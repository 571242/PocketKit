package cn.xianhua.pocketkit.vault;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable, strictly validated GitHub repository target for encrypted vault synchronization.
 *
 * <p>Only {@code github.com} repositories are accepted (GitHub Enterprise custom hosts are
 * explicitly out of scope). Normalization follows the owner/repo validation rules from
 * {@code RepositoryUpdater}, but rejects invalid input instead of falling back to a default repo.
 */
public final class VaultGitHubConfig {

    public static final String DEFAULT_BRANCH = "main";
    public static final String DEFAULT_VAULT_PATH = VaultStore.DEFAULT_FILE_NAME;

    private static final Pattern OWNER_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,38}");
    private static final Pattern REPO_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern BRANCH_PATTERN = Pattern.compile("[A-Za-z0-9._/-]{1,200}");
    private static final Pattern PATH_SEGMENT_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern COMMIT_SHA_PATTERN = Pattern.compile("[0-9a-fA-F]{7,40}");

    private final String owner;
    private final String repo;
    private final String branch;
    private final String vaultPath;

    public VaultGitHubConfig(String repositoryInput, String branch, String vaultPath) {
        String normalizedRepo = normalizeRepository(repositoryInput);
        int slash = normalizedRepo.indexOf('/');
        this.owner = normalizedRepo.substring(0, slash);
        this.repo = normalizedRepo.substring(slash + 1);
        this.branch = normalizeBranch(branch == null || branch.trim().isEmpty() ? DEFAULT_BRANCH : branch);
        this.vaultPath = normalizeVaultPath(
                vaultPath == null || vaultPath.trim().isEmpty() ? DEFAULT_VAULT_PATH : vaultPath);
    }

    /**
     * Normalizes {@code owner/repo}, {@code https://github.com/owner/repo(.git)}, or
     * {@code git@github.com:owner/repo(.git)} into canonical {@code owner/repo} form.
     *
     * @throws IllegalArgumentException if the input is malformed or points to a non-GitHub host.
     */
    public static String normalizeRepository(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Repository must not be null");
        }
        String text = value.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Repository must not be empty");
        }
        if (text.contains("?") || text.contains("#") || text.contains("\\") || containsControlOrSpace(text)) {
            throw new IllegalArgumentException("Repository contains disallowed characters");
        }

        // Handle SCP-style git@github.com:owner/repo(.git)
        if (text.startsWith("git@")) {
            int colon = text.indexOf(':');
            if (colon <= 4) {
                throw new IllegalArgumentException("Invalid git repository address");
            }
            String host = text.substring(4, colon).toLowerCase(Locale.ROOT);
            if (!isAllowedGitHubHost(host)) {
                throw new IllegalArgumentException("Only github.com repositories are supported");
            }
            text = text.substring(colon + 1);
        } else {
            // Strip scheme if present; only https/http/ssh/git schemes are stripped and host is strictly checked.
            int schemeIdx = text.indexOf("://");
            if (schemeIdx >= 0) {
                String scheme = text.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
                if (!scheme.equals("https") && !scheme.equals("http") && !scheme.equals("ssh") && !scheme.equals("git")) {
                    throw new IllegalArgumentException("Unsupported repository URL scheme");
                }
                text = text.substring(schemeIdx + 3);
                text = text.replaceFirst("^[^/@]+@", "");
                int firstSlash = text.indexOf('/');
                if (firstSlash <= 0) {
                    throw new IllegalArgumentException("Repository URL is missing owner/repo");
                }
                String host = text.substring(0, firstSlash).toLowerCase(Locale.ROOT);
                if (!isAllowedGitHubHost(host)) {
                    throw new IllegalArgumentException("Only github.com repositories are supported");
                }
                text = text.substring(firstSlash + 1);
            } else {
                // No scheme: check if it starts with a host prefix like github.com/owner/repo or evil.com/owner/repo
                int firstSlash = text.indexOf('/');
                if (firstSlash > 0) {
                    String firstSegment = text.substring(0, firstSlash);
                    if (firstSegment.contains(".") || firstSegment.contains(":")) {
                        if (!isAllowedGitHubHost(firstSegment.toLowerCase(Locale.ROOT))) {
                            throw new IllegalArgumentException("Only github.com repositories are supported");
                        }
                        text = text.substring(firstSlash + 1);
                    }
                }
            }
        }

        // Trim leading/trailing slashes and optional .git suffix
        while (text.startsWith("/")) {
            text = text.substring(1);
        }
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.endsWith(".git")) {
            text = text.substring(0, text.length() - 4);
        }

        String[] parts = text.split("/", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("Repository must be in owner/repo format");
        }
        String owner = parts[0];
        String repo = parts[1];
        if (!OWNER_PATTERN.matcher(owner).matches() || owner.endsWith("-") || owner.contains("--")) {
            throw new IllegalArgumentException("Invalid GitHub repository owner");
        }
        if (!REPO_PATTERN.matcher(repo).matches() || repo.equals(".") || repo.equals("..")) {
            throw new IllegalArgumentException("Invalid GitHub repository name");
        }
        return owner + "/" + repo;
    }

    public static String normalizeBranch(String branch) {
        if (branch == null) {
            throw new IllegalArgumentException("Branch must not be null");
        }
        String trimmed = branch.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Branch must not be empty");
        }
        if (trimmed.startsWith("/") || trimmed.endsWith("/")
                || trimmed.contains("..") || trimmed.contains("//")
                || trimmed.endsWith(".lock") || !BRANCH_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid Git branch name");
        }
        return trimmed;
    }

    public static String normalizeVaultPath(String path) {
        if (path == null) {
            throw new IllegalArgumentException("Vault path must not be null");
        }
        String trimmed = path.trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty() || trimmed.contains("\\") || trimmed.contains("?") || trimmed.contains("#")) {
            throw new IllegalArgumentException("Invalid vault file path");
        }
        String[] segments = trimmed.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || !PATH_SEGMENT_PATTERN.matcher(seg).matches()) {
                throw new IllegalArgumentException("Invalid vault file path segment");
            }
        }
        return trimmed;
    }

    public static String validateCommitSha(String commitSha) {
        if (commitSha == null) {
            throw new IllegalArgumentException("Commit SHA must not be null");
        }
        String trimmed = commitSha.trim();
        if (!COMMIT_SHA_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid Git commit SHA");
        }
        return trimmed;
    }

    private static boolean isAllowedGitHubHost(String host) {
        return "github.com".equals(host) || "www.github.com".equals(host);
    }

    private static boolean containsControlOrSpace(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    public String getOwner() {
        return owner;
    }

    public String getRepo() {
        return repo;
    }

    public String getRepository() {
        return owner + "/" + repo;
    }

    public String getBranch() {
        return branch;
    }

    public String getVaultPath() {
        return vaultPath;
    }

    /** Canonical key used to track remote blob SHA per synced vault file. */
    public String fileTrackingKey() {
        return getRepository() + "@" + branch + ":" + vaultPath;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VaultGitHubConfig)) return false;
        VaultGitHubConfig that = (VaultGitHubConfig) o;
        return owner.equals(that.owner)
                && repo.equals(that.repo)
                && branch.equals(that.branch)
                && vaultPath.equals(that.vaultPath);
    }

    @Override
    public int hashCode() {
        return Objects.hash(owner, repo, branch, vaultPath);
    }

    @Override
    public String toString() {
        return "VaultGitHubConfig{repository='" + getRepository()
                + "', branch='" + branch
                + "', vaultPath='" + vaultPath + "'}";
    }
}
