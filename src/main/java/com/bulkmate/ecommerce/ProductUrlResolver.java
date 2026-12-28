package com.bulkmate.ecommerce;

import com.bulkmate.ecommerce.fetch.FetchedPage;
import com.bulkmate.ecommerce.fetch.PoliteFetcher;
import com.bulkmate.ecommerce.fetch.SafeHttpFetcher.Accept;
import com.bulkmate.ecommerce.fetch.UrlGuard;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import lombok.RequiredArgsConstructor;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** URL in, parsed page out: validates, normalises, fetches safely (following validated redirects) and parses HTML without executing it. */
@Component
@RequiredArgsConstructor
public class ProductUrlResolver {
    private final UrlGuard guard;
    private final UrlNormalizer normalizer;
    private final PoliteFetcher fetcher;

    public URI normalize(String raw) {
        return normalizer.normalize(guard.validate(raw));
    }

    public PageContext resolve(String raw) {
        URI start = normalize(raw);
        FetchedPage page = fetcher.get(start.toString(), Accept.HTML);
        try {
            Document doc = Jsoup.parse(new ByteArrayInputStream(page.body()), page.charset() == null ? null : page.charset().name(), page.finalUri().toString());
            return new PageContext(start, page, doc, fetcher);
        } catch (IOException e) {
            throw new com.bulkmate.ecommerce.fetch.FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "UNREADABLE_PAGE", "The page could not be parsed");
        }
    }

    /** The page's declared canonical URL, accepted only if it is http(s), passes the guard and stays on the same site. */
    public URI canonical(PageContext ctx, ExtractedProduct extracted) {
        String declared = extracted.string(ExtractedProduct.CANONICAL_URL);
        URI fallback = normalizer.normalize(ctx.finalUri());
        if (declared == null) return fallback;
        try {
            URI c = normalizer.normalize(guard.validate(ctx.finalUri().resolve(declared).toString()));
            return sameSite(c.getHost(), ctx.finalUri().getHost()) ? c : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean sameSite(String a, String b) {
        return strip(a).equalsIgnoreCase(strip(b));
    }

    private static String strip(String h) {
        return h.startsWith("www.") ? h.substring(4) : h;
    }
}
