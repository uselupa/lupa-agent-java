package dev.lupa.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ValuePathAndConditionTest {
    enum Status { PAID, OPEN }

    static class Item {
        double price;

        Item(double price) {
            this.price = price;
        }
    }

    static class Order {
        int quantity = 5;
        double total = 144.0;
        boolean gift = true;
        String customerId = "VIP-7";
        Status status = Status.PAID;
        Object coupon = null;
        String password = "hunter2";
        List<Item> items = List.of(new Item(10), new Item(20));
        Map<String, String> meta = Map.of("channel", "web");

        int explode() {
            throw new IllegalStateException("a method was called");
        }
    }

    private final String[] names = {"order", "count"};
    private final Object[] values = {new Order(), 3};

    @BeforeEach
    void builtInRulesOnly() {
        Masking.reset();
    }

    private Object read(String path) {
        return ValuePath.parse(path).read(names, values);
    }

    private boolean holds(String condition) {
        return Condition.parse(condition).holds(names, values);
    }

    @Test
    void pathsReadFieldsElementsAndSizes() {
        assertEquals(3, read("count"));
        assertEquals(5, read("order.quantity"));
        assertEquals(20.0, read("order.items[1].price"));
        assertEquals(2, read("order.items.size()"));
        assertEquals("PAID", read("order.status.name()"));
        assertEquals(5, read("order.customerId.length()"));
    }

    @Test
    void whatCannotBeReadSaysWhy() {
        assertInstanceOf(ValuePath.Missing.class, read("nothing"));
        assertInstanceOf(ValuePath.Missing.class, read("order.nothing"));
        assertInstanceOf(ValuePath.Missing.class, read("order.items[9]"));
    }

    @Test
    void capturedVariablesCanBeReadByTheirSourceName() {
        double v = 3.5;
        Object rule = new Object() {
            double apply(double i) {
                return i * v;
            }
        };
        assertEquals(3.5, ValuePath.parse("rule.v").read(new String[] {"rule"}, new Object[] {rule}));
    }

    @Test
    void aPathThroughNullIsNull() {
        assertNull(read("order.coupon.code"));
        assertTrue(holds("order.coupon.code == null"));
    }

    @Test
    void pathsCannotCallApplicationMethods() {
        assertThrows(IllegalArgumentException.class, () -> ValuePath.parse("order.explode()"));
        assertThrows(IllegalArgumentException.class, () -> ValuePath.parse("order.total + 1"));
        assertThrows(IllegalArgumentException.class, () -> ValuePath.parse("System.exit(0)"));
        assertThrows(IllegalArgumentException.class, () -> ValuePath.parse(""));
    }

    @Test
    void pathsThroughSecretNamesAreHidden() {
        assertTrue(ValuePath.parse("order.password").hidden());
        assertTrue(ValuePath.parse("token.value").hidden());
        assertFalse(ValuePath.parse("order.total").hidden());
    }

    @Test
    void comparisonsOfNumbers() {
        assertTrue(holds("order.quantity >= 5"));
        assertTrue(holds("order.quantity == 5"));
        assertFalse(holds("order.quantity > 5"));
        assertTrue(holds("order.total < 144.5"));
        assertTrue(holds("order.total != 100"));
        assertTrue(holds("count <= 3"));
    }

    @Test
    void comparisonsOfTextBooleansEnumsAndNull() {
        assertTrue(holds("order.customerId == \"VIP-7\""));
        assertFalse(holds("order.customerId != \"VIP-7\""));
        assertTrue(holds("order.gift == true"));
        assertTrue(holds("order.status == \"PAID\""));
        assertTrue(holds("order.coupon == null"));
        assertTrue(holds("order.items != null"));
        assertFalse(holds("order.coupon != null"));
    }

    @Test
    void everyPartMustHold() {
        assertTrue(holds("order.quantity >= 3 && order.gift == true && order.customerId != null"));
        assertFalse(holds("order.quantity >= 3 && order.gift == false"));
    }

    @Test
    void aConditionReportsTheValuesItLookedAt() {
        java.util.List<String[]> seen = Condition.parse("order.quantity >= 3 && count > 1 && order.quantity < 100").seen(names, values);
        assertEquals(2, seen.size());
        assertEquals("order.quantity", seen.get(0)[0]);
        assertEquals("count", seen.get(1)[0]);
        assertEquals("3", seen.get(1)[1]);
        assertTrue(Condition.parse("order.nothing == 1").seen(names, values).isEmpty());
    }

    @Test
    void aConditionThatCannotMatchSaysWhy() {
        assertNull(Condition.parse("order.quantity >= 3").unreadable(names, values));
        String unknown = Condition.parse("cuont > 1").unreadable(names, values);
        assertTrue(unknown.contains("no variable 'cuont'") && unknown.contains("Variables here: order, count"), unknown);
        assertTrue(Condition.parse("order.nothing == 1").unreadable(names, values).contains("no field 'nothing'"));
    }

    @Test
    void aConditionOnSomethingMissingDoesNotHold() {
        assertFalse(holds("order.nothing == 1"));
        assertFalse(holds("order.customerId > 3"));
    }

    @Test
    void conditionsThatAreNotComparisonsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("order.quantity"));
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("order.quantity > 1 || count > 1"));
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("order.customerId > \"A\""));
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("order.explode() == 1"));
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("order.password == \"x\""),
                "a condition would let someone guess a secret one comparison at a time");
        assertThrows(IllegalArgumentException.class, () -> Condition.parse("a == 1" + " && a == 1".repeat(40)));
    }
}
