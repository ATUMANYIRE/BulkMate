package com.bulkmate.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.productmatching.ProductMatchCandidate;
import com.bulkmate.productmatching.ProductMatchCandidateRepository;
import com.bulkmate.support.FakeStore;
import com.bulkmate.support.IntegrationTest;
import com.bulkmate.support.TestApi;
import com.bulkmate.support.TestApi.Res;
import com.bulkmate.support.TestApi.TestUser;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

class ProductCatalogIT extends IntegrationTest {
    @Autowired TestApi api;
    @Autowired ProductMatchCandidateRepository candidates;
    FakeStore storeA, storeB;
    TestUser alice, bob;
    String tag = UUID.randomUUID().toString().substring(0, 6);

    @BeforeEach
    void setUp() {
        storeA = new FakeStore();
        storeB = new FakeStore();
        alice = api.registerVerified("alice");
        bob = api.registerVerified("bob");
    }

    @AfterEach
    void tearDown() {
        storeA.close();
        storeB.close();
    }

    private String page(String name, String brand, String gtin, String price, String currency) {
        return """
                <html><head><title>%s</title><script type="application/ld+json">
                {"@type":"Product","name":"%s","brand":{"name":"%s"}%s,"offers":{"price":"%s","priceCurrency":"%s"}}
                </script></head></html>""".formatted(name, name, brand, gtin == null ? "" : ",\"gtin13\":\"" + gtin + "\"", price, currency);
    }

    private Res submit(TestUser u, FakeStore s, String path) {
        return api.post(u, "/api/v1/products/submit", Map.of("url", s.url(path)));
    }

    @Test
    void submitStoresProductAndListingWithAdvertisedPriceBasis() {
        storeA.html("/p/soap", page("Zest Soap " + tag + " 100g", "Zest" + tag, null, "1.50", "USD"));
        Res r = submit(alice, storeA, "/p/soap?utm_campaign=x");
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.json().at("/selectedListing/priceBasis").asText()).isEqualTo("ADVERTISED_UNVERIFIED");
        assertThat(r.json().at("/selectedListing/advertisedPrice").decimalValue()).isEqualByComparingTo("1.50");
        assertThat(r.json().at("/selectedListing/extractionSource").asText()).isEqualTo("JSON_LD");
        assertThat(r.json().at("/selectedListing/canonicalUrl").asText()).doesNotContain("utm_");
        assertThat(r.json().at("/match/type").asText()).isEqualTo("NONE");
        assertThat(r.json().at("/provider/code").asText()).isEqualTo("GENERIC");
        assertThat(r.json().at("/product/variants/0/measureUnit").asText()).isEqualTo("G");
        // resubmitting the same URL is served from the stored listing without hitting the store again
        int hits = storeA.hits("/p/soap");
        Res again = submit(bob, storeA, "/p/soap");
        assertThat(again.json().path("fromCache").asBoolean()).isTrue();
        assertThat(storeA.hits("/p/soap")).isEqualTo(hits);
    }

    @Test
    void sameGtinFromAnotherStoreIsAnExactMatchAndSharesTheVariant() {
        storeA.html("/p/omo", page("Omo Auto 500ml", "Omo" + tag, "4006381333931", "3.00", "USD"));
        storeB.html("/item/42", page("OMO AUTO LIQUID DETERGENT (500 ml)", "Totally Different Brand String", "4006381333931", "2850", "RWF"));
        Res first = submit(alice, storeA, "/p/omo");
        Res second = submit(bob, storeB, "/item/42");
        assertThat(second.json().at("/match/type").asText()).isEqualTo("EXACT_IDENTIFIER");
        assertThat(second.json().at("/match/confidence").asDouble()).isEqualTo(1.0);
        assertThat(second.json().at("/match/explanation/0").asText()).contains("same GTIN");
        assertThat(second.json().at("/product/id").asText()).isEqualTo(first.json().at("/product/id").asText());
        assertThat(second.json().at("/selectedListing/variantId").asText()).isEqualTo(first.json().at("/selectedListing/variantId").asText());
        assertThat(second.json().at("/selectedListing/currency").asText()).isEqualTo("RWF");
        Res listings = api.get("/api/v1/products/" + first.json().at("/product/id").asText() + "/listings");
        assertThat(listings.json()).hasSize(2);
    }

    @Test
    void sameBrandAndNameWithoutBarcodeMatchesExactlyButDifferentSizeStaysADistinctVariant() {
        String brand = "Tilda" + tag;
        storeA.html("/rice1", page("Basmati Rice 1kg", brand, null, "4.50", "USD"));
        storeB.html("/r/1kg", page(brand + " BASMATI RICE 1 kg", brand, null, "4.20", "USD"));
        storeB.html("/r/5kg", page("Basmati Rice 5kg", brand, null, "19.00", "USD"));
        Res a = submit(alice, storeA, "/rice1");
        Res b = submit(bob, storeB, "/r/1kg");
        Res c = submit(bob, storeB, "/r/5kg");
        assertThat(b.json().at("/match/type").asText()).isEqualTo("EXACT_BRAND_PRODUCT");
        assertThat(b.json().at("/selectedListing/variantId").asText()).isEqualTo(a.json().at("/selectedListing/variantId").asText());
        assertThat(c.json().at("/match/type").asText()).isEqualTo("NEW_VARIANT_OF_KNOWN_PRODUCT");
        assertThat(c.json().at("/product/id").asText()).isEqualTo(a.json().at("/product/id").asText());
        assertThat(c.json().at("/selectedListing/variantId").asText()).isNotEqualTo(a.json().at("/selectedListing/variantId").asText());
        assertThat(c.json().at("/product/variants")).hasSize(2);
    }

    @Test
    void differentBrandsAreNeverMergedEvenWithIdenticalNames() {
        storeA.html("/a", page("Premium Basmati Rice 1kg", "BrandOne" + tag, null, "5", "USD"));
        storeB.html("/b", page("Premium Basmati Rice 1kg", "BrandTwo" + tag, null, "4", "USD"));
        Res a = submit(alice, storeA, "/a");
        Res b = submit(bob, storeB, "/b");
        assertThat(b.json().at("/match/type").asText()).isEqualTo("NONE");
        assertThat(b.json().at("/product/id").asText()).isNotEqualTo(a.json().at("/product/id").asText());
        assertThat(b.json().at("/suggestions")).isEmpty();
    }

    @Test
    void probableMatchesAreOnlySuggestedAndRequireConfirmation() {
        String brand = "Sunrise" + tag;
        storeA.html("/a", page("Sunrise Orange Juice Premium 1L", brand, null, "2", "USD"));
        storeB.html("/b", page("Premium Orange Juice Sunrise 1 L", brand, null, "1.9", "USD"));
        Res a = submit(alice, storeA, "/a");
        Res b = submit(bob, storeB, "/b");
        // word order differs, so family keys differ: not exact, hence a suggestion with an explanation
        assertThat(b.json().at("/match/type").asText()).isEqualTo("NONE");
        assertThat(b.json().at("/product/id").asText()).isNotEqualTo(a.json().at("/product/id").asText());
        assertThat(b.json().at("/suggestions")).hasSize(1);
        var s = b.json().at("/suggestions/0");
        assertThat(s.path("type").asText()).isEqualTo("ATTRIBUTE_MATCH");
        assertThat(s.path("confidence").asDouble()).isBetween(0.6, 1.0);
        assertThat(s.path("explanation").toString()).contains("same brand").contains("same size").contains("name similarity");
        assertThat(s.path("status").asText()).isEqualTo("SUGGESTED");
        // an unrelated user cannot confirm
        assertThat(api.post(alice, "/api/v1/products/matches/" + s.path("id").asText() + "/confirm", null).status()).isEqualTo(403);
        Res ok = api.post(bob, "/api/v1/products/matches/" + s.path("id").asText() + "/confirm", null);
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.str("status")).isEqualTo("CONFIRMED");
        // confirmed: bob's variant now resolves to alice's canonical variant
        Res variants = api.get("/api/v1/products/" + b.json().at("/product/id").asText() + "/variants");
        assertThat(variants.json().get(0).path("canonicalVariantId").asText()).isEqualTo(a.json().at("/selectedListing/variantId").asText());
        assertThat(api.post(bob, "/api/v1/products/matches/" + s.path("id").asText() + "/confirm", null).status()).isEqualTo(409);
    }

    @Test
    void incompatibleVariantsCannotBeForceConfirmed() {
        String brand = "Mill" + tag;
        storeA.html("/a", page("Flour 1kg", brand, null, "2", "USD"));
        storeB.html("/b", page("Flour 5kg", brand, null, "8", "USD"));
        Res a = submit(alice, storeA, "/a");
        Res b = submit(bob, storeB, "/b");
        // craft a bogus suggestion between a 5kg and a 1kg variant (the engine itself would never produce one)
        ProductMatchCandidate c = new ProductMatchCandidate();
        c.setSourceVariantId(UUID.fromString(b.json().at("/selectedListing/variantId").asText()));
        c.setCandidateVariantId(UUID.fromString(a.json().at("/selectedListing/variantId").asText()));
        c.setMatchType(com.bulkmate.productmatching.MatchType.SIMILARITY);
        c.setConfidence(BigDecimal.valueOf(0.7));
        c.setStatus(ProductMatchCandidate.Status.SUGGESTED);
        candidates.save(c);
        Res r = api.post(bob, "/api/v1/products/matches/" + c.getId() + "/confirm", null);
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.str("code")).isEqualTo("INCOMPATIBLE_VARIANTS");
        assertThat(r.str("message")).contains("different sizes");
    }

    @Test
    void searchFiltersPaginatesAndRejectsUnsafeSorting() {
        String brand = "Findable" + tag;
        for (int i = 1; i <= 3; i++) storeA.html("/s" + i, page("Searchable Widget " + i + " " + tag, brand, null, String.valueOf(10 * i), "USD"));
        for (int i = 1; i <= 3; i++) assertThat(submit(alice, storeA, "/s" + i).status()).isEqualTo(201);
        Res all = api.get("/api/v1/products?brand=" + brand + "&size=2&page=0&sort=name,asc");
        assertThat(all.json().path("totalElements").asInt()).isEqualTo(3);
        assertThat(all.json().path("items")).hasSize(2);
        assertThat(all.json().path("totalPages").asInt()).isEqualTo(2);
        assertThat(api.get("/api/v1/products?q=widget 2 " + tag).json().path("totalElements").asInt()).isEqualTo(1);
        assertThat(api.get("/api/v1/products?brand=" + brand + "&minPrice=15&currency=USD").json().path("totalElements").asInt()).isEqualTo(2);
        assertThat(api.get("/api/v1/products?brand=" + brand + "&minPrice=15&maxPrice=25").json().path("totalElements").asInt()).isEqualTo(1);
        assertThat(api.get("/api/v1/products?sort=passwordHash,asc").status()).isEqualTo(400);
        assertThat(api.get("/api/v1/products?q=%25%25").json().path("totalElements").asInt()).isZero();   // LIKE wildcards are escaped
    }

    @Test
    void gtinSearchFindsProductsAcrossBarcodeFormats() {
        storeA.html("/g", page("Barcode Thing " + tag, "BC" + tag, "4006381333931", "3", "USD"));
        assertThat(submit(alice, storeA, "/g").status()).isEqualTo(201);
        assertThat(api.get("/api/v1/products?gtin=04006381333931").json().path("totalElements").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(api.get("/api/v1/products?gtin=4006381333932").json().path("totalElements").asInt()).isZero();    // invalid check digit
    }

    @Test
    void extractPreviewDoesNotPersistAnything() {
        storeA.html("/preview", page("Preview Only " + tag, "PV" + tag, null, "9", "USD"));
        Res r = api.post(alice, "/api/v1/products/extract", Map.of("url", storeA.url("/preview")));
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.str("name")).startsWith("Preview Only");
        assertThat(r.json().at("/provenance/price/source").asText()).isEqualTo("JSON_LD");
        assertThat(api.get("/api/v1/products?q=Preview Only " + tag).json().path("totalElements").asInt()).isZero();
    }

    @Test
    void maliciousAndInvalidUrlsAreRejectedWithoutLeakingInternals() {
        for (String bad : new String[]{"http://169.254.169.254/latest/meta-data/", "http://localhost/admin", "http://[::1]/", "http://10.1.2.3/", "file:///etc/passwd",
                "http://2130706433/", "gopher://x/", "not a url", "http://user:pw@example.com/"}) {
            Res r = api.post(alice, "/api/v1/products/submit", Map.of("url", bad));
            assertThat(r.status()).as(bad).isIn(400, 422);
            assertThat(r.raw()).as(bad).doesNotContain("169.254").doesNotContain("Exception").doesNotContain("at com.");
        }
        storeA.redirect("/hop", "http://169.254.169.254/latest/meta-data/");
        Res redirect = submit(alice, storeA, "/hop");
        assertThat(redirect.status()).isEqualTo(422);
        assertThat(redirect.str("code")).isEqualTo("URL_NOT_ALLOWED");
    }

    @Test
    void unsupportedAndEmptyPagesReturnClearErrors() {
        storeA.json("/json", "{}").html("/blank", "<html><body>nothing here</body></html>").status("/missing", 404).status("/denied", 403);
        assertThat(submit(alice, storeA, "/json").str("code")).isEqualTo("UNSUPPORTED_CONTENT_TYPE");
        assertThat(submit(alice, storeA, "/blank").str("code")).isEqualTo("EXTRACTION_FAILED");
        assertThat(submit(alice, storeA, "/missing").str("code")).isEqualTo("PAGE_NOT_FOUND");
        assertThat(submit(alice, storeA, "/denied").str("code")).isEqualTo("BLOCKED_BY_SITE");
    }

    @Test
    void submissionRequiresAuthenticationButBrowsingDoesNot() {
        assertThat(api.call(HttpMethod.POST, "/api/v1/products/submit", null, Map.of("url", "http://example.com"), Map.of()).status()).isEqualTo(401);
        assertThat(api.get("/api/v1/products").status()).isEqualTo(200);
        assertThat(api.get("/api/v1/categories").json().size()).isGreaterThanOrEqualTo(8);
        assertThat(api.get("/api/v1/ecommerce/providers").json().toString()).contains("SHOPIFY").contains("CREDENTIALS_NOT_CONFIGURED");
    }
}
