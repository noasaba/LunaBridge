package dev.lunabridge.velocity;

import dev.lunabridge.discord.DiscordSettings;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;

/** Loss-minimizing, sequential migration for the Velocity properties file. */
final class VelocityConfigMigration {
    static final int CURRENT_SCHEMA = 7;

    private static final String LEGACY_CHANNEL_PREFIX = "discord.channels.";
    private static final String STABLE_CHANNEL_SUFFIX = ".lunachat-channel-id";

    private VelocityConfigMigration() { }

    static void migrate(Path file) throws IOException {
        byte[] originalBytes = Files.readAllBytes(file);
        Document document = Document.parse(decodeUtf8(originalBytes));
        int sourceVersion = sourceVersion(document);
        validate(document, sourceVersion);
        boolean removedLegacy = document.keys().stream().anyMatch(key ->
                isRemovedNetworkKey(key) || isLegacyChannelKey(key));
        if (sourceVersion == CURRENT_SCHEMA && !removedLegacy) return;
        if (removedLegacy) {
            document.commentOutMatching(key -> isRemovedNetworkKey(key) || isLegacyChannelKey(key),
                    "deprecated/removed in config-version 5");
        }

        int version = sourceVersion;
        while (version < CURRENT_SCHEMA) {
            switch (version) {
                case 0, 1, 2 -> { /* Historical schemas require no value transformation. */ }
                case 3 -> migrateThreeToFour(document);
                case 4 -> migrateFourToFive(document);
                case 5 -> { /* Source language is optional. */ }
                case 6 -> migrateMappedSourceLanguages(document);
                default -> throw new IllegalStateException("unsupported Velocity configuration schema " + version);
            }
            version++;
            document.set("config-version", Integer.toString(version));
        }

        validate(document, CURRENT_SCHEMA);
        byte[] migratedBytes = document.render().getBytes(StandardCharsets.UTF_8);
        createBackup(file, originalBytes, sourceVersion);
        replaceAtomically(file, migratedBytes);
    }

    static Properties read(Path file) throws IOException {
        Document document = Document.parse(Files.readString(file, StandardCharsets.UTF_8));
        int version = sourceVersion(document);
        validate(document, version);
        if (version != CURRENT_SCHEMA) {
            throw new IllegalStateException("Velocity configuration must be migrated before use");
        }
        return document.properties();
    }

    static void update(Path file, Map<String, String> updates, Set<String> removals) throws IOException {
        Document document = Document.parse(Files.readString(file, StandardCharsets.UTF_8));
        int version = sourceVersion(document);
        validate(document, version);
        if (version != CURRENT_SCHEMA) {
            throw new IllegalStateException("Velocity configuration must be migrated before update");
        }
        removals.forEach(document::remove);
        updates.forEach(document::set);
        validate(document, CURRENT_SCHEMA);
        replaceAtomically(file, document.render().getBytes(StandardCharsets.UTF_8));
    }

    private static int sourceVersion(Document document) {
        String raw = document.value("config-version");
        if (raw == null) return 0;
        int version;
        try {
            version = Integer.parseInt(raw.trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalStateException("config-version must be a non-negative integer", invalid);
        }
        if (version < 0) throw new IllegalStateException("config-version must be a non-negative integer");
        if (version > CURRENT_SCHEMA) {
            throw new IllegalStateException("Velocity configuration schema " + version
                    + " is newer than supported schema " + CURRENT_SCHEMA);
        }
        return version;
    }

    private static void validate(Document document, int version) {
        if (version == CURRENT_SCHEMA && !Integer.toString(CURRENT_SCHEMA).equals(document.value("config-version"))) {
            throw new IllegalStateException("config-version must be " + CURRENT_SCHEMA + " after migration");
        }
        for (String key : document.keys()) {
            if (key.startsWith(LEGACY_CHANNEL_PREFIX) && key.endsWith(".source-language")) {
                String discordChannelId = key.substring(LEGACY_CHANNEL_PREFIX.length(), key.length() - ".source-language".length());
                if (!discordChannelId.matches("[0-9]{5,32}")) throw new IllegalStateException("invalid Discord channel id");
                try { DiscordSettings.normalizeSourceLanguage(document.value(key)); }
                catch (IllegalArgumentException invalid) {
                    throw new IllegalStateException("invalid source-language for Discord channel " + discordChannelId, invalid);
                }
            }
            if (isStableChannelKey(key)) {
                String discordChannelId = key.substring(LEGACY_CHANNEL_PREFIX.length(),
                        key.length() - STABLE_CHANNEL_SUFFIX.length());
                if (!discordChannelId.matches("[0-9]{5,32}")) {
                    throw new IllegalStateException("invalid Discord channel id in " + key);
                }
                String stableId = document.value(key).trim();
                if (!stableId.isEmpty()) VelocitySettings.validateMapping(discordChannelId, stableId);
            }
        }
    }

    private static void migrateMappedSourceLanguages(Document document) {
        for (String key : document.keys()) {
            if (!isStableChannelKey(key) || document.value(key).isBlank()) continue;
            String languageKey = key.substring(0, key.length() - STABLE_CHANNEL_SUFFIX.length()) + ".source-language";
            String language = document.value(languageKey);
            if (language == null || language.isBlank()) document.set(languageKey, "auto");
        }
    }

    private static void migrateThreeToFour(Document document) {
        document.addAfter("discord.commands.players.text-trigger", "discord.minecraft-chat-format",
                DiscordSettings.DEFAULT_MINECRAFT_CHAT_FORMAT,
                "Minecraft-to-Discord format. Placeholders: {channel}, {username}, {message}, {japanized}.");
    }

    private static void migrateFourToFive(Document document) {
        document.addAfter("discord.minecraft-chat-format", "discord.external-display-name-format",
                DiscordSettings.DEFAULT_EXTERNAL_DISPLAY_NAME_FORMAT,
                "Discord-to-Minecraft author display name. {username} is the effective Discord display name.");
    }

    private static boolean isRemovedNetworkKey(String key) {
        return key.startsWith("network.") || key.startsWith("limits.") || key.equals("server.id");
    }

    private static boolean isLegacyChannelKey(String key) {
        return key.startsWith(LEGACY_CHANNEL_PREFIX) && !key.endsWith(STABLE_CHANNEL_SUFFIX) && !key.endsWith(".source-language");
    }

    private static boolean isStableChannelKey(String key) {
        return key.startsWith(LEGACY_CHANNEL_PREFIX) && key.endsWith(STABLE_CHANNEL_SUFFIX);
    }

    private static void createBackup(Path file, byte[] contents, int sourceVersion) throws IOException {
        String baseName = file.getFileName() + ".v" + sourceVersion + ".bak";
        for (int generation = 0; generation < 10_000; generation++) {
            String name = generation == 0 ? baseName : baseName + "." + generation;
            Path backup = file.resolveSibling(name);
            try (FileChannel output = FileChannel.open(backup, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                copyPermissions(file, backup);
                writeFully(output, contents);
                output.force(true);
                return;
            } catch (java.nio.file.FileAlreadyExistsException exists) {
                // Pick the next generation without modifying an existing backup.
            }
        }
        throw new IOException("could not allocate a non-overwriting configuration backup");
    }

    private static void replaceAtomically(Path file, byte[] contents) throws IOException {
        Path directory = file.toAbsolutePath().getParent();
        Path temporary = Files.createTempFile(directory, "config.properties.", ".tmp");
        boolean moved = false;
        try {
            copyPermissions(file, temporary);
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                writeFully(output, contents);
                output.force(true);
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                moved = true;
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("atomic configuration replacement is not supported by " + directory, unsupported);
            }
        } finally {
            if (!moved) Files.deleteIfExists(temporary);
        }
    }

    private static void writeFully(FileChannel output, byte[] contents) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(contents);
        while (buffer.hasRemaining()) output.write(buffer);
    }

    private static String decodeUtf8(byte[] contents) throws IOException {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(contents)).toString();
    }

    private static void copyPermissions(Path source, Path destination) throws IOException {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(source);
            Files.setPosixFilePermissions(destination, permissions);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX file systems keep their platform defaults.
        }
    }

    private static final class Document {
        private final List<Record> records;
        private final String newline;
        private final boolean trailingNewline;

        private Document(List<Record> records, String newline, boolean trailingNewline) {
            this.records = records;
            this.newline = newline;
            this.trailingNewline = trailingNewline;
            assertNoDuplicateKeys();
        }

        static Document parse(String text) {
            if (text.indexOf('\0') >= 0) throw new IllegalStateException("config.properties contains a NUL byte");
            String newline = text.contains("\r\n") ? "\r\n" : "\n";
            boolean trailingNewline = text.endsWith("\n") || text.endsWith("\r");
            String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
            List<String> lines = new ArrayList<>(Arrays.asList(normalized.split("\n", -1)));
            if (trailingNewline && !lines.isEmpty()) lines.removeLast();
            List<Record> records = new ArrayList<>();
            for (int index = 0; index < lines.size(); index++) {
                List<String> physical = new ArrayList<>();
                physical.add(lines.get(index));
                if (!isCommentOrBlank(lines.get(index))) {
                    while (isContinued(physical.getLast())) {
                        if (++index >= lines.size()) {
                            throw new IllegalStateException("config.properties ends in an unfinished continuation");
                        }
                        physical.add(lines.get(index));
                    }
                }
                records.add(Record.parse(physical));
            }
            return new Document(records, newline, trailingNewline);
        }

        Properties properties() {
            Properties properties = new Properties();
            entries().forEach(entry -> properties.setProperty(entry.key(), entry.value()));
            return properties;
        }

        List<Entry> entries() {
            return records.stream().map(Record::entry).filter(java.util.Objects::nonNull).toList();
        }

        Set<String> keys() {
            return new java.util.LinkedHashSet<>(entries().stream().map(Entry::key).toList());
        }

        boolean contains(String key) {
            return value(key) != null;
        }

        String value(String key) {
            return records.stream().map(Record::entry).filter(java.util.Objects::nonNull)
                    .filter(entry -> entry.key().equals(key)).map(Entry::value).findFirst().orElse(null);
        }

        void set(String key, String value) {
            int index = indexOf(key);
            Record replacement = Record.property(key, value);
            if (index >= 0) records.set(index, replacement);
            else records.add(replacement);
        }

        void addAfter(String anchor, String key, String value, String explanation) {
            if (contains(key)) return;
            int index = indexOf(anchor);
            List<Record> additions = List.of(Record.comment("# " + explanation), Record.property(key, value));
            if (index < 0) records.addAll(additions);
            else records.addAll(index + 1, additions);
        }

        void commentOutMatching(Predicate<String> predicate, String reason) {
            for (int index = 0; index < records.size(); index++) {
                Entry entry = records.get(index).entry();
                if (entry != null && predicate.test(entry.key())) records.set(index, records.get(index).commented(reason));
            }
        }

        void remove(String key) {
            int index = indexOf(key);
            if (index >= 0) records.remove(index);
        }

        String render() {
            String rendered = String.join(newline,
                    records.stream().flatMap(record -> record.lines().stream()).toList());
            return trailingNewline || !rendered.isEmpty() ? rendered + newline : rendered;
        }

        private int indexOf(String key) {
            for (int index = 0; index < records.size(); index++) {
                Entry entry = records.get(index).entry();
                if (entry != null && entry.key().equals(key)) return index;
            }
            return -1;
        }

        private void assertNoDuplicateKeys() {
            Map<String, Integer> counts = new LinkedHashMap<>();
            entries().forEach(entry -> counts.merge(entry.key(), 1, Integer::sum));
            counts.forEach((key, count) -> {
                if (count > 1) throw new IllegalStateException("duplicate property " + key + " makes the layout ambiguous");
            });
        }

        private static boolean isCommentOrBlank(String line) {
            String trimmed = line.stripLeading();
            return trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!");
        }

        private static boolean isContinued(String line) {
            int slashes = 0;
            for (int index = line.length() - 1; index >= 0 && line.charAt(index) == '\\'; index--) slashes++;
            return slashes % 2 == 1;
        }
    }

    private record Record(List<String> lines, Entry entry) {
        private Record {
            lines = List.copyOf(lines);
        }

        static Record parse(List<String> lines) {
            if (Document.isCommentOrBlank(lines.getFirst())) return new Record(lines, null);
            Properties parsed = new Properties();
            try {
                parsed.load(new StringReader(String.join("\n", lines) + "\n"));
            } catch (IOException impossible) {
                throw new IllegalStateException("could not parse config.properties", impossible);
            } catch (IllegalArgumentException malformed) {
                throw new IllegalStateException("config.properties contains a malformed property", malformed);
            }
            if (parsed.size() != 1) throw new IllegalStateException("config.properties contains an ambiguous property");
            Map.Entry<Object, Object> item = parsed.entrySet().iterator().next();
            String key = item.getKey().toString();
            if (key.isEmpty()) throw new IllegalStateException("config.properties contains an empty property key");
            return new Record(lines, new Entry(key, item.getValue().toString()));
        }

        static Record property(String key, String value) {
            return new Record(List.of(key + "=" + value), new Entry(key, value));
        }

        static Record comment(String comment) {
            return new Record(List.of(comment), null);
        }

        Record commented(String reason) {
            List<String> commented = new ArrayList<>();
            commented.add("# " + reason);
            lines.forEach(line -> commented.add("# " + line));
            return new Record(commented, null);
        }
    }

    private record Entry(String key, String value) { }
}
