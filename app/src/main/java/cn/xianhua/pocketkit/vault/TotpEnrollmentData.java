package cn.xianhua.pocketkit.vault;

import java.util.Map;
import java.util.Objects;

/**
 * Validated TOTP account enrollment parameters ready for review and storage inside
 * a {@link VaultEntry} of type {@link VaultEntry.Type#TOTP}.
 *
 * <p>{@link #toString()} intentionally redacts the Base32 secret so sensitive material
 * is never leaked to logs or diagnostics.
 */
public final class TotpEnrollmentData {

    public static final int DEFAULT_DIGITS = 6;
    public static final int DEFAULT_PERIOD = 30;
    public static final int MIN_PERIOD = 1;
    public static final int MAX_PERIOD = 300;

    public static final String FIELD_ISSUER = "totp_issuer";
    public static final String FIELD_ACCOUNT = "totp_account";
    public static final String FIELD_SECRET = "totp_secret";
    public static final String FIELD_ALGORITHM = "totp_algorithm";
    public static final String FIELD_DIGITS = "totp_digits";
    public static final String FIELD_PERIOD = "totp_period";

    private final String issuer;
    private final String accountLabel;
    private final String secret;
    private final TotpAlgorithm algorithm;
    private final int digits;
    private final int period;

    public TotpEnrollmentData(
            String issuer,
            String accountLabel,
            String secret,
            TotpAlgorithm algorithm,
            int digits,
            int period) {
        this.issuer = issuer == null ? "" : issuer.trim();
        this.accountLabel = accountLabel == null ? "" : accountLabel.trim();
        this.secret = Objects.requireNonNull(secret, "secret");
        this.algorithm = algorithm == null ? TotpAlgorithm.SHA1 : algorithm;
        this.digits = digits;
        this.period = period;
    }

    public String getIssuer() {
        return issuer;
    }

    public String getAccountLabel() {
        return accountLabel;
    }

    public String getSecret() {
        return secret;
    }

    public TotpAlgorithm getAlgorithm() {
        return algorithm;
    }

    public int getDigits() {
        return digits;
    }

    public int getPeriod() {
        return period;
    }

    public String getDisplayTitle() {
        if (!issuer.isEmpty() && !accountLabel.isEmpty()) {
            return issuer + " (" + accountLabel + ")";
        }
        if (!issuer.isEmpty()) {
            return issuer;
        }
        if (!accountLabel.isEmpty()) {
            return accountLabel;
        }
        return "两步验证账号";
    }

    /**
     * Converts this validated TOTP account into a {@link TotpConfig} compatible with the
     * unified {@code PKV1} vault authenticator model.
     */
    public TotpConfig toTotpConfig() throws VaultException {
        TotpConfig.Algorithm configAlgorithm;
        if (algorithm == TotpAlgorithm.SHA256) {
            configAlgorithm = TotpConfig.Algorithm.SHA256;
        } else if (algorithm == TotpAlgorithm.SHA512) {
            configAlgorithm = TotpConfig.Algorithm.SHA512;
        } else {
            configAlgorithm = TotpConfig.Algorithm.SHA1;
        }
        return new TotpConfig(secret, configAlgorithm, digits, period);
    }

    /**
     * Converts this validated TOTP account into a {@link VaultEntry} stored inside the
     * same encrypted {@code PKV1} vault document.
     */
    public VaultEntry toVaultEntry() {
        TotpConfig config;
        try {
            config = toTotpConfig();
        } catch (VaultException ex) {
            throw new IllegalStateException("Invalid TOTP enrollment parameters", ex);
        }
        return VaultEntry.newTotp(issuer, accountLabel, config)
                .title(getDisplayTitle())
                .username(accountLabel)
                .category("2FA")
                .build();
    }

    /**
     * Restores and validates a {@link TotpEnrollmentData} from a stored {@link VaultEntry}.
     */
    public static TotpEnrollmentData fromVaultEntry(VaultEntry entry) throws TotpParseException {
        if (entry == null || entry.getType() != VaultEntry.Type.TOTP) {
            throw new TotpParseException(TotpParseException.ErrorKind.MALFORMED_URI, "该条目不是 TOTP 验证器记录");
        }
        TotpConfig totp = entry.getTotp();
        if (totp != null) {
            String issuer = entry.getIssuer();
            String account = !entry.getAccount().isEmpty() ? entry.getAccount() : entry.getUsername();
            return TotpUriParser.parseManualEntry(
                    issuer,
                    account,
                    totp.getSecret(),
                    totp.getAlgorithm().getWireValue(),
                    String.valueOf(totp.getDigits()),
                    String.valueOf(totp.getPeriod()));
        }
        Map<String, String> fields = entry.getCustomFields();
        String issuer = fields.getOrDefault(FIELD_ISSUER, "");
        String account = fields.getOrDefault(FIELD_ACCOUNT, entry.getUsername());
        String secret = fields.getOrDefault(FIELD_SECRET, "");
        String algorithm = fields.getOrDefault(FIELD_ALGORITHM, TotpAlgorithm.SHA1.getWireValue());
        String digits = fields.getOrDefault(FIELD_DIGITS, String.valueOf(DEFAULT_DIGITS));
        String period = fields.getOrDefault(FIELD_PERIOD, String.valueOf(DEFAULT_PERIOD));
        return TotpUriParser.parseManualEntry(issuer, account, secret, algorithm, digits, period);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TotpEnrollmentData)) return false;
        TotpEnrollmentData that = (TotpEnrollmentData) o;
        return digits == that.digits
                && period == that.period
                && Objects.equals(issuer, that.issuer)
                && Objects.equals(accountLabel, that.accountLabel)
                && Objects.equals(secret, that.secret)
                && algorithm == that.algorithm;
    }

    @Override
    public int hashCode() {
        return Objects.hash(issuer, accountLabel, secret, algorithm, digits, period);
    }

    @Override
    public String toString() {
        return "TotpEnrollmentData{issuer='" + issuer + "', accountLabel='" + accountLabel
                + "', algorithm=" + algorithm + ", digits=" + digits + ", period=" + period
                + ", secret=[REDACTED]}";
    }
}
