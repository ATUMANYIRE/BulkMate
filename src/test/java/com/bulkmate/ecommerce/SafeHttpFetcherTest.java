package com.bulkmate.ecommerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ecommerce.fetch.*;
import com.bulkmate.ecommerce.fetch.SafeHttpFetcher.Accept;
import com.bulkmate.support.FakeStore;
import com.bulkmate.support.TestProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SafeHttpFetcherTest {
    FakeStore store;
    BulkMateProperties props = TestProps.localStore(true);
    SafeHttpFetcher fetcher;
    PoliteFetcher polite;

    @BeforeEach
    void setUp() {
        store = new FakeStore();
        UrlGuard guard = new UrlGuard(props);
        fetcher = new SafeHttpFetcher(props, guard);
        polite = new PoliteFetcher(fetcher, new RobotsPolicy(fetcher, props));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private String code(Throwable t) {
        return ((FetchException) t).getCode();
    }

    @Test
    void fetchesAnHtmlPage() {
        store.html("/p", "<html><title>Hi</title></html>");
        FetchedPage p = fetcher.get(store.url("/p"), Accept.HTML);
        assertThat(p.status()).isEqualTo(200);
        assertThat(p.text()).contains("<title>Hi</title>");
    }

    @Test
    void followsValidatedRedirectsAndReportsTheChain() {
        store.redirect("/a", store.url("/b")).redirect("/b", "/c").html("/c", "<html>done</html>");
        FetchedPage p = fetcher.get(store.url("/a"), Accept.HTML);
        assertThat(p.finalUri().getPath()).isEqualTo("/c");
        assertThat(p.redirectChain()).hasSize(2);
    }

    @Test
    void redirectIntoTheCloudMetadataServiceIsBlockedBeforeAnyRequest() {
        store.redirect("/evil", "http://169.254.169.254/latest/meta-data/iam/security-credentials/");
        assertThatThrownBy(() -> fetcher.get(store.url("/evil"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("URL_NOT_ALLOWED"));
    }

    @Test
    void redirectToLocalhostAndPrivateRangesIsBlocked() {
        store.redirect("/r1", "http://localhost:" + store.url("/").split(":")[2].replace("/", "") + "/x")
                .redirect("/r2", "http://10.0.0.8/admin").redirect("/r3", "http://[::1]/").redirect("/r4", "file:///etc/passwd");
        for (String p : new String[]{"/r1", "/r2", "/r3", "/r4"}) {
            assertThatThrownBy(() -> fetcher.get(store.url(p), Accept.HTML)).as(p).isInstanceOf(FetchException.class);
        }
    }

    @Test
    void redirectLoopsAreCut() {
        store.redirect("/loop", store.url("/loop"));
        assertThatThrownBy(() -> fetcher.get(store.url("/loop"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("TOO_MANY_REDIRECTS"));
        assertThat(store.hits("/loop")).isEqualTo(props.fetch().maxRedirects() + 1);
    }

    @Test
    void oversizeBodiesAreRejected() {
        store.html("/big", "x".repeat(300_000));
        assertThatThrownBy(() -> fetcher.get(store.url("/big"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("RESPONSE_TOO_LARGE"));
    }

    @Test
    void compressionBombsAreStoppedOnTheDecodedStream() {
        store.gzipBomb("/bomb", 20_000_000);        // ~20 KB on the wire, 20 MB decoded
        assertThatThrownBy(() -> fetcher.get(store.url("/bomb"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("RESPONSE_TOO_LARGE"));
    }

    @Test
    void onlyExpectedContentTypesAreAccepted() {
        store.route("/doc.pdf", 200, "application/pdf", new byte[]{1, 2, 3}, java.util.Map.of());
        store.json("/data", "{}");
        assertThatThrownBy(() -> fetcher.get(store.url("/doc.pdf"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("UNSUPPORTED_CONTENT_TYPE"));
        assertThatThrownBy(() -> fetcher.get(store.url("/data"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("UNSUPPORTED_CONTENT_TYPE"));
        assertThat(fetcher.get(store.url("/data"), Accept.JSON).text()).isEqualTo("{}");
    }

    @Test
    void siteBlocksAreRespectedNotBypassed() {
        store.status("/forbidden", 403).status("/limited", 429).status("/captcha", 503).status("/gone", 404).status("/boom", 500);
        assertThatThrownBy(() -> fetcher.get(store.url("/forbidden"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("BLOCKED_BY_SITE"));
        assertThatThrownBy(() -> fetcher.get(store.url("/limited"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("BLOCKED_BY_SITE"));
        assertThatThrownBy(() -> fetcher.get(store.url("/captcha"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("BLOCKED_BY_SITE"));
        assertThatThrownBy(() -> fetcher.get(store.url("/gone"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("PAGE_NOT_FOUND"));
        assertThatThrownBy(() -> fetcher.get(store.url("/boom"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("UPSTREAM_ERROR"));
        assertThat(store.hits("/forbidden")).as("no retry after a block").isEqualTo(1);
    }

    @Test
    void slowResponsesTimeOut() {
        store.stall("/slow", 3000);
        assertThatThrownBy(() -> fetcher.get(store.url("/slow"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("UPSTREAM_TIMEOUT"));
    }

    @Test
    void loopbackIsBlockedUnlessExplicitlyTrusted() {
        store.html("/p", "<html/>");
        SafeHttpFetcher strict = new SafeHttpFetcher(TestProps.strict(), new UrlGuard(TestProps.strict()));
        assertThatThrownBy(() -> strict.get(store.url("/p"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("URL_NOT_ALLOWED"));
        assertThat(store.hits("/p")).isZero();
    }

    @Test
    void robotsTxtDisallowStopsTheRequest() {
        store.text("/robots.txt", "User-agent: *\nDisallow: /private/\n").html("/private/item", "<html/>").html("/public/item", "<html/>");
        assertThatThrownBy(() -> polite.get(store.url("/private/item"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("ROBOTS_DISALLOWED"));
        assertThat(store.hits("/private/item")).isZero();
        assertThat(polite.get(store.url("/public/item"), Accept.HTML).status()).isEqualTo(200);
    }

    @Test
    void robotsRulesApplyToRedirectTargetsToo() {
        store.text("/robots.txt", "User-agent: *\nDisallow: /secret\n").redirect("/short", "/secret/item").html("/secret/item", "<html/>");
        assertThatThrownBy(() -> polite.get(store.url("/short"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("ROBOTS_DISALLOWED"));
        assertThat(store.hits("/secret/item")).isZero();
    }

    @Test
    void missingRobotsAllowsServerErrorDisallows() {
        store.status("/robots.txt", 404).html("/p", "<html/>");
        assertThat(polite.get(store.url("/p"), Accept.HTML).status()).isEqualTo(200);
        try (FakeStore broken = new FakeStore()) {
            broken.status("/robots.txt", 500).html("/p", "<html/>");
            assertThatThrownBy(() -> polite.get(broken.url("/p"), Accept.HTML)).satisfies(t -> assertThat(code(t)).isEqualTo("ROBOTS_DISALLOWED"));
        }
    }
}
