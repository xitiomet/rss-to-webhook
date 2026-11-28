package org.openstatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class ConfigStore
{
    static final String CONFIG_NAME = "rss-to-webhook.json";
    private final Path path;
    private AppConfig config;

    ConfigStore(Path path) throws IOException
    {
        this.path = path.toAbsolutePath();
        if (Files.exists(this.path))
            this.config = AppConfig.parse(JsonFiles.read(this.path));
        else
        {
            this.config = AppConfig.empty();
            JsonFiles.write(this.path, this.config.toJson());
        }
        Files.createDirectories(resourceDirectory());
    }

    synchronized AppConfig get()
    {
        return config;
    }

    synchronized void save(AppConfig replacement) throws IOException
    {
        JsonFiles.write(path, replacement.toJson());
        config = replacement;
    }

    interface Update
    {
        AppConfig apply(AppConfig current);
    }

    /** Atomically derives and saves a new configuration from the current one. */
    synchronized AppConfig update(Update update) throws IOException
    {
        AppConfig replacement = update.apply(config);
        save(replacement);
        return replacement;
    }

    Path statePath()
    {
        return path.resolveSibling(path.getFileName() + ".state.json");
    }

    Path logPath()
    {
        return path.resolveSibling(path.getFileName() + ".log.json");
    }

    Path resourceDirectory()
    {
        return path.getParent().resolve("res");
    }
}
