package dev.lunabridge.velocity;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** UUID-based opt-outs for a player's automatic Discord presence notifications. */
final class NotificationPreferenceStore {
    private static final long MAX_FILE_BYTES = 4L * 1024 * 1024;
    private static final int MAX_ENTRIES = 50_000;
    private final Path file;
    private final Set<UUID> disabled = new HashSet<>();

    NotificationPreferenceStore(Path dataDirectory) throws IOException {
        file = dataDirectory.resolve("notification-opt-outs.txt");
        if (!Files.exists(file)) return;
        if (Files.size(file) > MAX_FILE_BYTES) throw new IOException("Notification preference file is too large");
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank()) continue;
            try {
                disabled.add(UUID.fromString(line));
                if (disabled.size() > MAX_ENTRIES) throw new IOException("Too many notification preferences");
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid notification preference entry", invalid);
            }
        }
    }

    synchronized boolean isEnabled(UUID playerId) {
        return !disabled.contains(playerId);
    }

    synchronized void setEnabled(UUID playerId, boolean enabled) throws IOException {
        if (enabled == !disabled.contains(playerId)) return;
        Set<UUID> updated = new HashSet<>(disabled);
        if (enabled) updated.remove(playerId);
        else updated.add(playerId);
        if (updated.size() > MAX_ENTRIES) throw new IOException("Too many notification preferences");
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "notification-opt-outs-", ".tmp");
        try {
            Files.write(temporary, updated.stream().map(UUID::toString).sorted().toList());
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            disabled.clear();
            disabled.addAll(updated);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
