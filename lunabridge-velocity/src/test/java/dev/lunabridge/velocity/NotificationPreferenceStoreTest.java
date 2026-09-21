package dev.lunabridge.velocity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotificationPreferenceStoreTest {
    @TempDir Path directory;

    @Test void optOutPersistsByUuidAndDefaultsToEnabled() throws Exception {
        UUID player = UUID.randomUUID();
        NotificationPreferenceStore preferences = new NotificationPreferenceStore(directory);
        assertTrue(preferences.isEnabled(player));
        preferences.setEnabled(player, false);
        assertFalse(preferences.isEnabled(player));
        assertFalse(new NotificationPreferenceStore(directory).isEnabled(player));
        preferences.setEnabled(player, true);
        assertTrue(new NotificationPreferenceStore(directory).isEnabled(player));
    }

    @Test void invalidFileFailsRatherThanDiscardingOptOuts() throws Exception {
        Files.writeString(directory.resolve("notification-opt-outs.txt"), "invalid-uuid\n");
        assertThrows(IOException.class, () -> new NotificationPreferenceStore(directory));
    }
}
