package dev.lunabridge.velocity;

import com.noasaba.svsync.api.SVSyncApi;
import com.noasaba.svsync.api.Visibility;
import com.velocitypowered.api.network.ListenerType;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.PluginManager;
import com.velocitypowered.api.proxy.ProxyServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocitySettingsTest {
    @TempDir Path directory;

    @Test void olderSchemaMigratesAdditivelyAndTokenFileWins() throws Exception {
        Files.writeString(directory.resolve("token"), "file-token\n");
        Files.writeString(directory.resolve("config.properties"), """
                config-version=2
                discord.token=inline-token
                discord.token-file=token
                discord.channels.1307767610976243722.lunachat-channel-id=550e8400-e29b-41d4-a716-446655440000
                """);
        VelocitySettings settings = VelocitySettings.load(directory);
        assertEquals("file-token", settings.discord.token());
        assertEquals("550e8400-e29b-41d4-a716-446655440000",
                settings.discord.discordChannelToLunaChatChannelId().get("1307767610976243722"));
        String persisted = Files.readString(directory.resolve("config.properties"));
        assertTrue(persisted.contains("config-version=7"));
        assertEquals("Discord:{username}", settings.discord.option("discord.external-display-name-format", ""));
        assertTrue(persisted.contains("discord.minecraft-chat-format="));
        assertTrue(persisted.contains("discord.channels.1307767610976243722.source-language=auto"));
        assertEquals("[{channel}] {username}: {message}{japanized}",
                settings.discord.option("discord.minecraft-chat-format", ""));
        assertTrue(Files.exists(directory.resolve("config.properties.v2.bak")));
        VelocitySettings.load(directory);
        assertEquals(persisted, Files.readString(directory.resolve("config.properties")));
    }

    @Test void futureSchemaIsRejectedWithoutChangingOriginal() throws Exception {
        Path config = directory.resolve("config.properties");
        String original = "config-version=999\ndiscord.token=keep-me\n";
        Files.writeString(config, original);
        assertThrows(IllegalStateException.class, () -> VelocitySettings.load(directory));
        assertEquals(original, Files.readString(config));
    }

    @Test void legacyKeysAreCommentedAndBackupsNeverOverwrite() throws Exception {
        Path config = directory.resolve("config.properties");
        Files.writeString(config, """
                # operator note
                network.secret=do-not-log
                server.id=legacy
                discord.token=keep-me
                """);
        VelocitySettings.load(directory);
        String migrated = Files.readString(config);
        assertTrue(migrated.contains("# deprecated/removed in config-version 5"));
        assertTrue(migrated.contains("# network.secret=do-not-log"));
        assertTrue(migrated.contains("# operator note"));
        assertTrue(Files.exists(directory.resolve("config.properties.v0.bak")));

        Files.writeString(config, "network.secret=second\ndiscord.token=keep-me\n");
        VelocitySettings.load(directory);
        assertTrue(Files.exists(directory.resolve("config.properties.v0.bak.1")));
        assertTrue(Files.readString(directory.resolve("config.properties.v0.bak")).contains("do-not-log"));
    }

    @Test void setupPersistsStableIdWithoutRemovingExistingConfiguration() throws Exception {
        Files.writeString(directory.resolve("config.properties"), "config-version=3\ndiscord.token=keep-me\n");
        VelocitySettings.saveMapping(directory, "1307767610976243722",
                "550e8400-e29b-41d4-a716-446655440000");
        String persisted = Files.readString(directory.resolve("config.properties"));
        assertTrue(persisted.contains("discord.token=keep-me"));
        assertTrue(persisted.contains("config-version=7"));
        assertTrue(persisted.contains("discord.channels.1307767610976243722.lunachat-channel-id="
                + "550e8400-e29b-41d4-a716-446655440000"));
        assertTrue(persisted.contains("discord.channels.1307767610976243722.source-language=auto"));
    }

    @Test void mappingUpdatesPreserveCommentsAndCanBeRemoved() throws Exception {
        Files.writeString(directory.resolve("config.properties"), """
                # Keep this operator note
                config-version=6
                discord.token=keep-me
                discord.minecraft-chat-format=[{channel}] {username}: {message}{japanized}
                discord.external-display-name-format=Discord:{username}
                """);
        VelocitySettings.saveMapping(directory, "1307767610976243722",
                "550e8400-e29b-41d4-a716-446655440000");
        assertTrue(Files.readString(directory.resolve("config.properties")).contains("# Keep this operator note"));
        VelocitySettings.removeMapping(directory, "1307767610976243722");
        String persisted = Files.readString(directory.resolve("config.properties"));
        assertTrue(persisted.contains("# Keep this operator note"));
        assertTrue(!persisted.contains("discord.channels.1307767610976243722"));
    }

    @Test void sourceLanguageSurvivesMigrationAndIsRemovedWithItsMapping() throws Exception {
        Files.writeString(directory.resolve("config.properties"), """
                config-version=5
                discord.token=keep-me
                discord.channels.1307767610976243722.lunachat-channel-id=550e8400-e29b-41d4-a716-446655440000
                discord.channels.1307767610976243722.source-language=ja-JP
                """);
        VelocitySettings settings = VelocitySettings.load(directory);
        assertEquals("ja-JP", settings.discord.sourceLanguageForDiscordChannel("1307767610976243722"));
        assertTrue(Files.readString(directory.resolve("config.properties")).contains("config-version=7"));
        VelocitySettings.removeMapping(directory, "1307767610976243722");
        assertTrue(!Files.readString(directory.resolve("config.properties")).contains("source-language"));
    }

    @Test void invalidSourceLanguageIsRejected() throws Exception {
        Path config = directory.resolve("config.properties");
        String original = """
                config-version=6
                discord.channels.1307767610976243722.source-language=not_a_locale
                """;
        Files.writeString(config, original);
        assertThrows(IllegalStateException.class, () -> VelocitySettings.load(directory));
        assertEquals(original, Files.readString(config));
        assertTrue(!Files.exists(directory.resolve("config.properties.v6.bak")));
    }

    @Test void continuedAndEscapedPropertiesSurviveMappingUpdates() throws Exception {
        Path config = directory.resolve("config.properties");
        String original = "config-version=7\n"
                + "discord.token=keep-me\n"
                + "operator.comment=first\\\n  second\n"
                + "discord.channels.1307767610976243722.source\\-language=ja-JP\n";
        Files.writeString(config, original);
        VelocitySettings.saveMapping(directory, "1307767610976243722",
                "550e8400-e29b-41d4-a716-446655440000");
        assertEquals("ja-JP", VelocitySettings.load(directory).discord
                .sourceLanguageForDiscordChannel("1307767610976243722"));
        assertTrue(Files.readString(config).contains("operator.comment=first\\\n  second"));
        VelocitySettings.removeMapping(directory, "1307767610976243722");
        assertTrue(!Files.readString(config).contains("source\\-language"));
    }

    @Test void duplicateMappingsAreRejectedBeforeMigration() throws Exception {
        Path config = directory.resolve("config.properties");
        String original = "config-version=6\ndiscord.token=first\ndiscord.token=second\n";
        Files.writeString(config, original);
        assertThrows(IllegalStateException.class, () -> VelocitySettings.load(directory));
        assertEquals(original, Files.readString(config));
        assertTrue(!Files.exists(directory.resolve("config.properties.v6.bak")));
    }

    @Test void svsyncDistinguishesUnknownHiddenAndPublicState() {
        UUID playerId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        var logger = org.slf4j.LoggerFactory.getLogger("test");
        assertTrue(!new SVSyncApiAccess(state(false, false), logger, ignored -> { }).visibility(playerId)
                .equals(SVSyncVisibilityProvider.Visibility.PUBLIC));
        assertTrue(!new SVSyncApiAccess(state(true, true), logger, ignored -> { }).visibility(playerId)
                .equals(SVSyncVisibilityProvider.Visibility.PUBLIC));
        assertTrue(new SVSyncApiAccess(state(true, false), logger, ignored -> { }).visibility(playerId)
                .equals(SVSyncVisibilityProvider.Visibility.PUBLIC));
        assertEquals(SVSyncVisibilityProvider.Visibility.UNKNOWN,
                new SVSyncVisibilityProvider(new SVSyncApiAccess(state(false, false), logger, ignored -> { })).visibility(playerId));
        assertEquals(SVSyncVisibilityProvider.Visibility.HIDDEN,
                new SVSyncVisibilityProvider(new SVSyncApiAccess(state(true, true), logger, ignored -> { })).visibility(playerId));
        assertEquals(SVSyncVisibilityProvider.Visibility.PUBLIC,
                new SVSyncVisibilityProvider(new SVSyncApiAccess(state(true, false), logger, ignored -> { })).visibility(playerId));
    }

    @Test void unavailableSvsyncApiIsNotOperational() {
        var logger = org.slf4j.LoggerFactory.getLogger("test");
        assertTrue(!SVSyncVisibilityProvider.unavailable().isOperational());
        assertTrue(new SVSyncVisibilityProvider(new SVSyncApiAccess(state(false, false), logger, ignored -> { })).isOperational());
    }

    @Test void svsyncAccessFactoryIsPublicAndCallableThroughTheProductionReflectionSignature() throws Exception {
        var factory = SVSyncApiAccess.class.getMethod("create", Object.class,
                org.slf4j.Logger.class, java.util.function.Consumer.class);
        assertTrue(Modifier.isPublic(factory.getModifiers()));
        assertTrue(Modifier.isStatic(factory.getModifiers()));

        java.util.function.Consumer<SVSyncVisibilityProvider.Change> listener = ignored -> { };
        var access = (SVSyncVisibilityProvider.Access) factory.invoke(null, state(true, false),
                org.slf4j.LoggerFactory.getLogger("test"), listener);
        assertEquals(SVSyncVisibilityProvider.Visibility.PUBLIC,
                access.visibility(UUID.fromString("550e8400-e29b-41d4-a716-446655440000")));
        access.close();
    }

    @Test void installedSvsyncWithoutApiClassesUsesFailClosedFallback() throws Exception {
        String facadeName = SVSyncVisibilityProvider.class.getName();
        String accessName = SVSyncApiAccess.class.getName();
        ClassLoader parent = LunaBridgeVelocityPlugin.class.getClassLoader();
        ClassLoader withoutSvsync = new ClassLoader(parent) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.noasaba.svsync.api.")) throw new ClassNotFoundException(name);
                boolean bridgeClass = name.equals(facadeName) || name.startsWith(facadeName + "$")
                        || name.equals(accessName);
                if (!bridgeClass) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        String resource = name.replace('.', '/') + ".class";
                        try (var stream = parent.getResourceAsStream(resource)) {
                            if (stream == null) throw new ClassNotFoundException(name);
                            byte[] bytecode = stream.readAllBytes();
                            loaded = defineClass(name, bytecode, 0, bytecode.length);
                        } catch (java.io.IOException failure) {
                            throw new ClassNotFoundException(name, failure);
                        }
                    }
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
        };

        PluginContainer container = (PluginContainer) Proxy.newProxyInstance(parent,
                new Class<?>[]{PluginContainer.class}, (proxy, method, args) ->
                        method.getName().equals("getInstance") ? java.util.Optional.of(new Object()) : null);
        PluginManager pluginManager = (PluginManager) Proxy.newProxyInstance(parent,
                new Class<?>[]{PluginManager.class}, (proxy, method, args) ->
                        method.getName().equals("getPlugin") ? java.util.Optional.of(container) : null);
        ProxyServer proxy = (ProxyServer) Proxy.newProxyInstance(parent,
                new Class<?>[]{ProxyServer.class}, (instance, method, args) ->
                        method.getName().equals("getPluginManager") ? pluginManager : null);

        Class<?> facade = Class.forName(facadeName, true, withoutSvsync);
        var find = facade.getDeclaredMethod("find", ProxyServer.class, org.slf4j.Logger.class,
                java.util.function.Consumer.class);
        find.setAccessible(true);
        java.util.function.Consumer<Object> listener = ignored -> { };
        Object provider = ((java.util.Optional<?>) find.invoke(null, proxy,
                org.slf4j.LoggerFactory.getLogger("test"), listener)).orElseThrow();
        var isOperational = facade.getDeclaredMethod("isOperational");
        isOperational.setAccessible(true);
        assertTrue(!((Boolean) isOperational.invoke(provider)));
        var visibility = facade.getDeclaredMethod("visibility", UUID.class);
        visibility.setAccessible(true);
        assertEquals("UNKNOWN", visibility.invoke(provider,
                UUID.fromString("550e8400-e29b-41d4-a716-446655440000")).toString());
    }

    @Test void velocityPluginMainClassLinksWithoutSvsyncApiClasses() throws Exception {
        String pluginClassName = LunaBridgeVelocityPlugin.class.getName();
        String visibilityFacadeName = SVSyncVisibilityProvider.class.getName();
        ClassLoader parent = LunaBridgeVelocityPlugin.class.getClassLoader();
        ClassLoader withoutSvsync = new ClassLoader(parent) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.noasaba.svsync.api.")) throw new ClassNotFoundException(name);
                boolean bridgeClass = name.equals(pluginClassName) || name.equals(visibilityFacadeName)
                        || name.startsWith(visibilityFacadeName + "$");
                if (!bridgeClass) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        String resource = name.replace('.', '/') + ".class";
                        try (var stream = parent.getResourceAsStream(resource)) {
                            if (stream == null) throw new ClassNotFoundException(name);
                            byte[] bytecode = stream.readAllBytes();
                            loaded = defineClass(name, bytecode, 0, bytecode.length);
                        } catch (java.io.IOException failure) {
                            throw new ClassNotFoundException(name, failure);
                        }
                    }
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
        };

        Class<?> pluginClass = Class.forName(pluginClassName, true, withoutSvsync);
        Class<?> visibilityFacade = Class.forName(visibilityFacadeName, true, withoutSvsync);
        assertEquals(withoutSvsync, pluginClass.getClassLoader());
        assertEquals(withoutSvsync, visibilityFacade.getClassLoader());
        assertTrue(pluginClass.getDeclaredMethods().length > 0);
    }

    @Test void runtimeVisibilityLookupFailureMakesSvsyncFailClosed() {
        var provider = new SVSyncVisibilityProvider(new SVSyncApiAccess(new SVSyncApi() {
            @Override public boolean hasState(UUID playerId) { return false; }
            @Override public boolean isVanished(UUID playerId) { return false; }
            @Override public com.noasaba.svsync.api.Visibility getVisibility(UUID playerId) {
                throw new IllegalStateException("synthetic lookup failure");
            }
            @Override public com.noasaba.svsync.api.SVSyncSubscription addVisibilityListener(
                    com.noasaba.svsync.api.VisibilityListener listener) { return () -> { }; }
        }, org.slf4j.LoggerFactory.getLogger("test"), ignored -> { }));
        UUID playerId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        assertTrue(provider.isOperational());
        assertEquals(SVSyncVisibilityProvider.Visibility.UNKNOWN, provider.visibility(playerId));
        assertTrue(!provider.isOperational());
        assertTrue(!LunaBridgeVelocityPlugin.shouldListPlayer(true, provider.isOperational(),
                provider.visibility(playerId), true));
        provider.close();
    }

    @Test void unknownVisibilityFallsBackWithoutRevealingKnownHiddenPlayers() {
        assertTrue(LunaBridgeVelocityPlugin.isPublicState(true,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, null));
        assertTrue(LunaBridgeVelocityPlugin.isPublicState(true,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, true));
        assertTrue(!LunaBridgeVelocityPlugin.isPublicState(true,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, false));
        assertTrue(!LunaBridgeVelocityPlugin.isPublicState(false,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, null));
        assertTrue(!LunaBridgeVelocityPlugin.isPublicState(true,
                SVSyncVisibilityProvider.Visibility.HIDDEN, true));
    }

    @Test void playerListUsesTheDocumentedSvsyncVisibilityFallbackPolicy() {
        assertTrue(LunaBridgeVelocityPlugin.shouldListPlayer(false, false,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, null));
        assertTrue(!LunaBridgeVelocityPlugin.shouldListPlayer(true, false,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, null));
        assertTrue(LunaBridgeVelocityPlugin.shouldListPlayer(true, true,
                SVSyncVisibilityProvider.Visibility.PUBLIC, null));
        assertTrue(!LunaBridgeVelocityPlugin.shouldListPlayer(true, true,
                SVSyncVisibilityProvider.Visibility.HIDDEN, true));
        assertTrue(LunaBridgeVelocityPlugin.shouldListPlayer(true, true,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, null));
        assertTrue(LunaBridgeVelocityPlugin.shouldListPlayer(true, true,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, true));
        assertTrue(!LunaBridgeVelocityPlugin.shouldListPlayer(true, true,
                SVSyncVisibilityProvider.Visibility.UNKNOWN, false));
    }

    @Test void svsyncExplicitReappearIsTheOnlyVisibilityChangeThatAnnouncesLogin() {
        UUID playerId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        assertTrue(LunaBridgeVelocityPlugin.shouldNotifyReappear(new SVSyncVisibilityProvider.Change(
                playerId, SVSyncVisibilityProvider.Visibility.HIDDEN, SVSyncVisibilityProvider.Visibility.PUBLIC, true, "main")));
        assertTrue(!LunaBridgeVelocityPlugin.shouldNotifyReappear(new SVSyncVisibilityProvider.Change(
                playerId, SVSyncVisibilityProvider.Visibility.UNKNOWN, SVSyncVisibilityProvider.Visibility.PUBLIC, true, "main")));
        assertTrue(!LunaBridgeVelocityPlugin.shouldNotifyReappear(new SVSyncVisibilityProvider.Change(
                playerId, SVSyncVisibilityProvider.Visibility.HIDDEN, SVSyncVisibilityProvider.Visibility.PUBLIC, false, "main")));
    }

    @Test void initialPublicStateCompletesPendingPresenceButHiddenNeverDoes() {
        UUID playerId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        assertTrue(LunaBridgeVelocityPlugin.shouldCompletePendingPresence(new SVSyncVisibilityProvider.Change(
                playerId, SVSyncVisibilityProvider.Visibility.UNKNOWN, SVSyncVisibilityProvider.Visibility.PUBLIC, true, "main")));
        assertTrue(!LunaBridgeVelocityPlugin.shouldCompletePendingPresence(new SVSyncVisibilityProvider.Change(
                playerId, SVSyncVisibilityProvider.Visibility.UNKNOWN, SVSyncVisibilityProvider.Visibility.HIDDEN, true, "main")));
        assertTrue(!LunaBridgeVelocityPlugin.shouldCompletePendingPresence(new SVSyncVisibilityProvider.Change(
                playerId, SVSyncVisibilityProvider.Visibility.HIDDEN, SVSyncVisibilityProvider.Visibility.PUBLIC, true, "main")));
    }

    @Test void svsyncVisibilitySubscriptionIsClosed() {
        AtomicBoolean closed = new AtomicBoolean();
        SVSyncApi api = new SVSyncApi() {
            @Override public boolean hasState(UUID playerId) { return true; }
            @Override public boolean isVanished(UUID playerId) { return false; }
            @Override public Visibility getVisibility(UUID playerId) { return Visibility.PUBLIC; }
            @Override public com.noasaba.svsync.api.SVSyncSubscription addVisibilityListener(
                    com.noasaba.svsync.api.VisibilityListener listener) {
                return () -> closed.set(true);
            }
        };
        new SVSyncApiAccess(api, org.slf4j.LoggerFactory.getLogger("test"), ignored -> { }).close();
        assertTrue(closed.get());
    }

    @Test void administrationAllowsConsoleAndAuthorizedPlayersOnly() {
        assertTrue(LunaBridgeVelocityPlugin.isAdministrationAuthorized(true, false));
        assertTrue(LunaBridgeVelocityPlugin.isAdministrationAuthorized(false, true));
        assertTrue(!LunaBridgeVelocityPlugin.isAdministrationAuthorized(false, false));
    }

    @Test void disconnectUsesLastKnownVisibilityWhenSVSyncAlreadyRemovedState() {
        assertTrue(LunaBridgeVelocityPlugin.isPublicAtDisconnect(
                SVSyncVisibilityProvider.Visibility.UNKNOWN, true));
        assertTrue(!LunaBridgeVelocityPlugin.isPublicAtDisconnect(
                SVSyncVisibilityProvider.Visibility.UNKNOWN, false));
        assertTrue(!LunaBridgeVelocityPlugin.isPublicAtDisconnect(
                SVSyncVisibilityProvider.Visibility.HIDDEN, true));
    }

    @Test void discordLifecycleIsOwnedOnlyByTheMinecraftListener() {
        assertTrue(LunaBridgeVelocityPlugin.ownsDiscordLifecycle(ListenerType.MINECRAFT));
        assertTrue(!LunaBridgeVelocityPlugin.ownsDiscordLifecycle(ListenerType.QUERY));
    }

    @Test void seenPlayerStoreDistinguishesFirstLoginWithoutReplacingNormalLogin() throws Exception {
        SeenPlayerStore store = new SeenPlayerStore(directory);
        UUID playerId = UUID.fromString("550e8400-e29b-41d4-a716-446655440000");
        assertTrue(store.markFirst(playerId));
        assertTrue(!store.markFirst(playerId));
        assertEquals(java.util.List.of("login", "first-login"),
                LunaBridgeVelocityPlugin.loginNotificationTypes(true));
        assertEquals(java.util.List.of("login"),
                LunaBridgeVelocityPlugin.loginNotificationTypes(false));
    }

    private static SVSyncApi state(boolean hasState, boolean vanished) {
        return new SVSyncApi() {
            @Override public boolean hasState(UUID playerId) { return hasState; }
            @Override public boolean isVanished(UUID playerId) { return vanished; }
            @Override public com.noasaba.svsync.api.Visibility getVisibility(UUID playerId) {
                return !hasState ? com.noasaba.svsync.api.Visibility.UNKNOWN
                        : vanished ? com.noasaba.svsync.api.Visibility.HIDDEN
                        : com.noasaba.svsync.api.Visibility.PUBLIC;
            }
            @Override public com.noasaba.svsync.api.SVSyncSubscription addVisibilityListener(
                    com.noasaba.svsync.api.VisibilityListener listener) {
                return () -> { };
            }
        };
    }
}
