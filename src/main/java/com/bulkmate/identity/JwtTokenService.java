package com.bulkmate.identity;

import com.bulkmate.common.config.BulkMateProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class JwtTokenService {
    private final JwtEncoder encoder;
    private final BulkMateProperties props;
    private final Clock clock;

    /** Short-lived access token. Roles are deliberately NOT embedded: they are read from the database per request. */
    public String issueAccessToken(User user, boolean mfaVerified) {
        Instant now = Instant.now(clock);
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
                .issuer(props.security().issuer())
                .subject(user.getId().toString())
                .issuedAt(now)
                .expiresAt(now.plus(ttl(user)))
                .id(UUID.randomUUID().toString())
                .claim("typ", "access");
        if (mfaVerified) claims.claim("mfa", true);       // the session presented a second factor; admin APIs can require it
        JwtClaimsSet set = claims.build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), set)).getTokenValue();
    }

    /** Privileged sessions are shorter: a stolen admin token is useful for less time. */
    private java.time.Duration ttl(User user) {
        var t = props.security().accessTtl();
        return user.isAdmin() && props.security().adminAccessTtl().compareTo(t) < 0 ? props.security().adminAccessTtl() : t;
    }

    public long accessTtlSeconds(User user) {
        return ttl(user).toSeconds();
    }
}
