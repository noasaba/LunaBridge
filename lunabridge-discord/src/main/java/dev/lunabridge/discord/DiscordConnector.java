package dev.lunabridge.discord;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.ExternalMessageRequest;
import com.github.ucchyocean.lunachat.api.ExternalPublishResult;
import com.github.ucchyocean.lunachat.api.LunaChatIntegrationApi;
import com.github.ucchyocean.lunachat.api.MessageGateway;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.OriginKind;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.requests.GatewayIntent;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Locale;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Common Discord lifecycle and conversion layer shared by Paper standalone and Velocity. */
public final class DiscordConnector implements AutoCloseable {
    private static final int MAX_OUTBOUND = 256;
    private static final int MAX_PUBLISH_PENDING = 256;
    private static final int MAX_PUBLISH_ATTEMPTS = 5;
    private static final Method SOURCE_LANGUAGE_PUBLISH_METHOD =
            resolveSourceLanguagePublishMethod(MessageGateway.class);

    private final LunaChatIntegrationApi lunaChat;
    private final PlayerDirectory players;
    private volatile DiscordSettings settings;
    private final Logger logger;
    private volatile Map<String, List<String>> lunaChannelToDiscordChannels;
    private final MessageReceiptCache receipts = new MessageReceiptCache(4_096, Duration.ofHours(24), Clock.systemUTC());
    private final AtomicInteger outboundInFlight = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean legacyLanguageWarningLogged = new AtomicBoolean();
    private final AtomicBoolean detectorWarningLogged = new AtomicBoolean();
    private final Object completionMonitor = new Object();
    private final List<PendingOutbound> pendingUntilReady = new ArrayList<>();
    private final ScheduledExecutorService retryExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "lunabridge-discord-retry");
        thread.setDaemon(true);
        return thread;
    });
    private final BoundedPublishRetryQueue publishRetries;
    private final JDA jda;
    private volatile boolean ready;

    private record PendingOutbound(String channelId, String text, boolean allowConfiguredRole) { }

    private DiscordConnector(LunaChatIntegrationApi lunaChat, PlayerDirectory players, DiscordSettings settings,
                             Logger logger, JDA jda) {
        this.lunaChat = lunaChat;
        this.players = players;
        this.settings = settings;
        this.logger = logger;
        this.jda = jda;
        this.lunaChannelToDiscordChannels = reverseMappings(settings);
        this.publishRetries = new BoundedPublishRetryQueue(MAX_PUBLISH_PENDING, MAX_PUBLISH_ATTEMPTS,
                this::publishExternalWithDiagnostics, retryExecutor, Clock.systemUTC());
    }

    public static DiscordConnector start(LunaChatIntegrationApi lunaChat, PlayerDirectory players,
                                          DiscordSettings settings, Logger logger) {
        if (settings.token().isBlank() || settings.token().equals("PUT_DISCORD_BOT_TOKEN_HERE")) {
            logger.info("LunaBridge Discord gateway disabled: no token configured.");
            return disabled(lunaChat, players, settings, logger);
        }
        JDA jda = null;
        try {
            jda = JDABuilder.createDefault(settings.token())
                    .setEnableShutdownHook(false)
                    .enableIntents(GatewayIntent.GUILD_MESSAGES, GatewayIntent.MESSAGE_CONTENT)
                    .build();
            DiscordConnector result = new DiscordConnector(lunaChat, players, settings, logger, jda);
            DiscordConnector listenerTarget = result;
            jda.addEventListener(new ListenerAdapter() {
                @Override public void onReady(@NotNull ReadyEvent event) { listenerTarget.markReady(); }
                @Override public void onMessageReceived(@NotNull MessageReceivedEvent event) { listenerTarget.handleMessage(event); }
                @Override public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) { listenerTarget.handleSlash(event); }
            });
            if (jda.getStatus() == JDA.Status.CONNECTED) result.markReady();
            synchronizePlayersSlashCommand(jda, settings, logger);
            result.updateExternalTranslationDemand();
            logger.info("LunaBridge Discord gateway started as the platform-independent connector.");
            return result;
        } catch (RuntimeException failed) {
            if (jda != null) closeJda(jda, logger);
            logger.error("LunaBridge Discord gateway did not start; LunaChat remains available.", failed);
            return disabled(lunaChat, players, settings, logger);
        }
    }

    private static DiscordConnector disabled(LunaChatIntegrationApi api, PlayerDirectory players,
                                             DiscordSettings settings, Logger logger) {
        DiscordConnector connector = new DiscordConnector(api, players, settings, logger, null);
        connector.updateExternalTranslationDemand();
        return connector;
    }

    public void reconfigure(DiscordSettings updated) {
        if (!settings.token().equals(updated.token())) {
            throw new IllegalArgumentException("Discord token changes require a plugin restart");
        }
        boolean slashModeChanged = playersSlashEnabled(settings) != playersSlashEnabled(updated);
        settings = updated;
        lunaChannelToDiscordChannels = reverseMappings(updated);
        updateExternalTranslationDemand();
        if (slashModeChanged && jda != null) synchronizePlayersSlashCommand(jda, updated, logger);
    }

    private void updateExternalTranslationDemand() {
        ExternalTranslationDemandRegistration.update(lunaChat, settings, hasGateway(), logger);
    }

    public boolean hasGateway() { return jda != null && !closed.get(); }

    public boolean isReady() { return ready && !closed.get(); }

    public boolean sendSetupTest(String discordChannelId, String channelName) {
        if (!isReady()) return false;
        MessageChannel channel = jda.getChannelById(MessageChannel.class, discordChannelId);
        if (channel == null || !channel.canTalk()) return false;
        return send("✅ LunaBridge mapped this Discord channel to LunaChat "
                + DiscordText.suppressMentions(channelName) + ".", discordChannelId, false);
    }

    public void relayMinecraft(AcceptedMessage message) {
        relayMinecraft(new AcceptedMessageObserver.Delivery(message, "", Map.of()));
    }

    public void relayMinecraft(AcceptedMessageObserver.Delivery delivery) {
        AcceptedMessage message = delivery.message();
        if (closed.get() || message.origin().kind() != OriginKind.MINECRAFT) return;
        List<String> channelIds = lunaChannelToDiscordChannels.get(message.channelId().value());
        if (channelIds == null || channelIds.isEmpty() || !receipts.markIfNew(message.messageId())) return;
        String template = settings.option("discord.minecraft-chat-format",
                DiscordSettings.DEFAULT_MINECRAFT_CHAT_FORMAT);
        String text = DiscordText.suppressMentions(minecraftRelayText(message, template,
                translationForDiscord(delivery.sourceLanguage(), delivery.translations())));
        boolean accepted = false;
        for (String channelId : channelIds) accepted |= send(text, channelId, false);
        if (!accepted) receipts.forget(message.messageId());
    }

    static String minecraftRelayText(AcceptedMessage message, String template) {
        return minecraftRelayText(message, template, "");
    }

    static String minecraftRelayText(AcceptedMessage message, String template, String translation) {
        String channelName = DiscordText.stripMinecraftLegacyFormatting(message.channelName());
        String author = DiscordText.stripMinecraftLegacyFormatting(authorName(message));
        MinecraftChatParts content = splitMinecraftContent(message.content());
        String safeTranslation = translation == null ? ""
                : DiscordText.stripMinecraftLegacyFormatting(translation).trim();
        String translatedMessage = safeTranslation.isBlank() || safeTranslation.equalsIgnoreCase(content.message().trim())
                ? content.message()
                : content.message() + " (" + safeTranslation + ")";
        return format(template, Map.of(
                "channel", channelName,
                "username", author,
                "message", translatedMessage,
                "japanized", content.japanized()));
    }

    static String translationForDiscord(String sourceLanguage, Map<String, String> translations) {
        if (translations == null || translations.isEmpty() || "ja".equals(language(sourceLanguage))) return "";
        return translations.entrySet().stream()
                .filter(entry -> "ja".equals(language(entry.getKey())))
                .map(Map.Entry::getValue)
                .filter(value -> value != null && !value.isBlank())
                .map(String::trim)
                .findFirst()
                .orElse("");
    }

    private static String language(String languageTag) {
        if (languageTag == null || languageTag.isBlank()) return "";
        return Locale.forLanguageTag(languageTag.trim().replace('_', '-')).getLanguage().toLowerCase(Locale.ROOT);
    }

    private static MinecraftChatParts splitMinecraftContent(String content) {
        int marker = content.lastIndexOf(" §6(");
        if (marker >= 0 && content.endsWith(")")) {
            String message = DiscordText.stripMinecraftLegacyFormatting(content.substring(0, marker));
            String japanized = DiscordText.stripMinecraftLegacyFormatting(content.substring(marker));
            return new MinecraftChatParts(message, japanized);
        }
        return new MinecraftChatParts(DiscordText.stripMinecraftLegacyFormatting(content), "");
    }

    private record MinecraftChatParts(String message, String japanized) { }

    public boolean notification(String type, Map<String, String> placeholders) {
        if (closed.get() || !Boolean.parseBoolean(settings.option("discord.notifications.enable." + type, "true"))) return false;
        String template = settings.option("discord.notifications." + type, "");
        if (template.isBlank()) return false;
        String channelId = notificationChannelId(settings, type);
        if (!channelId.matches("[0-9]{5,32}")) return false;
        String roleId = "first-login".equals(type)
                ? settings.option("discord.notifications.first-login-role-id", "").trim() : "";
        boolean allowRole = roleId.matches("[0-9]{5,32}");
        String text = format(template, placeholders);
        if ("first-login".equals(type)) {
            String mainChannelId = settings.option("discord.notifications.channel-id", "").trim();
            if (mainChannelId.matches("[0-9]{5,32}") && !mainChannelId.equals(channelId)) {
                boolean mainAccepted = send(DiscordText.suppressMentions(text), mainChannelId, false);
                String mentionText = allowRole ? "<@&" + roleId + "> " + text : text;
                boolean mentionAccepted = send(allowRole
                                ? DiscordText.suppressMentionsExceptLeadingRole(mentionText)
                                : DiscordText.suppressMentions(mentionText),
                        channelId, allowRole);
                return mainAccepted && mentionAccepted;
            }
        }
        if (allowRole) text = "<@&" + roleId + "> " + text;
        return send(allowRole ? DiscordText.suppressMentionsExceptLeadingRole(text) : DiscordText.suppressMentions(text),
                channelId, allowRole);
    }

    static String notificationChannelId(DiscordSettings settings, String type) {
        String specific = settings.option("discord.notifications." + type + "-channel-id", "").trim();
        return specific.isEmpty() ? settings.option("discord.notifications.channel-id", "").trim() : specific;
    }

    public void finalNotification(String type, Map<String, String> placeholders) {
        notification(type, placeholders);
        awaitOutbound(Duration.ofSeconds(3));
        close();
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        updateExternalTranslationDemand();
        pendingUntilReady().forEach(ignored -> release());
        publishRetries.close();
        closeJda(jda, logger);
    }

    static void closeJda(JDA jda, Logger logger) {
        if (jda == null) return;
        try {
            jda.shutdownNow();
            if (!jda.awaitShutdown(5, TimeUnit.SECONDS)) {
                logger.warn("LunaBridge Discord gateway did not terminate within 5 seconds");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while waiting for LunaBridge Discord gateway shutdown");
        } catch (RuntimeException failure) {
            logger.warn("Could not fully shut down LunaBridge Discord gateway", failure);
        }
    }

    private void handleMessage(MessageReceivedEvent event) {
        if (closed.get() || event.getAuthor().isBot() || event.isWebhookMessage()) return;
        String lunaChannelId = mappedLunaChannelId(event);
        if (lunaChannelId == null) return;
        String messageContent = event.getMessage().getContentDisplay();
        if (settings.option("discord.commands.players.text-trigger", "!p").equals(messageContent.trim())
                && textPlayersEnabled(settings)) {
            respond(event.getChannel(), playersText());
            return;
        }
        String content = externalContent(messageContent, externalMediaUrls(event.getMessage()));
        String effectiveName = event.getMember() == null ? event.getAuthor().getName() : event.getMember().getEffectiveName();
        String displayName = externalDisplayName(settings.option("discord.external-display-name-format",
                DiscordSettings.DEFAULT_EXTERNAL_DISPLAY_NAME_FORMAT), effectiveName);
        try {
            ExternalMessageRequest request = new ExternalMessageRequest(
                    new com.github.ucchyocean.lunachat.api.ChannelId(lunaChannelId),
                    new com.github.ucchyocean.lunachat.api.ExternalMessageIdentity("lunabridge:discord", event.getMessageId()),
                    new MessageAuthor.External("lunabridge:discord", event.getAuthor().getId(), displayName),
                    content, Instant.now(), Duration.ofMinutes(5));
            String sourceLanguage = resolveDiscordSourceLanguage(messageContent,
                    mappedDiscordChannelId(settings, event.getChannel().getId(), parentChannelId(event)));
            if (!publishRetries.submit(request, sourceLanguage)) logger.warn("LunaBridge Discord publish queue is full or closing");
        } catch (IllegalArgumentException invalid) {
            logger.warn("Rejected invalid Discord bridge message: {}", invalid.getMessage());
        }
    }

    private String resolveDiscordSourceLanguage(String message, String discordChannelId) {
        String configured = settings.sourceLanguageForDiscordChannel(discordChannelId);
        try {
            return DiscordSourceLanguage.resolve(configured, message, MessageGateway.class.getClassLoader());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            if (detectorWarningLogged.compareAndSet(false, true)) {
                logger.warn("LunaChat source-language detector is unavailable; publishing without language metadata.");
            }
            return "";
        }
    }

    private CompletionStage<ExternalPublishResult> publishExternalWithDiagnostics(
            ExternalMessageRequest request, String sourceLanguage) {
        logger.info("LunaBridge external publish request: {} sourceLanguage={}",
                externalPublishRequestDiagnostic(request), sourceLanguage.isBlank() ? "unspecified" : sourceLanguage);
        CompletionStage<ExternalPublishResult> stage;
        try {
            Method languageMethod = SOURCE_LANGUAGE_PUBLISH_METHOD;
            if (languageMethod == null) {
                if (!sourceLanguage.isBlank() && legacyLanguageWarningLogged.compareAndSet(false, true)) {
                    logger.warn("LunaChat API {} does not support Discord source-language; messages will be published without translation metadata",
                            lunaChat.apiVersion());
                }
                stage = lunaChat.messages().publishExternal(request);
            } else {
                stage = publishExternalWithLanguage(lunaChat.messages(), request, sourceLanguage, languageMethod);
            }
        } catch (RuntimeException failure) {
            logger.warn("LunaBridge external publish threw before admission: {}", externalPublishRequestDiagnostic(request), failure);
            throw failure;
        }
        stage.whenComplete((result, failure) -> {
            if (failure != null) {
                logger.warn("LunaBridge external publish failed before admission result: {}",
                        externalPublishRequestDiagnostic(request), failure);
            } else if (result == null) {
                logger.warn("LunaBridge external publish returned no admission result: {}",
                        externalPublishRequestDiagnostic(request));
            } else {
                logger.info("LunaBridge external publish admission result: {}",
                        externalPublishResultDiagnostic(request, result));
            }
        });
        return stage;
    }

    static Method resolveSourceLanguagePublishMethod(Class<?> gatewayType) {
        try {
            return gatewayType.getMethod("publishExternal", ExternalMessageRequest.class, String.class);
        } catch (NoSuchMethodException unavailable) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static CompletionStage<ExternalPublishResult> publishExternalWithLanguage(
            MessageGateway gateway, ExternalMessageRequest request, String sourceLanguage, Method languageMethod) {
        if (languageMethod == null || sourceLanguage.isBlank()) return gateway.publishExternal(request);
        try {
            return (CompletionStage<ExternalPublishResult>) languageMethod.invoke(gateway, request, sourceLanguage);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("LunaChat source-language publish method is inaccessible", failure);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("LunaChat source-language publish failed", cause);
        }
    }

    static String externalPublishRequestDiagnostic(ExternalMessageRequest request) {
        return "channelId=" + request.channelId().value()
                + " identity=" + request.identity().namespace() + ":" + request.identity().value();
    }

    static String externalDisplayName(String format, String effectiveName) {
        String safeName = stripExternalDisplayName(effectiveName);
        if (safeName.isBlank()) safeName = "unknown";
        String safeFormat = stripExternalDisplayName(format);
        String displayName = safeFormat.replace("{username}", safeName).trim();
        return DiscordText.fit(displayName.isBlank() ? safeName : displayName, 256);
    }

    static String externalContent(String messageContent, List<String> imageUrls) {
        StringBuilder safeUrls = new StringBuilder();
        for (String url : imageUrls.stream().filter(value -> !value.isBlank()).distinct().toList()) {
            int separatorLength = safeUrls.isEmpty() ? 0 : 1;
            if (url.length() > DiscordText.MAX_LENGTH - safeUrls.length() - separatorLength) continue;
            if (separatorLength != 0) safeUrls.append(' ');
            safeUrls.append(url);
        }
        String urls = safeUrls.toString();
        if (urls.isEmpty()) return DiscordText.fit(messageContent);
        if (messageContent.isBlank()) return DiscordText.fit(urls);
        int messageLimit = DiscordText.MAX_LENGTH - urls.length() - 1;
        if (messageLimit < 1) return urls;
        return DiscordText.fit(messageContent, messageLimit) + " " + urls;
    }

    private static List<String> externalMediaUrls(Message message) {
        List<String> urls = new ArrayList<>();
        message.getAttachments().stream().filter(Message.Attachment::isImage)
                .map(Message.Attachment::getUrl).forEach(urls::add);
        message.getStickers().stream().map(sticker -> sticker.getIconUrl()).forEach(urls::add);
        for (MessageEmbed embed : message.getEmbeds()) {
            if (embed.getImage() != null) urls.add(embed.getImage().getUrl());
            else if (embed.getThumbnail() != null) urls.add(embed.getThumbnail().getUrl());
        }
        return List.copyOf(urls);
    }

    private String mappedLunaChannelId(MessageReceivedEvent event) {
        String parentId = event.getChannelType().isThread()
                ? parentChannelId(event.getChannel().asThreadChannel()) : null;
        return mappedLunaChannelId(settings, event.getChannel().getId(), parentId);
    }

    static String mappedLunaChannelId(DiscordSettings settings, String channelId, String parentChannelId) {
        String direct = settings.discordChannelToLunaChatChannelId().get(channelId);
        return direct != null ? direct : parentChannelId == null ? null
                : settings.discordChannelToLunaChatChannelId().get(parentChannelId);
    }

    static String mappedDiscordChannelId(DiscordSettings settings, String channelId, String parentChannelId) {
        return settings.discordChannelToLunaChatChannelId().containsKey(channelId) || parentChannelId == null
                ? channelId : parentChannelId;
    }

    private static String parentChannelId(MessageReceivedEvent event) {
        return event.getChannelType().isThread() ? parentChannelId(event.getChannel().asThreadChannel()) : null;
    }

    static String parentChannelId(ThreadChannel thread) {
        return thread.getParentChannel().getId();
    }

    private static String stripExternalDisplayName(String text) {
        StringBuilder sanitized = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (character == '\u00a7') {
                if (index + 1 < text.length()) index++;
                continue;
            }
            if (character == '\r' || character == '\n' || Character.isISOControl(character)) continue;
            sanitized.append(character);
        }
        return sanitized.toString();
    }

    static String externalPublishResultDiagnostic(ExternalMessageRequest request, ExternalPublishResult result) {
        return externalPublishRequestDiagnostic(request)
                + " admissionStatus=" + result.status()
                + " logicalMessageId=" + (result.messageId() == null ? "none" : result.messageId())
                + " retryable=" + result.retryable()
                + " diagnostic=" + result.diagnosticCode()
                + " clientDeliveryConfirmed=false";
    }

    private void handleSlash(SlashCommandInteractionEvent event) {
        if (!"players".equals(event.getName())) return;
        if (!playersSlashEnabled(settings)) {
            respondSlash(event, "The LunaBridge /players command is disabled.");
            return;
        }
        String parentId = event.getChannelType().isThread()
                ? parentChannelId(event.getChannel().asThreadChannel()) : null;
        if (mappedLunaChannelId(settings, event.getChannel().getId(), parentId) == null) {
            respondSlash(event, "LunaBridge commands are not enabled in this channel.");
            return;
        }
        respondSlash(event, playersText());
    }

    private void respondSlash(SlashCommandInteractionEvent event, String text) {
        if (!reserve()) return;
        try {
            event.reply(DiscordText.fit(DiscordText.suppressMentions(text))).setEphemeral(true)
                    .setAllowedMentions(Collections.emptySet())
                    .queue(ignored -> release(), failed -> { release(); logger.warn("LunaBridge Discord slash response failed"); });
        } catch (RuntimeException unavailable) { release(); logger.warn("LunaBridge Discord slash response unavailable"); }
    }

    private void respond(MessageChannel channel, String text) {
        if (!reserve()) return;
        try {
            channel.sendMessage(DiscordText.fit(DiscordText.suppressMentions(text))).setAllowedMentions(Collections.emptySet())
                    .mentionRepliedUser(false).queue(ignored -> release(), failed -> { release(); logger.warn("LunaBridge Discord response failed"); });
        } catch (RuntimeException unavailable) { release(); logger.warn("LunaBridge Discord response unavailable"); }
    }

    private boolean send(String text, String channelId, boolean allowConfiguredRole) {
        if (jda == null || !reserve()) return false;
        String safe = DiscordText.fit(text);
        synchronized (pendingUntilReady) {
            if (closed.get()) { release(); return false; }
            if (!ready) {
                pendingUntilReady.add(new PendingOutbound(channelId, safe, allowConfiguredRole));
                return true;
            }
        }
        dispatch(channelId, safe, allowConfiguredRole);
        return true;
    }

    private void markReady() {
        List<PendingOutbound> pending;
        synchronized (pendingUntilReady) {
            if (ready || closed.get()) return;
            ready = true;
            pending = new ArrayList<>(pendingUntilReady);
            pendingUntilReady.clear();
        }
        logger.info("LunaBridge Discord gateway ready; flushing {} queued delivery attempt(s).", pending.size());
        pending.forEach(outbound -> dispatch(outbound.channelId(), outbound.text(), outbound.allowConfiguredRole()));
    }

    private List<PendingOutbound> pendingUntilReady() {
        synchronized (pendingUntilReady) {
            List<PendingOutbound> pending = new ArrayList<>(pendingUntilReady);
            pendingUntilReady.clear();
            return pending;
        }
    }

    private void dispatch(String channelId, String text, boolean allowConfiguredRole) {
        if (closed.get() || jda == null) { release(); return; }
        MessageChannel channel = jda.getChannelById(MessageChannel.class, channelId);
        if (channel == null) { release(); logger.warn("LunaBridge Discord channel {} is unavailable", channelId); return; }
        try {
            channel.sendMessage(text).mentionRepliedUser(false)
                    .setAllowedMentions(allowConfiguredRole ? Set.of(Message.MentionType.ROLE) : Collections.emptySet())
                    .queue(ignored -> release(), failed -> { release(); logger.warn("LunaBridge Discord delivery failed"); });
        } catch (RuntimeException unavailable) { release(); logger.warn("LunaBridge Discord delivery unavailable"); }
    }

    private boolean reserve() {
        if (jda == null || closed.get()) return false;
        int reserved = outboundInFlight.incrementAndGet();
        if (reserved > MAX_OUTBOUND || closed.get()) { release(); return false; }
        return true;
    }

    private void release() {
        outboundInFlight.decrementAndGet();
        synchronized (completionMonitor) { completionMonitor.notifyAll(); }
    }

    private void awaitOutbound(Duration maximum) {
        long deadline = System.nanoTime() + maximum.toNanos();
        synchronized (completionMonitor) {
            while (outboundInFlight.get() > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try { completionMonitor.wait(Math.max(1, Math.min(Duration.ofNanos(remaining).toMillis(), 250))); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    private String playersText() {
        return playersText(players);
    }

    static String playersText(PlayerDirectory players) {
        List<PlayerDirectory.PlayerGroup> groups = players.onlinePlayersByServer().stream()
                .filter(group -> !group.playerNames().isEmpty())
                .sorted(java.util.Comparator.comparing(PlayerDirectory.PlayerGroup::serverName))
                .toList();
        if (groups.isEmpty()) return "現在ログイン中のプレイヤーはいません";
        String body = groups.stream()
                .map(group -> group.serverName() + " (" + group.playerNames().size() + "): "
                        + String.join(" ", group.playerNames().stream().sorted().toList()))
                .collect(java.util.stream.Collectors.joining("\n"));
        String prefix = "ログイン中のプレイヤー\n```\n";
        String suffix = "\n```";
        return prefix + DiscordText.fit(body, DiscordText.MAX_LENGTH - prefix.length() - suffix.length()) + suffix;
    }

    public static boolean textPlayersEnabled(DiscordSettings settings) {
        String mode = settings.option("discord.commands.players.mode", "both").trim().toLowerCase(Locale.ROOT);
        return Boolean.parseBoolean(settings.option("discord.text-commands.enabled", "true"))
                && ("text".equals(mode) || "both".equals(mode));
    }

    public static boolean playersSlashEnabled(DiscordSettings settings) {
        String mode = settings.option("discord.commands.players.mode", "both").trim().toLowerCase(Locale.ROOT);
        return "slash".equals(mode) || "both".equals(mode);
    }

    public static boolean isAllowedCommandChannel(DiscordSettings settings, String channelId) {
        return settings.discordChannelToLunaChatChannelId().containsKey(channelId);
    }

    static String format(String template, Map<String, String> placeholders) {
        StringBuilder result = new StringBuilder(template.length());
        for (int index = 0; index < template.length();) {
            boolean doubled = template.startsWith("{{", index);
            if (doubled || template.charAt(index) == '{') {
                int keyStart = index + (doubled ? 2 : 1);
                String closing = doubled ? "}}" : "}";
                int keyEnd = template.indexOf(closing, keyStart);
                if (keyEnd >= 0) {
                    String replacement = placeholders.get(template.substring(keyStart, keyEnd));
                    if (replacement != null) {
                        result.append(replacement);
                        index = keyEnd + closing.length();
                        continue;
                    }
                }
            }
            result.append(template.charAt(index++));
        }
        return result.toString();
    }

    private static String authorName(AcceptedMessage message) {
        MessageAuthor author = message.author();
        if (author instanceof MessageAuthor.Player player) return player.displayName();
        if (author instanceof MessageAuthor.External external) return external.displayName();
        if (author instanceof MessageAuthor.System system) return system.name();
        return "Unknown";
    }

    static Map<String, List<String>> reverseMappings(DiscordSettings settings) {
        Map<String, List<String>> reverse = new LinkedHashMap<>();
        settings.discordChannelToLunaChatChannelId().forEach((discord, luna) ->
                reverse.computeIfAbsent(luna, ignored -> new ArrayList<>()).add(discord));
        reverse.replaceAll((ignored, discordChannels) -> List.copyOf(discordChannels));
        return Map.copyOf(reverse);
    }

    private static void synchronizePlayersSlashCommand(JDA jda, DiscordSettings settings, Logger logger) {
        if (playersSlashEnabled(settings)) {
            jda.upsertCommand(Commands.slash("players", "Show online Minecraft players"))
                    .queue(ignored -> { }, error -> logger.warn("Could not register LunaBridge /players command"));
            return;
        }
        jda.retrieveCommands().queue(commands -> commands.stream()
                        .filter(command -> "players".equals(command.getName()))
                        .forEach(command -> jda.deleteCommandById(command.getId()).queue(
                                ignored -> { }, error -> logger.warn("Could not remove stale LunaBridge /players command"))),
                error -> logger.warn("Could not inspect Discord commands for stale LunaBridge /players command"));
    }
}
