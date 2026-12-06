package tictactoe;

import java.nio.file.Path;

/** Entry point:  java -cp out tictactoe.Main   (reads .env and environment variables) */
public final class Main {
    public static void main(String[] args) throws Exception {
        App app = new App(new Config(Path.of(".env")));
        app.start();
        Runtime.getRuntime().addShutdownHook(new Thread(app::stop));
        System.out.println("==========================================================");
        System.out.println(" Multiplayer Tic-Tac-Toe (Java) listening on http://localhost:" + app.server.port());
        System.out.println(" WebSocket endpoint : ws://localhost:" + app.server.port() + "/ws");
        System.out.println(" Gemini AI coach    : " + (app.gemini.configured()
                ? "enabled (model " + app.gemini.activeModel() + ")"
                : "NOT configured - hints use the local engine (set GEMINI_API_KEY in .env)"));
        System.out.println(" Turn timer         : " + app.rooms.turnSeconds() + "s");
        System.out.println("==========================================================");
        Thread.currentThread().join();
    }
}
