package cn.xianhua.pocketkit.remote;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;

/**
 * Pure Java 17 unit tests for {@link SafeRemoteClient}: cross-protocol CRLF validation,
 * WebDAV pre-delete emptiness checks, centralized staged uploads, and single-retry read recovery.
 */
public final class SafeRemoteClientTest {

    @Test
    public void rejectsCrAndLfAcrossAllProtocolsAndOperations() throws Exception {
        File source = Files.createTempFile("pocketkit-safe-crlf-", ".txt").toFile();
        Files.write(source.toPath(), "data".getBytes(StandardCharsets.UTF_8));
        try {
            for (RemoteSession.Protocol protocol : RemoteSession.Protocol.values()) {
                FakeRemoteClient delegate = new FakeRemoteClient(protocol);
                SafeRemoteClient client = new SafeRemoteClient(protocol, delegate, null);

                expectIOException(() -> client.list("/dir\r\nDELE /x"), protocol + " list CRLF");
                expectIOException(() -> client.open("/file\nname"), protocol + " open LF");
                expectIOException(() -> client.upload("/file\rname", source), protocol + " upload CR");
                expectIOException(() -> client.delete("/file\r\n", false), protocol + " delete CRLF");
                expectIOException(() -> client.mkdir("/dir\n"), protocol + " mkdir LF");
                expectIOException(() -> client.rename("/a\rb", "c"), protocol + " rename path CR");
                expectIOException(() -> client.rename("/a", "c\nd"), protocol + " rename newName LF");

                check(delegate.calls.isEmpty(),
                        protocol + " must block CRLF before delegating any call: " + delegate.calls);
            }
        } finally {
            source.delete();
        }
    }

    @Test
    public void webDavBlocksNonEmptyDirectoryDeleteAndAllowsEmptyDirectoryDelete() throws Exception {
        FakeRemoteClient dav = new FakeRemoteClient(RemoteSession.Protocol.WEBDAV);
        dav.dirListings.put("/nonempty", Collections.singletonList(
                new RemoteClient.Entry("child.txt", "/nonempty/child.txt", false, 10, 0)));
        dav.dirListings.put("/empty", Collections.emptyList());

        SafeRemoteClient client = new SafeRemoteClient(RemoteSession.Protocol.WEBDAV, dav, null);

        expectIOException(() -> client.delete("/nonempty", true),
                "WebDAV non-empty directory delete must fail");
        check(!dav.calls.contains("delete:/nonempty:true"),
                "WebDAV must not invoke native DELETE on non-empty directory");

        client.delete("/empty", true);
        check(dav.calls.contains("list:/empty") && dav.calls.contains("delete:/empty:true"),
                "WebDAV empty directory delete checks list() then delegates delete()");

        dav.calls.clear();
        client.delete("/file.txt", false);
        check(!dav.calls.contains("list:/file.txt") && dav.calls.contains("delete:/file.txt:false"),
                "WebDAV file delete delegates directly without list()");

        // Non-WebDAV protocols rely on native non-recursive rmdir.
        FakeRemoteClient sftp = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        SafeRemoteClient safeSftp = new SafeRemoteClient(RemoteSession.Protocol.SFTP, sftp, null);
        safeSftp.delete("/dir", true);
        check(sftp.calls.equals(Collections.singletonList("delete:/dir:true")),
                "SFTP directory delete delegates directly: " + sftp.calls);
    }

    @Test
    public void stagedUploadCommitsAndReplacesExistingFileForSftpSmbAndFtp() throws Exception {
        byte[] oldBytes = "old-important-content".getBytes(StandardCharsets.UTF_8);
        byte[] newBytes = "new-uploaded-content-12345".getBytes(StandardCharsets.UTF_8);
        File source = Files.createTempFile("pocketkit-safe-up-", ".bin").toFile();
        Files.write(source.toPath(), newBytes);
        try {
            for (RemoteSession.Protocol protocol : new RemoteSession.Protocol[]{
                    RemoteSession.Protocol.SFTP,
                    RemoteSession.Protocol.SMB,
                    RemoteSession.Protocol.FTP
            }) {
                String target = protocol == RemoteSession.Protocol.SMB
                        ? "\\docs\\report.bin" : "/docs/report.bin";

                // 1. New file upload: staged temp -> rename to target.
                FakeRemoteClient fresh = new FakeRemoteClient(protocol);
                SafeRemoteClient safeFresh = new SafeRemoteClient(protocol, fresh, null);
                safeFresh.upload(target, source);

                check(Arrays.equals(newBytes, fresh.files.get(target)),
                        protocol + " target has exact uploaded bytes");
                check(fresh.files.size() == 1,
                        protocol + " no leftover temp files after commit: " + fresh.files.keySet());
                check(fresh.uploadedPaths.size() == 1 && !fresh.uploadedPaths.get(0).equals(target)
                                && fresh.uploadedPaths.get(0).contains(".pocketkit-tmp-"),
                        protocol + " uploaded via sibling temp path: " + fresh.uploadedPaths);

                // 2. Existing file overwrite when protocol rename refuses overwrite.
                FakeRemoteClient existing = new FakeRemoteClient(protocol);
                existing.refuseRenameOverwrite = true;
                existing.files.put(target, oldBytes);
                SafeRemoteClient safeExisting = new SafeRemoteClient(protocol, existing, null);
                safeExisting.upload(target, source);

                check(Arrays.equals(newBytes, existing.files.get(target)),
                        protocol + " replaced existing target safely");
                check(existing.files.size() == 1,
                        protocol + " cleaned backup and temp files: " + existing.files.keySet());
            }
        } finally {
            source.delete();
        }
    }

    @Test
    public void stagedUploadCleansTempAndPreservesExistingTargetOnFailure() throws Exception {
        byte[] oldBytes = "original-file".getBytes(StandardCharsets.UTF_8);
        byte[] newBytes = "partial-new-file".getBytes(StandardCharsets.UTF_8);
        File source = Files.createTempFile("pocketkit-safe-fail-", ".bin").toFile();
        Files.write(source.toPath(), newBytes);
        try {
            // Case A: upload to temp fails mid-transfer.
            FakeRemoteClient uploadFails = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
            uploadFails.files.put("/keep.txt", oldBytes);
            uploadFails.failUpload = new IOException("connection dropped mid-transfer");
            SafeRemoteClient safeA = new SafeRemoteClient(RemoteSession.Protocol.SFTP, uploadFails, null);

            expectIOException(() -> safeA.upload("/keep.txt", source), "upload failure propagates");
            check(Arrays.equals(oldBytes, uploadFails.files.get("/keep.txt")),
                    "existing file untouched when staged upload fails");
            check(uploadFails.files.size() == 1,
                    "temp file deleted after upload failure: " + uploadFails.files.keySet());
            check(uploadFails.calls.stream().anyMatch(c -> c.startsWith("delete:/.pocketkit-tmp-")),
                    "temp file cleanup delete() was invoked: " + uploadFails.calls);

            // Case B: rename fails -> temp file deleted and existing file preserved.
            FakeRemoteClient renameFails = new FakeRemoteClient(RemoteSession.Protocol.SMB);
            renameFails.files.put("\\keep.txt", oldBytes);
            renameFails.failAllRenames = new IOException("rename refused");
            SafeRemoteClient safeB = new SafeRemoteClient(RemoteSession.Protocol.SMB, renameFails, null);

            expectIOException(() -> safeB.upload("\\keep.txt", source), "rename failure propagates");
            check(Arrays.equals(oldBytes, renameFails.files.get("\\keep.txt")),
                    "existing SMB file untouched when promote rename fails");
            check(renameFails.files.size() == 1,
                    "SMB temp file cleaned up after rename failure: " + renameFails.files.keySet());

            // Case C: backup succeeds, second promote rename fails -> backup restored & temp deleted.
            FakeRemoteClient promoteFails = new FakeRemoteClient(RemoteSession.Protocol.FTP);
            promoteFails.files.put("/keep.txt", oldBytes);
            promoteFails.refuseRenameOverwrite = true;
            promoteFails.failSecondTempRename = true;
            SafeRemoteClient safeC = new SafeRemoteClient(RemoteSession.Protocol.FTP, promoteFails, null);

            expectIOException(() -> safeC.upload("/keep.txt", source), "promote failure propagates");
            check(Arrays.equals(oldBytes, promoteFails.files.get("/keep.txt")),
                    "existing FTP file restored from backup when promote fails");
            check(promoteFails.files.size() == 1,
                    "temp file deleted and backup restored: " + promoteFails.files.keySet());
        } finally {
            source.delete();
        }
    }

    @Test
    public void webDavUploadDelegatesDirectlyWithoutTempStaging() throws Exception {
        byte[] payload = "direct-webdav".getBytes(StandardCharsets.UTF_8);
        File source = Files.createTempFile("pocketkit-dav-direct-", ".bin").toFile();
        Files.write(source.toPath(), payload);
        try {
            FakeRemoteClient dav = new FakeRemoteClient(RemoteSession.Protocol.WEBDAV);
            SafeRemoteClient safeDav = new SafeRemoteClient(RemoteSession.Protocol.WEBDAV, dav, null);

            safeDav.upload("/direct.bin", source);
            check(dav.uploadedPaths.equals(Collections.singletonList("/direct.bin")),
                    "WebDAV must upload directly to target path without temp staging: " + dav.uploadedPaths);
            check(dav.calls.stream().noneMatch(c -> c.startsWith("rename:")),
                    "WebDAV must not issue MOVE/rename during upload: " + dav.calls);
        } finally {
            source.delete();
        }
    }

    @Test
    public void recoversOnceForDeadOrDroppedReadCallsAndNeverRetriesMutations() throws Exception {
        // 1. alive() == false before list() -> closes stale, reconnects once, succeeds.
        FakeRemoteClient stale1 = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        stale1.alive = false;
        FakeRemoteClient fresh1 = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        fresh1.dirListings.put("/", Collections.singletonList(
                new RemoteClient.Entry("ok.txt", "/ok.txt", false, 3, 0)));
        AtomicInteger reconnects1 = new AtomicInteger();
        SafeRemoteClient client1 = new SafeRemoteClient(RemoteSession.Protocol.SFTP, stale1, () -> {
            reconnects1.incrementAndGet();
            return fresh1;
        });

        List<RemoteClient.Entry> entries = client1.list("/");
        check(reconnects1.get() == 1, "reconnected exactly once when alive() was false");
        check(stale1.closed, "stale client was closed before reconnect");
        check(entries.size() == 1 && "ok.txt".equals(entries.get(0).name), "recovered list succeeded");

        // 2. open() hits SocketException -> closes stale, reconnects once, succeeds.
        FakeRemoteClient stale2 = new FakeRemoteClient(RemoteSession.Protocol.FTP);
        stale2.failOpen = new SocketException("Connection reset");
        FakeRemoteClient fresh2 = new FakeRemoteClient(RemoteSession.Protocol.FTP);
        fresh2.files.put("/doc.txt", "hello".getBytes(StandardCharsets.UTF_8));
        AtomicInteger reconnects2 = new AtomicInteger();
        SafeRemoteClient client2 = new SafeRemoteClient(RemoteSession.Protocol.FTP, stale2, () -> {
            reconnects2.incrementAndGet();
            return fresh2;
        });

        try (InputStream in = client2.open("/doc.txt")) {
            check("hello".equals(readText(in)), "recovered open() returned file content");
        }
        check(reconnects2.get() == 1, "open() reconnected exactly once on SocketException");
        check(stale2.closed, "stale client closed after transport error");

        // 3. Single-retry limit: if recovered client also fails, do not reconnect a second time.
        FakeRemoteClient stale3 = new FakeRemoteClient(RemoteSession.Protocol.SMB);
        stale3.failList = new SocketException("Broken pipe");
        FakeRemoteClient alsoBroken = new FakeRemoteClient(RemoteSession.Protocol.SMB);
        alsoBroken.failList = new SocketException("Still down");
        AtomicInteger reconnects3 = new AtomicInteger();
        SafeRemoteClient client3 = new SafeRemoteClient(RemoteSession.Protocol.SMB, stale3, () -> {
            reconnects3.incrementAndGet();
            return alsoBroken;
        });
        expectIOException(() -> client3.list("\\"), "second failure propagates");
        check(reconnects3.get() == 1, "must not retry more than once: " + reconnects3.get());

        // 4. Non-recoverable errors (host-key / TLS handshake / not found) must NOT reconnect.
        FakeRemoteClient semantic = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        semantic.failList = new IOException("not found",
                new SftpException(ChannelSftp.SSH_FX_NO_SUCH_FILE, "No such file"));
        semantic.failOpen = new SSLHandshakeException("wrong cert");
        AtomicInteger reconnects4 = new AtomicInteger();
        SafeRemoteClient client4 = new SafeRemoteClient(RemoteSession.Protocol.SFTP, semantic, () -> {
            reconnects4.incrementAndGet();
            return new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        });
        expectIOException(() -> client4.list("/missing"), "not found propagates");
        expectIOException(() -> client4.open("/tls"), "SSLHandshakeException propagates");
        check(reconnects4.get() == 0, "must not reconnect on semantic/TLS handshake errors");

        // 5. Mutating operations must NEVER auto-retry.
        File source = Files.createTempFile("pocketkit-no-retry-", ".bin").toFile();
        Files.write(source.toPath(), "x".getBytes(StandardCharsets.UTF_8));
        try {
            FakeRemoteClient mut = new FakeRemoteClient(RemoteSession.Protocol.FTP);
            mut.failDelete = new SocketException("dropped");
            mut.failRename = new SocketException("dropped");
            mut.failMkdir = new SocketException("dropped");
            mut.failUpload = new SocketException("dropped");
            AtomicInteger mutReconnects = new AtomicInteger();
            SafeRemoteClient safeMut = new SafeRemoteClient(RemoteSession.Protocol.FTP, mut, () -> {
                mutReconnects.incrementAndGet();
                return new FakeRemoteClient(RemoteSession.Protocol.FTP);
            });

            expectIOException(() -> safeMut.delete("/a", false), "delete failure propagates");
            expectIOException(() -> safeMut.rename("/a", "b"), "rename failure propagates");
            expectIOException(() -> safeMut.mkdir("/d"), "mkdir failure propagates");
            expectIOException(() -> safeMut.upload("/u", source), "upload failure propagates");
            check(mutReconnects.get() == 0,
                    "mutations must never trigger reconnect: " + mutReconnects.get());
        } finally {
            source.delete();
        }
    }

    @Test
    public void aliveRecoversWhenDeadAndClosePreventsFurtherReconnects() throws Exception {
        FakeRemoteClient dead = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        dead.alive = false;
        FakeRemoteClient live = new FakeRemoteClient(RemoteSession.Protocol.SFTP);
        AtomicInteger reconnects = new AtomicInteger();
        SafeRemoteClient client = new SafeRemoteClient(RemoteSession.Protocol.SFTP, dead, () -> {
            reconnects.incrementAndGet();
            return live;
        });

        check(client.alive(), "alive() recovers dead transport once");
        check(reconnects.get() == 1 && dead.closed, "alive() closed dead client and reconnected once");

        client.close();
        check(live.closed, "close() closes active delegate");
        check(!client.alive(), "alive() returns false after close() without reconnecting");
        check(reconnects.get() == 1, "close() prevents further reconnects");
        expectIOException(() -> client.list("/"), "list() fails after close()");
    }

    private static final class FakeRemoteClient implements RemoteClient {
        final RemoteSession.Protocol protocol;
        final List<String> calls = new ArrayList<>();
        final List<String> uploadedPaths = new ArrayList<>();
        final Map<String, byte[]> files = new HashMap<>();
        final Map<String, List<Entry>> dirListings = new HashMap<>();
        boolean alive = true;
        boolean closed;
        boolean refuseRenameOverwrite;
        boolean failSecondTempRename;
        int tempRenameAttempts;
        IOException failList;
        IOException failOpen;
        IOException failUpload;
        IOException failDelete;
        IOException failRename;
        IOException failAllRenames;
        IOException failMkdir;

        FakeRemoteClient(RemoteSession.Protocol protocol) {
            this.protocol = protocol;
        }

        @Override public String label() { return protocol.label; }
        @Override public String describe() { return protocol.label + " fake"; }

        @Override public List<Entry> list(String path) throws IOException {
            calls.add("list:" + path);
            if (failList != null) throw failList;
            return dirListings.getOrDefault(path, Collections.emptyList());
        }

        @Override public InputStream open(String path) throws IOException {
            calls.add("open:" + path);
            if (failOpen != null) throw failOpen;
            byte[] data = files.get(path);
            if (data == null) throw new IOException("not found: " + path);
            return new ByteArrayInputStream(data);
        }

        @Override public void upload(String path, File source) throws IOException {
            calls.add("upload:" + path);
            uploadedPaths.add(path);
            if (failUpload != null) {
                files.put(path, new byte[]{1, 2}); // simulate partial remote file left behind
                throw failUpload;
            }
            files.put(path, Files.readAllBytes(source.toPath()));
        }

        @Override public void delete(String path, boolean directory) throws IOException {
            calls.add("delete:" + path + ":" + directory);
            if (failDelete != null) throw failDelete;
            files.remove(path);
        }

        @Override public void rename(String path, String newName) throws IOException {
            calls.add("rename:" + path + "->" + newName);
            if (failAllRenames != null) throw failAllRenames;
            if (failRename != null) throw failRename;
            if (failSecondTempRename && path.contains(".pocketkit-tmp-")) {
                tempRenameAttempts++;
                if (tempRenameAttempts >= 2) {
                    throw new IOException("simulated second promote failure");
                }
            }
            char sep = protocol == RemoteSession.Protocol.SMB ? '\\' : '/';
            int idx = path.lastIndexOf(sep);
            String parent = idx < 0 ? "" : (idx == 0 ? String.valueOf(sep) : path.substring(0, idx));
            String dest = parent.isEmpty() ? newName
                    : (parent.charAt(parent.length() - 1) == sep ? parent + newName : parent + sep + newName);
            if (refuseRenameOverwrite && files.containsKey(dest)) {
                throw new IOException("target exists: " + dest);
            }
            byte[] data = files.remove(path);
            if (data == null) throw new IOException("source missing: " + path);
            files.put(dest, data);
        }

        @Override public void mkdir(String path) throws IOException {
            calls.add("mkdir:" + path);
            if (failMkdir != null) throw failMkdir;
        }

        @Override public boolean alive() { return alive && !closed; }

        @Override public void close() { closed = true; }
    }

    private static String readText(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n > 0) out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void expectIOException(ThrowingRunnable action, String message) throws Exception {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected IOException: " + message);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
