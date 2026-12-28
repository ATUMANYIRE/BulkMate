package com.bulkmate.ecommerce.fetch;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** SafeHttpFetcher + robots.txt checks on the first request and every redirect hop. Used by all extraction code. */
@Component
@RequiredArgsConstructor
public class PoliteFetcher {
    private final SafeHttpFetcher fetcher;
    private final RobotsPolicy robots;

    public FetchedPage get(String url, SafeHttpFetcher.Accept accept) {
        return fetcher.get(url, accept, robots::requireAllowed);
    }
}
