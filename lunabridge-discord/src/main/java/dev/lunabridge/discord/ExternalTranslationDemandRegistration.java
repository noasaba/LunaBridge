package dev.lunabridge.discord;

import org.slf4j.Logger;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Optional reflective API bridge so newer LunaBridge still runs on older LunaChat. */
final class ExternalTranslationDemandRegistration {
    private static final String INTEGRATION_ID = "lunabridge.discord";
    private static final String UPDATE_METHOD = "updateExternalTranslationDemand";

    private ExternalTranslationDemandRegistration() { }

    static void update(Object api, DiscordSettings settings, boolean gatewayActive, Logger logger) {
        if (api == null) return;
        Map<String, Set<String>> demand = demandFor(settings, gatewayActive);
        Method method;
        try {
            method = api.getClass().getMethod(UPDATE_METHOD, String.class, Map.class);
        } catch (NoSuchMethodException olderLunaChat) {
            // API versions before external-demand signaling continue relaying original text.
            return;
        }
        try {
            method.invoke(api, INTEGRATION_ID, demand);
        } catch (IllegalAccessException | InvocationTargetException | RuntimeException failure) {
            logger.warn("Could not update LunaChat external translation demand; attempting to clear the previous demand snapshot.", failure);
            clearDemandAfterFailure(api, method, logger);
        }
    }

    private static void clearDemandAfterFailure(Object api, Method method, Logger logger) {
        try {
            method.invoke(api, INTEGRATION_ID, Map.of());
        } catch (IllegalAccessException | InvocationTargetException | RuntimeException cleanupFailure) {
            logger.warn("Could not clear LunaChat external translation demand after an update failure; stale demand may remain until the integration reconnects.", cleanupFailure);
        }
    }

    static Map<String, Set<String>> demandFor(DiscordSettings settings, boolean gatewayActive) {
        if (!gatewayActive || settings.discordChannelToLunaChatChannelId().isEmpty()) return Map.of();
        Map<String, Set<String>> demand = new LinkedHashMap<>();
        settings.discordChannelToLunaChatChannelId().values().forEach(channelId ->
                demand.put(channelId, Set.of("ja")));
        return Map.copyOf(demand);
    }
}
