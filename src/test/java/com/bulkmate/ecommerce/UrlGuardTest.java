package com.bulkmate.ecommerce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.ecommerce.fetch.GuardedDnsResolver;
import com.bulkmate.ecommerce.fetch.UrlGuard;
import com.bulkmate.support.TestProps;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UrlGuardTest {
    private final UrlGuard guard = new UrlGuard(TestProps.strict());

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1/", "http://localhost/admin", "http://LOCALHOST./", "http://[::1]/", "http://[::ffff:127.0.0.1]/",
            "http://10.0.0.5/", "http://172.16.3.4/", "http://192.168.1.1/", "http://169.254.169.254/latest/meta-data/",
            "http://metadata.google.internal/computeMetadata/v1/", "http://100.100.100.200/", "http://0.0.0.0/", "http://[fd00::1]/",
            "http://[fe80::1]/", "http://[::ffff:169.254.169.254]/", "http://[64:ff9b::7f00:1]/", "http://[2002:7f00:1::]/",
            "http://2130706433/", "http://0x7f.0.0.1/", "http://017700000001/", "http://127.1/", "http://intranet/", "http://printer.local/",
            "http://service.internal/", "http://192.0.0.192/", "http://198.18.0.1/", "http://255.255.255.255/", "http://224.0.0.1/"})
    void blocksInternalAndObfuscatedTargets(String url) {
        assertThatThrownBy(() -> guard.validate(url)).isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isIn("URL_NOT_ALLOWED", "INVALID_URL");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.com/a", "file:///etc/passwd", "gopher://example.com/", "javascript:alert(1)", "data:text/html,hi", "//example.com/x", "example.com", "", "   ", "http://"})
    void rejectsNonHttpSchemesAndGarbage(String url) {
        assertThatThrownBy(() -> guard.validate(url)).isInstanceOf(ApiException.class);
    }

    @Test
    void rejectsCredentialsPortsAndOverlongUrls() {
        assertThatThrownBy(() -> guard.validate("http://user:pw@example.com/")).hasMessageContaining("credentials");
        assertThatThrownBy(() -> guard.validate("http://example.com:8080/")).hasMessageContaining("Port 8080");
        assertThatThrownBy(() -> guard.validate("http://example.com:22/")).hasMessageContaining("Port 22");
        assertThatThrownBy(() -> guard.validate("https://example.com/" + "a".repeat(2100))).hasMessageContaining("too long");
    }

    @Test
    void acceptsOrdinaryPublicStoreUrlsAndStripsFragments() {
        assertThat(guard.validate("https://shop.example.com/products/rice-5kg?variant=12#reviews").toString())
                .isEqualTo("https://shop.example.com/products/rice-5kg?variant=12");
        assertThat(guard.validate("http://example.com").getPath()).isEqualTo("/");
        assertThat(guard.validate("https://93.184.216.34/p").getHost()).isEqualTo("93.184.216.34");
        assertThat(guard.validate("https://bücher.example/p").getHost()).isEqualTo("xn--bcher-kva.example");
    }

    @Test
    void addressClassification() throws Exception {
        for (String ip : List.of("8.8.8.8", "1.1.1.1", "93.184.216.34", "2606:4700:4700::1111")) {
            assertThat(UrlGuard.isPublic(InetAddress.getByName(ip))).as(ip).isTrue();
        }
        for (String ip : List.of("127.0.0.1", "10.1.1.1", "172.31.255.255", "192.168.0.1", "169.254.169.254", "100.64.0.1", "0.1.2.3", "::1", "fc00::1", "fe80::abcd", "2001:db8::1", "2001:0:4136:e378:8000:63bf:3fff:fdd2")) {
            assertThat(UrlGuard.isPublic(InetAddress.getByName(ip))).as(ip).isFalse();
        }
    }

    @Test
    void resolverValidatesTheSameAddressesTheClientConnectsTo() throws Exception {
        // DNS rebinding: the first answer is public, the second (attacker flips the record) is the metadata service.
        AtomicInteger calls = new AtomicInteger();
        GuardedDnsResolver resolver = new GuardedDnsResolver(guard, host -> calls.getAndIncrement() == 0
                ? new InetAddress[]{addr(8, 8, 8, 8)} : new InetAddress[]{addr(169, 254, 169, 254)});
        assertThat(resolver.resolve("evil.example")).hasSize(1);
        assertThatThrownBy(() -> resolver.resolve("evil.example")).isInstanceOf(GuardedDnsResolver.BlockedAddressException.class);
    }

    @Test
    void resolverRefusesHostsWithAnyPrivateAnswer() {
        GuardedDnsResolver resolver = new GuardedDnsResolver(guard, host -> new InetAddress[]{addr(8, 8, 8, 8), addr(10, 0, 0, 1)});
        assertThatThrownBy(() -> resolver.resolve("mixed.example")).isInstanceOf(GuardedDnsResolver.BlockedAddressException.class);
    }

    @Test
    void trustedHostsMayResolveToLoopbackButNothingElseMay() throws Exception {
        UrlGuard trusting = new UrlGuard(TestProps.localStore(false));
        GuardedDnsResolver resolver = new GuardedDnsResolver(trusting, host -> new InetAddress[]{addr(127, 0, 0, 1)});
        assertThat(resolver.resolve("127.0.0.1")).hasSize(1);
        assertThatThrownBy(() -> resolver.resolve("other.example")).isInstanceOf(GuardedDnsResolver.BlockedAddressException.class);
        assertThatThrownBy(() -> trusting.validate("http://169.254.169.254/")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> trusting.validate("http://10.0.0.1/")).isInstanceOf(ApiException.class);
    }

    private static InetAddress addr(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[]{(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
