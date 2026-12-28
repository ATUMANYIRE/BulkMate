package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.TestUser;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Cross-cutting HTTP hardening: body limits, error hygiene, headers, CORS, token tampering (throttling is in RateLimitIT). */
class SecurityHardeningIT extends FlowSupport {
    @Autowired MockMvc mvc;

    private MockHttpServletResponse send(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse();
    }

    private static String body(MockHttpServletResponse r) throws Exception {
        return r.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void oversizedBodiesAreRejectedBeforeAnythingReadsThem() throws Exception {
        String huge = "{\"x\":\"" + "a".repeat(1_048_576) + "\"}";
        MockHttpServletResponse r = send(post("/api/v1/groups").contentType(MediaType.APPLICATION_JSON).content(huge));
        assertThat(r.getStatus()).isEqualTo(413);
        assertThat(mapper.readTree(body(r)).path("code").asText()).isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @Test
    void everyFailureHasOneShape_andLeaksNothing() throws Exception {
        String token = api.registerVerified("hardening").token();
        record Probe(String name, MockHttpServletRequestBuilder req, int status) {}
        List<Probe> probes = List.of(
                new Probe("bad uuid", get("/api/v1/groups/not-a-uuid"), 400),
                new Probe("malformed json", post("/api/v1/groups").contentType(MediaType.APPLICATION_JSON).content("{broken"), 400),
                new Probe("wrong content type", post("/api/v1/groups").contentType(MediaType.TEXT_PLAIN).content("hi"), 415),
                new Probe("wrong method", delete("/api/v1/groups"), 405),
                new Probe("unknown route", get("/api/v1/definitely-not-here"), 404),
                new Probe("unknown group", get("/api/v1/groups/00000000-0000-0000-0000-000000000001"), 404),
                new Probe("empty object", post("/api/v1/groups").contentType(MediaType.APPLICATION_JSON).content("{}"), 400),
                new Probe("not an admin", get("/api/v1/admin/users"), 403));
        for (Probe p : probes) {
            MockHttpServletResponse r = send(p.req().accept(MediaType.APPLICATION_JSON).header("Authorization", "Bearer " + token));
            String raw = body(r);
            assertThat(r.getStatus()).as(p.name() + ": " + raw).isEqualTo(p.status());
            JsonNode j = mapper.readTree(raw);
            assertThat(j.path("code").asText()).as(p.name()).isNotBlank();
            assertThat(j.path("status").asInt()).as(p.name()).isEqualTo(p.status());
            assertThat(j.path("requestId").asText()).as(p.name()).isNotBlank();
            assertThat(raw).as(p.name()).doesNotContain("Exception", "org.springframework", "com.bulkmate", "hibernate", "\tat ", "SELECT ");
        }
    }

    @Test
    void hostileQueryParametersAreHarmless() throws Exception {
        for (String q : List.of("q=%27%20OR%201%3D1%20--", "sort=password,desc", "sort=id;drop%20table%20users", "size=100000", "page=-5", "size=-1", "minPrice=abc")) {
            MockHttpServletResponse r = send(get("/api/v1/groups?" + q));
            assertThat(r.getStatus()).as(q).isLessThan(500);
            if (r.getStatus() == 200) assertThat(mapper.readTree(body(r)).path("size").asInt()).as(q).isLessThanOrEqualTo(100);
        }
    }

    @Test
    void responsesCarryDefensiveHeaders_andRequestIds() throws Exception {
        MockHttpServletResponse r = send(get("/api/v1/groups").header("X-Request-Id", "req-12345678"));
        assertThat(r.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(r.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(r.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(r.getHeader("Content-Security-Policy")).isEqualTo("default-src 'none'; frame-ancestors 'none'");
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        assertThat(r.getHeader("X-Request-Id")).as("well-formed ids are echoed").isEqualTo("req-12345678");
        String replaced = send(get("/api/v1/groups").header("X-Request-Id", "x y\"z")).getHeader("X-Request-Id");
        assertThat(replaced).as("malformed ids are replaced").isNotEqualTo("x y\"z").hasSizeGreaterThanOrEqualTo(8);
    }

    @Test
    void corsOnlyAllowsConfiguredOrigins() throws Exception {
        MockHttpServletResponse evil = send(options("/api/v1/groups").header("Origin", "https://evil.example").header("Access-Control-Request-Method", "GET"));
        assertThat(evil.getStatus()).isEqualTo(403);
        assertThat(evil.getHeader("Access-Control-Allow-Origin")).isNull();
        MockHttpServletResponse ok = send(options("/api/v1/groups").header("Origin", "http://localhost:3000").header("Access-Control-Request-Method", "GET"));
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(ok.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://localhost:3000");
    }

    @Test
    void protectedRoutesNeedAGenuineToken() throws Exception {
        assertThat(send(get("/api/v1/users/me")).getStatus()).isEqualTo(401);
        TestUser u = api.registerVerified("tamper");
        String good = u.token();
        assertThat(send(get("/api/v1/users/me").header("Authorization", "Bearer " + good)).getStatus()).isEqualTo(200);
        String[] parts = good.split("\\.");
        String flipped = parts[0] + "." + parts[1] + "." + (parts[2].charAt(0) == 'A' ? "B" : "A") + parts[2].substring(1);
        assertThat(send(get("/api/v1/users/me").header("Authorization", "Bearer " + flipped)).getStatus()).as("signature changed").isEqualTo(401);
        Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
        String none = e.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "." + parts[1] + ".";
        assertThat(send(get("/api/v1/users/me").header("Authorization", "Bearer " + none)).getStatus()).as("alg=none").isEqualTo(401);
        assertThat(send(get("/api/v1/users/me").header("Authorization", "Bearer garbage")).getStatus()).isEqualTo(401);
        assertThat(send(get("/api/v1/users/me").header("Authorization", "Basic dXNlcjpwYXNz")).getStatus()).as("wrong scheme").isEqualTo(401);
        assertThat(send(get("/actuator/metrics")).getStatus()).as("metrics are admin only").isEqualTo(401);
        assertThat(send(get("/actuator/env")).getStatus()).as("env is never exposed").isIn(401, 404);
        assertThat(send(get("/actuator/health")).getStatus()).isEqualTo(200);
    }

    @Test
    void openApiDocumentIsServed() throws Exception {
        MockHttpServletResponse r = send(get("/v3/api-docs"));
        assertThat(r.getStatus()).isEqualTo(200);
        JsonNode doc = mapper.readTree(body(r));
        assertThat(doc.path("openapi").asText()).startsWith("3.");
        assertThat(doc.path("paths").has("/api/v1/groups")).isTrue();
        assertThat(doc.path("paths").has("/api/v1/payments/webhooks/{provider}")).isTrue();
    }
}
