package shop;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;

/** Methods whose calls a block watch has to tell apart. Outside the agent's package, whose classes are never watched. */
public final class Calls {

    public static volatile CyclicBarrier together;

    private final long made;

    public Calls(int order) {
        this.made = order * 2L;
        List.of(order).forEach(one -> check(one));
    }

    /** Every call waits for the others in the middle, so their lines are certain to be mixed. */
    public static int handle(int order) throws Exception {
        int price = order * 10;
        together.await();
        long tax = price / 10;
        together.await();
        double total = price + tax;
        return (int) total;
    }

    public static int lambdaFirst(int order) {
        List.of(1, 2, 3).forEach(one -> check(one + order));
        int price = order * 10;
        return price;
    }

    public static int nested(int order) {
        int price = order * 10;
        List.of(1, 2).forEach(one ->
                List.of(3).forEach(two ->
                        check(one + two)));
        return price;
    }

    public static int down(int order) {
        int left = order - 1;
        int below = left > 0 ? down(left) : 0;
        int sum = below + order;
        return sum;
    }

    public static int elsewhere(int order) throws Exception {
        int price = order * 10;
        Thread other = new Thread(() ->
                check(order));
        other.start();
        other.join();
        return price;
    }

    public static int looped(int order) {
        int sum = 0;
        for (int i = 0; i < order; i++) {
            int step = i * 2;
            sum += step;
        }
        return sum;
    }

    public static int mixed(int order) {
        long big = order;
        double half = big / 2.0;
        for (long i = 0; i < 2; i++) {
            try {
                String text = "n" + i;
                half += text.length();
            } finally {
                big += 1;
            }
        }
        switch (order) {
            case 1:
                return (int) big;
            default:
                return (int) half;
        }
    }

    static void check(int value) {
        if (value < 0) {
            throw new IllegalArgumentException("negative");
        }
    }

    public long made() {
        return made;
    }

    /** Starts one thread for each argument and waits for all of them. */
    public static void atOnce(java.util.function.IntConsumer work, int... arguments) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(arguments.length);
        for (int argument : arguments) {
            new Thread(() -> {
                try {
                    work.accept(argument);
                } finally {
                    done.countDown();
                }
            }).start();
        }
        done.await();
    }
}
