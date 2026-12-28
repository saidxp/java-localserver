package httpserver;

import httpserver.config.AppConfig;
import httpserver.config.ConfigLoader;
import httpserver.routing.Router;
import httpserver.server.EventLoop;
import httpserver.server.ListenerGroup;
import httpserver.server.ServerMetrics;
import httpserver.session.SessionManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Bootstrap only: load and validate config, build objects, open listeners,
 * run the single event loop, and shut down cleanly.
 */
public class Main {

    private static final long IDLE_TIMEOUT_MS = 15_000;

    public static void main(String[] args) {
        Path configFile = Path.of(args.length > 0 ? args[0] : "config.json");

        AppConfig config;
        try {
            if (!Files.isRegularFile(configFile)) {
                System.err.println("Config file not found: " + configFile.toAbsolutePath());
                System.exit(1);
                return;
            }
            config = ConfigLoader.load(configFile);
        } catch (Exception e) {
            // Fail fast on bad config — better than starting a broken server.
            System.err.println("Invalid configuration: " + e.getMessage());
            System.exit(1);
            return;
        }

        SessionManager sessions = new SessionManager();
        ServerMetrics metrics = new ServerMetrics();

        final EventLoop loop;
        final ListenerGroup listeners;
        try {
            loop = new EventLoop(sessions, IDLE_TIMEOUT_MS);
            Router router = new Router(config, sessions, metrics, loop);
            loop.setRouter(router);
            System.out.println("LocalServer starting from " + configFile.toAbsolutePath());
            listeners = new ListenerGroup(loop, config);
        } catch (IOException e) {
            System.err.println("Failed to start listeners: " + e.getMessage());
            System.exit(1);
            return;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down...");
            listeners.close();
            loop.stop();
        }));

        // Single thread runs the event loop for every server and connection.
        loop.run();
    }
}
