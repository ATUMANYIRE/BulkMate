package com.bulkmate.ecommerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ecommerce.NormalizedProduct.NormalizedVariant;
import com.bulkmate.ecommerce.ProductExtractionService.ExtractionResult;
import com.bulkmate.ecommerce.adapters.*;
import com.bulkmate.ecommerce.fetch.*;
import com.bulkmate.support.FakeStore;
import com.bulkmate.support.TestProps;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProductExtractionTest {
    FakeStore store;
    ProductExtractionService service;

    @BeforeEach
    void setUp() {
        store = new FakeStore();
        BulkMateProperties props = TestProps.localStore(false);
        UrlGuard guard = new UrlGuard(props);
        SafeHttpFetcher fetcher = new SafeHttpFetcher(props, guard);
        PoliteFetcher polite = new PoliteFetcher(fetcher, new RobotsPolicy(fetcher, props));
        ObjectMapper om = new ObjectMapper();
        EcommerceProviderRepository repo = mock(EcommerceProviderRepository.class);
        when(repo.findAll()).thenReturn(List.of("GENERIC", "SHOPIFY", "WOOCOMMERCE", "MAGENTO", "BIGCOMMERCE").stream().map(c -> {
            EcommerceProviderEntity e = new EcommerceProviderEntity();
            e.setCode(c);
            e.setEnabled(true);
            return e;
        }).toList());
        ProviderRegistry registry = new ProviderRegistry(List.of(new GenericProvider(), new ShopifyProvider(om), new WooCommerceProvider(om),
                new MagentoProvider(om, props), new BigCommerceProvider(props)), repo, props);
        service = new ProductExtractionService(new ProductUrlResolver(guard, new UrlNormalizer(), polite), new UniversalProductExtractor(),
                new StoreDetector(registry), new ProductNormalizer(Clock.systemUTC()));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    static final String JSON_LD_PAGE = """
            <html><head><title>Omo Auto Detergent 500ml | MegaShop</title>
            <link rel="canonical" href="/p/omo-500">
            <script type="application/ld+json">
            {"@context":"https://schema.org","@type":"Product","name":"Omo Auto Detergent 500ml","brand":{"@type":"Brand","name":"Omo"},
             "sku":"OMO-500","gtin13":"4006381333931","description":"<p>Washes <b>clean</b></p>",
             "image":["https://cdn.example.com/omo.jpg","https://cdn.example.com/omo.jpg","javascript:alert(1)"],
             "offers":{"@type":"Offer","price":"3.00","priceCurrency":"usd","availability":"https://schema.org/InStock"}}
            </script></head><body><h1>Omo Auto Detergent 500ml</h1></body></html>""";

    @Test
    void genericJsonLdProductIsExtractedWithProvenance() {
        store.html("/p/omo-500", JSON_LD_PAGE);
        ExtractionResult r = service.extract(store.url("/p/omo-500?utm_source=mail&fbclid=abc"));
        NormalizedProduct p = r.product();
        assertThat(r.providerCode()).isEqualTo("GENERIC");
        assertThat(p.name()).isEqualTo("Omo Auto Detergent 500ml");
        assertThat(p.brand()).isEqualTo("Omo");
        assertThat(p.description()).isEqualTo("Washes clean");
        assertThat(p.images()).containsExactly("https://cdn.example.com/omo.jpg");       // deduped, non-http dropped
        NormalizedVariant v = p.variants().get(0);
        assertThat(v.price()).isEqualByComparingTo("3.00");
        assertThat(v.currency()).isEqualTo("USD");
        assertThat(v.gtin()).isEqualTo("04006381333931");
        assertThat(v.measureValue()).isEqualByComparingTo("500");
        assertThat(v.measureUnit()).isEqualTo("ML");
        assertThat(v.availability()).isEqualTo("IN_STOCK");
        assertThat(p.familyKey()).isEqualTo("auto detergent");
        assertThat(p.extractionSource()).isEqualTo("JSON_LD");
        assertThat(p.provenance().get("price")).containsEntry("source", "JSON_LD");
        assertThat(p.confidence().doubleValue()).isGreaterThan(0.8);
        assertThat(p.canonicalUrl()).endsWith("/p/omo-500").doesNotContain("utm_").doesNotContain("fbclid");
    }

    @Test
    void shopifyStoreUsesPublicProductEndpointForVariantsAndPrices() {
        store.html("/products/rice", """
                <html><head><script src="https://cdn.shopify.com/s/x.js"></script><title>Rice</title>
                <script>var Shopify = Shopify || {}; Shopify.shop="t.myshopify.com"; Shopify.currency = {"active":"USD","rate":"1.0"};</script></head><body/></html>""");
        store.json("/products/rice.js", """
                {"id":1,"title":"Tilda Basmati Rice","vendor":"Tilda","type":"Grocery","description":"<p>Long grain</p>","tags":["rice"],
                 "images":["//cdn.shopify.com/a.jpg"],"options":[{"name":"Size","position":1,"values":["1kg","5kg"]}],
                 "variants":[{"id":111,"title":"1kg","option1":"1kg","sku":"TIL-1","barcode":"4006381333931","price":450,"available":true},
                             {"id":222,"title":"5kg","option1":"5kg","sku":"TIL-5","barcode":"","price":1900,"available":false}]}""");
        ExtractionResult r = service.extract(store.url("/products/rice?variant=222"));
        NormalizedProduct p = r.product();
        assertThat(r.providerCode()).isEqualTo("SHOPIFY");
        assertThat(r.detectionScore()).isGreaterThanOrEqualTo(0.5);
        assertThat(p.brand()).isEqualTo("Tilda");
        assertThat(p.variants()).hasSize(2);
        assertThat(p.variants().get(0).price()).isEqualByComparingTo("4.50");
        assertThat(p.variants().get(1).price()).isEqualByComparingTo("19.00");
        assertThat(p.variants().get(0).variantKey()).isNotEqualTo(p.variants().get(1).variantKey());   // 1kg and 5kg are different units
        assertThat(p.variants().get(1).measureValue()).isEqualByComparingTo("5000");
        assertThat(p.selectedVariant()).isEqualTo(1);                                                   // ?variant=222
        assertThat(p.variants().get(1).availability()).isEqualTo("OUT_OF_STOCK");
        assertThat(p.images()).containsExactly("https://cdn.shopify.com/a.jpg");
        assertThat(p.extractionSource()).isEqualTo("PLATFORM_API");
    }

    @Test
    void shopifyEndpointFailureFallsBackToPageDataWithAWarning() {
        store.html("/products/mug", """
                <html><head><script src="https://cdn.shopify.com/s/x.js"></script>
                <meta property="og:title" content="Blue Mug"/><meta property="og:price:amount" content="9.99"/><meta property="og:price:currency" content="USD"/>
                </head></html>""").status("/products/mug.js", 404);
        ExtractionResult r = service.extract(store.url("/products/mug"));
        assertThat(r.providerCode()).isEqualTo("SHOPIFY");
        assertThat(r.product().name()).isEqualTo("Blue Mug");
        assertThat(r.product().variants().get(0).price()).isEqualByComparingTo("9.99");
        assertThat(r.product().warnings()).anyMatch(w -> w.contains("Shopify product endpoint unavailable"));
    }

    @Test
    void wooCommerceStoreApiProvidesVariationPrices() {
        store.html("/product/tshirt/", """
                <html><head><meta name="generator" content="WooCommerce 9.1"/><title>T-shirt</title></head>
                <body class="woocommerce single-product"></body></html>""");
        store.json("/wp-json/wc/store/v1/products", """
                [{"id":10,"name":"Cotton T-shirt","sku":"TS","short_description":"<p>Soft</p>","images":[{"src":"https://s.example/t.jpg"}],
                  "categories":[{"name":"Clothing"}],"prices":{"price":"1500","currency_code":"USD","currency_minor_unit":2},
                  "variations":[{"id":11,"attributes":[{"name":"Size","value":"M"}]},{"id":12,"attributes":[{"name":"Size","value":"L"}]}]}]""");
        store.json("/wp-json/wc/store/v1/products/11", "{\"prices\":{\"price\":\"1500\"},\"is_in_stock\":true}");
        store.json("/wp-json/wc/store/v1/products/12", "{\"prices\":{\"price\":\"1700\"},\"is_in_stock\":false}");
        NormalizedProduct p = service.extract(store.url("/product/tshirt/")).product();
        assertThat(p.variants()).hasSize(2);
        assertThat(p.variants().get(0).price()).isEqualByComparingTo("15.00");
        assertThat(p.variants().get(1).price()).isEqualByComparingTo("17.00");
        assertThat(p.variants().get(0).attributes()).containsEntry("size", "m");
        assertThat(p.categoryHint()).isEqualTo("Clothing");
    }

    @Test
    void magentoConfigurableOptionsBecomeVariants() {
        store.html("/jacket.html", """
                <html><head><meta property="og:title" content="Rain Jacket"/><meta property="og:price:currency" content="EUR"/>
                <script type="text/x-magento-init">{"[data-role=swatch-options]":{"Magento_Swatches/js/swatch-renderer":{"jsonConfig":
                {"attributes":{"93":{"id":"93","code":"size","label":"Size","options":[{"id":"1","label":"S"},{"id":"2","label":"M"}]}},
                 "index":{"501":{"93":"1"},"502":{"93":"2"}},"sku":{"501":"RJ-S","502":"RJ-M"},
                 "optionPrices":{"501":{"finalPrice":{"amount":59.9}},"502":{"finalPrice":{"amount":64.9}}}}}}}</script></head></html>""");
        ExtractionResult r = service.extract(store.url("/jacket.html"));
        assertThat(r.providerCode()).isEqualTo("MAGENTO");
        assertThat(r.product().variants()).hasSize(2);
        assertThat(r.product().variants().get(1).price()).isEqualByComparingTo("64.9");
        assertThat(r.product().variants().get(1).sku()).isEqualTo("RJ-M");
        assertThat(r.product().variants().get(0).currency()).isEqualTo("EUR");
    }

    @Test
    void bigCommerceIsDetectedAndEnrichedFromThePage() {
        store.html("/lamp/", """
                <html><head><meta property="og:title" content="Desk Lamp"/><meta property="product:price:amount" content="30"/>
                <link href="https://cdn11.bigcommerce.com/s-abc/stencil/x.css"/><script>var BCData = {"currency":{"code":"USD"}};</script></head>
                <body><dd class="productView-info-value--sku" data-product-sku="LAMP-1">LAMP-1</dd></body></html>""");
        ExtractionResult r = service.extract(store.url("/lamp/"));
        assertThat(r.providerCode()).isEqualTo("BIGCOMMERCE");
        assertThat(r.product().variants().get(0).sku()).isEqualTo("LAMP-1");
        assertThat(r.product().variants().get(0).currency()).isEqualTo("USD");
        assertThat(r.product().variants().get(0).price()).isEqualByComparingTo("30");
    }

    @Test
    void pagesWithoutAnyStructuredDataGetLowConfidenceNotInventedFields() {
        store.html("/misc", "<html><head><title>Fancy Gadget | Gadget World</title></head><body></body></html>");
        NormalizedProduct p = service.extract(store.url("/misc")).product();
        assertThat(p.name()).isEqualTo("Fancy Gadget");
        assertThat(p.variants().get(0).price()).isNull();
        assertThat(p.variants().get(0).currency()).isNull();
        assertThat(p.variants().get(0).gtin()).isNull();
        assertThat(p.brand()).isNull();
        assertThat(p.confidence().doubleValue()).isLessThan(0.15);
        assertThat(p.warnings()).anyMatch(w -> w.contains("page title"));
    }

    @Test
    void aPriceWithoutACurrencyIsDiscarded() {
        store.html("/nocur", "<html><head><meta property=\"og:title\" content=\"Thing\"/><meta property=\"product:price:amount\" content=\"12.00\"/></head></html>");
        NormalizedProduct p = service.extract(store.url("/nocur")).product();
        assertThat(p.variants().get(0).price()).isNull();
        assertThat(p.warnings()).anyMatch(w -> w.contains("without a currency"));
    }

    @Test
    void invalidBarcodesAreDroppedNotTrusted() {
        store.html("/badgtin", """
                <html><head><script type="application/ld+json">{"@type":"Product","name":"Widget","gtin13":"4006381333932","sku":"W1"}</script></head></html>""");
        NormalizedProduct p = service.extract(store.url("/badgtin")).product();
        assertThat(p.variants().get(0).gtin()).isNull();
        assertThat(p.variants().get(0).sku()).isEqualTo("W1");
        assertThat(p.warnings()).anyMatch(w -> w.contains("invalid barcode"));
    }

    @Test
    void emptyPagesFailGracefully() {
        store.html("/empty", "<html><body>Hello</body></html>");
        assertThatThrownBy(() -> service.extract(store.url("/empty"))).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("EXTRACTION_FAILED");
    }

    @Test
    void hostileStructuredDataIsIgnoredNotExecutedOrExploded() {
        String deep = "[".repeat(5000) + "]".repeat(5000);
        store.html("/evil", "<html><head><meta property=\"og:title\" content=\"Safe Product\"/><script type=\"application/ld+json\">" + deep
                + "</script><script>alert(1)</script></head></html>");
        ExtractionResult r = service.extract(store.url("/evil"));
        assertThat(r.product().name()).isEqualTo("Safe Product");
        assertThat(r.product().warnings()).anyMatch(w -> w.contains("unreadable JSON-LD"));
    }

    @Test
    void redirectedShortLinksResolveToTheRealPage() {
        store.redirect("/s/abc", "/p/omo-500").html("/p/omo-500", JSON_LD_PAGE);
        ExtractionResult r = service.extract(store.url("/s/abc"));
        assertThat(r.product().sourceUrl()).endsWith("/p/omo-500");
        assertThat(r.product().name()).contains("Omo");
    }

    @Test
    void canonicalLinksToOtherSitesAreIgnored() {
        store.html("/p", "<html><head><link rel=\"canonical\" href=\"https://evil.example/phish\"/><meta property=\"og:title\" content=\"Thing\"/></head></html>");
        assertThat(service.extract(store.url("/p")).product().canonicalUrl()).startsWith(store.url("/p"));
    }

    @Test
    void nonHtmlAndUnreachableTargetsAreRejectedWithClearCodes() {
        store.json("/api", "{}").status("/missing", 404);
        assertThatThrownBy(() -> service.extract(store.url("/api"))).extracting(e -> ((ApiException) e).getCode()).isEqualTo("UNSUPPORTED_CONTENT_TYPE");
        assertThatThrownBy(() -> service.extract(store.url("/missing"))).extracting(e -> ((ApiException) e).getCode()).isEqualTo("PAGE_NOT_FOUND");
        assertThatThrownBy(() -> service.extract("not a url")).extracting(e -> ((ApiException) e).getCode()).isEqualTo("INVALID_URL");
        assertThatThrownBy(() -> service.extract("http://169.254.169.254/latest/meta-data/")).extracting(e -> ((ApiException) e).getCode()).isEqualTo("URL_NOT_ALLOWED");
    }

    @Test
    void sizesInTitlesProduceDistinctVariantKeysAndSharedFamilyKey() {
        store.html("/rice1", "<html><head><meta property=\"og:title\" content=\"Tilda Basmati Rice 1kg\"/><meta property=\"product:brand\" content=\"Tilda\"/></head></html>");
        store.html("/rice5", "<html><head><meta property=\"og:title\" content=\"Tilda Basmati Rice 5kg\"/><meta property=\"product:brand\" content=\"Tilda\"/></head></html>");
        NormalizedProduct a = service.extract(store.url("/rice1")).product();
        NormalizedProduct b = service.extract(store.url("/rice5")).product();
        assertThat(a.familyKey()).isEqualTo(b.familyKey()).isEqualTo("basmati rice");
        assertThat(a.variants().get(0).variantKey()).isNotEqualTo(b.variants().get(0).variantKey());
    }
}
