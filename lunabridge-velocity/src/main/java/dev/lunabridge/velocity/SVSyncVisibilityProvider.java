package dev.lunabridge.velocity;

import com.velocitypowered.api.proxy.ProxyServer;
import org.slf4j.Logger;

import java.lang.reflect.InvocationTargetException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Optional facade that keeps SVSync types out of the Velocity plugin's class-loading path. */
final class SVSyncVisibilityProvider implements AutoCloseable {
    private final Access access;

    SVSyncVisibilityProvider(Access access) { this.access = access; }

    static Optional<SVSyncVisibilityProvider> find(ProxyServer proxy, Logger logger,
                                                   Consumer<Change> listener) {
        try {
            var container = proxy.getPluginManager().getPlugin("svsync");
            if (container.isEmpty()) return Optional.empty();
            Optional<?> instance = container.orElseThrow().getInstance();
            if (instance.isEmpty()) {
                logger.warn("SVSync is installed but has no plugin instance; public presence is fail-closed.");
                return Optional.of(unavailable());
            }

            Class<?> accessType = Class.forName("dev.lunabridge.velocity.SVSyncApiAccess", true,
                    SVSyncVisibilityProvider.class.getClassLoader());
            Object value = accessType.getMethod("create", Object.class, Logger.class, Consumer.class)
                    .invoke(null, instance.get(), logger, listener);
            if (!(value instanceof Access access)) {
                logger.warn("SVSync is installed but does not expose the expected API; public presence is fail-closed.");
                return Optional.of(unavailable());
            }
            return Optional.of(new SVSyncVisibilityProvider(access));
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException failure) {
            logger.warn("SVSync API is unavailable; public presence is fail-closed.", failure);
            return Optional.of(unavailable());
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof LinkageError linkage) {
                logger.warn("SVSync API is unavailable; public presence is fail-closed.", linkage);
            } else if (cause instanceof RuntimeException runtime) {
                logger.warn("SVSync API is unavailable; public presence is fail-closed.", runtime);
            } else {
                logger.warn("SVSync API is unavailable; public presence is fail-closed.", cause);
            }
            return Optional.of(unavailable());
        } catch (LinkageError | RuntimeException failure) {
            logger.warn("SVSync API is unavailable; public presence is fail-closed.", failure);
            return Optional.of(unavailable());
        }
    }

    static SVSyncVisibilityProvider unavailable() {
        return new SVSyncVisibilityProvider(new Access() {
            @Override public Visibility visibility(UUID playerId) { return Visibility.UNKNOWN; }
            @Override public boolean isOperational() { return false; }
            @Override public void close() { }
        });
    }

    Visibility visibility(UUID playerId) { return access.visibility(playerId); }

    boolean isOperational() { return access.isOperational(); }

    @Override public void close() { access.close(); }

    interface Access extends AutoCloseable {
        Visibility visibility(UUID playerId);
        boolean isOperational();
        @Override void close();
    }

    record Change(UUID playerId, Visibility previousVisibility, Visibility visibility,
                  boolean connected, String serverName) { }

    enum Visibility { PUBLIC, HIDDEN, UNKNOWN }
}
