package com.bulkmate.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bulkmate.support.FlowSupport;
import com.bulkmate.support.TestApi.TestUser;
import java.security.Principal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.AbstractMessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;

/** Drives the STOMP inbound security interceptor directly with CONNECT / SUBSCRIBE / SEND frames. */
class WebSocketSecurityIT extends FlowSupport {
    @Autowired @Qualifier("clientInboundChannel") MessageChannel inbound;

    private Message<byte[]> frame(StompCommand cmd, String authHeader, String destination, Principal user) {
        StompHeaderAccessor acc = StompHeaderAccessor.create(cmd);
        acc.setSessionId("test-session");
        if (authHeader != null) acc.addNativeHeader("Authorization", authHeader);
        if (destination != null) acc.setDestination(destination);
        if (user != null) acc.setUser(user);
        acc.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], acc.getMessageHeaders());
    }

    private Message<?> through(Message<byte[]> m) {
        Message<?> cur = m;
        for (ChannelInterceptor i : ((AbstractMessageChannel) inbound).getInterceptors()) {
            cur = i.preSend(cur, inbound);
            if (cur == null) break;
        }
        return cur;
    }

    @Test
    void connect_requiresAValidAccessToken() {
        TestUser u = api.registerVerified("ws");
        assertThatThrownBy(() -> through(frame(StompCommand.CONNECT, null, null, null))).isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.CONNECT, "Bearer not.a.token", null, null))).isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.CONNECT, "Basic abc", null, null))).isInstanceOf(MessagingException.class);

        Message<?> ok = through(frame(StompCommand.CONNECT, "Bearer " + u.token(), null, null));
        Principal p = StompHeaderAccessor.wrap(ok).getUser();
        assertThat(p).as("principal is attached to the session").isNotNull();
        assertThat(p.getName()).isEqualTo(u.id.toString());
    }

    @Test
    void subscriptions_areLimitedToPublicGroupTopicsAndOwnQueue() {
        TestUser org = api.registerVerified("ws-org"), u = api.registerVerified("ws");
        UUID open = openGroup(org, variant(), 10);
        Map<String, Object> draftBody = groupBody(variant(), 10);
        draftBody.put("publish", false);
        UUID draft = openGroup(org, draftBody);
        Principal who = StompHeaderAccessor.wrap(through(frame(StompCommand.CONNECT, "Bearer " + u.token(), null, null))).getUser();

        assertThat(through(frame(StompCommand.SUBSCRIBE, null, "/topic/groups/" + open, who))).isNotNull();
        assertThat(through(frame(StompCommand.SUBSCRIBE, null, "/user/queue/notifications", who))).isNotNull();
        assertThatThrownBy(() -> through(frame(StompCommand.SUBSCRIBE, null, "/topic/groups/" + open, null))).as("anonymous session").isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.SUBSCRIBE, null, "/topic/groups/" + draft, who))).as("drafts are private").isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.SUBSCRIBE, null, "/topic/groups/not-a-uuid", who))).isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.SUBSCRIBE, null, "/topic/admin", who))).isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.SUBSCRIBE, null, "/user/someone-else/queue/notifications", who))).isInstanceOf(MessagingException.class);
        assertThatThrownBy(() -> through(frame(StompCommand.SEND, null, "/topic/groups/" + open, who))).as("clients cannot publish").isInstanceOf(MessagingException.class);
    }
}
