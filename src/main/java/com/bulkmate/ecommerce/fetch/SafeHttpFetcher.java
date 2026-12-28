package com.bulkmate.ecommerce.fetch;

import com.bulkmate.common.config.BulkMateProperties;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * The only component allowed to talk to third-party sites. Enforces: http(s) only, public addresses only (checked at
 * connect time), manual redirect validation, timeouts, response size cap on the DECODED stream (zip-bomb safe),
 * content-type allow-list, no cookies, no credentials, no proxies. Does not attempt to bypass blocks or CAPTCHAs.
 */
@Slf4j
@Component
public class SafeHttpFetcher {
    public enum Accept {
        HTML("text/html,application/xhtml+xml;q=0.9,*/*;q=0.1"),
        JSON("application/json"),
        TEXT("text/plain,text/*;q=0.5");

        final String header;

        Accept(String header) {
            this.header = header;
        }

        boolean allows(String mime) {
            if (mime == null) return this == TEXT;
            return switch (this) {
                case HTML -> mime.equals("text/html") || mime.equals("application/xhtml+xml");
                case JSON -> mime.equals("application/json") || mime.equals("text/json") || mime.endsWith("+json");
                case TEXT -> mime.startsWith("text/");
            };
        }
    }

    private final BulkMateProperties.Fetch cfg;
    private final UrlGuard guard;
    private final CloseableHttpClient client;

    public SafeHttpFetcher(BulkMateProperties props, UrlGuard guard) {
        this.cfg = props.fetch();
        this.guard = guard;
        var cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new GuardedDnsResolver(guard))
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(cfg.connectTimeout()))
                        .setSocketTimeout(Timeout.of(cfg.readTimeout())).build())
                .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(Timeout.of(cfg.readTimeout())).build())
                .setMaxConnTotal(64).setMaxConnPerRoute(4).build();
        this.client = HttpClients.custom()
                .setConnectionManager(cm)
                .setUserAgent(cfg.userAgent())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setRedirectsEnabled(false)                       // redirects are followed manually so every hop is validated
                        .setConnectionRequestTimeout(Timeout.of(cfg.connectTimeout()))
                        .setResponseTimeout(Timeout.of(cfg.readTimeout())).build())
                .disableCookieManagement()
                .disableAuthCaching()
                .disableAutomaticRetries()
                .evictIdleConnections(org.apache.hc.core5.util.TimeValue.ofSeconds(30))
                .build();
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }

    public FetchedPage get(String url, Accept accept) {
        return get(url, accept, u -> {});
    }

    /** @param hopCheck invoked with every URL (first request and each redirect target) BEFORE it is requested. */
    public FetchedPage get(String url, Accept accept, Consumer<URI> hopCheck) {
        URI current = guard.validate(url);
        List<URI> chain = new ArrayList<>();
        long deadline = System.nanoTime() + cfg.totalTimeout().toNanos();
        for (int hop = 0; ; hop++) {
            if (hop > cfg.maxRedirects()) throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "TOO_MANY_REDIRECTS", "Too many redirects");
            hopCheck.accept(current);
            final URI target = current;
            Raw raw;
            try {
                raw = client.execute(new HttpGet(target) {{
                    setHeader("Accept", accept.header);
                    setHeader("Accept-Language", "en");
                }}, resp -> read(resp, target, accept, deadline));
            } catch (FetchException e) {
                throw e;
            } catch (GuardedDnsResolver.BlockedAddressException e) {
                throw FetchException.notAllowed("URL points to a non-public address");
            } catch (java.net.UnknownHostException e) {
                throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "HOST_NOT_FOUND", "The host could not be resolved");
            } catch (SocketTimeoutException e) {
                throw new FetchException(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", "The store did not respond in time");
            } catch (SSLException e) {
                throw new FetchException(HttpStatus.BAD_GATEWAY, "TLS_ERROR", "Secure connection to the store failed");
            } catch (ConnectException e) {
                throw new FetchException(HttpStatus.BAD_GATEWAY, "UPSTREAM_UNREACHABLE", "Could not connect to the store");
            } catch (IOException e) {
                log.debug("fetch I/O failure: {}", e.getClass().getSimpleName());
                throw new FetchException(HttpStatus.BAD_GATEWAY, "UPSTREAM_ERROR", "Failed to read the store response");
            }
            if (raw.redirect() == null) {
                return new FetchedPage(target, raw.status(), raw.contentType(), raw.body(), raw.charset(), List.copyOf(chain));
            }
            URI next;
            try {
                next = guard.validate(target.resolve(raw.redirect()).toString());
            } catch (IllegalArgumentException e) {
                throw FetchException.invalidUrl("Invalid redirect target");
            }
            if ("https".equals(target.getScheme()) && "http".equals(next.getScheme())) {
                throw FetchException.notAllowed("Redirect downgrades from https to http");
            }
            chain.add(next);
            current = next;
        }
    }

    private record Raw(int status, String redirect, String contentType, byte[] body, Charset charset) {}

    private Raw read(ClassicHttpResponse resp, URI uri, Accept accept, long deadline) throws IOException {
        int status = resp.getCode();
        if (status >= 300 && status < 400 && status != 304) {
            Header loc = resp.getFirstHeader("Location");
            if (loc == null || loc.getValue().isBlank()) throw new FetchException(HttpStatus.BAD_GATEWAY, "UPSTREAM_ERROR", "Redirect without target", status);
            return new Raw(status, loc.getValue(), null, null, null);
        }
        if (status == 401 || status == 403 || status == 429 || status == 451 || status == 503) {
            // Access control or anti-bot protection: we respect it and do not retry or work around it.
            throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "BLOCKED_BY_SITE", "The store does not allow automated access to this page", status);
        }
        if (status == 404 || status == 410) throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "PAGE_NOT_FOUND", "The page was not found", status);
        if (status >= 400) throw new FetchException(HttpStatus.BAD_GATEWAY, "UPSTREAM_ERROR", "The store returned an error (" + status + ")", status);
        HttpEntity entity = resp.getEntity();
        if (entity == null) throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "EMPTY_RESPONSE", "The store returned no content", status);
        ContentType ct = ContentType.parseLenient(entity.getContentType());
        String mime = ct == null || ct.getMimeType() == null ? null : ct.getMimeType().toLowerCase(Locale.ROOT);
        if (!accept.allows(mime)) {
            throw new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "UNSUPPORTED_CONTENT_TYPE", "The URL does not return a supported document type", status);
        }
        long max = cfg.maxBytes();
        if (entity.getContentLength() > max) throw tooLarge();
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(64 * 1024, max));
        byte[] buf = new byte[8192];
        try (InputStream in = entity.getContent()) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (out.size() + n > max) throw tooLarge();
                out.write(buf, 0, n);
                if (System.nanoTime() > deadline) throw new FetchException(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT", "The store responded too slowly");
            }
        }
        return new Raw(status, null, mime, out.toByteArray(), ct == null ? null : ct.getCharset());
    }

    private static FetchException tooLarge() {
        return new FetchException(HttpStatus.UNPROCESSABLE_ENTITY, "RESPONSE_TOO_LARGE", "The page is too large to process");
    }
}
