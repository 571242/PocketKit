package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class PasswordGeneratorTest {

    @Test
    public void defaultGenerationSatisfiesAllCharacterClassesAndExcludesAmbiguous() {
        PasswordGenerator.Result res = PasswordGenerator.generate(PasswordGenerator.Options.defaults());
        assertEquals(PasswordGenerator.DEFAULT_LENGTH, res.password.length());
        assertTrue("Expected entropy >= 90 bits, got " + res.entropyBits, res.entropyBits >= 90.0);
        assertFalse(res.strengthLabel.isEmpty());

        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasDigit = false;
        boolean hasSymbol = false;
        for (int i = 0; i < res.password.length(); i++) {
            char c = res.password.charAt(i);
            assertEquals("Ambiguous char leaked: " + c, -1, PasswordGenerator.AMBIGUOUS.indexOf(c));
            if (PasswordGenerator.UPPER.indexOf(c) >= 0) hasUpper = true;
            if (PasswordGenerator.LOWER.indexOf(c) >= 0) hasLower = true;
            if (PasswordGenerator.DIGITS.indexOf(c) >= 0) hasDigit = true;
            if (PasswordGenerator.SYMBOLS.indexOf(c) >= 0) hasSymbol = true;
        }
        assertTrue("Missing uppercase", hasUpper);
        assertTrue("Missing lowercase", hasLower);
        assertTrue("Missing digit", hasDigit);
        assertTrue("Missing symbol", hasSymbol);
    }

    @Test
    public void rejectsInvalidLengthOrEmptyCharset() {
        try {
            PasswordGenerator.generate(new PasswordGenerator.Options(7, true, true, true, true, true));
            fail("Expected length < 8 to fail");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            PasswordGenerator.generate(new PasswordGenerator.Options(65, true, true, true, true, true));
            fail("Expected length > 64 to fail");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            PasswordGenerator.generate(new PasswordGenerator.Options(16, false, false, false, false, true));
            fail("Expected empty charset to fail");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test
    public void entropyAndStrengthLabelsMatchThresholds() {
        assertEquals(64.0, PasswordGenerator.calculateEntropyBits(16, 16), 0.001);
        assertTrue(PasswordGenerator.strengthLabel(110.0).contains("极强"));
        assertEquals("强", PasswordGenerator.strengthLabel(80.0));
        assertEquals("中等", PasswordGenerator.strengthLabel(60.0));
        assertTrue(PasswordGenerator.strengthLabel(40.0).contains("偏弱"));
    }
}
