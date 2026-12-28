package com.bulkmate.support;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.bulkmate.common.mail.EmailMessage;
import com.bulkmate.common.mail.SimulatedEmailSender;
import com.bulkmate.outbox.OutboxProcessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Thin MockMvc wrapper: every call returns status + parsed JSON so tests read like API transcripts. */
@Component
@RequiredArgsConstructor
public class TestApi {
    public static final String PASSWORD = "Sup3rSecret-pass";
    private final MockMvc mvc;
    private final ObjectMapper mapper;
    private final SimulatedEmailSender emails;
    private final MutableClock clock;
    private final OutboxProcessor outbox;

    public record Res(int status, JsonNode json, String raw) {
        public String str(String field) {
            return json.path(field).asText();
        }

        public UUID id() {
            return UUID.fromString(json.path("id").asText());
        }
    }

    /** A registered user whose bearer token is transparently refreshed if the test clock jumped since it was issued. */
    public class TestUser {
        public final String email;
        public final UUID id;
        private String token;
        private long tokenOffset;

        TestUser(String email, UUID id, String token) {
            this.email = email;
            this.id = id;
            this.token = token;
            this.tokenOffset = clock.offset();
        }

        public String token() {
            if (tokenOffset != clock.offset()) {
                Res r = call(HttpMethod.POST, "/api/v1/auth/login", null, Map.of("email", email, "password", PASSWORD), Map.of());
                token = r.str("accessToken");
                tokenOffset = clock.offset();
            }
            return token;
        }
    }

    public TestUser registerVerified(String prefix) {
        TestUser u = register(prefix);
        verifyEmail(u.email);
        return u;
    }

    public TestUser register(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.bulkmate.local";
        Res r = call(HttpMethod.POST, "/api/v1/auth/register", null,
                Map.of("email", email, "password", PASSWORD, "displayName", prefix + " Tester", "countryCode", "RW"), Map.of());
        if (r.status() != 201) throw new IllegalStateException("register failed: " + r.raw());
        return new TestUser(email, UUID.fromString(r.json().at("/user/id").asText()), r.str("accessToken"));
    }

    public void verifyEmail(String email) {
        String token = latestToken(email, "verify-email");
        Res r = call(HttpMethod.POST, "/api/v1/auth/verify-email", null, Map.of("token", token), Map.of());
        if (r.status() != 204) throw new IllegalStateException("verify failed: " + r.raw());
    }

    public String latestToken(String email, String path) {
        for (EmailMessage m : emails.messages()) {
            if (m.to().equalsIgnoreCase(email) && m.body().contains("/" + path + "?token=")) {
                Matcher mt = Pattern.compile(path + "\\?token=([A-Za-z0-9_-]+)").matcher(m.body());
                if (mt.find()) return mt.group(1);
            }
        }
        throw new IllegalStateException("no " + path + " e-mail for " + email);
    }

    public Res get(TestUser u, String path) { return call(HttpMethod.GET, path, u, null, Map.of()); }
    public Res get(String path) { return call(HttpMethod.GET, path, null, null, Map.of()); }
    public Res post(TestUser u, String path, Object body) { return call(HttpMethod.POST, path, u, body, Map.of()); }
    public Res post(TestUser u, String path, Object body, String idemKey) { return call(HttpMethod.POST, path, u, body, Map.of("Idempotency-Key", idemKey)); }
    public Res put(TestUser u, String path, Object body) { return call(HttpMethod.PUT, path, u, body, Map.of()); }
    public Res patch(TestUser u, String path, Object body) { return call(HttpMethod.PATCH, path, u, body, Map.of()); }
    public Res delete(TestUser u, String path) { return call(HttpMethod.DELETE, path, u, null, Map.of()); }

    public Res call(HttpMethod method, String path, TestUser u, Object body, Map<String, String> headers) {
        return callWithToken(method, path, u == null ? null : u.token(), body, headers);
    }

    public Res callWithToken(HttpMethod method, String path, String token, Object body, Map<String, String> headers) {
        try {
            MockHttpServletRequestBuilder b = request(method, path).accept(MediaType.APPLICATION_JSON);
            if (token != null) b.header("Authorization", "Bearer " + token);
            headers.forEach(b::header);
            if (body != null) b.contentType(MediaType.APPLICATION_JSON).content(body instanceof String s ? s : mapper.writeValueAsString(body));
            outbox.drain();      // the background worker is off in tests: run whatever earlier requests queued, so each call sees a settled system
            MvcResult r = mvc.perform(b).andReturn();
            outbox.drain();      // ...and whatever this request queued, so the next read (API or direct SQL) sees its effects
            String raw = r.getResponse().getContentAsString();
            JsonNode json = raw.isBlank() ? mapper.createObjectNode() : mapper.readTree(raw);
            return new Res(r.getResponse().getStatus(), json, raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public Res rawPost(String path, String rawBody, Map<String, String> headers) {
        try {
            MockHttpServletRequestBuilder b = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON).content(rawBody);
            headers.forEach(b::header);
            outbox.drain();
            MvcResult r = mvc.perform(b).andReturn();
            outbox.drain();
            String raw = r.getResponse().getContentAsString();
            return new Res(r.getResponse().getStatus(), raw.isBlank() ? mapper.createObjectNode() : mapper.readTree(raw), raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
