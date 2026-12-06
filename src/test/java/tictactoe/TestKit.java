package tictactoe;

import java.util.*;

/** Tiny test harness (no JUnit needed): named tests, assertions, summary, non-zero exit on failure. */
final class TestKit {
    private static int passed = 0, failed = 0;
    private static final List<String> failures = new ArrayList<>();

    interface Body { void run() throws Exception; }

    static void test(String name, Body b) {
        long t = System.currentTimeMillis();
        try {
            b.run();
            passed++;
            System.out.printf("  PASS  %-72s %4d ms%n", name, System.currentTimeMillis() - t);
        } catch (Throwable e) {
            failed++;
            failures.add(name + " -> " + e);
            System.out.printf("  FAIL  %s%n        %s%n", name, e);
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(4, st.length); i++) System.out.println("          at " + st[i]);
        }
    }

    static void section(String s) { System.out.println("\n== " + s); }

    static void check(boolean cond, String msg) { if (!cond) throw new AssertionError(msg); }

    static void eq(Object expected, Object actual, String msg) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(msg + " (expected <" + expected + "> but was <" + actual + ">)");
    }

    static int finish() {
        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        for (String f : failures) System.out.println("  FAILED: " + f);
        return failed == 0 ? 0 : 1;
    }
}
