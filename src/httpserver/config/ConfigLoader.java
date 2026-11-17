package httpserver.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Config entry point: read file -> JsonParser -> ConfigMapper ->
 * ConfigValidator -> immutable AppConfig. Fails fast with ALL errors.
 */
public final class ConfigLoader {

    private ConfigLoader() { }

    public static AppConfig load(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Object tree = JsonParser.parse(text);
        ConfigMapper.Result mapped = ConfigMapper.map(tree);

        List<String> errors = new ArrayList<>(mapped.errors());
        errors.addAll(ConfigValidator.validate(mapped.config()));

        if (!errors.isEmpty()) {
            throw new ConfigException(String.join("\n", errors));
        }
        return mapped.config();
    }
}
