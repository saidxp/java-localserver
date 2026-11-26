package httpserver.session;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A server-side session: an id plus a bag of attributes and a last-access time.
 */
public class Session {

    public static final String COOKIE_NAME = "SESSIONID";

    private final String id;
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
    private volatile long lastAccessed;

    public Session(String id) {
        this.id = id;
        this.lastAccessed = System.currentTimeMillis();
    }

    public String id() { return id; }

    public void touch() { this.lastAccessed = System.currentTimeMillis(); }

    public long lastAccessed() { return lastAccessed; }

    public Object get(String key) { return attributes.get(key); }

    public void set(String key, Object value) { attributes.put(key, value); }

    /** Increment an integer counter attribute; returns the new value. */
    public int increment(String key) {
        Object cur = attributes.get(key);
        int next = (cur instanceof Integer) ? ((Integer) cur) + 1 : 1;
        attributes.put(key, next);
        return next;
    }

    public Map<String, Object> attributes() { return attributes; }
}
