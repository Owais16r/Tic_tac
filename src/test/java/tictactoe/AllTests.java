package tictactoe;

/** Runs every test:  java -cp out:out-test tictactoe.AllTests   (exit code 0 = all green) */
public final class AllTests {
    public static void main(String[] args) throws Exception {
        long t = System.currentTimeMillis();
        UnitTests.run();
        IntegrationTests.run();
        System.out.println("\nTotal time: " + (System.currentTimeMillis() - t) / 1000.0 + " s");
        int code = TestKit.finish();
        System.exit(code);
    }
}
