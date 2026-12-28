package com.bulkmate.notifications;

import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.groups.GroupStatus;
import com.bulkmate.identity.UserJwtAuthenticationConverter;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

/**
 * STOMP over WebSocket at /ws. CONNECT must carry "Authorization: Bearer <access token>" (same token as the REST API, re-validated against the
 * database). Clients may subscribe to /topic/groups/{id} (public aggregates) and their own /user/queue/notifications, and cannot send application messages.
 */
@Configuration
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {
    private final BulkMateProperties props;
    private final JwtDecoder decoder;
    private final UserJwtAuthenticationConverter converter;
    private final BuyingGroupRepository groups;

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws").setAllowedOriginPatterns(props.security().allowedOrigins().toArray(new String[0]));
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic", "/queue");
        registry.setUserDestinationPrefix("/user");
        registry.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                StompHeaderAccessor acc = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (acc == null || acc.getCommand() == null) return message;
                switch (acc.getCommand()) {
                    case CONNECT -> acc.setUser(authenticate(acc.getFirstNativeHeader("Authorization")));
                    case SUBSCRIBE -> authorizeSubscription(acc);
                    case SEND -> throw new MessagingException("Clients cannot publish messages");
                    default -> { }
                }
                return message;
            }
        });
    }

    private Authentication authenticate(String header) {
        if (header == null || !header.startsWith("Bearer ")) throw new MessagingException("Authentication required");
        try {
            return converter.convert(decoder.decode(header.substring(7).trim()));
        } catch (RuntimeException e) {
            throw new MessagingException("Invalid or expired token");
        }
    }

    private void authorizeSubscription(StompHeaderAccessor acc) {
        if (acc.getUser() == null) throw new MessagingException("Authentication required");
        String dest = acc.getDestination() == null ? "" : acc.getDestination();
        if (dest.equals("/user/queue/notifications")) return;
        if (dest.startsWith("/topic/groups/")) {
            try {
                UUID id = UUID.fromString(dest.substring("/topic/groups/".length()));
                if (groups.findById(id).filter(g -> g.getStatus() != GroupStatus.DRAFT).isPresent()) return;
            } catch (IllegalArgumentException ignored) {
                // falls through to rejection
            }
        }
        throw new MessagingException("Subscription not permitted");
    }
}
