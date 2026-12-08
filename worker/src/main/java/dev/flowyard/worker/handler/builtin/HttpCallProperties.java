package dev.flowyard.worker.handler.builtin;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where {@code http.call} may send requests. By default only public addresses are reachable; loopback, private,
 * link-local (including cloud metadata at 169.254.169.254), shared (CGNAT), unspecified, multicast and reserved
 * addresses are refused. See {@link HttpDestinationPolicy}.
 *
 * @param allowHosts host names (or IP literals) that may be called whatever they resolve to, matched exactly and
 *                   case-insensitively against the URL host, e.g. {@code api} for a service on an internal network
 * @param allowCidrs address ranges that may be called although they are not public, e.g. {@code 10.20.0.0/16} or
 *                   {@code 127.0.0.1/32}; a bare address means that address only
 * @param maxRedirects redirects followed per call; every hop is checked again
 */
@ConfigurationProperties(prefix = "flowyard.worker.http")
public record HttpCallProperties(List<String> allowHosts, List<String> allowCidrs,
        @DefaultValue("5") int maxRedirects) {

    public HttpCallProperties {
        allowHosts = allowHosts == null ? List.of() : allowHosts.stream().filter(h -> !h.isBlank()).toList();
        allowCidrs = allowCidrs == null ? List.of() : allowCidrs.stream().filter(c -> !c.isBlank()).toList();
        if (maxRedirects < 0 || maxRedirects > 20) {
            throw new IllegalArgumentException("flowyard.worker.http.max-redirects must be between 0 and 20");
        }
    }

    /** Nothing internal allowed, at most 5 redirects. */
    public static HttpCallProperties defaults() {
        return new HttpCallProperties(List.of(), List.of(), 5);
    }
}
