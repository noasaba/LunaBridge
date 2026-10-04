package dev.lunabridge.discord;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Optional;
import java.util.regex.Pattern;

/** Resolves the publish locale without changing or sending the original Discord content elsewhere. */
final class DiscordSourceLanguage {
    private static final String DETECTOR_CLASS =
            "com.github.ucchyocean.lunachat.api.SourceLanguageDetector";
    private static final Pattern DETECTION_NOISE = Pattern.compile(
            "(?i)https?://\\S+|www\\.\\S+|<@!?[0-9]{5,25}>|<@&[0-9]{5,25}>|<#\\d{5,25}>"
                    + "|<a?:[A-Za-z0-9_]{2,32}:\\d{5,25}>|@everyone\\b|@here\\b");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private DiscordSourceLanguage() { }

    static String resolve(String configuredLanguage, String message, ClassLoader apiLoader)
            throws ReflectiveOperationException {
        String configured = DiscordSettings.normalizeSourceLanguage(configuredLanguage);
        if (!configured.isEmpty() && !configured.equalsIgnoreCase("auto")) return configured;
        String input = detectionInput(message);
        if (input.isEmpty()) return "";
        return detect(input, apiLoader).orElse("");
    }

    static String detectionInput(String message) {
        String withoutNoise = DETECTION_NOISE.matcher(message).replaceAll(" ");
        return WHITESPACE.matcher(withoutNoise).replaceAll(" ").trim();
    }

    static Optional<String> detect(String text, ClassLoader apiLoader) throws ReflectiveOperationException {
        Class<?> detector = Class.forName(DETECTOR_CLASS, true, apiLoader);
        Method method = detector.getMethod("detect", String.class);
        if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != Optional.class) {
            throw new NoSuchMethodException("SourceLanguageDetector.detect(String) has an incompatible signature");
        }
        Object result;
        try {
            result = method.invoke(null, text);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw failure;
        }
        if (!(result instanceof Optional<?> optional) || optional.isEmpty()) return Optional.empty();
        Object value = optional.orElseThrow();
        if (!(value instanceof String language)) return Optional.empty();
        String normalized = language.trim().toLowerCase(java.util.Locale.ROOT);
        return normalized.equals("ja") || normalized.equals("en") ? Optional.of(normalized) : Optional.empty();
    }
}
