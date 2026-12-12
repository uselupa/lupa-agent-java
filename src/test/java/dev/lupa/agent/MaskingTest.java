package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MaskingTest {
    @BeforeEach
    @AfterEach
    void builtInRulesOnly() {
        Masking.reset();
    }

    @Test
    void namesThatHoldSecretsAreSensitiveHoweverTheyAreSpelled() {
        for (String name : List.of("password", "userPassword", "USER_PASSWORD", "apiKey", "api_key", "accessToken",
                "clientSecret", "Authorization", "cardNumber", "card_number", "cvv", "pin", "otp", "sessionId", "cookie")) {
            assertTrue(Masking.sensitive(name), name);
        }
    }

    @Test
    void ordinaryNamesAreNot() {
        // "pin" and "pan" count only as whole names: shipping and company are not secrets
        for (String name : List.of("total", "shipping", "company", "author", "quantity", "customerId", "spinner")) {
            assertFalse(Masking.sensitive(name), name);
        }
    }

    @Test
    void addedNamesMatchWholeWords() {
        Masking.addNames(List.of("iban", "taxNumber"));
        assertTrue(Masking.sensitive("iban"));
        assertTrue(Masking.sensitive("customerIban"));
        assertTrue(Masking.sensitive("customer_tax_number"));
        assertFalse(Masking.sensitive("ibanez"));
    }

    @Test
    void showOnlyHidesEverythingElseButNeverUnhidesASecret() {
        Masking.showOnly(List.of("order", "total"));
        assertFalse(Masking.hidden("order"));
        assertFalse(Masking.hidden("orderTotal"));
        assertFalse(Masking.hidden("this"));
        assertTrue(Masking.hidden("customer"));
        Masking.showOnly(List.of("password"));
        assertTrue(Masking.hidden("password"));
    }

    @Test
    void cardNumbersAreMaskedOnlyWhenTheyPassTheCheckDigit() {
        assertEquals("paid with ***", Masking.scrub("paid with 4111 1111 1111 1111"));
        assertEquals("paid with ***", Masking.scrub("paid with 4111-1111-1111-1111"));
        assertEquals("card ***", Masking.scrub("card 4111111111111111"));
        assertEquals("order 4111111111111112", Masking.scrub("order 4111111111111112"));
        assertEquals("amount 1234567890123456.50", Masking.scrub("amount 1234567890123456.50"));
    }

    @Test
    void tokensAndCredentialsAreMasked() {
        assertEquals("jwt ***", Masking.scrub("jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0In0.abc123"));
        assertEquals("Bearer ***", Masking.scrub("Bearer abcdef1234567890"));
        assertEquals("header Basic ***", Masking.scrub("header Basic dXNlcjpwYXNzd29yZA=="));
        assertEquals("postgres://***@db.internal:5432/shop", Masking.scrub("postgres://admin:s3cr3t@db.internal:5432/shop"));
        assertEquals("https://example.com/a:b@c", Masking.scrub("https://example.com/a:b@c"));
    }

    @Test
    void personalDataIsMaskedUnlessSwitchedOff() {
        assertEquals("mail ***", Masking.scrub("mail ayla.h@example.co.uk"));
        assertEquals("call *** now", Masking.scrub("call +994 50 123 45 67 now"));
        assertEquals("***", Masking.scrub("0501234567"));
        Masking.scrubPersonal(false);
        assertEquals("mail ayla.h@example.co.uk", Masking.scrub("mail ayla.h@example.co.uk"));
        assertEquals("0501234567", Masking.scrub("0501234567"));
        assertEquals("card ***", Masking.scrub("card 4111111111111111"));
    }

    @Test
    void ordinaryTextIsLeftAlone() {
        for (String text : List.of("", "abc", "order 17 for 3 items", "total=144.0", "2026-12-11T10:00:00Z", "id 123456789")) {
            assertEquals(text, Masking.scrub(text));
        }
    }

    @Test
    void rulesFromTheServerReplaceTheStartingOnes() {
        assertTrue(Masking.sensitive("userEmailToken"));
        assertEquals("write to ***", Masking.scrub("write to ana@example.com"));
        java.util.Map<String, Object> shapes = new java.util.HashMap<>();
        shapes.put("email", Boolean.FALSE);
        Masking.apply(java.util.Map.of("version", 2, "names", List.of("salary"), "shapes", shapes));
        assertTrue(Masking.sensitive("monthly_salary"));
        assertFalse(Masking.sensitive("password"));
        assertEquals("write to ana@example.com", Masking.scrub("write to ana@example.com"));
        assertEquals(2, Masking.rulesVersion());
        Masking.reset();
        assertEquals(0, Masking.rulesVersion());
        assertEquals("write to ***", Masking.scrub("write to ana@example.com"));
    }
}
