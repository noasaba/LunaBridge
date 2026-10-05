package dev.lunabridge.velocity;

import com.github.ucchyocean.lunachat.api.LunaChatApiProvider;
import com.github.ucchyocean.lunachat.api.LunaChatIntegrationApi;
import com.github.ucchyocean.lunachat.api.RuntimeRole;
import com.github.ucchyocean.lunachat.api.Subscription;
import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPreShutdownEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.event.proxy.ListenerBoundEvent;
import com.velocitypowered.api.event.proxy.ListenerCloseEvent;
import com.velocitypowered.api.network.ListenerType;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import dev.lunabridge.discord.AuthorityValidation;
import dev.lunabridge.discord.AcceptedMessageObserver;
import dev.lunabridge.discord.BridgeAdministration;
import dev.lunabridge.discord.DiscordConnector;
import dev.lunabridge.discord.PlayerDirectory;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.ArrayList;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.List;

/** Velocity platform adapter; LunaChat owns all Minecraft network authority and transport. */
@Plugin(id = "lunabridge-velocity", name = "LunaBridge Velocity", version = LunaBridgeBuildVersion.VERSION,
        authors = {"LunaBridge"}, dependencies = {
        @Dependency(id = "lunachat", optional = false), @Dependency(id = "svsync", optional = true)})
public final class LunaBridgeVelocityPlugin {
    static final String ADMIN_PERMISSION = "lunabridge.admin";
    static final String NOTIFICATION_PERMISSION = "lunabridge.notifications.toggle";
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private final Set<UUID> connected = ConcurrentHashMap.newKeySet();
    private final Map<UUID, PlayerLocation> playerLocations = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> lastKnownPublic = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, String>> pendingInitialJoins = new ConcurrentHashMap<>();
    private final Map<UUID, Map<String, String>> pendingSwitches = new ConcurrentHashMap<>();
    private DiscordConnector discord;
    private Subscription subscription;
    private SeenPlayerStore seenPlayers;
    private volatile NotificationPreferenceStore notificationPreferences;
    private VelocitySettings settings;
    private LunaChatIntegrationApi api;
    private SVSyncVisibilityProvider svsync;
    private boolean bridgeStarted;
    private boolean shuttingDown;

    private record PlayerLocation(String playerName, String serverName) { }

    @Inject public LunaBridgeVelocityPlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe public void initialize(ProxyInitializeEvent event) {
        try {
            settings = VelocitySettings.load(dataDirectory);
            Object instance = proxy.getPluginManager().getPlugin("lunachat")
                    .flatMap(container -> container.getInstance()).orElse(null);
            if (!(instance instanceof LunaChatApiProvider provider)) {
                throw new IllegalStateException("LunaChat-Velocity provider is unavailable");
            }
            api = provider.current().orElseThrow(
                    () -> new IllegalStateException("LunaChat Integration API v1 is not currently available"));
            AuthorityValidation.require(api, RuntimeRole.NETWORK_AUTHORITY);
            svsync = SVSyncVisibilityProvider.find(proxy, logger, this::visibilityChanged).orElse(null);
            if (svsync != null) logger.info("SVSync public presence filtering enabled.");
            seenPlayers = new SeenPlayerStore(dataDirectory);
            notificationPreferences = new NotificationPreferenceStore(dataDirectory);
            proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("lunabridge")
                    .plugin(this).build(), new AdministrationCommand());
            logger.info("LunaBridge initialized; Discord gateway will start after the Minecraft listener binds.");
        } catch (IOException | RuntimeException failure) {
            cleanup();
            logger.error("LunaBridge did not start; LunaChat remains untouched.", failure);
        }
    }

    @Subscribe public void listenerBound(ListenerBoundEvent event) {
        if (ownsDiscordLifecycle(event.getListenerType())) startBridge();
    }

    @Subscribe public void listenerClosed(ListenerCloseEvent event) {
        if (!ownsDiscordLifecycle(event.getListenerType())) return;
        synchronized (this) {
            closeBridge();
            bridgeStarted = false;
            connected.clear();
            playerLocations.clear();
            lastKnownPublic.clear();
        }
        logger.info("LunaBridge stopped because the Minecraft listener closed.");
    }

    private synchronized void startBridge() {
        if (bridgeStarted || shuttingDown || settings == null || api == null) return;
        DiscordConnector startedDiscord = null;
        Subscription startedSubscription = null;
        try {
            captureConnectedPlayers();
            PlayerDirectory players = new PlayerDirectory() {
                @Override public List<String> onlinePlayerNames() { return publicPlayerNames(); }
                @Override public List<PlayerGroup> onlinePlayersByServer() { return publicPlayersByServer(); }
            };
            startedDiscord = DiscordConnector.start(api, players,
                    BridgeAdministration.routableSettings(api, settings.discord), logger);
            DiscordConnector relayTarget = startedDiscord;
            startedSubscription = AcceptedMessageObserver.subscribe(api.messages(), relayTarget::relayMinecraft);
            discord = startedDiscord;
            subscription = startedSubscription;
            bridgeStarted = true;
            startedDiscord.notification("startup", Map.of("online", Integer.toString(publicPlayerCount()), "max", "?"));
            logger.info("LunaBridge enabled after the Minecraft listener bound successfully.");
        } catch (RuntimeException failure) {
            if (startedSubscription != null) try { startedSubscription.close(); }
            catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            if (startedDiscord != null) try { startedDiscord.close(); }
            catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            logger.error("LunaBridge Discord startup failed after listener bind; all acquired resources were closed.", failure);
        }
    }

    @Subscribe public void connected(ServerConnectedEvent event) {
        if (settings == null || discord == null) return;
        String to = event.getServer().getServerInfo().getName();
        playerLocations.put(event.getPlayer().getUniqueId(), new PlayerLocation(event.getPlayer().getUsername(), to));
        Map<String, String> values = values(event.getPlayer().getUsername(), event.getPlayer().getUniqueId(), "", to);
        if (event.getPreviousServer().isEmpty()) {
            lastKnownPublic.remove(event.getPlayer().getUniqueId());
            connected.add(event.getPlayer().getUniqueId());
            pendingInitialJoins.put(event.getPlayer().getUniqueId(), values);
            notifyJoinAfterSVSyncState(event.getPlayer().getUniqueId(), values, 0);
        } else {
            String from = event.getPreviousServer().orElseThrow().getServerInfo().getName();
            if (!from.equals(to)) {
                UUID playerId = event.getPlayer().getUniqueId();
                pendingSwitches.put(playerId, values(event.getPlayer().getUsername(), playerId, from, to));
                notifySwitchAfterSVSyncState(playerId, 0);
            }
        }
    }

    @Subscribe public void disconnected(DisconnectEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        boolean publiclyVisible = isPublicAtDisconnect(playerId);
        boolean wasTracked = connected.remove(playerId);
        playerLocations.remove(playerId);
        pendingInitialJoins.remove(playerId);
        pendingSwitches.remove(playerId);
        lastKnownPublic.remove(playerId);
        DiscordConnector connector = discord;
        if (connector != null && wasTracked && publiclyVisible && notificationsEnabled(playerId)) {
            connector.notification("quit", values(event.getPlayer().getUsername(), playerId, "", ""));
        }
    }

    @Subscribe public void preShutdown(ProxyPreShutdownEvent event) {
        shuttingDown = true;
        if (discord != null) discord.finalNotification("shutdown", Map.of("online", Integer.toString(publicPlayerCount()), "max", "?"));
        cleanup();
    }

    @Subscribe public void shutdown(ProxyShutdownEvent event) { cleanup(); }

    private synchronized void cleanup() {
        proxy.getCommandManager().unregister("lunabridge");
        closeBridge();
        bridgeStarted = false;
        seenPlayers = null;
        notificationPreferences = null;
        settings = null;
        api = null;
        if (svsync != null) try { svsync.close(); }
        catch (RuntimeException failure) { logger.warn("Could not close SVSync visibility subscription", failure); }
        svsync = null;
        connected.clear();
        playerLocations.clear();
        lastKnownPublic.clear();
        pendingInitialJoins.clear();
        pendingSwitches.clear();
    }

    private void closeBridge() {
        if (subscription != null) try { subscription.close(); } catch (RuntimeException failure) { logger.warn("Could not close LunaChat subscription", failure); }
        subscription = null;
        if (discord != null) try { discord.close(); } catch (RuntimeException failure) { logger.warn("Could not close Discord connector", failure); }
        discord = null;
    }

    private static Map<String, String> values(String player, UUID uuid, String from, String server) {
        return Map.of("player", player, "uuid", uuid.toString(), "from", from, "server", server);
    }

    private void visibilityChanged(SVSyncVisibilityProvider.Change change) {
        if (change.visibility() == SVSyncVisibilityProvider.Visibility.HIDDEN) {
            lastKnownPublic.put(change.playerId(), false);
            pendingInitialJoins.remove(change.playerId());
            pendingSwitches.remove(change.playerId());
            return;
        }
        if (change.visibility() == SVSyncVisibilityProvider.Visibility.PUBLIC) {
            lastKnownPublic.put(change.playerId(), true);
        }
        if (shouldCompletePendingPresence(change)) {
            proxy.getScheduler().buildTask(this, () -> deliverInitialJoin(change.playerId())).schedule();
            proxy.getScheduler().buildTask(this, () -> deliverSwitch(change.playerId())).schedule();
        }
        if (!shouldNotifyReappear(change)) return;
        pendingInitialJoins.remove(change.playerId());
        proxy.getScheduler().buildTask(this, () -> {
            DiscordConnector connector = discord;
            PlayerLocation location = playerLocations.get(change.playerId());
            if (connector == null || location == null || !connected.contains(change.playerId())
                    || !notificationsEnabled(change.playerId())) return;
            connector.notification("login", values(location.playerName(), change.playerId(), "",
                    change.serverName().isBlank() ? location.serverName() : change.serverName()));
        }).schedule();
    }

    static boolean shouldNotifyReappear(SVSyncVisibilityProvider.Change change) {
        return change.connected()
                && change.previousVisibility() == SVSyncVisibilityProvider.Visibility.HIDDEN
                && change.visibility() == SVSyncVisibilityProvider.Visibility.PUBLIC;
    }

    static boolean shouldCompletePendingPresence(SVSyncVisibilityProvider.Change change) {
        return change.connected()
                && change.previousVisibility() == SVSyncVisibilityProvider.Visibility.UNKNOWN
                && change.visibility() == SVSyncVisibilityProvider.Visibility.PUBLIC;
    }

    private void notifyJoinAfterSVSyncState(UUID playerId, Map<String, String> values, int attempt) {
        proxy.getScheduler().buildTask(this, () -> {
            if (discord == null || !connected.contains(playerId) || !pendingInitialJoins.containsKey(playerId)) return;
            if (svsync != null && svsync.visibility(playerId) == SVSyncVisibilityProvider.Visibility.UNKNOWN) {
                if (attempt < 4) {
                    notifyJoinAfterSVSyncState(playerId, values, attempt + 1);
                    return;
                }
            }
            deliverInitialJoin(playerId);
        }).delay(400, TimeUnit.MILLISECONDS).schedule();
    }

    private void notifySwitchAfterSVSyncState(UUID playerId, int attempt) {
        proxy.getScheduler().buildTask(this, () -> {
            if (discord == null || !pendingSwitches.containsKey(playerId)) return;
            if (svsync != null && svsync.visibility(playerId) == SVSyncVisibilityProvider.Visibility.UNKNOWN) {
                if (attempt < 4) {
                    notifySwitchAfterSVSyncState(playerId, attempt + 1);
                    return;
                }
            }
            deliverSwitch(playerId);
        }).delay(400, TimeUnit.MILLISECONDS).schedule();
    }

    private void deliverSwitch(UUID playerId) {
        DiscordConnector connector = discord;
        Map<String, String> values = pendingSwitches.get(playerId);
        PlayerLocation location = playerLocations.get(playerId);
        if (connector == null || values == null || location == null
                || !location.serverName().equals(values.get("server")) || !isPublic(playerId)) return;
        if (pendingSwitches.remove(playerId, values) && notificationsEnabled(playerId))
            connector.notification("server-switch", values);
    }

    private void deliverInitialJoin(UUID playerId) {
        DiscordConnector connector = discord;
        if (connector == null || !connected.contains(playerId) || !isPublic(playerId)) return;
        Map<String, String> values = pendingInitialJoins.remove(playerId);
        if (values == null) return;
        if (!notificationsEnabled(playerId)) {
            try {
                if (seenPlayers != null) seenPlayers.markFirst(playerId);
            } catch (IOException failure) {
                logger.error("Could not persist first-login state", failure);
            }
            return;
        }
        connector.notification("login", values);
        try {
            if (seenPlayers != null && !seenPlayers.isSeen(playerId)
                    && connector.notification("first-login", values)) {
                seenPlayers.markFirst(playerId);
            }
        } catch (IOException failure) {
            logger.error("Could not persist first-login state", failure);
        }
    }

    private boolean isPublic(UUID playerId) {
        if (svsync == null) return true;
        SVSyncVisibilityProvider.Visibility visibility = svsync.visibility(playerId);
        if (visibility == SVSyncVisibilityProvider.Visibility.UNKNOWN) {
            boolean fallback = isPublicState(svsync.isOperational(), visibility, null);
            return lastKnownPublic.computeIfAbsent(playerId, ignored -> fallback);
        }
        boolean publiclyVisible = isPublicState(svsync.isOperational(), visibility, lastKnownPublic.get(playerId));
        lastKnownPublic.put(playerId, publiclyVisible);
        return publiclyVisible;
    }

    private boolean isListedAsPublic(UUID playerId) {
        if (svsync == null) return true;
        return shouldListPlayer(true, svsync.isOperational(), svsync.visibility(playerId),
                lastKnownPublic.get(playerId));
    }

    static boolean shouldListPlayer(boolean svsyncInstalled, boolean apiOperational,
                                    SVSyncVisibilityProvider.Visibility visibility, Boolean lastKnownPublic) {
        return !svsyncInstalled || isPublicState(apiOperational, visibility, lastKnownPublic);
    }

    static boolean isPublicState(boolean operational, SVSyncVisibilityProvider.Visibility visibility,
                                 Boolean lastKnown) {
        if (!operational) return false;
        if (visibility == SVSyncVisibilityProvider.Visibility.PUBLIC) return true;
        if (visibility == SVSyncVisibilityProvider.Visibility.HIDDEN) return false;
        return lastKnown == null || lastKnown;
    }

    private boolean notificationsEnabled(UUID playerId) {
        NotificationPreferenceStore preferences = notificationPreferences;
        return preferences == null || preferences.isEnabled(playerId);
    }

    private boolean isPublicAtDisconnect(UUID playerId) {
        if (svsync == null) return true;
        SVSyncVisibilityProvider.Visibility visibility = svsync.visibility(playerId);
        return isPublicAtDisconnect(visibility, lastKnownPublic.get(playerId));
    }

    static boolean isPublicAtDisconnect(SVSyncVisibilityProvider.Visibility visibility, Boolean lastKnown) {
        if (visibility == SVSyncVisibilityProvider.Visibility.PUBLIC) return true;
        if (visibility == SVSyncVisibilityProvider.Visibility.HIDDEN) return false;
        return Boolean.TRUE.equals(lastKnown);
    }

    private List<String> publicPlayerNames() {
        return playerLocations.entrySet().stream()
                .filter(entry -> isListedAsPublic(entry.getKey()))
                .map(entry -> entry.getValue().playerName()).toList();
    }

    private int publicPlayerCount() {
        return publicPlayerNames().size();
    }

    private List<PlayerDirectory.PlayerGroup> publicPlayersByServer() {
        Map<String, List<String>> grouped = new TreeMap<>();
        playerLocations.forEach((playerId, location) -> {
            if (isListedAsPublic(playerId)) {
                grouped.computeIfAbsent(location.serverName(), ignored -> new ArrayList<>()).add(location.playerName());
            }
        });
        return grouped.entrySet().stream()
                .map(entry -> new PlayerDirectory.PlayerGroup(entry.getKey(), entry.getValue())).toList();
    }

    private void captureConnectedPlayers() {
        proxy.getAllPlayers().forEach(player -> player.getCurrentServer().ifPresent(server -> {
            UUID playerId = player.getUniqueId();
            playerLocations.put(playerId, new PlayerLocation(player.getUsername(), server.getServerInfo().getName()));
            connected.add(playerId);
            isPublic(playerId);
        }));
    }

    private String presenceDiagnostic() {
        int published = 0;
        int hidden = 0;
        int unknown = 0;
        for (UUID playerId : playerLocations.keySet()) {
            SVSyncVisibilityProvider.Visibility state = svsync == null
                    ? SVSyncVisibilityProvider.Visibility.PUBLIC : svsync.visibility(playerId);
            if (state == SVSyncVisibilityProvider.Visibility.HIDDEN) hidden++;
            else if (state == SVSyncVisibilityProvider.Visibility.UNKNOWN) unknown++;
            if (isListedAsPublic(playerId)) published++;
        }
        String svsyncState = svsync == null ? "not installed"
                : svsync.isOperational() ? "connected" : "API unavailable (fail-closed)";
        return "Presence: proxy-online=" + proxy.getAllPlayers().size() + ", tracked=" + playerLocations.size()
                + ", published=" + published + ", hidden=" + hidden + ", state-pending=" + unknown
                + ", pending-login=" + pendingInitialJoins.size()
                + ", pending-switch=" + pendingSwitches.size() + ", SVSync=" + svsyncState;
    }

    private final class AdministrationCommand implements SimpleCommand {
        @Override public void execute(Invocation invocation) {
            CommandSource source = invocation.source();
            String[] arguments = invocation.arguments();
            if (arguments.length > 0 && "notifications".equalsIgnoreCase(arguments[0])) {
                if (!(source instanceof Player player) || !source.hasPermission(NOTIFICATION_PERMISSION)) {
                    source.sendPlainMessage("You do not have permission to change notification settings.");
                    return;
                }
                NotificationPreferenceStore preferences = notificationPreferences;
                if (preferences == null) {
                    source.sendPlainMessage("LunaBridge notification settings are unavailable.");
                    return;
                }
                if (arguments.length == 1 || (arguments.length == 2 && "status".equalsIgnoreCase(arguments[1]))) {
                    source.sendPlainMessage("Discord presence notifications: "
                            + (preferences.isEnabled(player.getUniqueId()) ? "ON" : "OFF"));
                    return;
                }
                if (arguments.length == 2 && ("on".equalsIgnoreCase(arguments[1]) || "off".equalsIgnoreCase(arguments[1]))) {
                    boolean enabled = "on".equalsIgnoreCase(arguments[1]);
                    try {
                        preferences.setEnabled(player.getUniqueId(), enabled);
                        source.sendPlainMessage("Discord presence notifications: " + (enabled ? "ON" : "OFF"));
                    } catch (IOException failure) {
                        logger.error("Could not persist Discord notification preference", failure);
                        source.sendPlainMessage("Could not save notification settings; the previous setting remains active.");
                    }
                    return;
                }
                source.sendPlainMessage("Usage: /lunabridge notifications <on|off|status>");
                return;
            }
            boolean console = source instanceof ConsoleCommandSource;
            if (!isAdministrationAuthorized(console, !console && source.hasPermission(ADMIN_PERMISSION))) {
                source.sendPlainMessage("You do not have permission to administer LunaBridge.");
                return;
            }
            if (arguments.length == 1 && "doctor".equalsIgnoreCase(arguments[0])) {
                BridgeAdministration.doctor(api, settings.discord, discord != null && discord.hasGateway(),
                        discord != null && discord.isReady()).forEach(invocation.source()::sendPlainMessage);
                invocation.source().sendPlainMessage(presenceDiagnostic());
                return;
            }
            if (arguments.length == 3 && "setup".equalsIgnoreCase(arguments[0])) {
                try {
                    var channel = BridgeAdministration.resolveSetup(api, arguments[1], arguments[2]);
                    VelocitySettings.saveMapping(dataDirectory, arguments[1], channel.id().value());
                    VelocitySettings updated = VelocitySettings.load(dataDirectory);
                    settings = updated;
                    invocation.source().sendPlainMessage("OK mapped Discord " + arguments[1] + " -> "
                            + channel.name() + " (" + channel.id().value() + ")");
                    if (discord == null) invocation.source().sendPlainMessage("WAIT mapping saved; restart the proxy to recover the bridge");
                    else {
                        discord.reconfigure(BridgeAdministration.routableSettings(api, updated.discord));
                        invocation.source().sendPlainMessage(discord.sendSetupTest(arguments[1], channel.name())
                                ? "OK Discord setup test queued" : "FAIL Discord gateway unavailable; mapping was saved");
                    }
                } catch (IOException | RuntimeException failure) {
                    invocation.source().sendPlainMessage("FAIL " + failure.getMessage());
                }
                return;
            }
            if (arguments.length == 2 && "unmap".equalsIgnoreCase(arguments[0])) {
                try {
                    VelocitySettings.removeMapping(dataDirectory, arguments[1]);
                    VelocitySettings updated = VelocitySettings.load(dataDirectory);
                    settings = updated;
                    if (discord != null) discord.reconfigure(BridgeAdministration.routableSettings(api, updated.discord));
                    source.sendPlainMessage("OK removed Discord channel mapping " + arguments[1]);
                } catch (IOException | RuntimeException failure) {
                    source.sendPlainMessage("FAIL " + failure.getMessage());
                }
                return;
            }
            invocation.source().sendPlainMessage("Usage: lunabridge doctor | lunabridge setup <discord-channel-id> <lunachat-name-or-alias> | lunabridge unmap <discord-channel-id>");
        }

        @Override public List<String> suggest(Invocation invocation) {
            CommandSource source = invocation.source();
            boolean admin = isAdministrationAuthorized(source instanceof ConsoleCommandSource,
                    source.hasPermission(ADMIN_PERMISSION));
            boolean notifications = source instanceof Player && source.hasPermission(NOTIFICATION_PERMISSION);
            if (invocation.arguments().length <= 1) {
                if (admin && notifications) return List.of("doctor", "setup", "unmap", "notifications");
                if (admin) return List.of("doctor", "setup", "unmap");
                if (notifications) return List.of("notifications");
            }
            if (notifications && invocation.arguments().length == 2
                    && "notifications".equalsIgnoreCase(invocation.arguments()[0])) return List.of("on", "off", "status");
            return List.of();
        }
    }

    static boolean isAdministrationAuthorized(boolean console, boolean permissionGranted) {
        return console || permissionGranted;
    }

    static boolean ownsDiscordLifecycle(ListenerType listenerType) {
        return listenerType == ListenerType.MINECRAFT;
    }

    static List<String> loginNotificationTypes(boolean firstLogin) {
        return firstLogin ? List.of("login", "first-login") : List.of("login");
    }
}
