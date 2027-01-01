package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VaultMergerTest {

    @Test
    public void mergesDisjointConcurrentEditsAndTombstonesDeterministically() throws Exception {
        TotpConfig totpA = TotpConfig.ofDefault("JBSWY3DPEHPK3PXP");
        TotpConfig totpB = TotpConfig.ofDefault("GEZDGNBVGY3TQOJQ");

        // Shared entry edited earlier on local, deleted later on remote -> tombstone wins.
        VaultEntry localEdited = VaultEntry.newTotp("GitHub", "old@example.com", totpA)
                .id("shared-delete")
                .createdAtEpochMs(1000L)
                .updatedAtEpochMs(2000L)
                .revision(2L)
                .build();
        VaultEntry remoteDeleted = localEdited.markDeleted(3000L);

        // Shared entry deleted earlier on local, updated/restored later on remote -> newer edit wins.
        VaultEntry localDeleted = VaultEntry.newTotp("AWS", "root@example.com", totpA)
                .id("shared-restore")
                .createdAtEpochMs(1100L)
                .updatedAtEpochMs(2500L)
                .revision(2L)
                .deleted(true)
                .build();
        VaultEntry remoteRestored = VaultEntry.newTotp("AWS", "root-new@example.com", totpB)
                .id("shared-restore")
                .createdAtEpochMs(1100L)
                .updatedAtEpochMs(4000L)
                .revision(3L)
                .deleted(false)
                .build();

        // Disjoint additions on each device.
        VaultEntry onlyLocal = VaultEntry.newCredential("Bank")
                .id("only-local")
                .username("userA")
                .password("passA")
                .totp(totpA)
                .createdAtEpochMs(1200L)
                .updatedAtEpochMs(1200L)
                .build();
        VaultEntry onlyRemote = VaultEntry.newTotp("Cloudflare", "userB@example.com", totpB)
                .id("only-remote")
                .createdAtEpochMs(1300L)
                .updatedAtEpochMs(1300L)
                .build();

        VaultDocument localDoc = VaultDocument.create(
                "vault-shared-1", 5L, 1000L, 2500L,
                Arrays.asList(localEdited, localDeleted, onlyLocal));
        VaultDocument remoteDoc = VaultDocument.create(
                "vault-shared-1", 6L, 1000L, 4000L,
                Arrays.asList(remoteDeleted, remoteRestored, onlyRemote));

        VaultDocument mergedLR = VaultMerger.merge(localDoc, remoteDoc);
        VaultDocument mergedRL = VaultMerger.merge(remoteDoc, localDoc);

        // Commutativity: merge(local, remote) == merge(remote, local)
        assertEquals(mergedLR, mergedRL);
        assertEquals(4, mergedLR.getEntries().size());

        Map<String, VaultEntry> byId = new HashMap<>();
        for (VaultEntry e : mergedLR.getEntries()) {
            byId.put(e.getId(), e);
        }

        assertTrue("Newer tombstone must win over older edit", byId.get("shared-delete").isDeleted());
        assertFalse("Newer edit must win over older tombstone", byId.get("shared-restore").isDeleted());
        assertEquals("root-new@example.com", byId.get("shared-restore").getAccount());
        assertEquals(onlyLocal, byId.get("only-local"));
        assertEquals(onlyRemote, byId.get("only-remote"));

        // Active authenticator view excludes deleted tombstone and includes restored + both disjoint items.
        assertEquals(3, mergedLR.listAuthenticatorItems().size());

        // Idempotency: merging merged doc with itself preserves entries and revision.
        VaultDocument idempotent = VaultMerger.merge(mergedLR, mergedLR);
        assertEquals(mergedLR, idempotent);
    }

    @Test
    public void equalTimestampAndRevisionPrefersTombstoneDeterministically() throws Exception {
        TotpConfig totp = TotpConfig.ofDefault("JBSWY3DPEHPK3PXP");
        VaultEntry alive = VaultEntry.newTotp("Slack", "alice@example.com", totp)
                .id("tie-id")
                .createdAtEpochMs(1000L)
                .updatedAtEpochMs(5000L)
                .revision(2L)
                .deleted(false)
                .build();
        VaultEntry tombstone = alive.toBuilder().deleted(true).build();

        VaultDocument docA = VaultDocument.create("v1", 2L, 1000L, 5000L, Arrays.asList(alive));
        VaultDocument docB = VaultDocument.create("v1", 2L, 1000L, 5000L, Arrays.asList(tombstone));

        VaultDocument mergedAB = VaultMerger.merge(docA, docB);
        VaultDocument mergedBA = VaultMerger.merge(docB, docA);
        assertEquals(mergedAB, mergedBA);
        assertTrue(mergedAB.getEntries().get(0).isDeleted());
    }

    @Test
    public void unlockMigratedVaultMergesCleanlyWithUnmigratedPeer() throws Exception {
        VaultEntry legacyEntry = VaultEntry.newCredential("GitHub")
                .id("shared-legacy-totp")
                .username("alice@example.com")
                .category("totp")
                .customField("totp_secret", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")
                .customField("totp_issuer", "GitHub")
                .customField("totp_digits", "6")
                .customField("totp_period", "30")
                .customField("totp_algorithm", "SHA1")
                .createdAtEpochMs(1_000L)
                .updatedAtEpochMs(1_000L)
                .revision(1L)
                .build();

        VaultDocument unmigratedPeer = VaultDocument.create(
                "vault-sync-1", 1L, 1_000L, 1_000L, Arrays.asList(legacyEntry));
        VaultDocument migratedDevice = unmigratedPeer.normalizeLegacyTotpEntries(2_000L);

        VaultDocument mergedAB = VaultMerger.merge(migratedDevice, unmigratedPeer);
        VaultDocument mergedBA = VaultMerger.merge(unmigratedPeer, migratedDevice);

        assertEquals(mergedAB, mergedBA);
        assertEquals(1, mergedAB.getEntries().size());
        VaultEntry winner = mergedAB.getEntries().get(0);
        assertEquals("shared-legacy-totp", winner.getId());
        assertEquals(VaultEntry.Type.TOTP, winner.getType());
        assertEquals(1_000L, winner.getCreatedAtEpochMs());
        assertTrue(winner.hasTotp());
        assertEquals(1, mergedAB.listAuthenticatorItems().size());
        assertEquals("287082", mergedAB.listAuthenticatorItems().get(0).generateCode(59L));
        assertEquals(mergedAB, VaultMerger.merge(mergedAB, mergedAB));
    }
}
