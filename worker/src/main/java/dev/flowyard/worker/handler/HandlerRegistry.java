package dev.flowyard.worker.handler;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.AnnotatedElementUtils;

/** Handlers by name, built from every {@link TaskHandler}-annotated {@link Handler} bean. */
public class HandlerRegistry {

    private final Map<String, Handler> handlers;

    public HandlerRegistry(List<Handler> beans) {
        Map<String, Handler> byName = new TreeMap<>();
        for (Handler handler : beans) {
            TaskHandler annotation = AnnotatedElementUtils.findMergedAnnotation(
                    AopUtils.getTargetClass(handler), TaskHandler.class);
            if (annotation == null || annotation.value().isBlank()) {
                throw new IllegalStateException(handler.getClass().getName()
                        + " implements Handler but has no @TaskHandler name");
            }
            Handler previous = byName.putIfAbsent(annotation.value(), handler);
            if (previous != null) {
                throw new IllegalStateException("handler name '" + annotation.value() + "' is used by both "
                        + previous.getClass().getName() + " and " + handler.getClass().getName());
            }
        }
        this.handlers = Collections.unmodifiableMap(byName);
    }

    /** Registry with explicitly named handlers (no annotation needed). */
    public static HandlerRegistry of(Map<String, Handler> handlers) {
        return new HandlerRegistry(new TreeMap<>(handlers));
    }

    private HandlerRegistry(TreeMap<String, Handler> handlers) {
        this.handlers = Collections.unmodifiableMap(handlers);
    }

    public Optional<Handler> find(String name) {
        return Optional.ofNullable(handlers.get(name));
    }

    public Set<String> names() {
        return handlers.keySet();
    }
}
