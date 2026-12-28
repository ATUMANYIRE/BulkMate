package com.bulkmate.ecommerce.fetch;

import com.bulkmate.common.config.BulkMateProperties;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Per-origin robots.txt cache. Follows RFC 9309: robots.txt missing/forbidden (4xx) means allowed, server errors or
 * unreachable means disallowed. Blocked-address errors are NOT swallowed.
 */
@Slf4j
@Component
public class RobotsPolicy {
    private record Entry(RobotsRules rules, Instant expires) {}

    private static final String AGENT_TOKEN = "bulkmatebot";
    private final SafeHttpFetcher fetcher;
    private final BulkMateProperties.Fetch cfg;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    public RobotsPolicy(SafeHttpFetcher fetcher, BulkMateProperties props) {
        this.fetcher = fetcher;
        this.cfg = props.fetch();
    }

    public void requireAllowed(URI uri) {
        if (!cfg.respectRobots()) return;
        String origin = uri.getScheme() + "://" + uri.getAuthority();
        Entry e = cache.get(origin);
        if (e == null || e.expires.isBefore(Instant.now())) {
            if (cache.size() > 2000) cache.clear();
            e = new Entry(load(origin), Instant.now().plus(cfg.robotsTtl()));
            cache.put(origin, e);
        }
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        if (!e.rules.allows(path)) {
            throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "ROBOTS_DISALLOWED", "The store's robots.txt does not allow automated access to this page");
        }
    }

    private RobotsRules load(String origin) {
        try {
            FetchedPage p = fetcher.get(origin + "/robots.txt", SafeHttpFetcher.Accept.TEXT);
            return RobotsRules.parse(p.text(), AGENT_TOKEN);
        } catch (FetchException e) {
            if (e.getCode().equals("URL_NOT_ALLOWED")) throw e;
            int s = e.getUpstreamStatus();
            if (s == 404 || s == 410 || s == 401 || s == 403) return RobotsRules.allowAll();   // "unavailable": no restrictions
            if (e.getCode().equals("UNSUPPORTED_CONTENT_TYPE") || e.getCode().equals("EMPTY_RESPONSE")) return RobotsRules.allowAll();
            log.debug("robots.txt unreachable for an origin ({}), treating as disallowed", e.getCode());
            return RobotsRules.disallowAll();
        }
    }
}
