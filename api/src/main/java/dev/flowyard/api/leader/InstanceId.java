package dev.flowyard.api.leader;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * The id of this API replica ({@code flowyard.instance-id}, {@code FLOWYARD_INSTANCE_ID}), by default the host name
 * (the container id in docker compose, so {@code docker kill <instanceId>} works). 1 to 40 characters of
 * {@code [A-Za-z0-9._-]}, checked at startup. It should be unique among live replicas; the election itself is per
 * session, a duplicate only makes two replicas look alike.
 */
public record InstanceId(String value) {

    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,40}");

    public InstanceId {
        if (value == null || !VALID.matcher(value).matches()) {
            throw new IllegalArgumentException("flowyard.instance-id (FLOWYARD_INSTANCE_ID) must be 1 to 40 characters"
                    + " of [A-Za-z0-9._-], got '" + value + "'");
        }
    }

    /** The configured id, or the host name when none is configured. */
    public static InstanceId resolve(String configured) {
        if (configured != null && !configured.isBlank()) {
            return new InstanceId(configured.strip());
        }
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (UnknownHostException e) {
                host = "api";
            }
        }
        // A fully qualified host name keeps its first label; anything else that does not fit is replaced.
        String label = host.contains(".") ? host.substring(0, host.indexOf('.')) : host;
        String cleaned = label.replaceAll("[^A-Za-z0-9._-]", "-");
        return new InstanceId(cleaned.isEmpty() ? "api" : cleaned.substring(0, Math.min(40, cleaned.length())));
    }

    @Override
    public String toString() {
        return value;
    }
}
