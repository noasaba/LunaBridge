package dev.lunabridge.discord;

import com.github.ucchyocean.lunachat.api.SourceLanguageDetector;
import com.github.ucchyocean.lunachat.api.ApiVersion;
import com.github.ucchyocean.lunachat.api.Capability;
import com.github.ucchyocean.lunachat.api.ChannelQueryService;
import com.github.ucchyocean.lunachat.api.LunaChatIntegrationApi;
import com.github.ucchyocean.lunachat.api.MessageGateway;
import com.github.ucchyocean.lunachat.api.NetworkStatusService;
import com.github.ucchyocean.lunachat.api.RuntimeRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.lang.reflect.Proxy;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.unions.IThreadContainerUnion;

import static org.junit.jupiter.api.Assertions.*;

class DiscordContractTest {
    @TempDir Path temporaryDirectory;

    @Test void connectorForcesJdaShutdownAndWaitsForTermination() {
        AtomicBoolean shutdownNow = new AtomicBoolean();
        AtomicBoolean awaited = new AtomicBoolean();
        JDA jda = (JDA) Proxy.newProxyInstance(JDA.class.getClassLoader(), new Class<?>[]{JDA.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("shutdownNow")) { shutdownNow.set(true); return null; }
                    if (method.getName().equals("awaitShutdown")) { awaited.set(true); return true; }
                    if (method.getReturnType() == boolean.class) return false;
                    if (method.getReturnType() == int.class) return 0;
                    if (method.getReturnType() == long.class) return 0L;
                    return null;
                });
        DiscordConnector.closeJda(jda, org.slf4j.LoggerFactory.getLogger("test"));
        assertTrue(shutdownNow.get());
        assertTrue(awaited.get());
    }

    @Test void frozenApiV1RoleAndCapabilitiesAreRequired() {
        LunaChatIntegrationApi api = api(RuntimeRole.STANDALONE_AUTHORITY,
                EnumSet.of(Capability.QUERY_CHANNELS, Capability.OBSERVE_ACCEPTED_MESSAGES,
                        Capability.PUBLISH_EXTERNAL_MESSAGES));
        assertDoesNotThrow(() -> AuthorityValidation.require(api, RuntimeRole.STANDALONE_AUTHORITY));
        assertThrows(IllegalStateException.class, () -> AuthorityValidation.require(api, RuntimeRole.NETWORK_AUTHORITY));
        assertThrows(IllegalStateException.class, () -> AuthorityValidation.require(
                api(RuntimeRole.NETWORK_EDGE, api.capabilities()), RuntimeRole.STANDALONE_AUTHORITY));
        assertThrows(IllegalStateException.class, () -> AuthorityValidation.require(
                api(RuntimeRole.STANDALONE_AUTHORITY, Set.of(Capability.OBSERVE_ACCEPTED_MESSAGES)),
                RuntimeRole.STANDALONE_AUTHORITY));
    }

    @Test void receiptCacheEvictsOldestAndNeverDropsNewMessagesAtCapacity() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        MessageReceiptCache cache = new MessageReceiptCache(2, Duration.ofSeconds(10), clock);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID third = UUID.randomUUID();
        assertTrue(cache.markIfNew(first));
        assertFalse(cache.markIfNew(first));
        assertTrue(cache.markIfNew(second));
        assertTrue(cache.markIfNew(third));
        assertFalse(cache.markIfNew(third));
        assertTrue(cache.markIfNew(first));
        assertEquals(2, cache.size());
        cache.forget(first);
        assertTrue(cache.markIfNew(first));
    }

    @Test void reverseMappingsPreserveEveryDiscordDestination() {
        String stableId = "550e8400-e29b-41d4-a716-446655440000";
        DiscordSettings settings = new DiscordSettings("token", Map.of(
                "1307767610976243722", stableId,
                "1307767610976243723", stableId), Map.of());

        assertEquals(Set.of("1307767610976243722", "1307767610976243723"),
                new HashSet<>(DiscordConnector.reverseMappings(settings).get(stableId)));
    }

    @Test void threadInheritsParentMappingAndSourceLanguageUnlessDirectlyMapped() {
        String parentId = "1307767610976243722";
        String threadId = "1307767610976243723";
        String channelId = "550e8400-e29b-41d4-a716-446655440000";
        DiscordSettings settings = new DiscordSettings("token", Map.of(parentId, channelId), Map.of(
                "discord.channels." + parentId + ".source-language", "ja"));
        assertEquals(parentId, DiscordConnector.mappedDiscordChannelId(settings, threadId, parentId));
        assertEquals("ja", settings.sourceLanguageForDiscordChannel(
                DiscordConnector.mappedDiscordChannelId(settings, threadId, parentId)));
        assertEquals(threadId, DiscordConnector.mappedDiscordChannelId(settings, threadId, null));
    }

    @Test void doctorClassifiesNonReadyNetworkStates() {
        DiscordSettings settings = new DiscordSettings("token", Map.of(), Map.of());
        assertTrue(BridgeAdministration.doctor(apiWithNetworkState(
                        com.github.ucchyocean.lunachat.api.NetworkState.READY), settings, true, true)
                .stream().anyMatch(line -> line.startsWith("OK network READY")));
        assertTrue(BridgeAdministration.doctor(apiWithNetworkState(
                        com.github.ucchyocean.lunachat.api.NetworkState.RELOADING), settings, true, true)
                .stream().anyMatch(line -> line.startsWith("WAIT network RELOADING")));
        assertTrue(BridgeAdministration.doctor(apiWithNetworkState(
                        com.github.ucchyocean.lunachat.api.NetworkState.DEGRADED), settings, true, true)
                .stream().anyMatch(line -> line.startsWith("FAIL network DEGRADED")));
        assertTrue(BridgeAdministration.doctor(apiWithNetworkState(
                        com.github.ucchyocean.lunachat.api.NetworkState.UNAVAILABLE), settings, true, true)
                .stream().anyMatch(line -> line.startsWith("FAIL network UNAVAILABLE")));
        assertTrue(BridgeAdministration.doctor(apiWithNetworkState(
                        com.github.ucchyocean.lunachat.api.NetworkState.SHUTTING_DOWN), settings, true, true)
                .stream().anyMatch(line -> line.startsWith("FAIL network SHUTTING_DOWN")));
    }

    @Test void playersTextGroupsOnlyPublicPlayersByServer() {
        PlayerDirectory directory = new PlayerDirectory() {
            @Override public java.util.List<String> onlinePlayerNames() { return java.util.List.of("ignored"); }
            @Override public java.util.List<PlayerGroup> onlinePlayersByServer() {
                return java.util.List.of(new PlayerGroup("survival", java.util.List.of("Zoe", "Alice")),
                        new PlayerGroup("lobby", java.util.List.of()),
                        new PlayerGroup("creative", java.util.List.of("Bob")));
            }
        };

        assertEquals("ログイン中のプレイヤー\n```\ncreative (1): Bob\nsurvival (2): Alice Zoe\n```",
                DiscordConnector.playersText(directory));
    }

    @Test void playersTextUsesOnlyTheRequiredEmptyState() {
        assertEquals("現在ログイン中のプレイヤーはいません",
                DiscordConnector.playersText(() -> java.util.List.of()));
    }

    @Test void playersTextKeepsCodeFenceClosedWhenTheListIsLong() {
        String text = DiscordConnector.playersText(() -> java.util.stream.IntStream.range(0, 500)
                .mapToObj(index -> "player" + index).toList());
        assertTrue(text.length() <= DiscordText.MAX_LENGTH);
        assertTrue(text.startsWith("ログイン中のプレイヤー\n```\n"));
        assertTrue(text.endsWith("\n```"));
    }

    @Test void discordTextDoesNotSplitSurrogatePairOrAllowMentions() {
        String fitted = DiscordText.fit("a".repeat(1_998) + "😀tail");
        assertTrue(fitted.length() <= DiscordText.MAX_LENGTH);
        assertTrue(fitted.endsWith("…"));
        assertFalse(Character.isHighSurrogate(fitted.charAt(fitted.length() - 2)));
        assertEquals("@\u200Beveryone", DiscordText.suppressMentions("@everyone"));
    }

    @Test void discordTextRemovesMinecraftFormattingAndPreservesUnicode() {
        assertEquals("aaa (あああ)", DiscordText.stripMinecraftLegacyFormatting("aaa §6(あああ)"));
        assertEquals("Bold reset", DiscordText.stripMinecraftLegacyFormatting("§lBold §rreset"));
        assertEquals("Hex 😀", DiscordText.stripMinecraftLegacyFormatting("§x§1§2§A§b§F§0Hex 😀"));
        assertEquals("noa_berry", DiscordText.stripMinecraftLegacyFormatting("noa_berry"));
        assertEquals("literal §z", DiscordText.stripMinecraftLegacyFormatting("literal §z"));
    }

    @Test void minecraftFormattingRemovalComposesWithMentionSuppressionAndLengthLimit() {
        String safe = DiscordText.fit(DiscordText.suppressMentions(
                DiscordText.stripMinecraftLegacyFormatting("§c@everyone " + "a".repeat(2_100))));
        assertTrue(safe.startsWith("@\u200Beveryone "));
        assertTrue(safe.length() <= DiscordText.MAX_LENGTH);
        assertTrue(safe.endsWith("…"));
    }

    @Test void minecraftRelaySanitizesPresentationWithoutChangingAcceptedMessage() {
        Instant created = Instant.parse("2026-08-25T00:00:00Z");
        var message = new com.github.ucchyocean.lunachat.api.AcceptedMessage(
                UUID.randomUUID(),
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                "§aglobal",
                new com.github.ucchyocean.lunachat.api.MessageOrigin(
                        com.github.ucchyocean.lunachat.api.OriginKind.MINECRAFT,
                        "lunachat.minecraft", UUID.randomUUID().toString()),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.Player(
                        UUID.randomUUID(), "noa_berry", "§bnoa_berry"),
                "backend", "aaa §6(あああ)", created, created.plus(Duration.ofMinutes(5)));

        assertEquals("[global] noa_berry: aaa (あああ)", DiscordConnector.minecraftRelayText(message,
                "[{channel}] {username}: {message}{japanized}"));
        assertEquals("noa_berry @ global > aaa / (あああ)", DiscordConnector.minecraftRelayText(message,
                "{username} @ {channel} > {message} /{japanized}"));
        assertEquals("§aglobal", message.channelName());
        assertEquals("aaa §6(あああ)", message.content());
        assertEquals("§bnoa_berry", ((com.github.ucchyocean.lunachat.api.MessageAuthor.Player) message.author()).displayName());
    }

    @Test void minecraftRelayLeavesJapanizedPlaceholderEmptyWhenSuffixIsAbsent() {
        Instant created = Instant.parse("2026-08-25T00:00:00Z");
        var message = new com.github.ucchyocean.lunachat.api.AcceptedMessage(
                UUID.randomUUID(),
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                "global",
                new com.github.ucchyocean.lunachat.api.MessageOrigin(
                        com.github.ucchyocean.lunachat.api.OriginKind.MINECRAFT,
                        "lunachat.minecraft", UUID.randomUUID().toString()),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.Player(
                        UUID.randomUUID(), "Tomochan10", "Tomochan10"),
                "lobby", "test", created, created.plus(Duration.ofMinutes(5)));

        assertEquals("[global] Tomochan10: test", DiscordConnector.minecraftRelayText(message,
                "[{channel}] {username}: {message}{japanized}"));
    }

    @Test void minecraftRelayAddsJapaneseContextTranslationWithoutMixingJapanizeSuffix() {
        var message = minecraftAcceptedMessage("hello §6(ハロー)");
        String translation = DiscordConnector.translationForDiscord("en-US", Map.of("ja-JP", "こんにちは"));

        assertEquals("[global] noa_berry: hello (こんにちは) (ハロー)",
                DiscordConnector.minecraftRelayText(message,
                        "[{channel}] {username}: {message}{japanized}", translation));
        assertEquals("", DiscordConnector.translationForDiscord("ja", Map.of("ja", "こんにちは")));
        assertEquals("", DiscordConnector.translationForDiscord("en", Map.of()));
        assertEquals("", DiscordConnector.translationForDiscord("en", Map.of("fr", "bonjour")));
    }

    @Test void externalTranslationDemandTracksOnlyMappedChannelsAndSafelyIgnoresLegacyApi() {
        AtomicReference<Object[]> update = new java.util.concurrent.atomic.AtomicReference<>();
        LunaChatIntegrationApi api = (LunaChatIntegrationApi) Proxy.newProxyInstance(
                LunaChatIntegrationApi.class.getClassLoader(), new Class<?>[]{LunaChatIntegrationApi.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("updateExternalTranslationDemand")) {
                        update.set(arguments);
                        return null;
                    }
                    return null;
                });
        DiscordSettings settings = new DiscordSettings("token", Map.of(
                "discord-1", "550e8400-e29b-41d4-a716-446655440000",
                "discord-2", "550e8400-e29b-41d4-a716-446655440000",
                "discord-3", "550e8400-e29b-41d4-a716-446655440001"), Map.of());

        ExternalTranslationDemandRegistration.update(api, settings, true,
                org.slf4j.LoggerFactory.getLogger(getClass()));
        assertEquals("lunabridge.discord", update.get()[0]);
        assertEquals(Map.of(
                "550e8400-e29b-41d4-a716-446655440000", Set.of("ja"),
                "550e8400-e29b-41d4-a716-446655440001", Set.of("ja")), update.get()[1]);

        ExternalTranslationDemandRegistration.update(api, settings, false,
                org.slf4j.LoggerFactory.getLogger(getClass()));
        assertEquals(Map.of(), update.get()[1]);
        assertDoesNotThrow(() -> ExternalTranslationDemandRegistration.update(new Object(), settings, true,
                org.slf4j.LoggerFactory.getLogger(getClass())));
    }

    @Test void failedExternalTranslationDemandUpdateBestEffortClearsPreviousSnapshot() {
        AtomicInteger updateCalls = new AtomicInteger();
        AtomicReference<Object[]> cleanupCall = new AtomicReference<>();
        LunaChatIntegrationApi api = (LunaChatIntegrationApi) Proxy.newProxyInstance(
                LunaChatIntegrationApi.class.getClassLoader(), new Class<?>[]{LunaChatIntegrationApi.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("updateExternalTranslationDemand")) {
                        if (updateCalls.getAndIncrement() == 0) {
                            throw new IllegalArgumentException("channel is not registered");
                        }
                        cleanupCall.set(arguments);
                        return null;
                    }
                    return null;
                });
        DiscordSettings settings = new DiscordSettings("token", Map.of(
                "discord-1", "550e8400-e29b-41d4-a716-446655440099"), Map.of());

        ExternalTranslationDemandRegistration.update(api, settings, true,
                org.slf4j.LoggerFactory.getLogger(getClass()));

        assertEquals(2, updateCalls.get());
        assertEquals("lunabridge.discord", cleanupCall.get()[0]);
        assertEquals(Map.of(), cleanupCall.get()[1]);
    }

    @Test void contextObserverIsPreferredAndLegacyObserverRemainsTheFallback() {
        var message = minecraftAcceptedMessage("hello");
        java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<com.github.ucchyocean.lunachat.api.AcceptedMessageContext>> contextListener =
                new java.util.concurrent.atomic.AtomicReference<>();
        AtomicInteger contextRegistrations = new AtomicInteger();
        AtomicInteger legacyRegistrations = new AtomicInteger();
        AtomicBoolean closed = new AtomicBoolean();
        ContextGateway contextGateway = (ContextGateway) Proxy.newProxyInstance(
                ContextGateway.class.getClassLoader(), new Class<?>[]{ContextGateway.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("observeAcceptedMessageContexts")) {
                        contextRegistrations.incrementAndGet();
                        @SuppressWarnings("unchecked")
                        var listener = (java.util.function.Consumer<com.github.ucchyocean.lunachat.api.AcceptedMessageContext>) arguments[0];
                        contextListener.set(listener);
                        return (com.github.ucchyocean.lunachat.api.Subscription) () -> closed.set(true);
                    }
                    if (method.getName().equals("observeAcceptedMessages")) {
                        legacyRegistrations.incrementAndGet();
                        return (com.github.ucchyocean.lunachat.api.Subscription) () -> { };
                    }
                    return null;
                });
        java.util.concurrent.atomic.AtomicReference<AcceptedMessageObserver.Delivery> observed =
                new java.util.concurrent.atomic.AtomicReference<>();

        var subscription = AcceptedMessageObserver.subscribe(contextGateway, observed::set);
        contextListener.get().accept(new com.github.ucchyocean.lunachat.api.AcceptedMessageContext(
                message, "en", Map.of("ja", "こんにちは")));

        assertEquals(1, contextRegistrations.get());
        assertEquals(0, legacyRegistrations.get());
        assertEquals("en", observed.get().sourceLanguage());
        assertEquals("こんにちは", observed.get().translations().get("ja"));
        subscription.close();
        assertTrue(closed.get());

        java.util.concurrent.atomic.AtomicReference<AcceptedMessageObserver.Delivery> legacyObserved =
                new java.util.concurrent.atomic.AtomicReference<>();
        MessageGateway legacyGateway = (MessageGateway) Proxy.newProxyInstance(MessageGateway.class.getClassLoader(),
                new Class<?>[]{MessageGateway.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("observeAcceptedMessageContexts")) {
                        @SuppressWarnings("unchecked")
                        var listener = (java.util.function.Consumer<com.github.ucchyocean.lunachat.api.AcceptedMessageContext>) arguments[0];
                        listener.accept(new com.github.ucchyocean.lunachat.api.AcceptedMessageContext(message, ""));
                        return (com.github.ucchyocean.lunachat.api.Subscription) () -> { };
                    }
                    if (method.getName().equals("observeAcceptedMessages")) {
                        @SuppressWarnings("unchecked")
                        var listener = (com.github.ucchyocean.lunachat.api.AcceptedMessageListener) arguments[0];
                        listener.onAccepted(message);
                        return (com.github.ucchyocean.lunachat.api.Subscription) () -> { };
                    }
                    return null;
                });
        AcceptedMessageObserver.subscribe(legacyGateway, legacyObserved::set);
        assertEquals(message, legacyObserved.get().message());
        assertEquals("", legacyObserved.get().sourceLanguage());
        assertTrue(legacyObserved.get().translations().isEmpty());
    }

    private static com.github.ucchyocean.lunachat.api.AcceptedMessage minecraftAcceptedMessage(String content) {
        Instant created = Instant.parse("2026-08-25T00:00:00Z");
        return new com.github.ucchyocean.lunachat.api.AcceptedMessage(UUID.randomUUID(),
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                "global", new com.github.ucchyocean.lunachat.api.MessageOrigin(
                com.github.ucchyocean.lunachat.api.OriginKind.MINECRAFT, "lunachat.minecraft", UUID.randomUUID().toString()),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.Player(UUID.randomUUID(), "noa_berry", "noa_berry"),
                "backend", content, created, created.plus(Duration.ofMinutes(5)));
    }

    private interface ContextGateway extends MessageGateway {
    }

    @Test void officialApiRecordConstructionUsesDiscordIdentityContract() {
        var channel = new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000");
        var identity = new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "123");
        var author = new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice");
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(channel, identity, author,
                "hello", Instant.parse("2026-01-01T00:00:00Z"), Duration.ofMinutes(5));
        assertEquals(identity.namespace(), author.namespace());
        assertEquals("123", request.identity().value());
    }

    @Test void externalDisplayNamePrefixesDiscordAndRemovesLegacyFormattingAndNewlines() {
        assertEquals("Discord:Noa Berry", DiscordConnector.externalDisplayName("Discord:{username}",
                "§bNoa\n Berry\r"));
        assertEquals("[Discord] Noa", DiscordConnector.externalDisplayName("[Discord] {username}", "Noa"));
        assertEquals("unknown", DiscordConnector.externalDisplayName("§a\n", "§b\r"));
        assertEquals(256, DiscordConnector.externalDisplayName("x".repeat(300), "Noa").length());
    }

    @Test void externalContentAppendsOnlyImageAttachmentUrls() {
        assertEquals("https://cdn.discordapp.com/attachments/image.png",
                DiscordConnector.externalContent("", List.of("https://cdn.discordapp.com/attachments/image.png")));
        assertEquals("look https://cdn.discordapp.com/attachments/image.png https://cdn.discordapp.com/attachments/second.gif",
                DiscordConnector.externalContent("look", List.of("https://cdn.discordapp.com/attachments/image.png",
                        "https://cdn.discordapp.com/attachments/second.gif")));
        assertEquals("text", DiscordConnector.externalContent("text", List.of()));
    }

    @Test void externalContentKeepsBoundaryLengthUrlWithoutThrowingOrTruncatingIt() {
        String url = "https://x/" + "a".repeat(DiscordText.MAX_LENGTH - "https://x/".length());
        assertEquals(DiscordText.MAX_LENGTH, url.length());
        assertEquals(url, DiscordConnector.externalContent("caption", List.of(url)));
        assertEquals(url, DiscordConnector.externalContent("caption", List.of(url, "https://x/too-long")));
    }

    @Test void formatDoesNotExpandPlaceholdersInsideInsertedValues() {
        Map<String, String> placeholders = new java.util.LinkedHashMap<>();
        placeholders.put("message", "literal {username} and {{username}}");
        placeholders.put("username", "Alice");
        assertEquals("literal {username} and {{username}}", DiscordConnector.format("{message}", placeholders));
        assertEquals("{{unknown}} Alice", DiscordConnector.format("{{unknown}} {username}", placeholders));
    }

    @Test void playersModesIgnoreSurroundingWhitespaceConsistently() {
        DiscordSettings settings = new DiscordSettings("", Map.of(), Map.of(
                "discord.commands.players.mode", "both "));
        assertTrue(DiscordConnector.textPlayersEnabled(settings));
        assertTrue(DiscordConnector.playersSlashEnabled(settings));
        settings = new DiscordSettings("", Map.of(), Map.of("discord.commands.players.mode", " text\t"));
        assertTrue(DiscordConnector.textPlayersEnabled(settings));
        assertFalse(DiscordConnector.playersSlashEnabled(settings));
    }

    @Test void externalPublishDiagnosticsCorrelateAdmissionWithoutLoggingContent() {
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "123"),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice"),
                "do not log this content", Instant.parse("2026-01-01T00:00:00Z"), Duration.ofMinutes(5));
        UUID logicalMessageId = UUID.fromString("650e8400-e29b-41d4-a716-446655440000");
        var result = new com.github.ucchyocean.lunachat.api.ExternalPublishResult(
                com.github.ucchyocean.lunachat.api.PublishStatus.ACCEPTED, logicalMessageId, false, "ACCEPTED");

        String diagnostic = DiscordConnector.externalPublishResultDiagnostic(request, result);
        assertTrue(diagnostic.contains("channelId=550e8400-e29b-41d4-a716-446655440000"));
        assertTrue(diagnostic.contains("identity=lunabridge:discord:123"));
        assertTrue(diagnostic.contains("logicalMessageId=" + logicalMessageId));
        assertTrue(diagnostic.contains("clientDeliveryConfirmed=false"));
        assertFalse(diagnostic.contains("do not log this content"));
    }

    @Test void tokenFileTakesPrecedenceAndRejectsMultipleLines() throws Exception {
        Path token = temporaryDirectory.resolve("discord.token");
        Files.writeString(token, "file-token\n");
        assertEquals("file-token", DiscordToken.resolve("inline-token", "discord.token", temporaryDirectory));
        Files.writeString(token, "first\nsecond\n");
        assertThrows(java.io.IOException.class,
                () -> DiscordToken.resolve("inline-token", "discord.token", temporaryDirectory));
    }

    @Test void setupResolvesNamesOnceAndRequiresExternalPublishing() {
        var enabled = new com.github.ucchyocean.lunachat.api.ChannelDescriptor(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                "global", Set.of("g"), true);
        var disabled = new com.github.ucchyocean.lunachat.api.ChannelDescriptor(
                new com.github.ucchyocean.lunachat.api.ChannelId("650e8400-e29b-41d4-a716-446655440000"),
                "staff", Set.of(), false);
        LunaChatIntegrationApi api = apiWithChannels(enabled, disabled);
        assertEquals(enabled, BridgeAdministration.resolveSetup(api, "1307767610976243722", "g"));
        assertThrows(IllegalArgumentException.class,
                () -> BridgeAdministration.resolveSetup(api, "1307767610976243722", "staff"));
        assertThrows(IllegalArgumentException.class,
                () -> BridgeAdministration.resolveSetup(api, "not-a-snowflake", "global"));
    }

    @Test void unroutableMappingsAreExcludedWithoutDisablingValidMappings() {
        var enabled = new com.github.ucchyocean.lunachat.api.ChannelDescriptor(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                "global", Set.of(), true);
        var disabled = new com.github.ucchyocean.lunachat.api.ChannelDescriptor(
                new com.github.ucchyocean.lunachat.api.ChannelId("650e8400-e29b-41d4-a716-446655440000"),
                "staff", Set.of(), false);
        DiscordSettings configured = new DiscordSettings("token", Map.of(
                "10000", enabled.id().value(), "20000", disabled.id().value(),
                "30000", "750e8400-e29b-41d4-a716-446655440000"), Map.of());

        DiscordSettings active = BridgeAdministration.routableSettings(apiWithChannels(enabled, disabled), configured);
        assertEquals(Map.of("10000", enabled.id().value()), active.discordChannelToLunaChatChannelId());
    }

    @Test void threadUsesParentMappingUnlessItHasItsOwnMapping() {
        DiscordSettings settings = new DiscordSettings("token", Map.of("10000", "parent", "20000", "thread"), Map.of());
        assertEquals("parent", DiscordConnector.mappedLunaChannelId(settings, "30000", "10000"));
        assertEquals("thread", DiscordConnector.mappedLunaChannelId(settings, "20000", "10000"));
        assertNull(DiscordConnector.mappedLunaChannelId(settings, "30000", null));
    }

    @Test void forumThreadUsesGeneralParentChannelWithoutRequiringMessageChannelParent() {
        IThreadContainerUnion forumParent = (IThreadContainerUnion) Proxy.newProxyInstance(
                IThreadContainerUnion.class.getClassLoader(), new Class<?>[]{IThreadContainerUnion.class},
                (proxy, method, arguments) -> method.getName().equals("getId") ? "10000" : null);
        ThreadChannel thread = (ThreadChannel) Proxy.newProxyInstance(
                ThreadChannel.class.getClassLoader(), new Class<?>[]{ThreadChannel.class},
                (proxy, method, arguments) -> method.getName().equals("getParentChannel") ? forumParent : null);
        assertEquals("10000", DiscordConnector.parentChannelId(thread));
    }

    @Test void blankSpecificNotificationChannelFallsBackToGlobalChannel() {
        DiscordSettings settings = new DiscordSettings("token", Map.of(), Map.of(
                "discord.notifications.channel-id", "10000",
                "discord.notifications.first-login-channel-id", ""));
        assertEquals("10000", DiscordConnector.notificationChannelId(settings, "first-login"));
    }

    @Test void longExternalMessageKeepsImageUrl() {
        String url = "https://cdn.discordapp.com/image.png";
        String content = DiscordConnector.externalContent("x".repeat(DiscordText.MAX_LENGTH), List.of(url));
        assertTrue(content.length() <= DiscordText.MAX_LENGTH);
        assertTrue(content.endsWith(" " + url));
    }

    @Test void doctorReportsInvalidUserFacingOptionsWithoutExposingToken() {
        DiscordSettings settings = new DiscordSettings("secret-token", Map.of(), Map.of(
                "discord.commands.players.mode", "typo",
                "discord.text-commands.enabled", "yes",
                "discord.notifications.enable.join", "true",
                "discord.notifications.join", "joined",
                "discord.notifications.channel-id", "bad"));
        List<String> lines = BridgeAdministration.doctor(apiWithNetworkState(
                com.github.ucchyocean.lunachat.api.NetworkState.READY), settings, true, true);
        assertTrue(lines.stream().anyMatch(line -> line.contains("players.mode")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("text-commands.enabled")));
        assertTrue(lines.stream().anyMatch(line -> line.contains("notifications.channel-id")));
        assertTrue(lines.stream().noneMatch(line -> line.contains("secret-token")));
    }

    @Test void nonRetryablePublishResultIsTerminal() {
        AtomicInteger attempts = new AtomicInteger();
        var executor = Executors.newSingleThreadScheduledExecutor();
        var queue = new BoundedPublishRetryQueue(1, 5, (request, sourceLanguage) -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(
                    com.github.ucchyocean.lunachat.api.ExternalPublishResult.rejected(
                            com.github.ucchyocean.lunachat.api.PublishStatus.FORBIDDEN, true, "forbidden"));
        }, executor, Clock.systemUTC());
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "123"),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice"),
                "hello", Instant.now(), Duration.ofMinutes(5));
        assertTrue(queue.submit(request));
        assertEquals(1, attempts.get());
        assertEquals(0, queue.pendingCount());
        queue.close();
    }

    @Test void pendingPublishExpiresEvenWhenStageNeverCompletesAndLateCompletionCannotRemoveNewEntry()
            throws Exception {
        var executor = Executors.newSingleThreadScheduledExecutor();
        var stages = new java.util.concurrent.CopyOnWriteArrayList<CompletableFuture<
                com.github.ucchyocean.lunachat.api.ExternalPublishResult>>();
        var observedLanguages = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var queue = new BoundedPublishRetryQueue(1, 5, (request, sourceLanguage) -> {
            observedLanguages.add(sourceLanguage);
            CompletableFuture<com.github.ucchyocean.lunachat.api.ExternalPublishResult> stage = new CompletableFuture<>();
            stages.add(stage);
            return stage;
        }, executor, Clock.systemUTC());
        var identity = new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "123");
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"), identity,
                new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice"),
                "hello", Instant.now(), Duration.ofSeconds(1));
        assertTrue(queue.submit(request, " ja-JP "));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (queue.pendingCount() != 0 && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(0, queue.pendingCount());

        var replacement = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                request.channelId(), identity, request.author(), "replacement", Instant.now(), Duration.ofSeconds(5));
        assertTrue(queue.submit(replacement));
        assertEquals(2, stages.size());
        assertEquals(List.of("ja-JP", ""), observedLanguages);
        stages.get(0).complete(new com.github.ucchyocean.lunachat.api.ExternalPublishResult(
                com.github.ucchyocean.lunachat.api.PublishStatus.ACCEPTED, java.util.UUID.randomUUID(), false, "ACCEPTED"));
        assertEquals(1, queue.pendingCount());
        stages.get(1).complete(new com.github.ucchyocean.lunachat.api.ExternalPublishResult(
                com.github.ucchyocean.lunachat.api.PublishStatus.ACCEPTED, java.util.UUID.randomUUID(), false, "ACCEPTED"));
        assertEquals(0, queue.pendingCount());
        queue.close();
    }

    @Test void sourceLanguageIsOptionalAndValidatedAsLanguageTag() {
        DiscordSettings settings = new DiscordSettings("token", Map.of(), Map.of(
                "discord.channels.1307767610976243722.source-language", " ja-JP "));
        assertEquals("ja-JP", settings.sourceLanguageForDiscordChannel("1307767610976243722"));
        assertEquals("", settings.sourceLanguageForDiscordChannel("1307767610976243723"));
        assertThrows(IllegalArgumentException.class,
                () -> DiscordSettings.normalizeSourceLanguage("not_a_locale"));
        assertEquals("auto", DiscordSettings.normalizeSourceLanguage(" AUTO "));
    }

    @Test void automaticSourceLanguageUsesLocalDetectorOnTextWithoutUrlsOrDiscordMentions() throws Exception {
        String raw = "Hello 世界 https://example.org/path <@123456789012345678> "
                + "<@&123456789012345678> <#123456789012345678> @everyone";
        String detectorInput = DiscordSourceLanguage.detectionInput(raw);
        assertEquals("Hello 世界", detectorInput);
        assertEquals(SourceLanguageDetector.detect(detectorInput),
                DiscordSourceLanguage.detect(detectorInput, SourceLanguageDetector.class.getClassLoader()));
        assertEquals("en", DiscordSourceLanguage.resolve("auto", raw, SourceLanguageDetector.class.getClassLoader()));
        assertEquals(raw, DiscordConnector.externalContent(raw, List.of()));
    }

    @Test void explicitSourceLanguageOverridesAutomaticDetectionAndUnknownIsSafe() throws Exception {
        ClassLoader unavailable = new ClassLoader(null) { };
        assertEquals("en-US", DiscordSourceLanguage.resolve("en-US", "日本語", unavailable));
        assertEquals("ja", DiscordSourceLanguage.resolve("auto", "こんにちは <@123456789012345678>",
                SourceLanguageDetector.class.getClassLoader()));
        assertEquals("", DiscordSourceLanguage.resolve("auto", "🙂 https://example.org",
                SourceLanguageDetector.class.getClassLoader()));
        assertEquals("", DiscordSourceLanguage.resolve("", "<@123456789012345678> @here",
                SourceLanguageDetector.class.getClassLoader()));
    }

    @Test void retryRetainsTheConfiguredSourceLanguage() throws Exception {
        var observedLanguages = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var retried = new java.util.concurrent.CountDownLatch(2);
        var executor = Executors.newSingleThreadScheduledExecutor();
        var queue = new BoundedPublishRetryQueue(1, 3, (request, sourceLanguage) -> {
            observedLanguages.add(sourceLanguage);
            retried.countDown();
            if (observedLanguages.size() == 1) {
                return CompletableFuture.completedFuture(new com.github.ucchyocean.lunachat.api.ExternalPublishResult(
                        com.github.ucchyocean.lunachat.api.PublishStatus.UNAVAILABLE, null, true, "UNAVAILABLE"));
            }
            return CompletableFuture.completedFuture(new com.github.ucchyocean.lunachat.api.ExternalPublishResult(
                    com.github.ucchyocean.lunachat.api.PublishStatus.ACCEPTED, java.util.UUID.randomUUID(), false, "ACCEPTED"));
        }, executor, Clock.systemUTC());
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "retry"),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice"),
                "hello", Instant.now(), Duration.ofMinutes(5));

        assertTrue(queue.submit(request, "ja-JP"));
        assertTrue(retried.await(3, TimeUnit.SECONDS));
        assertEquals(List.of("ja-JP", "ja-JP"), observedLanguages);
        queue.close();
    }

    @Test void legacyGatewayFallbackUsesOneArgumentPublisher() {
        AtomicInteger oldCalls = new AtomicInteger();
        MessageGateway gateway = (MessageGateway) Proxy.newProxyInstance(MessageGateway.class.getClassLoader(),
                new Class<?>[]{MessageGateway.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("publishExternal") && arguments.length == 1) {
                        oldCalls.incrementAndGet();
                        return CompletableFuture.completedFuture(com.github.ucchyocean.lunachat.api.ExternalPublishResult.rejected(
                                com.github.ucchyocean.lunachat.api.PublishStatus.FORBIDDEN, false, "test"));
                    }
                    return null;
                });
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "123"),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice"),
                "hello", Instant.now(), Duration.ofMinutes(5));

        assertNull(DiscordConnector.resolveSourceLanguagePublishMethod(LegacyGateway.class));
        assertNotNull(DiscordConnector.publishExternalWithLanguage(gateway, request, "ja-JP", null));
        assertEquals(1, oldCalls.get());
    }

    @Test void apiV12PublisherReceivesConfiguredSourceLanguage() {
        java.util.concurrent.atomic.AtomicReference<String> observedLanguage = new java.util.concurrent.atomic.AtomicReference<>();
        MessageGateway gateway = (MessageGateway) Proxy.newProxyInstance(MessageGateway.class.getClassLoader(),
                new Class<?>[]{MessageGateway.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("publishExternal") && arguments.length == 2) {
                        observedLanguage.set((String) arguments[1]);
                        return CompletableFuture.completedFuture(com.github.ucchyocean.lunachat.api.ExternalPublishResult.rejected(
                                com.github.ucchyocean.lunachat.api.PublishStatus.FORBIDDEN, false, "test"));
                    }
                    return null;
                });
        var request = new com.github.ucchyocean.lunachat.api.ExternalMessageRequest(
                new com.github.ucchyocean.lunachat.api.ChannelId("550e8400-e29b-41d4-a716-446655440000"),
                new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", "456"),
                new com.github.ucchyocean.lunachat.api.MessageAuthor.External("lunabridge:discord", "456", "Alice"),
                "こんにちは", Instant.now(), Duration.ofMinutes(5));
        var method = DiscordConnector.resolveSourceLanguagePublishMethod(MessageGateway.class);

        assertNotNull(method);
        assertNotNull(DiscordConnector.publishExternalWithLanguage(gateway, request, "ja", method));
        assertEquals("ja", observedLanguage.get());
    }

    private interface LegacyGateway {
        Object publishExternal(com.github.ucchyocean.lunachat.api.ExternalMessageRequest request);
    }

    private static LunaChatIntegrationApi api(RuntimeRole role, Set<Capability> capabilities) {
        return new LunaChatIntegrationApi() {
            @Override public ApiVersion apiVersion() { return new ApiVersion(1, 0, 0); }
            @Override public RuntimeRole runtimeRole() { return role; }
            @Override public Set<Capability> capabilities() { return capabilities; }
            @Override public ChannelQueryService channels() { return null; }
            @Override public MessageGateway messages() { return null; }
            @Override public NetworkStatusService networkStatus() { return null; }
        };
    }

    private static LunaChatIntegrationApi apiWithChannels(
            com.github.ucchyocean.lunachat.api.ChannelDescriptor... descriptors) {
        return new LunaChatIntegrationApi() {
            @Override public ApiVersion apiVersion() { return new ApiVersion(1, 0, 0); }
            @Override public RuntimeRole runtimeRole() { return RuntimeRole.NETWORK_AUTHORITY; }
            @Override public Set<Capability> capabilities() { return EnumSet.allOf(Capability.class); }
            @Override public ChannelQueryService channels() {
                return new ChannelQueryService() {
                    @Override public java.util.Optional<com.github.ucchyocean.lunachat.api.ChannelDescriptor> find(
                            com.github.ucchyocean.lunachat.api.ChannelId id) {
                        return java.util.Arrays.stream(descriptors).filter(value -> value.id().equals(id)).findFirst();
                    }
                    @Override public java.util.Optional<com.github.ucchyocean.lunachat.api.ChannelDescriptor> findByNameOrAlias(
                            String name) {
                        return java.util.Arrays.stream(descriptors)
                                .filter(value -> value.name().equals(name) || value.aliases().contains(name)).findFirst();
                    }
                    @Override public com.github.ucchyocean.lunachat.api.ChannelPage listVisibleToIntegration(
                            com.github.ucchyocean.lunachat.api.ChannelPageRequest request) { return null; }
                };
            }
            @Override public MessageGateway messages() { return null; }
            @Override public NetworkStatusService networkStatus() { return null; }
        };
    }

    private static LunaChatIntegrationApi apiWithNetworkState(
            com.github.ucchyocean.lunachat.api.NetworkState state) {
        return new LunaChatIntegrationApi() {
            @Override public ApiVersion apiVersion() { return new ApiVersion(1, 0, 0); }
            @Override public RuntimeRole runtimeRole() { return RuntimeRole.NETWORK_AUTHORITY; }
            @Override public Set<Capability> capabilities() { return EnumSet.allOf(Capability.class); }
            @Override public ChannelQueryService channels() { return null; }
            @Override public MessageGateway messages() { return null; }
            @Override public NetworkStatusService networkStatus() {
                return () -> new com.github.ucchyocean.lunachat.api.NetworkStatus(
                        state, state.name(), Instant.parse("2026-08-31T00:00:00Z"));
            }
        };
    }
}
