package dev.lunabridge.discord;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Immutable Discord-only configuration supplied by a platform adapter. */
public record DiscordSettings(
        String token,
        Map<String, String> discordChannelToLunaChatChannelId,
        Map<String, String> options) {
    public static final String DEFAULT_MINECRAFT_CHAT_FORMAT =
            "[{channel}] {username}: {message}{japanized}";
    public static final String DEFAULT_EXTERNAL_DISPLAY_NAME_FORMAT = "Discord:{username}";

    public DiscordSettings {
        token = Objects.requireNonNull(token, "token").trim();
        discordChannelToLunaChatChannelId = Map.copyOf(new LinkedHashMap<>(
                Objects.requireNonNull(discordChannelToLunaChatChannelId, "channel mappings")));
        options = Map.copyOf(new LinkedHashMap<>(Objects.requireNonNull(options, "options")));
    }

    public String option(String key, String fallback) {
        return options.getOrDefault(key, fallback);
    }

    public String sourceLanguageForDiscordChannel(String discordChannelId) {
        return normalizeSourceLanguage(option("discord.channels." + discordChannelId + ".source-language", ""));
    }

    public static String normalizeSourceLanguage(String sourceLanguage) {
        String normalized = Objects.requireNonNull(sourceLanguage, "sourceLanguage").trim();
        if (normalized.equalsIgnoreCase("auto")) return "auto";
        if (!normalized.isEmpty() && !normalized.matches("(?i)[a-z]{2,8}(?:-[a-z0-9]{1,8})*")) {
            throw new IllegalArgumentException("source-language must be a BCP 47 language tag");
        }
        return normalized;
    }
}
