package shop;

/** Lines that create an object and choose its arguments on the way. Outside the agent's package, whose classes are never watched. */
public final class Choices {

    private Choices() {
    }

    public static Object one(boolean yes) {
        return new StringBuilder(yes ? "yes" : "no");
    }

    public static Object inside(boolean yes) {
        return new StringBuilder(new StringBuilder(yes ? "yes" : "no").append(yes ? 1 : 2));
    }

    public static Object overLines(boolean yes) {
        return new StringBuilder(
                yes ? "yes" : "no");
    }

    public static Object two(boolean yes) {
        Object first = new StringBuilder(yes ? "a" : "b"); Object second = new StringBuilder(yes ? "c" : "d");
        return first + "" + second;
    }

    public static Object thrown(boolean yes) {
        throw new IllegalStateException(yes ? "yes" : "no");
    }
}
