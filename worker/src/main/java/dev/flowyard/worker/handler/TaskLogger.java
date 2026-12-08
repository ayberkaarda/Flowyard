package dev.flowyard.worker.handler;

/** Writes lines to {@code task_log} for the current task attempt. */
public interface TaskLogger {

    void log(String level, String message);

    default void info(String message) {
        log("INFO", message);
    }

    default void warn(String message) {
        log("WARN", message);
    }

    default void error(String message) {
        log("ERROR", message);
    }
}
