package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ValueFormatterTest {
    enum Status { PAID, OPEN }

    static class Customer {
        String name = "Ayla";
        String password = "hunter2";
        String email = "ayla@example.com";
    }

    static class Order {
        int id = 17;
        double total = 144.0;
        Status status = Status.PAID;
        Customer customer = new Customer();
        List<String> tags = List.of("gift", "vip");
    }

    /** Its toString would be a bug to call: looking at a value must not run application code. */
    static class Explosive {
        int fuse = 3;

        @Override
        public String toString() {
            throw new IllegalStateException("toString was called");
        }
    }

    static class LoudList extends ArrayList<String> {
        private static final long serialVersionUID = 1L;

        @Override
        public int size() {
            throw new IllegalStateException("size was called");
        }
    }

    @BeforeEach
    void builtInRulesOnly() {
        Masking.reset();
    }

    @Test
    void simpleValues() {
        assertEquals("null", ValueFormatter.format(null));
        assertEquals("42", ValueFormatter.format(42));
        assertEquals("1.5", ValueFormatter.format(1.5));
        assertEquals("true", ValueFormatter.format(true));
        assertEquals("\"hello\"", ValueFormatter.format("hello"));
        assertEquals("PAID", ValueFormatter.format(Status.PAID));
        assertEquals("12.50", ValueFormatter.format(new BigDecimal("12.50")));
    }

    @Test
    void objectsAreWrittenFieldByFieldWithSecretsMasked() {
        String text = ValueFormatter.format(new Customer());
        assertEquals("Customer{name=\"Ayla\", password=***, email=\"***\"}", text);
    }

    @Test
    void nestedObjectsAreNamedButNotOpened() {
        String text = ValueFormatter.format(new Order());
        assertTrue(text.startsWith("Order{id=17, total=144.0, status=PAID, customer=Customer@"), text);
        assertTrue(text.contains("tags=") && text.contains("\"gift\"") && text.contains("\"vip\""), text);
        assertFalse(text.contains("hunter2"), text);
    }

    @Test
    void capturedVariablesAreShownUnderTheirSourceNames() {
        double v = 3.5;
        Object rule = new Object() {
            double apply(double i) {
                return i * v;
            }
        };
        String text = ValueFormatter.format(rule);
        assertTrue(text.contains("v=3.5"), text);
        assertFalse(text.contains("val$v"), text);
        assertFalse(text.contains("this$0"), text);
    }

    @Test
    void capturedSecretsAreMaskedUnderTheirSourceNames() {
        String password = "hunter2";
        Object keeper = new Object() {
            String reveal() {
                return password;
            }
        };
        String text = ValueFormatter.formatFull(keeper);
        assertTrue(text.contains("password=***"), text);
        assertFalse(text.contains("hunter2"), text);
        assertFalse(text.contains("val$password"), text);
    }

    @Test
    void applicationCodeIsNeverRun() {
        assertEquals("Explosive{fuse=3}", ValueFormatter.format(new Explosive()));
        String list = ValueFormatter.format(new LoudList());
        assertFalse(list.contains("["), list);
    }

    @Test
    void collectionsShowTheirSizeAndFirstElements() {
        List<Integer> many = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            many.add(i);
        }
        String text = ValueFormatter.format(many);
        assertTrue(text.contains("size=9") && text.contains("0, 1, 2, 3, 4, ...") && !text.contains("5,"), text);
        assertTrue(ValueFormatter.format(new ArrayList<String>()).contains("size=0"));
    }

    @Test
    void mapValuesUnderSecretKeysAreMasked() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("user", "ayla");
        map.put("api_key", "k-123456");
        String text = ValueFormatter.format(map);
        assertTrue(text.contains("user=\"ayla\"") && text.contains("api_key=***"), text);
        assertFalse(text.contains("k-123456"), text);
    }

    @Test
    void longTextIsCut() {
        String text = ValueFormatter.format("x".repeat(1000));
        assertTrue(text.length() < 220 && text.endsWith("...\""), text.length() + " characters");
    }

    @Test
    void arrays() {
        assertTrue(ValueFormatter.format(new int[] {1, 2, 3}).contains("1, 2, 3"));
        assertEquals("byte[2]", ValueFormatter.format(new byte[] {104, 105}), "raw bytes may be a key: only their length is shown");
        assertEquals("char[3]", ValueFormatter.format(new char[] {'a', 'b', 'c'}), "a password is often held as characters");
    }

    @Test
    void containersOfTheJdkHaveTheNameAPersonKnows() {
        assertEquals("List(size=2)[\"a\", \"b\"]", ValueFormatter.format(List.of("a", "b")));
        assertEquals("List(size=3)[1, 2, 3]", ValueFormatter.format(List.of(1, 2, 3)));
        assertEquals("Map(size=1){k=1}", ValueFormatter.format(Map.of("k", 1)));
        assertEquals("Set(size=1)[1]", ValueFormatter.format(java.util.Set.of(1)));
        assertEquals("List(size=0)", ValueFormatter.format(java.util.Collections.emptyList()));
        assertEquals("ArrayList(size=1)[1]", ValueFormatter.format(new ArrayList<>(List.of(1))));
    }

    @Test
    void whatTheJdkKeepsToItselfIsSaidInWords() {
        assertEquals("Thread(unreadable)", ValueFormatter.format(new Thread()));
        assertEquals("Optional{value=5}", ValueFormatter.format(java.util.Optional.of(5)));
        assertEquals("Optional{value=null}", ValueFormatter.format(java.util.Optional.empty()));
        assertEquals("<unreadable>", ValueFormatter.format(ValueFormatter.Unreadable.INSTANCE));
    }
}
