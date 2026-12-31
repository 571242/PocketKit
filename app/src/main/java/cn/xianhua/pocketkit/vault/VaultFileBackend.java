package cn.xianhua.pocketkit.vault;

import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * Atomic file persistence backend for encrypted {@code PKV1} vault bytes.
 *
 * <p>On Android, {@link #androidAtomic(File)} delegates to {@link android.util.AtomicFile}
 * under {@code context.getNoBackupFilesDir()}. On host JVM tests, {@link #jvmAtomic(File)}
 * implements equivalent temp-file + fsync + atomic rename semantics without Android framework stubs.
 */
public interface VaultFileBackend {

    File targetFile();

    boolean exists();

    byte[] read() throws IOException;

    void write(byte[] data) throws IOException;

    void delete() throws IOException;

    static VaultFileBackend androidAtomic(File targetFile) {
        return new AndroidAtomicBackend(targetFile);
    }

    static VaultFileBackend jvmAtomic(File targetFile) {
        return new JvmAtomicBackend(targetFile);
    }

    final class AndroidAtomicBackend implements VaultFileBackend {
        private final File target;

        AndroidAtomicBackend(File target) {
            this.target = target;
        }

        @Override
        public File targetFile() {
            return target;
        }

        @Override
        public boolean exists() {
            return target.exists() || new File(target.getPath() + ".bak").exists();
        }

        @Override
        public byte[] read() throws IOException {
            return new AtomicFile(target).readFully();
        }

        @Override
        public void write(byte[] data) throws IOException {
            ensureParentDir(target);
            AtomicFile atomic = new AtomicFile(target);
            FileOutputStream stream = null;
            try {
                stream = atomic.startWrite();
                stream.write(data);
                stream.flush();
                atomic.finishWrite(stream);
                stream = null;
            } finally {
                if (stream != null) {
                    atomic.failWrite(stream);
                }
            }
        }

        @Override
        public void delete() {
            new AtomicFile(target).delete();
        }
    }

    final class JvmAtomicBackend implements VaultFileBackend {
        private final File target;

        JvmAtomicBackend(File target) {
            this.target = target;
        }

        @Override
        public File targetFile() {
            return target;
        }

        @Override
        public boolean exists() {
            return target.isFile();
        }

        @Override
        public byte[] read() throws IOException {
            return Files.readAllBytes(target.toPath());
        }

        @Override
        public void write(byte[] data) throws IOException {
            File parent = ensureParentDir(target);
            File tmp = new File(parent, target.getName() + ".tmp." + UUID.randomUUID().toString().replace("-", ""));
            boolean committed = false;
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(data);
                    fos.flush();
                    fos.getFD().sync();
                }
                try {
                    Files.move(tmp.toPath(), target.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                committed = true;
            } finally {
                if (!committed && tmp.exists()) {
                    // Best-effort cleanup of uncommitted staging file; never touch target.
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }

        @Override
        public void delete() throws IOException {
            Files.deleteIfExists(target.toPath());
        }
    }

    static File ensureParentDir(File target) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("Failed to create vault directory");
        }
        return parent;
    }
}
