package com.bulkmate.identity;

import com.bulkmate.common.api.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class MfaController {
    private final MfaService mfa;
    private final AuthService auth;
    private final UserRepository users;

    public record CodeRequest(@NotBlank @Pattern(regexp = "\\d{6}", message = "must be the 6-digit code from your authenticator app") String code) {}

    @PostMapping("/api/v1/auth/mfa/enroll")
    public MfaService.Enrollment enroll(@AuthenticationPrincipal AuthenticatedUser me) {
        return mfa.enroll(me.id(), me.email());
    }

    @PostMapping("/api/v1/auth/mfa/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody CodeRequest r) {
        mfa.confirm(me.id(), r.code());
        auth.logoutAll(me.id());          // sessions started before the second factor existed are ended; sign in again with a code
    }

    @GetMapping("/api/v1/auth/mfa")
    public Map<String, Object> status(@AuthenticationPrincipal AuthenticatedUser me) {
        return Map.of("enrolled", mfa.enrolled(me.id()), "available", mfa.configured());
    }

    /** Lost device: a super administrator removes the factor and ends the user's sessions. The user must enrol again. */
    @DeleteMapping("/api/v1/admin/users/{id}/mfa")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reset(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        if (!users.existsById(id)) throw ApiException.notFound("User");
        mfa.reset(me.id(), id);
        auth.logoutAll(id);
    }
}
