package com.bulkmate.ecommerce;

import com.bulkmate.ecommerce.fetch.FetchedPage;
import com.bulkmate.ecommerce.fetch.PoliteFetcher;
import java.net.URI;
import org.jsoup.nodes.Document;

/** A fetched, parsed product page plus a polite fetcher for additional (robots-checked) platform requests. */
public record PageContext(URI requestedUri, FetchedPage page, Document doc, PoliteFetcher fetcher) {
    public URI finalUri() {
        return page.finalUri();
    }

    public String html() {
        return doc.outerHtml();
    }

    public String origin() {
        return finalUri().getScheme() + "://" + finalUri().getAuthority();
    }

    public String host() {
        return finalUri().getHost();
    }
}
