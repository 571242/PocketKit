package cn.xianhua.pocketkit.vault.totp;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class TotpGeneratorTest {

    // Official RFC 6238 Appendix B ASCII test seeds
    private static final byte[] SEED_SHA1 =
            "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SEED_SHA256 =
            "12345678901234567890123456789012".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SEED_SHA512 =
            "1234567890123456789012345678901234567890123456789012345678901234".getBytes(StandardCharsets.US_ASCII);

    @Test
    public void rfc6238AppendixBVectorsSha1() {
        assertEquals("94287082", TotpGenerator.generateCode(SEED_SHA1, 59L, TotpAlgorithm.SHA1, 8, 30));
        assertEquals("07081804", TotpGenerator.generateCode(SEED_SHA1, 1111111109L, TotpAlgorithm.SHA1, 8, 30));
        assertEquals("14050471", TotpGenerator.generateCode(SEED_SHA1, 1111111111L, TotpAlgorithm.SHA1, 8, 30));
        assertEquals("89005924", TotpGenerator.generateCode(SEED_SHA1, 1234567890L, TotpAlgorithm.SHA1, 8, 30));
        assertEquals("69279037", TotpGenerator.generateCode(SEED_SHA1, 2000000000L, TotpAlgorithm.SHA1, 8, 30));
        assertEquals("65353130", TotpGenerator.generateCode(SEED_SHA1, 20000000000L, TotpAlgorithm.SHA1, 8, 30));
    }

    @Test
    public void rfc6238AppendixBVectorsSha256() {
        assertEquals("46119246", TotpGenerator.generateCode(SEED_SHA256, 59L, TotpAlgorithm.SHA256, 8, 30));
        assertEquals("68084774", TotpGenerator.generateCode(SEED_SHA256, 1111111109L, TotpAlgorithm.SHA256, 8, 30));
        assertEquals("67062674", TotpGenerator.generateCode(SEED_SHA256, 1111111111L, TotpAlgorithm.SHA256, 8, 30));
        assertEquals("91819424", TotpGenerator.generateCode(SEED_SHA256, 1234567890L, TotpAlgorithm.SHA256, 8, 30));
        assertEquals("90698825", TotpGenerator.generateCode(SEED_SHA256, 2000000000L, TotpAlgorithm.SHA256, 8, 30));
        assertEquals("77737706", TotpGenerator.generateCode(SEED_SHA256, 20000000000L, TotpAlgorithm.SHA256, 8, 30));
    }

    @Test
    public void rfc6238AppendixBVectorsSha512() {
        assertEquals("90693936", TotpGenerator.generateCode(SEED_SHA512, 59L, TotpAlgorithm.SHA512, 8, 30));
        assertEquals("25091201", TotpGenerator.generateCode(SEED_SHA512, 1111111109L, TotpAlgorithm.SHA512, 8, 30));
        assertEquals("99943326", TotpGenerator.generateCode(SEED_SHA512, 1111111111L, TotpAlgorithm.SHA512, 8, 30));
        assertEquals("93441116", TotpGenerator.generateCode(SEED_SHA512, 1234567890L, TotpAlgorithm.SHA512, 8, 30));
        assertEquals("38618901", TotpGenerator.generateCode(SEED_SHA512, 2000000000L, TotpAlgorithm.SHA512, 8, 30));
        assertEquals("47863826", TotpGenerator.generateCode(SEED_SHA512, 20000000000L, TotpAlgorithm.SHA512, 8, 30));
    }

    @Test
    public void sixDigitDynamicTruncationPreservesLeadingZeros() {
        // Last 6 digits of RFC 6238 SHA1 vectors (includes leading zeros 081804, 050471, 005924)
        assertEquals("287082", TotpGenerator.generateCode(SEED_SHA1, 59L, TotpAlgorithm.SHA1, 6, 30));
        assertEquals("081804", TotpGenerator.generateCode(SEED_SHA1, 1111111109L, TotpAlgorithm.SHA1, 6, 30));
        assertEquals("050471", TotpGenerator.generateCode(SEED_SHA1, 1111111111L, TotpAlgorithm.SHA1, 6, 30));
        assertEquals("005924", TotpGenerator.generateCode(SEED_SHA1, 1234567890L, TotpAlgorithm.SHA1, 6, 30));
        assertEquals("279037", TotpGenerator.generateCode(SEED_SHA1, 2000000000L, TotpAlgorithm.SHA1, 6, 30));
        assertEquals("353130", TotpGenerator.generateCode(SEED_SHA1, 20000000000L, TotpAlgorithm.SHA1, 6, 30));

        // 6-digit SHA256 and SHA512 checks
        assertEquals("119246", TotpGenerator.generateCode(SEED_SHA256, 59L, TotpAlgorithm.SHA256, 6, 30));
        assertEquals("084774", TotpGenerator.generateCode(SEED_SHA256, 1111111109L, TotpAlgorithm.SHA256, 6, 30));
        assertEquals("091201", TotpGenerator.generateCode(SEED_SHA512, 1111111109L, TotpAlgorithm.SHA512, 6, 30));
    }

    @Test
    public void stepBoundaryCountdownMathAndCodeRotation() {
        TotpSpec spec = new TotpSpec("Example", "alice@example.com", SEED_SHA1, TotpAlgorithm.SHA1, 8, 30);

        // Step 0: [0..29]
        TotpCode t0 = TotpGenerator.generate(spec, 0L);
        assertEquals(30, t0.getRemainingSeconds());
        assertEquals(0L, t0.getTimeStep());
        assertEquals(30, t0.getPeriodSeconds());

        TotpCode t1 = TotpGenerator.generate(spec, 1L);
        assertEquals(t0.getCode(), t1.getCode());
        assertEquals(29, t1.getRemainingSeconds());
        assertEquals(0L, t1.getTimeStep());

        TotpCode t29 = TotpGenerator.generate(spec, 29L);
        assertEquals(t0.getCode(), t29.getCode());
        assertEquals(1, t29.getRemainingSeconds());
        assertEquals(0L, t29.getTimeStep());

        // Step 1: [30..59] -> RFC vector "94287082"
        TotpCode t30 = TotpGenerator.generate(spec, 30L);
        assertEquals("94287082", t30.getCode());
        assertEquals(30, t30.getRemainingSeconds());
        assertEquals(1L, t30.getTimeStep());

        TotpCode t59 = TotpGenerator.generate(spec, 59L);
        assertEquals("94287082", t59.getCode());
        assertEquals(1, t59.getRemainingSeconds());
        assertEquals(1L, t59.getTimeStep());

        // Step 2: [60..89]
        TotpCode t60 = TotpGenerator.generate(spec, 60L);
        assertEquals(30, t60.getRemainingSeconds());
        assertEquals(2L, t60.getTimeStep());
        assertFalse(t59.getCode().equals(t60.getCode()));
    }

    @Test
    public void customPeriodCountdownMath() {
        assertEquals(15, TotpGenerator.remainingSeconds(0L, 15));
        assertEquals(1, TotpGenerator.remainingSeconds(14L, 15));
        assertEquals(15, TotpGenerator.remainingSeconds(15L, 15));
        assertEquals(60, TotpGenerator.remainingSeconds(120L, 60));
        assertEquals(1, TotpGenerator.remainingSeconds(119L, 60));
        assertEquals(1, TotpGenerator.remainingSeconds(999L, 1));
    }

    @Test
    public void injectableClockProducesDeterministicCodes() {
        Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(1111111109L), ZoneOffset.UTC);
        TotpGenerator generator = new TotpGenerator(fixedClock);
        TotpSpec spec = new TotpSpec("Example", "alice", SEED_SHA1, TotpAlgorithm.SHA1, 8, 30);

        TotpCode result = generator.generate(spec);
        assertEquals("07081804", result.getCode());
        assertEquals(1, result.getRemainingSeconds()); // 1111111109 % 30 == 29 -> 30 - 29 == 1
        assertEquals("07081804", generator.generateCode(spec));
        assertEquals("07081804", TotpGenerator.generateCode(SEED_SHA1, fixedClock, TotpAlgorithm.SHA1, 8, 30));
        assertEquals(1, TotpGenerator.remainingSeconds(fixedClock, 30));
        assertFalse("TotpCode.toString() must redact live code", result.toString().contains("07081804"));
    }

    @Test
    public void rejectsInvalidParameters() {
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(null, 59L, TotpAlgorithm.SHA1, 6, 30));
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(new byte[0], 59L, TotpAlgorithm.SHA1, 6, 30));
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(SEED_SHA1, 59L, null, 6, 30));
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(SEED_SHA1, 59L, TotpAlgorithm.SHA1, 7, 30));
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(SEED_SHA1, 59L, TotpAlgorithm.SHA1, 4, 30));
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(SEED_SHA1, 59L, TotpAlgorithm.SHA1, 6, 0));
        assertThrowsIllegalArg(() -> TotpGenerator.generateCode(SEED_SHA1, 59L, TotpAlgorithm.SHA1, 6, -30));
        assertThrowsIllegalArg(() -> TotpGenerator.generate((TotpSpec) null, 59L));
        assertThrowsIllegalArg(() -> TotpGenerator.generate(SEED_SHA1, (Clock) null, TotpAlgorithm.SHA1, 6, 30));
        assertThrowsIllegalArg(() -> new TotpGenerator(null));
    }

    private static void assertThrowsIllegalArg(Runnable action) {
        try {
            action.run();
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }
}
