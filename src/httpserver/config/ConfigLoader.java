package httpserver.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Config entry point: read file -> JsonParser -> ConfigMapper ->
 * ConfigValidator -> immutable AppConfig. Invalid servers are dropped with
 * warnings so the other valid servers can still start.
 */
public final class ConfigLoader {

    private ConfigLoader() { }

    public static AppConfig load(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Object tree = JsonParser.parse(text);
        ConfigMapper.Result mapped = ConfigMapper.map(tree);

        List<String> errors = new ArrayList<>();
        List<String> globalErrors = new ArrayList<>();
        Set<Integer> badServers = new HashSet<>();
        for (String error : mapped.errors()) {
            int idx = serverIndex(error);
            if (idx >= 0) {
                badServers.add(idx);
                errors.add(error);
            } else {
                globalErrors.add(error);
            }
        }
        if (!globalErrors.isEmpty()) {
            errors.addAll(globalErrors);
            throw new ConfigException(String.join("\n", errors));
        }

        ConfigValidator.Partial partial = ConfigValidator.validatePartial(mapped.config(), badServers);
        errors.addAll(partial.errors());

        if (partial.config().servers().isEmpty()) {
            throw new ConfigException(String.join("\n", errors));
        }
        for (String error : errors) {
            System.err.println("[config] warning: " + error);
        }
        return partial.config();
    }

    private static int serverIndex(String error) {
        if (error == null || !error.startsWith("servers[")) return -1;
        int end = error.indexOf(']', 8);
        if (end < 0) return -1;
        try {
            return Integer.parseInt(error.substring(8, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
