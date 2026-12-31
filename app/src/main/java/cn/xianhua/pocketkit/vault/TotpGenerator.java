package cn.xianhua.pocketkit.vault;

import cn.xianhua.pocketkit.vault.totp.Base32Codec;

/**
 * Deprecated delegating wrapper over {@link cn.xianhua.pocketkit.vault.totp.TotpGenerator}
 * and {@link Base32Codec}.
 *
 * @deprecated Use {@link cn.xianhua.pocketkit.vault.totp.TotpGenerator} and {@link Base32Codec} directly.
 */
@Deprecated
public final class TotpGenerator {

    private TotpGenerator() {
    }

    /**
     * Generates a zero-padded TOTP code for the given {@link TotpConfig} and UNIX epoch seconds.
     */
    public static String generateCode(TotpConfig config, long epochSeconds) throws VaultException {
        if (config == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP configuration must not be null");
        }
        byte[] keyBytes = decodeBase32(config.getSecret());
        try {
            return cn.xianhua.pocketkit.vault.totp.TotpGenerator.generateCode(
                    keyBytes,
                    epochSeconds,
                    config.getAlgorithm().toTotpAlgorithm(),
                    config.getDigits(),
                    config.getPeriod());
        } catch (IllegalArgumentException ex) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, ex.getMessage());
        } catch (IllegalStateException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "TOTP HMAC generation failed");
        } finally {
            VaultKeyDerivation.wipe(keyBytes);
        }
    }

    /**
     * Returns the number of whole seconds remaining in the current TOTP time step.
     */
    public static int remainingSeconds(TotpConfig config, long epochSeconds) {
        return cn.xianhua.pocketkit.vault.totp.TotpGenerator.remainingSeconds(epochSeconds, config.getPeriod());
    }

    /**
     * Decodes an RFC 4648 Base32 string (case-insensitive, ignoring spaces/hyphens and optional '=' padding).
     * Caller is responsible for wiping the returned byte array in a {@code finally} block.
     */
    public static byte[] decodeBase32(String base32) throws VaultException {
        try {
            return Base32Codec.decode(base32);
        } catch (IllegalArgumentException ex) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, ex.getMessage());
        }
    }
}
