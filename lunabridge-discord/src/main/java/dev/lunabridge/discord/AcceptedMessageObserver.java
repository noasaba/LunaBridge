package dev.lunabridge.discord;

import com.github.ucchyocean.lunachat.api.AcceptedMessage;
import com.github.ucchyocean.lunachat.api.MessageGateway;
import com.github.ucchyocean.lunachat.api.Subscription;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** Uses API 1.3 context events when present, without linking the optional context type. */
public final class AcceptedMessageObserver {
    public record Delivery(AcceptedMessage message, String sourceLanguage, Map<String, String> translations) {
        public Delivery {
            Objects.requireNonNull(message, "message");
            sourceLanguage = sourceLanguage == null ? "" : sourceLanguage;
            translations = Map.copyOf(new LinkedHashMap<>(translations == null ? Map.of() : translations));
        }
    }

    private AcceptedMessageObserver() { }

    public static Subscription subscribe(MessageGateway gateway, Consumer<Delivery> listener) {
        Objects.requireNonNull(gateway, "gateway");
        Objects.requireNonNull(listener, "listener");
        Method contextObserver = contextObserver(gateway.getClass());
        if (contextObserver == null) {
            return gateway.observeAcceptedMessages(message -> listener.accept(new Delivery(message, "", Map.of())));
        }

        Consumer<Object> contextListener = context -> listener.accept(readContext(context));
        try {
            if (!contextObserver.canAccess(gateway)) contextObserver.trySetAccessible();
            Object registration = contextObserver.invoke(gateway, contextListener);
            if (registration instanceof Subscription subscription) return subscription;
            if (registration instanceof AutoCloseable closeable) {
                return () -> {
                    try { closeable.close(); }
                    catch (Exception failure) { throw new IllegalStateException("Could not close accepted-message context observer", failure); }
                };
            }
            throw new IllegalStateException("LunaChat context observer did not return a closeable subscription");
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("LunaChat context observer is inaccessible", failure);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("LunaChat context observer registration failed", cause);
        }
    }

    static Method contextObserver(Class<?> gatewayType) {
        try {
            Method method = gatewayType.getMethod("observeAcceptedMessageContexts", Consumer.class);
            return method.getParameterCount() == 1 ? method : null;
        } catch (NoSuchMethodException unavailable) {
            return null;
        }
    }

    private static Delivery readContext(Object context) {
        Objects.requireNonNull(context, "accepted message context");
        try {
            Object message = invokeAccessor(context, "message");
            Object sourceLanguage = invokeAccessor(context, "sourceLanguage");
            Object translations = invokeAccessor(context, "translations");
            if (!(message instanceof AcceptedMessage accepted)) {
                throw new IllegalStateException("LunaChat context message is not the shared AcceptedMessage API type");
            }
            if (!(sourceLanguage instanceof String language) && sourceLanguage != null) {
                throw new IllegalStateException("LunaChat context sourceLanguage is not a string");
            }
            if (!(translations instanceof Map<?, ?> values) && translations != null) {
                throw new IllegalStateException("LunaChat context translations is not a map");
            }
            Map<String, String> mappedTranslations = new LinkedHashMap<>();
            if (translations instanceof Map<?, ?> values) for (Map.Entry<?, ?> entry : values.entrySet()) {
                if (entry.getKey() instanceof String key && entry.getValue() instanceof String value) {
                    mappedTranslations.put(key, value);
                }
            }
            return new Delivery(accepted, (String) sourceLanguage, mappedTranslations);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("LunaChat accepted-message context has an incompatible shape", failure);
        }
    }

    private static Object invokeAccessor(Object context, String name) throws ReflectiveOperationException {
        Method accessor = context.getClass().getMethod(name);
        if (!accessor.canAccess(context)) accessor.trySetAccessible();
        try { return accessor.invoke(context); }
        catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw failure;
        }
    }
}
