package com.bulkmate.identity;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.authentication.AbstractAuthenticationToken;

/** Turns a verified JWT into a principal using the CURRENT database state (suspension, role changes, revocation). */
@Component
@RequiredArgsConstructor
public class UserJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {
    public static final String MFA_VERIFIED = "MFA_VERIFIED";
    private final UserRepository users;

    @Override
    @Transactional(readOnly = true)
    public AbstractAuthenticationToken convert(Jwt jwt) {
        User u = users.findById(UUID.fromString(jwt.getSubject())).orElseThrow(this::invalid);
        if (u.getStatus() != UserStatus.ACTIVE) throw invalid();
        Instant validAfter = u.getTokensValidAfter();
        if (validAfter != null && jwt.getIssuedAt().isBefore(validAfter.truncatedTo(ChronoUnit.SECONDS))) throw invalid();
        var principal = new AuthenticatedUser(u.getId(), u.getEmail(), Set.copyOf(u.getRoles()), u.isEmailVerified());
        var authorities = new java.util.ArrayList<org.springframework.security.core.GrantedAuthority>(principal.roles().stream().map(r -> new SimpleGrantedAuthority("ROLE_" + r.name())).toList());
        if (Boolean.TRUE.equals(jwt.getClaim("mfa"))) authorities.add(new SimpleGrantedAuthority(MFA_VERIFIED));
        return new UsernamePasswordAuthenticationToken(principal, jwt, authorities);
    }

    private OAuth2AuthenticationException invalid() {
        return new OAuth2AuthenticationException(new OAuth2Error("invalid_token", "Token is no longer valid", null));
    }
}
