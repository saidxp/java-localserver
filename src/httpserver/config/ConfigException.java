package httpserver.config;

/** Thrown when config.json is structurally invalid or fails validation. */
public final class ConfigException extends RuntimeException {

    public ConfigException(String message) {
        super(message);
    }
}
