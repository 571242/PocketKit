package cn.xianhua.pocketkit.totp;

import cn.xianhua.pocketkit.vault.VaultEntry;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * In-memory decrypted TOTP account backed by a mutable {@code byte[]} secret buffer
 * that is explicitly zeroed via {@link Arrays#fill(byte[], byte)} when the session locks
 * or the Activity is destroyed.
 *
 * <p>Persisted inside the shared encrypted {@code PKV1} vault as a {@link VaultEntry}
 * with {@code category = "totp"} and TOTP parameters stored in {@code customFields}.
 */
public final class TotpAccount {

    public static final String VAULT_CATEGORY = "totp";
    public static final String FIELD_SECRET = "totp_secret";
    public static final String FIELD_ISSUER = "totp_issuer";
    public static final String FIELD_DIGITS = "totp_digits";
    public static final String FIELD_PERIOD = "totp_period";
    public static final String FIELD_ALGORITHM = "totp_algorithm";

    private final String id;
    private final String issuer;
    private final String accountName;
    private final byte[] secretBytes;
    private final int digits;
    private final int periodSeconds;
    private final TotpGenerator.Algorithm algorithm;
    private boolean wiped;

    public TotpAccount(
            String id,
            String issuer,
            String accountName,
            byte[] secretBytes,
            int digits,
            int periodSeconds,
            TotpGenerator.Algorithm algorithm) {
        if (secretBytes == null || secretBytes.length == 0) {
            throw new IllegalArgumentException("TOTP secret bytes must not be empty");
        }
        this.id = (id == null || id.isEmpty()) ? UUID.randomUUID().toString() : id;
        this.issuer = issuer == null ? "" : issuer.trim();
        this.accountName = accountName == null ? "" : accountName.trim();
        this.secretBytes = secretBytes;
        this.digits = digits;
        this.periodSeconds = periodSeconds;
        this.algorithm = algorithm == null ? TotpGenerator.Algorithm.SHA1 : algorithm;
        this.wiped = false;
    }

    public String getId() {
        return id;
    }

    public String getIssuer() {
        return issuer;
    }

    public String getAccountName() {
        return accountName;
    }

    public String getDisplayLabel() {
        if (!issuer.isEmpty() && !accountName.isEmpty()) {
            return issuer + " (" + accountName + ")";
        }
        if (!issuer.isEmpty()) {
            return issuer;
        }
        if (!accountName.isEmpty()) {
            return accountName;
        }
        return "TOTP";
    }

    public int getDigits() {
        return digits;
    }

    public int getPeriodSeconds() {
        return periodSeconds;
    }

    public TotpGenerator.Algorithm getAlgorithm() {
        return algorithm;
    }

    public boolean isWiped() {
        return wiped;
    }

    /**
     * Generates the live TOTP code for {@code epochSeconds}.
     *
     * @throws IllegalStateException if this account's secret buffer has already been wiped.
     */
    public String generateCode(long epochSeconds) {
        if (wiped) {
            throw new IllegalStateException("TOTP secret has been wiped");
        }
        return TotpGenerator.generate(secretBytes, epochSeconds, periodSeconds, digits, algorithm);
    }

    /**
     * Zeroes the decrypted TOTP secret buffer in place using {@link Arrays#fill(byte[], byte)}.
     */
    public void wipe() {
        Arrays.fill(secretBytes, (byte) 0);
        wiped = true;
    }

    /** Package-private accessor for unit tests verifying {@link Arrays#fill} zeroization. */
    byte[] secretBufferForTest() {
        return secretBytes;
    }

    public static boolean isTotpEntry(VaultEntry entry) {
        if (entry == null) {
            return false;
        }
        Map<String, String> fields = entry.getCustomFields();
        String secret = fields.get(FIELD_SECRET);
        return VAULT_CATEGORY.equals(entry.getCategory()) && secret != null && !secret.trim().isEmpty();
    }

    /**
     * Converts a {@link VaultEntry} from the encrypted {@code PKV1} vault into an in-memory
     * {@link TotpAccount} whose secret is decoded into a wipeable {@code byte[]} buffer.
     */
    public static TotpAccount fromVaultEntry(VaultEntry entry) {
        Objects.requireNonNull(entry, "entry");
        Map<String, String> fields = entry.getCustomFields();
        String base32Secret = fields.get(FIELD_SECRET);
        if (base32Secret == null || base32Secret.trim().isEmpty()) {
            throw new IllegalArgumentException("VaultEntry does not contain a TOTP secret");
        }
        byte[] secretBytes = TotpGenerator.decodeBase32(base32Secret);
        String issuer = fields.getOrDefault(FIELD_ISSUER, entry.getTitle());
        String accountName = entry.getUsername();
        int digits = parseIntOrDefault(fields.get(FIELD_DIGITS), TotpGenerator.DEFAULT_DIGITS);
        int period = parseIntOrDefault(fields.get(FIELD_PERIOD), TotpGenerator.DEFAULT_PERIOD_SECONDS);
        TotpGenerator.Algorithm algorithm = TotpGenerator.Algorithm.parse(fields.get(FIELD_ALGORITHM));
        return new TotpAccount(entry.getId(), issuer, accountName, secretBytes, digits, period, algorithm);
    }

    /**
     * Builds a {@link VaultEntry} suitable for persisting inside {@code VaultDocument}.
     */
    public static VaultEntry toVaultEntry(
            String id,
            String issuer,
            String accountName,
            String base32Secret,
            int digits,
            int periodSeconds,
            TotpGenerator.Algorithm algorithm) {
        String normalizedSecret = TotpGenerator.normalizeBase32(base32Secret);
        // Validate Base32 before persisting and immediately wipe probe buffer.
        byte[] probe = TotpGenerator.decodeBase32(normalizedSecret);
        Arrays.fill(probe, (byte) 0);

        String safeIssuer = issuer == null ? "" : issuer.trim();
        String safeAccount = accountName == null ? "" : accountName.trim();
        String title = safeIssuer.isEmpty() ? (safeAccount.isEmpty() ? "TOTP" : safeAccount) : safeIssuer;
        TotpGenerator.Algorithm alg = algorithm == null ? TotpGenerator.Algorithm.SHA1 : algorithm;

        VaultEntry.Builder builder = VaultEntry.newCredential(title)
                .username(safeAccount)
                .category(VAULT_CATEGORY)
                .customField(FIELD_SECRET, normalizedSecret)
                .customField(FIELD_ISSUER, safeIssuer)
                .customField(FIELD_DIGITS, Integer.toString(digits))
                .customField(FIELD_PERIOD, Integer.toString(periodSeconds))
                .customField(FIELD_ALGORITHM, alg.getWireName());
        if (id != null && !id.isEmpty()) {
            builder.id(id);
        }
        return builder.build();
    }

    private static int parseIntOrDefault(String raw, int defaultValue) {
        if (raw == null || raw.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    @Override
    public String toString() {
        return "TotpAccount{id='" + id + "', issuer='" + issuer + "', digits=" + digits
                + ", period=" + periodSeconds + ", algorithm=" + algorithm + ", wiped=" + wiped + "}";
    }
}
