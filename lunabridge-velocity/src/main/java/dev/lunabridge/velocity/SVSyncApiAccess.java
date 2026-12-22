package dev.lunabridge.velocity;

import com.noasaba.svsync.api.SVSyncApi;
import com.noasaba.svsync.api.SVSyncSubscription;
import com.noasaba.svsync.api.Visibility;
import com.noasaba.svsync.api.VisibilityChange;
import org.slf4j.Logger;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Loaded reflectively only when SVSync is present, so optional API classes do not link the main plugin. */
final class SVSyncApiAccess implements SVSyncVisibilityProvider.Access {
    private final SVSyncApi api;
    private final SVSyncSubscription subscription;
    private final Logger logger;
    private final Consumer<SVSyncVisibilityProvider.Change> listener;
    private final AtomicBoolean lookupFailed = new AtomicBoolean();
    private final AtomicBoolean lookupFailureLogged = new AtomicBoolean();

    SVSyncApiAccess(SVSyncApi api, Logger logger, Consumer<SVSyncVisibilityProvider.Change> listener) {
        this.api = api;
        this.logger = logger;
        this.listener = listener;
        this.subscription = api.addVisibilityListener(this::visibilityChanged);
    }

    public static SVSyncVisibilityProvider.Access create(Object instance,
                                                          Logger logger,
                                                          Consumer<SVSyncVisibilityProvider.Change> listener) {
        if (!(instance instanceof SVSyncApi api)) throw new IllegalStateException("SVSyncApi is unavailable");
        return new SVSyncApiAccess(api, logger, listener);
    }

    @Override public SVSyncVisibilityProvider.Visibility visibility(UUID playerId) {
        try {
            return map(api.getVisibility(playerId));
        } catch (RuntimeException failure) {
            lookupFailed.set(true);
            if (lookupFailureLogged.compareAndSet(false, true)) {
                logger.warn("SVSync state lookup failed; treating unavailable state as non-public.", failure);
            }
            return SVSyncVisibilityProvider.Visibility.UNKNOWN;
        }
    }

    @Override public boolean isOperational() { return !lookupFailed.get(); }

    @Override public void close() { subscription.close(); }

    private void visibilityChanged(VisibilityChange change) {
        listener.accept(new SVSyncVisibilityProvider.Change(change.playerId(),
                map(change.previousVisibility()), map(change.visibility()), change.connected(), change.serverName()));
    }

    private static SVSyncVisibilityProvider.Visibility map(Visibility visibility) {
        if (visibility == Visibility.PUBLIC) return SVSyncVisibilityProvider.Visibility.PUBLIC;
        if (visibility == Visibility.HIDDEN) return SVSyncVisibilityProvider.Visibility.HIDDEN;
        return SVSyncVisibilityProvider.Visibility.UNKNOWN;
    }
}
