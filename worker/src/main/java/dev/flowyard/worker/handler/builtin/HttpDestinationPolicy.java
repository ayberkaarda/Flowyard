package dev.flowyard.worker.handler.builtin;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Decides which addresses {@code http.call} may connect to. The check runs on the resolved addresses, inside the
 * DNS resolver of the HTTP client's connection manager: the addresses that pass are exactly the ones the
 * connection is opened to, so a name cannot resolve to a public address for the check and to an internal one for
 * the connection (DNS rebinding). The URL host is also checked up front, for a clear error before any connection.
 *
 * <p>Refused unless allowed: unspecified ({@code 0.0.0.0/8}, {@code ::}), loopback ({@code 127.0.0.0/8},
 * {@code ::1}), private ({@code 10/8}, {@code 172.16/12}, {@code 192.168/16}, {@code fc00::/7}, {@code fec0::/10}),
 * link-local ({@code 169.254/16} with cloud metadata, {@code fe80::/10}), shared address space / CGNAT
 * ({@code 100.64/10}), IETF protocol assignments ({@code 192.0.0/24}), benchmarking ({@code 198.18/15}), reserved and
 * broadcast ({@code 240/4}) and multicast ({@code 224/4}, {@code ff00::/8}). IPv6 addresses that embed an IPv4
 * address (IPv4-mapped, IPv4-compatible, IPv4-translated/SIIT {@code ::ffff:0:0/96}, NAT64 {@code 64:ff9b::/96},
 * 6to4 {@code 2002::/16}, ISATAP interface identifiers) are judged by that IPv4 address; local-use NAT64
 * ({@code 64:ff9b:1::/48}) and Teredo ({@code 2001::/32}) are refused outright. A name with several addresses is refused when any of them is refused.
 *
 * <p>Allowed anyway: a URL host listed in {@code allowHosts} (any address), and addresses inside {@code allowCidrs}.
 */
public final class HttpDestinationPolicy {

    /** Resolves a host name or IP literal; {@link InetAddress#getAllByName} in production. */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** The destination is not allowed. An {@link UnknownHostException}, so HTTP clients pass it through as is. */
    public static final class BlockedDestinationException extends UnknownHostException {
        BlockedDestinationException(String message) {
            super(message);
        }
    }

    private record Cidr(byte[] network, int prefix, String text) {

        boolean contains(InetAddress address) {
            byte[] bytes = address.getAddress();
            if (bytes.length != network.length) {
                return false;
            }
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (bytes[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xff << (8 - rest)) & 0xff;
            return (bytes[full] & mask) == (network[full] & mask);
        }
    }

    private static final String HINT = "allow it with flowyard.worker.http.allow-hosts "
            + "(FLOWYARD_WORKER_HTTP_ALLOW_HOSTS) or flowyard.worker.http.allow-cidrs (FLOWYARD_WORKER_HTTP_ALLOW_CIDRS)";

    private final Set<String> allowHosts;
    private final List<Cidr> allowCidrs;
    private final Resolver resolver;

    public HttpDestinationPolicy(List<String> allowHosts, List<String> allowCidrs, Resolver resolver) {
        this.allowHosts = allowHosts.stream().map(HttpDestinationPolicy::normalize).collect(Collectors.toSet());
        List<Cidr> cidrs = new ArrayList<>();
        for (String cidr : allowCidrs) {
            cidrs.add(parseCidr(cidr.strip()));
        }
        this.allowCidrs = List.copyOf(cidrs);
        this.resolver = resolver;
    }

    public static HttpDestinationPolicy of(HttpCallProperties properties) {
        return new HttpDestinationPolicy(properties.allowHosts(), properties.allowCidrs(), InetAddress::getAllByName);
    }

    /**
     * Resolves {@code host} and returns the addresses a connection may use; throws
     * {@link BlockedDestinationException} when the host is not allowed.
     */
    public InetAddress[] resolve(String host) throws UnknownHostException {
        String name = normalize(host);
        if (name.isEmpty()) {
            throw new UnknownHostException("empty host");
        }
        InetAddress[] addresses = resolver.resolve(name);
        if (allowHosts.contains(name)) {
            return addresses;
        }
        for (InetAddress address : addresses) {
            String reason = refusedBecause(address);
            if (reason != null && allowCidrs.stream().noneMatch(c -> c.contains(address))) {
                String target = address.getHostAddress();
                throw new BlockedDestinationException("http.call to " + name + " blocked: "
                        + (name.equals(normalize(target)) ? "" : "it resolves to " + target + ", ")
                        + reason + " address; " + HINT);
            }
        }
        return addresses;
    }

    /** Why the address is not public, or {@code null} when it is. */
    static String refusedBecause(InetAddress address) {
        if (address instanceof Inet6Address v6) {
            byte[] b6 = v6.getAddress();
            if (b6[0] == 0 && b6[1] == 0x64 && b6[2] == (byte) 0xff && b6[3] == (byte) 0x9b && b6[4] == 0
                    && b6[5] == 1) {
                return "local-use NAT64 (64:ff9b:1::/48)";
            }
            if (b6[0] == 0x20 && b6[1] == 0x01 && b6[2] == 0 && b6[3] == 0) {
                return "Teredo (2001::/32)";
            }
            Inet4Address embedded = embeddedIpv4(v6.getAddress());
            if (embedded != null) {
                String reason = refusedBecause(embedded);
                return reason == null ? null : reason + " (embedded IPv4)";
            }
        }
        if (address.isAnyLocalAddress()) {
            return "unspecified";
        }
        if (address.isLoopbackAddress()) {
            return "loopback";
        }
        if (address.isLinkLocalAddress()) {
            return "link-local";
        }
        if (address.isSiteLocalAddress()) {
            return "private";
        }
        if (address.isMulticastAddress()) {
            return "multicast";
        }
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            if (first == 0) {
                return "unspecified";
            }
            if (first == 100 && (second & 0xc0) == 64) {
                return "shared (CGNAT)";
            }
            if (first == 192 && second == 0 && (b[2] & 0xff) == 0) {
                return "reserved";
            }
            if (first == 198 && (second & 0xfe) == 18) {
                return "reserved";
            }
            if (first >= 240) {
                return "reserved";
            }
            return null;
        }
        if ((b[0] & 0xfe) == 0xfc) {
            return "private (unique local)";
        }
        return null;
    }

    /** The IPv4 address inside an IPv4-mapped, IPv4-compatible, NAT64 or 6to4 IPv6 address, else null. */
    private static Inet4Address embeddedIpv4(byte[] b) {
        boolean zeroPrefix = true;
        for (int i = 0; i < 10; i++) {
            zeroPrefix &= b[i] == 0;
        }
        byte[] v4 = null;
        if (zeroPrefix && ((b[10] == (byte) 0xff && b[11] == (byte) 0xff) || (b[10] == 0 && b[11] == 0))) {
            boolean unspecifiedOrLoopback = b[10] == 0 && b[12] == 0 && b[13] == 0 && b[14] == 0 && (b[15] & 0xfe) == 0;
            if (!unspecifiedOrLoopback) {
                v4 = new byte[] {b[12], b[13], b[14], b[15]};
            }
        } else if (b[0] == 0 && b[1] == 0x64 && b[2] == (byte) 0xff && b[3] == (byte) 0x9b) {
            boolean zeros = true;
            for (int i = 4; i < 12; i++) {
                zeros &= b[i] == 0;
            }
            if (zeros) {
                v4 = new byte[] {b[12], b[13], b[14], b[15]};
            }
        } else if (b[0] == 0x20 && b[1] == 0x02) {
            v4 = new byte[] {b[2], b[3], b[4], b[5]};
        } else if (allZero(b, 0, 8) && b[8] == (byte) 0xff && b[9] == (byte) 0xff && b[10] == 0 && b[11] == 0) {
            // IPv4-translated (SIIT, ::ffff:0:a.b.c.d).
            v4 = new byte[] {b[12], b[13], b[14], b[15]};
        } else if ((b[8] & 0xfd) == 0 && b[9] == 0 && b[10] == 0x5e && b[11] == (byte) 0xfe) {
            // ISATAP interface identifier (::0:5efe:a.b.c.d or ::200:5efe:a.b.c.d) under any prefix.
            v4 = new byte[] {b[12], b[13], b[14], b[15]};
        }
        if (v4 == null) {
            return null;
        }
        try {
            return (Inet4Address) InetAddress.getByAddress(v4);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    static String normalize(String host) {
        String h = host == null ? "" : host.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    private static Cidr parseCidr(String text) {
        int slash = text.indexOf('/');
        String address = slash < 0 ? text : text.substring(0, slash);
        if (!address.matches("[0-9A-Fa-f:.]+") || !(address.contains(".") || address.contains(":"))) {
            throw new IllegalArgumentException("flowyard.worker.http.allow-cidrs: '" + text
                    + "' is not an IP address or CIDR range");
        }
        byte[] network;
        try {
            network = InetAddress.getByName(address).getAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("flowyard.worker.http.allow-cidrs: '" + text + "' is not valid", e);
        }
        int prefix;
        try {
            prefix = slash < 0 ? network.length * 8 : Integer.parseInt(text.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("flowyard.worker.http.allow-cidrs: '" + text
                    + "' has an invalid prefix length", e);
        }
        if (prefix < 0 || prefix > network.length * 8) {
            throw new IllegalArgumentException("flowyard.worker.http.allow-cidrs: '" + text
                    + "' has an invalid prefix length");
        }
        return new Cidr(network, prefix, text);
    }
}
