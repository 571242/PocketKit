package cn.xianhua.pocketkit.vault;

import java.util.Arrays;

/**
 * Transport abstraction for zero-knowledge remote storage of encrypted {@code PKV1} vault files.
 *
 * <p>Implementations transfer ONLY authenticated, encrypted {@code PKV1} byte envelopes and
 * never handle master passwords or decrypted vault payloads.
 */
public interface VaultSyncTransport {

    /**
     * Snapshot of a remote encrypted {@code PKV1} vault file.
     */
    final class RemoteSnapshot {
        private final boolean exists;
        private final byte[] envelopeBytes;
        private final String versionToken;

        private RemoteSnapshot(boolean exists, byte[] envelopeBytes, String versionToken) {
            this.exists = exists;
            this.envelopeBytes = envelopeBytes == null ? null : Arrays.copyOf(envelopeBytes, envelopeBytes.length);
            this.versionToken = versionToken;
        }

        public static RemoteSnapshot notFound() {
            return new RemoteSnapshot(false, null, null);
        }

        public static RemoteSnapshot of(byte[] envelopeBytes, String versionToken) {
            return new RemoteSnapshot(true, envelopeBytes, versionToken);
        }

        public boolean exists() {
            return exists;
        }

        public byte[] getEnvelopeBytes() {
            return envelopeBytes == null ? null : Arrays.copyOf(envelopeBytes, envelopeBytes.length);
        }

        public String getVersionToken() {
            return versionToken;
        }
    }

    /**
     * Downloads the remote encrypted {@code PKV1} envelope bytes, or returns
     * {@link RemoteSnapshot#notFound()} if the remote file does not exist yet.
     */
    RemoteSnapshot download() throws VaultException;

    /**
     * Uploads encrypted {@code PKV1} envelope bytes to the remote backend.
     *
     * <p>Implementations must validate {@link Pkv1Envelope#inspectHeader(byte[])} before sending
     * to guarantee that unencrypted plaintext can never be uploaded.
     *
     * @param pkv1Bytes             Valid encrypted {@code PKV1} envelope bytes.
     * @param expectedVersionToken  Optional optimistic concurrency token (e.g. WebDAV ETag or GitHub blob SHA)
     *                              from the prior {@link #download()}, or {@code null} when creating a new file.
     * @return Snapshot containing the updated remote version token.
     * @throws VaultException with {@link VaultException.ErrorCode#SYNC_CONFLICT} if the remote file changed concurrently.
     */
    RemoteSnapshot upload(byte[] pkv1Bytes, String expectedVersionToken) throws VaultException;
}
