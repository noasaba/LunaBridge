package dev.lunabridge.velocity;

import dev.lunabridge.discord.DiscordSettings;
import dev.lunabridge.discord.DiscordToken;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

final class VelocitySettings {
    final DiscordSettings discord;

    private VelocitySettings(DiscordSettings discord) { this.discord = discord; }

    static VelocitySettings load(Path dataDirectory) throws IOException {
        Files.createDirectories(dataDirectory);
        Path file = dataDirectory.resolve("config.properties");
        if (!Files.exists(file)) try (InputStream defaults = VelocitySettings.class.getResourceAsStream("/config.properties")) {
            if (defaults == null) throw new IOException("bundled config missing");
            Files.copy(defaults, file);
        }
        VelocityConfigMigration.migrate(file);
        Properties properties = VelocityConfigMigration.read(file);

        Map<String, String> mappings = new LinkedHashMap<>();
        for (String property : properties.stringPropertyNames()) {
            String prefix = "discord.channels.";
            String suffix = ".lunachat-channel-id";
            if (!property.startsWith(prefix) || !property.endsWith(suffix)) continue;
            String discordChannelId = property.substring(prefix.length(), property.length() - suffix.length());
            String stableId = properties.getProperty(property, "").trim();
            if (stableId.isEmpty()) continue;
            validateMapping(discordChannelId, stableId);
            if (mappings.put(discordChannelId, stableId) != null) throw new IllegalStateException("duplicate Discord channel mapping");
        }
        Map<String, String> options = new LinkedHashMap<>();
        for (String property : properties.stringPropertyNames()) options.put(property, properties.getProperty(property, ""));
        String token = DiscordToken.resolve(properties.getProperty("discord.token", ""),
                properties.getProperty("discord.token-file", ""), dataDirectory);
        return new VelocitySettings(new DiscordSettings(token, mappings, options));
    }

    static void saveMapping(Path dataDirectory, String discordChannelId, String stableId) throws IOException {
        validateMapping(discordChannelId, stableId);
        Path file = dataDirectory.resolve("config.properties");
        VelocityConfigMigration.migrate(file);
        Properties properties = VelocityConfigMigration.read(file);
        Map<String, String> updates = new LinkedHashMap<>();
        updates.put("discord.channels." + discordChannelId + ".lunachat-channel-id", stableId);
        String sourceLanguageKey = "discord.channels." + discordChannelId + ".source-language";
        if (properties.getProperty(sourceLanguageKey) == null
                || properties.getProperty(sourceLanguageKey).isBlank()) {
            updates.put(sourceLanguageKey, "auto");
        }
        VelocityConfigMigration.update(file, updates, Set.of());
    }

    static void removeMapping(Path dataDirectory, String discordChannelId) throws IOException {
        if (!discordChannelId.matches("[0-9]{5,32}")) throw new IllegalStateException("invalid Discord channel id");
        Path file = dataDirectory.resolve("config.properties");
        VelocityConfigMigration.migrate(file);
        VelocityConfigMigration.update(file, Map.of(),
                Set.of("discord.channels." + discordChannelId + ".lunachat-channel-id",
                        "discord.channels." + discordChannelId + ".source-language"));
    }

    static void validateMapping(String discordChannelId, String stableId) {
        if (!discordChannelId.matches("[0-9]{5,32}")) throw new IllegalStateException("invalid Discord channel id");
        try {
            if (!UUID.fromString(stableId).toString().equals(stableId)) throw new IllegalStateException("ChannelId must be canonical UUID");
        } catch (IllegalArgumentException invalid) { throw new IllegalStateException("ChannelId must be canonical UUID", invalid); }
    }

}
