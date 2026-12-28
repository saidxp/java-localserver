package httpserver.server;

import java.util.concurrent.atomic.AtomicLong;

/** Simple live counters exposed by the /metrics route. */
public final class ServerMetrics {

    private final long startMillis = System.currentTimeMillis();
    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();

    public void record(int statusCode) {
        requests.incrementAndGet();
        if (statusCode >= 400) errors.incrementAndGet();
    }

    public String toJson(int activeSessions) {
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        long uptime = (System.currentTimeMillis() - startMillis) / 1000;
        return "{\n"
                + "  \"uptime_seconds\": " + uptime + ",\n"
                + "  \"requests_total\": " + requests.get() + ",\n"
                + "  \"errors_total\": " + errors.get() + ",\n"
                + "  \"sessions_active\": " + activeSessions + ",\n"
                + "  \"memory_used_bytes\": " + used + ",\n"
                + "  \"memory_max_bytes\": " + runtime.maxMemory() + "\n"
                + "}\n";
    }
}
