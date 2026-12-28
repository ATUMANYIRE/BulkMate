package com.bulkmate.ecommerce;

import static org.assertj.core.api.Assertions.assertThat;

import com.bulkmate.ecommerce.fetch.RobotsRules;
import java.math.BigDecimal;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ParsersTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1,299.00|1299.00", "1.299,00|1299.00", "12.50|12.50", "$12|12", "1 299,5|1299.5", "1.299.000|1299000", "12,5|12.5", "1,299|1299", "RWF 4,500|4500"})
    void parsesMarketPriceFormats(String in, String expected) {
        assertThat(PriceParser.parse(in)).isEqualByComparingTo(new BigDecimal(expected));
    }

    @Test
    void priceParserNeverInvents() {
        assertThat(PriceParser.parse(null)).isNull();
        assertThat(PriceParser.parse("call for price")).isNull();
        assertThat(PriceParser.parse("-5")).isEqualByComparingTo("5");   // sign stripped as a non-numeric character: nothing negative is ever returned
    }

    @Test
    void gtinCheckDigitsAndCanonicalForm() {
        assertThat(Gtin.parse("4006381333931").canonical14()).isEqualTo("04006381333931");
        assertThat(Gtin.parse("036000291452").canonical14()).isEqualTo("00036000291452");
        assertThat(Gtin.parse("0036000291452").canonical14()).isEqualTo(Gtin.parse("036000291452").canonical14());   // UPC-A == EAN-13 with leading zero
        assertThat(Gtin.parse("96385074").format()).isEqualTo("EAN_8");
        assertThat(Gtin.parse("4006381333932")).isNull();      // wrong check digit
        assertThat(Gtin.parse("12345")).isNull();
        assertThat(Gtin.parse("abc")).isNull();
    }

    @Test
    void measuresNormaliseToBaseUnitsAndStaySeparate() {
        var kg = MeasureParser.parse("Tilda Basmati Rice 1kg");
        var five = MeasureParser.parse("Tilda Basmati Rice 5 kg");
        assertThat(kg.value()).isEqualByComparingTo("1000");
        assertThat(five.value()).isEqualByComparingTo("5000");
        assertThat(kg.unit()).isEqualTo("G");
        assertThat(MeasureParser.parse("Detergent 500ml").value()).isEqualByComparingTo("500");
        assertThat(MeasureParser.parse("Detergent 2 L").value()).isEqualByComparingTo("2000");
        assertThat(MeasureParser.parse("Detergent 2 L").unit()).isEqualTo("ML");
        assertThat(MeasureParser.parse("Flour 0.5kg").value()).isEqualByComparingTo("500");
        assertThat(MeasureParser.parse("Flour 0,5 kg").value()).isEqualByComparingTo("500");
    }

    @Test
    void packsAndMultipacks() {
        var multi = MeasureParser.parse("Cola 6 x 330ml");
        assertThat(multi.packQuantity()).isEqualTo(6);
        assertThat(multi.value()).isEqualByComparingTo("330");
        assertThat(MeasureParser.parse("Tissue pack of 12").packQuantity()).isEqualTo(12);
        assertThat(MeasureParser.parse("Water 24-pack 500ml").packQuantity()).isEqualTo(24);
        assertThat(MeasureParser.parse("USB cable").hasMeasure()).isFalse();
        assertThat(MeasureParser.parse("Rice 1kg (also 5kg bag)").ambiguous()).isTrue();      // conflicting sizes are not guessed
        assertThat(MeasureParser.parse("Rice 1kg (also 5kg bag)").hasMeasure()).isFalse();
        assertThat(MeasureParser.parse("Coffee 16 oz").unit()).isEqualTo("OZ");              // imperial never converted into metric
    }

    @Test
    void urlNormalizerStripsTrackingAndSortsQuery() {
        UrlNormalizer n = new UrlNormalizer();
        assertThat(n.normalize(URI.create("HTTPS://Shop.Example.com:443/Products/x?utm_source=a&variant=3&fbclid=zz&color=red#frag")).toString())
                .isEqualTo("https://shop.example.com/Products/x?color=red&variant=3");
        assertThat(n.normalize(URI.create("http://shop.example.com:80/p;jsessionid=ABC123?ref=home")).toString()).isEqualTo("http://shop.example.com/p");
        assertThat(UrlNormalizer.queryParam(URI.create("https://a.b/p?variant=77&x=1"), "variant")).isEqualTo("77");
    }

    @Test
    void robotsRulesFollowRfc9309() {
        String body = """
                User-agent: *
                Disallow: /private/
                Disallow: /*?session=
                Allow: /private/public-page
                Disallow: /cart$

                User-agent: BulkMateBot
                Disallow: /blocked-for-us/
                """;
        RobotsRules generic = RobotsRules.parse(body, "someotherbot");
        assertThat(generic.allows("/products/x")).isTrue();
        assertThat(generic.allows("/private/secret")).isFalse();
        assertThat(generic.allows("/private/public-page")).isTrue();       // longer Allow beats shorter Disallow
        assertThat(generic.allows("/a?session=1")).isFalse();
        assertThat(generic.allows("/cart")).isFalse();
        assertThat(generic.allows("/cart/items")).isTrue();                // $ anchors the rule
        RobotsRules ours = RobotsRules.parse(body, "bulkmatebot");
        assertThat(ours.allows("/blocked-for-us/x")).isFalse();
        assertThat(ours.allows("/private/secret")).isTrue();               // the specific group replaces the wildcard group
        assertThat(RobotsRules.parse("User-agent: *\nDisallow:\n", "x").allows("/anything")).isTrue();
        assertThat(RobotsRules.disallowAll().allows("/")).isFalse();
    }
}
