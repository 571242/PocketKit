package cn.xianhua.pocketkit.vault;

import cn.xianhua.pocketkit.vault.totp.Base32Codec;

import java.util.Objects;

/**
 * Unified authenticator item projected from either a standalone {@code type: "totp"}
 * {@link VaultEntry} or a password {@code type: "credential"} entry with an optional
 * {@code totp} sub-object.
 */
public final class VaultAuthenticatorItem {

    private final String entryId;
    private final VaultEntry.Type sourceType;
    private final String issuer;
    private final String account;
    private final TotpConfig totp;
    private final String category;

    public VaultAuthenticatorItem(
            String entryId,
            VaultEntry.Type sourceType,
            String issuer,
            String account,
            TotpConfig totp) {
        this(entryId, sourceType, issuer, account, totp, "");
    }

    public VaultAuthenticatorItem(
            String entryId,
            VaultEntry.Type sourceType,
            String issuer,
            String account,
            TotpConfig totp,
            String category) {
        this.entryId = Objects.requireNonNull(entryId, "entryId");
        this.sourceType = Objects.requireNonNull(sourceType, "sourceType");
        this.issuer = issuer == null ? "" : issuer;
        this.account = account == null ? "" : account;
        this.totp = Objects.requireNonNull(totp, "totp");
        this.category = category == null ? "" : category;
    }

    public String getEntryId() {
        return entryId;
    }

    public VaultEntry.Type getSourceType() {
        return sourceType;
    }

    public boolean isStandaloneTotp() {
        return sourceType == VaultEntry.Type.TOTP;
    }

    public String getIssuer() {
        return issuer;
    }

    public String getAccount() {
        return account;
    }

    public TotpConfig getTotp() {
        return totp;
    }

    public String getCategory() {
        return category;
    }

    public String generateCode(long epochSeconds) throws VaultException {
        byte[] keyBytes = null;
        try {
            keyBytes = Base32Codec.decode(totp.getSecret());
            return cn.xianhua.pocketkit.vault.totp.TotpGenerator.generateCode(
                    keyBytes,
                    epochSeconds,
                    totp.getAlgorithm().toTotpAlgorithm(),
                    totp.getDigits(),
                    totp.getPeriod());
        } catch (IllegalArgumentException ex) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, ex.getMessage());
        } catch (IllegalStateException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "TOTP HMAC generation failed");
        } finally {
            Base32Codec.wipe(keyBytes);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VaultAuthenticatorItem)) return false;
        VaultAuthenticatorItem that = (VaultAuthenticatorItem) o;
        return Objects.equals(entryId, that.entryId)
                && sourceType == that.sourceType
                && Objects.equals(issuer, that.issuer)
                && Objects.equals(account, that.account)
                && Objects.equals(totp, that.totp)
                && Objects.equals(category, that.category);
    }

    @Override
    public int hashCode() {
        return Objects.hash(entryId, sourceType, issuer, account, totp, category);
    }

    @Override
    public String toString() {
        return "VaultAuthenticatorItem{entryId='" + entryId + "', sourceType=" + sourceType
                + ", issuer='" + issuer + "', redacted=true}";
    }
}
