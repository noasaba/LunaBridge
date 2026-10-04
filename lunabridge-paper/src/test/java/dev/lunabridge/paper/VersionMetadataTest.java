package dev.lunabridge.paper;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionMetadataTest {
    @Test void schemaSixMappedChannelsMigrateToAutoWithoutOverwritingExplicitLanguages() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("bridges.1307767610976243722.lunachat-channel-id",
                "550e8400-e29b-41d4-a716-446655440000");
        config.set("bridges.1307767610976243723.lunachat-channel-id",
                "550e8400-e29b-41d4-a716-446655440001");
        config.set("bridges.1307767610976243723.source-language", "en-US");

        PaperSettings.migrateSourceLanguages(config, 6);

        assertEquals("auto", config.getString("bridges.1307767610976243722.source-language"));
        assertEquals("en-US", config.getString("bridges.1307767610976243723.source-language"));
    }

    @Test void paperMetadataUsesTheGradleProductAndApiVersions() throws Exception {
        try (InputStream resource = VersionMetadataTest.class.getResourceAsStream("/plugin.yml")) {
            assertNotNull(resource);
            String metadata = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(metadata.contains("version: " + System.getProperty("lunabridge.projectVersion")));
            assertTrue(metadata.contains("api-version: '26.2'"));
            assertTrue(metadata.contains("lunabridge:"));
            assertTrue(metadata.contains("permission: lunabridge.admin"));
        }
    }
}
