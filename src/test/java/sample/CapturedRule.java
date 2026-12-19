package sample;

/**
 * A sample application class, outside the agent's own package so the transformer will rewrite it,
 * holding a variable captured by an anonymous class.
 */
public final class CapturedRule {
    public interface Rule {
        double apply(double i);
    }

    private CapturedRule() {
    }

    public static Rule captured(double v) {
        return new Rule() {
            public double apply(double i) {
                double d = i * v;
                return d;
            }

            public double fail(double i) {
                double d = i * v;
                if (d > 1000) {
                    throw new IllegalStateException("too big");
                }
                return d;
            }
        };
    }
}
