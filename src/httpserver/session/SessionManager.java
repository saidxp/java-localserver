package httpserver.session;

import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** In-memory store of server-side sessions, keyed by session id. */
public final class SessionManager {

    /** Result of resolving a request's cookie into a session. */
    public static final class Resolved {
        public final Session session;
        public final boolean isNew;
        Resolved(Session s, boolean n) { this.session = s; this.isNew = n; }
    }

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** Look up the session from the parsed request cookies, creating one if needed. */
    public Resolved resolve(Map<String, String> requestCookies) {
        String id = requestCookies == null ? null : requestCookies.get(Session.COOKIE_NAME);
        if (id != null) {
            Session existing = sessions.get(id);
            if (existing != null) {
                existing.touch();
                return new Resolved(existing, false);
            }
        }
        Session fresh = new Session(newId());
        sessions.put(fresh.id(), fresh);
        return new Resolved(fresh, true);
    }

    /** Number of sessions currently in memory. */
    public int size() { return sessions.size(); }

    /** Remove sessions idle for longer than {@code ttlMillis}. */
    public void evictExpired(long ttlMillis) {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> now - e.getValue().lastAccessed() > ttlMillis);
    }

    private String newId() {
        byte[] b = new byte[16];
        random.nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
}
