package dev.flowyard.worker.handler;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.core.annotation.AliasFor;
import org.springframework.stereotype.Component;

/**
 * Marks a {@link Handler} bean and names the workflow {@code handler} it executes. Annotated classes are
 * component-scanned and collected by {@link HandlerRegistry} at startup. The handler name doubles as the bean name.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Component
public @interface TaskHandler {

    /** Handler name as used in workflow definitions, e.g. {@code "http.call"}. */
    @AliasFor(annotation = Component.class)
    String value();
}
