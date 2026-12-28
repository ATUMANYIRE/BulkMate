package com.bulkmate.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.bulkmate.support.FlowSupport;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Rate limiting is off in every other test context; this one turns it on with a tiny auth budget. Needs its own context, so it makes no registrations. */
@TestPropertySource(properties = {"bulkmate.rate-limit.enabled=true", "bulkmate.rate-limit.auth-per-minute=3"})
class RateLimitIT extends FlowSupport {
    @Autowired MockMvc mvc;

    private MockHttpServletResponse send(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn().getResponse();
    }

    @Test
    void authEndpointsAreThrottled_andOtherTrafficIsNot() throws Exception {
        String bad = "{\"email\":\"nobody@test.bulkmate.local\",\"password\":\"Wrong-pass-123\"}";
        for (int i = 0; i < 3; i++) {
            assertThat(send(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(bad)).getStatus()).as("attempt " + i).isEqualTo(401);
        }
        MockHttpServletResponse limited = send(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(bad));
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isEqualTo("60");
        assertThat(mapper.readTree(limited.getContentAsString(StandardCharsets.UTF_8)).path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(send(get("/api/v1/groups")).getStatus()).as("the general API has its own bucket").isEqualTo(200);
    }
}
