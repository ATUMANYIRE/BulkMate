package com.bulkmate.users;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;

public final class UserDtos {
    private UserDtos() {}

    public record UpdateProfileRequest(
            @Size(min = 1, max = 100) String displayName,
            @Size(max = 32) String phone,
            @Pattern(regexp = "^[A-Za-z]{2}$", message = "must be a 2-letter ISO country code") String countryCode) {}

    public record AddressRequest(
            @Size(max = 50) String label,
            @NotBlank @Size(max = 100) String recipientName,
            @NotBlank @Size(max = 200) String line1,
            @Size(max = 200) String line2,
            @NotBlank @Size(max = 100) String city,
            @Size(max = 100) String region,
            @Size(max = 20) String postalCode,
            @NotBlank @Pattern(regexp = "^[A-Za-z]{2}$", message = "must be a 2-letter ISO country code") String countryCode,
            @Size(max = 32) String phone,
            Boolean makeDefault) {}

    public record AddressDto(UUID id, String label, String recipientName, String line1, String line2, String city,
                             String region, String postalCode, String countryCode, String phone, boolean isDefault) {
        static AddressDto of(Address a) {
            return new AddressDto(a.getId(), a.getLabel(), a.getRecipientName(), a.getLine1(), a.getLine2(), a.getCity(),
                    a.getRegion(), a.getPostalCode(), a.getCountryCode(), a.getPhone(), a.isDefaultAddress());
        }
    }

    public record PreferencesRequest(
            Boolean emailNotifications,
            Boolean inAppNotifications,
            @Pattern(regexp = "^[A-Za-z]{3}$", message = "must be a 3-letter ISO currency code") String preferredCurrency,
            @Pattern(regexp = "^[a-z]{2}(-[A-Za-z]{2,4})?$", message = "must be a locale like en or en-US") String locale) {}

    public record PreferencesDto(boolean emailNotifications, boolean inAppNotifications, String preferredCurrency, String locale) {
        static PreferencesDto of(UserPreferences p) {
            return new PreferencesDto(p.isEmailNotifications(), p.isInAppNotifications(), p.getPreferredCurrency(), p.getLocale());
        }
    }
}
