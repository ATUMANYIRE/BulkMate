package com.bulkmate.identity;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

public final class AuthDtos {
    private AuthDtos() {}

    public static final String PASSWORD_RULE = "^(?=.*[A-Za-z])(?=.*\\d).+$";
    public static final String PASSWORD_MSG = "Password must be 10-72 characters and contain a letter and a digit";

    public record RegisterRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 10, max = 72, message = PASSWORD_MSG) @Pattern(regexp = PASSWORD_RULE, message = PASSWORD_MSG) String password,
            @NotBlank @Size(max = 100) String displayName,
            @Size(max = 32) String phone,
            @Pattern(regexp = "^[A-Za-z]{2}$", message = "must be a 2-letter ISO country code") String countryCode) {}

    public record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 72) String password,
                               @Size(max = 8) String mfaCode) {
        public LoginRequest(String email, String password) {
            this(email, password, null);
        }
    }

    public record RefreshRequest(@NotBlank @Size(max = 200) String refreshToken) {}

    public record ForgotPasswordRequest(@NotBlank @Email @Size(max = 254) String email) {}

    public record ResetPasswordRequest(
            @NotBlank @Size(max = 200) String token,
            @NotBlank @Size(min = 10, max = 72, message = PASSWORD_MSG) @Pattern(regexp = PASSWORD_RULE, message = PASSWORD_MSG) String newPassword) {}

    public record ChangePasswordRequest(
            @NotBlank @Size(max = 72) String currentPassword,
            @NotBlank @Size(min = 10, max = 72, message = PASSWORD_MSG) @Pattern(regexp = PASSWORD_RULE, message = PASSWORD_MSG) String newPassword) {}

    public record VerifyEmailRequest(@NotBlank @Size(max = 200) String token) {}

    public record UserDto(UUID id, String email, String displayName, String phone, String countryCode, Set<Role> roles,
                          boolean emailVerified, UserStatus status, Instant createdAt) {
        public static UserDto of(User u) {
            return new UserDto(u.getId(), u.getEmail(), u.getDisplayName(), u.getPhone(), u.getCountryCode(),
                    Set.copyOf(u.getRoles()), u.isEmailVerified(), u.getStatus(), u.getCreatedAt());
        }
    }

    public record TokenResponse(String accessToken, String tokenType, long expiresIn, String refreshToken, UserDto user) {}
}
