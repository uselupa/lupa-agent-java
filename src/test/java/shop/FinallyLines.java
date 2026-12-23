package shop;

import java.util.ArrayList;
import java.util.List;

/** The code that is watched. {@code mark} says which line called it, so that no line number is written down here. */
public final class FinallyLines {
    public static final List<Integer> LINES = new ArrayList<>();

    private FinallyLines() {
    }

    static int mark() {
        LINES.add(new Throwable().getStackTrace()[1].getLineNumber());
        return 1;
    }

    public static void caught(int x) {
        try {
            Math.floorDiv(10, x);
        } catch (ArithmeticException e) {
            String.valueOf(e);
        } finally {
            mark();
        }
    }

    public static void uncaught(int x) {
        try {
            Math.floorDiv(10, x);
        } finally {
            mark();
        }
    }

    public static void nested(int x) {
        try {
            try {
                Math.floorDiv(10, x);
            } finally {
                mark();
            }
        } catch (ArithmeticException e) {
            String.valueOf(e);
        }
    }

    public static int returning(int x) {
        for (int i = 0; i < 3; i++) {
            try {
                if (i == x) {
                    return i;
                }
                if (i == 1) {
                    continue;
                }
            } finally {
                mark();
            }
        }
        return -1;
    }

    public static void loopHead(int x) {
        for (int i = mark(); i < x; i++) {
            String.valueOf(i);
        }
    }

    public static void overLines(int x) {
        String.format("%s %s", mark(),
                String.valueOf(x),
                String.valueOf(x));
    }
}
