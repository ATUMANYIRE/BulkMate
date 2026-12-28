package com.bulkmate.ecommerce.fetch;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import org.apache.hc.client5.http.DnsResolver;

/**
 * DNS-rebinding defence. The HTTP client connects to exactly the addresses returned here, so the addresses that were
 * validated ARE the addresses used (no second lookup an attacker could answer differently). If ANY returned address is
 * non-public the whole host is refused.
 */
public class GuardedDnsResolver implements DnsResolver {
    public interface Lookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** Raised for blocked destinations; mapped to URL_NOT_ALLOWED by the fetcher. */
    public static class BlockedAddressException extends UnknownHostException {
        public BlockedAddressException(String host) {
            super("blocked non-public address for host " + host);
        }
    }

    private final UrlGuard guard;
    private final Lookup lookup;

    public GuardedDnsResolver(UrlGuard guard) {
        this(guard, InetAddress::getAllByName);
    }

    public GuardedDnsResolver(UrlGuard guard, Lookup lookup) {
        this.guard = guard;
        this.lookup = lookup;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        String h = host.toLowerCase(Locale.ROOT);
        InetAddress[] all = lookup.resolve(host);
        if (all.length == 0) throw new UnknownHostException(host);
        if (guard.isTrusted(h)) return all;
        for (InetAddress a : all) {
            if (!UrlGuard.isPublic(a)) throw new BlockedAddressException(host);
        }
        return all;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }
}
