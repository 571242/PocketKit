# Architectural Proposal: Unify D05 (`aichat`) onto `VaultLlmProfileStore` (`llm`)

> **Status**: Deferred — pending `VaultActivity` landing on `master` and explicit owner approval (`Plan -> Independent review -> Owner review -> Implement`).
> **Retention Rule**: No files under `app/src/main/java/cn/xianhua/pocketkit/aichat/` or `app/src/main/java/cn/xianhua/pocketkit/llm/` may be deleted without explicit owner approval.

## 1. Current State (Pre-Release Hardening Phase)
- **`D05` (`AiApiChatTool`)** is the single active AI chat & API testing tool on `master`.
- `ApiProfile.normalizeBaseUrl` and `ApiProfile.validationError` now delegate to `cn.xianhua.pocketkit.llm.OpenAiUrlNormalizer`, ensuring bare hosts append `/v1` and embedded URL credentials (`user:pass@host`) are rejected.
- `D05` continues to store profiles in `SharedPreferences("pocketkit_ai_api_profiles")` sealed with device-local `AndroidKeyStore` AES/GCM (`ApiProfileStore`), and the `D05` UI explicitly discloses that keys are device-local and not yet synced with the `PKV1` vault.
- All 18 files under `app/src/main/java/cn/xianhua/pocketkit/llm/` (including `VaultLlmProfileStore` and `OpenAiClient`) are retained untouched for the deferred consolidation phase.

## 2. Catalog Collision Resolution Plan
- **`D05`**: Remains owned by `AiApiChatTool` (`LocalToolsActivity`).
- **PR #67 (`VaultActivity`)**: Reassign from colliding `D05` to the next free `D`-series catalog ID (`D06`) once owner-reviewed and rebased on latest `master`.
- **PR #91 (`llm.LlmChatActivity`, `D06`)**: Pause or supersede pending owner review so PocketKit does not ship two overlapping AI chat UIs or stale catalog counts.

## 3. Deferred Consolidation Architecture (Post-`VaultActivity` Landing)
Once `VaultActivity` lands on `master` and the owner approves consolidation:

1. **Storage Target**: Migrate `D05` profile persistence from `ApiProfileStore` (`SharedPreferences("pocketkit_ai_api_profiles")`) to `VaultLlmProfileStore` (`vault.pkv1`, Argon2id + AES-256-GCM with memory zeroization on lock).
2. **One-Way Compatible Migration**:
   - On first unlock of `VaultSession` inside `D05`, detect any existing profiles in `SharedPreferences("pocketkit_ai_api_profiles")` (`profiles_v1`).
   - Import profiles non-destructively into `VaultLlmProfileStore` (preserving `id`, `name`, normalized `baseUrl`, `apiKey`, `defaultModel`, `models`, and selected profile ID).
   - Mark migration complete only after `VaultStore` commit succeeds; keep fallback read compatibility until verified, then scrub legacy `SharedPreferences` secrets upon user confirmation or automatic post-commit cleanup.
3. **Unlock UX**:
   - Wire `VaultSession` unlock prompt into `AiApiChatTool` when accessing saved vault-backed API keys, while keeping keyless local endpoints (e.g. `127.0.0.1:11434/v1` Ollama) usable without forcing a vault unlock.
4. **Package Cleanup (Owner-Gated)**:
   - Only after migration and unit/integration tests are verified on `master` and explicitly approved by the owner, deprecate or remove superseded `aichat` storage/client duplicates.
