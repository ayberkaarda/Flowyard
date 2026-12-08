package dev.flowyard.common.workflow;

import java.util.Set;

/** Names of the task handlers that ship with Flowyard. The single source of truth for API and worker. */
public final class BuiltInHandlers {

    public static final String SLEEP = "sleep";
    public static final String HTTP_CALL = "http.call";
    public static final String FAIL_RANDOMLY = "fail.randomly";
    public static final String ECHO = "echo";

    /** All built-in handler names. */
    public static final Set<String> NAMES = Set.of(SLEEP, HTTP_CALL, FAIL_RANDOMLY, ECHO);

    private BuiltInHandlers() {
    }
}
