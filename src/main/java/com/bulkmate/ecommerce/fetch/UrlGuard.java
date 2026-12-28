package com.bulkmate.ecommerce.fetch;

import com.bulkmate.common.config.BulkMateProperties;
import java.net.IDN;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Static SSRF checks on a URL (scheme, port, credentials, hostname patterns, IP literals) plus the address
 * classification used again at connect time by {@link GuardedDnsResolver}.
 */
@Component
public class UrlGuard {
    private static final int MAX_URL_LENGTH = 2048;
    private static final Pattern NUMERIC_HOST = Pattern.compile("^(0x[0-9a-f]+|\\d+)(\\.(0x[0-9a-f]+|\\d+)){0,3}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DOTTED_QUAD = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final List<String> BLOCKED_SUFFIXES = List.of(".localhost", ".local", ".internal", ".localdomain", ".home.arpa", ".lan", ".intranet", ".corp");
    private static final Set<String> BLOCKED_NAMES = Set.of("localhost", "metadata", "metadata.google.internal", "instance-data",
            "metadata.azure.com", "kubernetes.default", "kubernetes.default.svc");

    private final Set<String> trustedHosts;
    private final Set<Integer> allowedPorts;

    public UrlGuard(BulkMateProperties props) {
        this.trustedHosts = Set.copyOf(props.fetch().trustedHosts().stream().map(h -> h.toLowerCase(Locale.ROOT)).toList());
        this.allowedPorts = Set.copyOf(props.fetch().allowedPorts());
    }

    public boolean isTrusted(String host) {
        return host != null && trustedHosts.contains(host.toLowerCase(Locale.ROOT));
    }

    /** Validates syntax and policy without any DNS lookups. Returns the parsed URI with an ASCII (IDN) host and no fragment. */
    public URI validate(String raw) {
        if (raw == null || raw.isBlank()) throw FetchException.invalidUrl("URL is required");
        String s = raw.trim();
        if (s.length() > MAX_URL_LENGTH) throw FetchException.invalidUrl("URL is too long");
        if (s.chars().anyMatch(c -> c < 0x21 || c == 0x7f) && s.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
            throw FetchException.invalidUrl("URL contains control characters");
        }
        URI uri;
        try {
            uri = new URI(asciiAuthority(s.replace(" ", "%20")));
        } catch (URISyntaxException e) {
            throw FetchException.invalidUrl("URL is not well formed");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) throw FetchException.invalidUrl("Only http and https URLs are supported");
        if (uri.getRawUserInfo() != null) throw FetchException.notAllowed("URLs with embedded credentials are not allowed");
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw FetchException.invalidUrl("URL has no host");
        host = host.toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        boolean trusted = isTrusted(host);
        int port = uri.getPort() != -1 ? uri.getPort() : (scheme.equals("https") ? 443 : 80);
        if (!trusted && !allowedPorts.contains(port)) throw FetchException.notAllowed("Port " + port + " is not allowed");
        if (!trusted) checkHostName(host);
        try {
            String ascii = host.startsWith("[") ? host : IDN.toASCII(host);
            return new URI(scheme, null, ascii, uri.getPort(), uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getPath(), null, null)
                    .resolve(buildTail(uri));
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw FetchException.invalidUrl("URL is not well formed");
        }
    }

    /** java.net.URI yields a null host for non-ASCII names, so convert the host part to punycode before parsing. */
    private static String asciiAuthority(String s) {
        int start = s.indexOf("://");
        if (start < 0) return s;
        int end = s.length();
        for (char c : new char[]{'/', '?', '#'}) {
            int i = s.indexOf(c, start + 3);
            if (i >= 0) end = Math.min(end, i);
        }
        String authority = s.substring(start + 3, end);
        if (authority.chars().allMatch(c -> c < 128) || authority.contains("@") || authority.startsWith("[")) return s;
        int colon = authority.lastIndexOf(':');
        String host = colon >= 0 ? authority.substring(0, colon) : authority;
        String port = colon >= 0 ? authority.substring(colon) : "";
        try {
            return s.substring(0, start + 3) + IDN.toASCII(host) + port + s.substring(end);
        } catch (IllegalArgumentException e) {
            throw FetchException.invalidUrl("URL host is not valid");
        }
    }

    private static URI buildTail(URI uri) {
        // Keep the raw path/query exactly as supplied (encoding-sensitive for some stores), drop only the fragment.
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return URI.create(path + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : ""));
    }

    private void checkHostName(String host) {
        if (host.contains(":")) {                                  // IPv6 literal (URI keeps the brackets)
            checkLiteral(host.replace("[", "").replace("]", ""));
            return;
        }
        if (BLOCKED_NAMES.contains(host) || BLOCKED_SUFFIXES.stream().anyMatch(host::endsWith)) {
            throw FetchException.notAllowed("URL points to a non-public host");
        }
        if (DOTTED_QUAD.matcher(host).matches()) {
            checkLiteral(host);
            return;
        }
        if (NUMERIC_HOST.matcher(host).matches()) {
            // decimal / hex / octal / short-form IPv4 tricks such as http://2130706433/ or http://0x7f.1/
            throw FetchException.notAllowed("Obfuscated IP addresses are not allowed");
        }
        if (!host.contains(".")) throw FetchException.notAllowed("Single-label hostnames are not allowed");
    }

    private void checkLiteral(String literal) {
        try {
            if (!isPublic(InetAddress.getByName(literal))) throw FetchException.notAllowed("URL points to a non-public address");
        } catch (UnknownHostException e) {
            throw FetchException.invalidUrl("URL has an invalid IP address");
        }
    }

    /** True only for globally routable unicast addresses. Everything reserved, private, loopback, link-local or tunnelled is rejected. */
    public static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF;
        if (a instanceof Inet4Address) {
            int b2 = b[2] & 0xFF;
            if (b0 == 0) return false;                                           // 0.0.0.0/8
            if (b0 == 100 && (b1 & 0xC0) == 64) return false;                    // 100.64.0.0/10 carrier-grade NAT (incl. 100.100.100.200)
            if (b0 == 192 && b1 == 0 && b2 == 0) return false;                   // 192.0.0.0/24 IETF protocol assignments
            if (b0 == 192 && b1 == 0 && b2 == 2) return false;                   // TEST-NET-1
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return false;               // benchmarking
            if (b0 == 198 && b1 == 51 && b2 == 100) return false;                // TEST-NET-2
            if (b0 == 203 && b1 == 0 && b2 == 113) return false;                 // TEST-NET-3
            return b0 < 240;                                                     // 240.0.0.0/4 reserved + broadcast
        }
        if (a instanceof Inet6Address) {
            if ((b0 & 0xFE) == 0xFC) return false;                               // fc00::/7 unique local
            if (b0 == 0x20 && b1 == 0x01 && b[2] == 0 && b[3] == 0) return false; // 2001::/32 Teredo
            if (b0 == 0x20 && b1 == 0x01 && b[2] == 0x0d && (b[3] & 0xFF) == 0xb8) return false; // 2001:db8::/32 documentation
            if (b0 == 0x01 && b1 == 0 && allZero(b, 2, 8)) return false;         // 100::/64 discard-only
            if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xff && (b[3] & 0xFF) == 0x9b && allZero(b, 4, 12)) {
                return embeddedV4Public(b, 12);                                  // 64:ff9b::/96 NAT64
            }
            if (b0 == 0x20 && b1 == 0x02) return embeddedV4Public(b, 2);         // 2002::/16 6to4
            if (allZero(b, 0, 10) && (b[10] & 0xFF) == 0xff && (b[11] & 0xFF) == 0xff) return embeddedV4Public(b, 12); // ::ffff:a.b.c.d
            if (allZero(b, 0, 12)) return false;                                 // ::a.b.c.d deprecated IPv4-compatible
        }
        return true;
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) if (b[i] != 0) return false;
        return true;
    }

    private static boolean embeddedV4Public(byte[] b, int off) {
        try {
            return isPublic(InetAddress.getByAddress(new byte[]{b[off], b[off + 1], b[off + 2], b[off + 3]}));
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
