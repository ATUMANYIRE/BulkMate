package com.bulkmate.users;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.domain.Money;
import com.bulkmate.identity.AuthDtos.UserDto;
import com.bulkmate.identity.UserRepository;
import com.bulkmate.users.UserDtos.*;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional
public class UserService {
    private static final int MAX_ADDRESSES = 20;
    private final UserRepository users;
    private final AddressRepository addresses;
    private final UserPreferencesRepository prefs;

    @Transactional(readOnly = true)
    public UserDto profile(UUID userId) {
        return UserDto.of(users.findById(userId).orElseThrow(() -> ApiException.notFound("User")));
    }

    public UserDto updateProfile(UUID userId, UpdateProfileRequest r) {
        var u = users.findById(userId).orElseThrow(() -> ApiException.notFound("User"));
        if (r.displayName() != null) u.setDisplayName(r.displayName().trim());
        if (r.phone() != null) u.setPhone(r.phone());
        if (r.countryCode() != null) u.setCountryCode(r.countryCode().toUpperCase());
        return UserDto.of(u);
    }

    @Transactional(readOnly = true)
    public List<AddressDto> listAddresses(UUID userId) {
        return addresses.findByUserIdOrderByCreatedAtAsc(userId).stream().map(AddressDto::of).toList();
    }

    public AddressDto addAddress(UUID userId, AddressRequest r) {
        if (addresses.countByUserId(userId) >= MAX_ADDRESSES) throw ApiException.unprocessable("TOO_MANY_ADDRESSES", "Address limit reached");
        Address a = new Address();
        a.setUserId(userId);
        boolean first = addresses.countByUserId(userId) == 0;
        apply(a, r);
        if (first || Boolean.TRUE.equals(r.makeDefault())) {
            addresses.clearDefault(userId);
            a.setDefaultAddress(true);
        }
        return AddressDto.of(addresses.save(a));
    }

    public AddressDto updateAddress(UUID userId, UUID id, AddressRequest r) {
        Address a = addresses.findByIdAndUserId(id, userId).orElseThrow(() -> ApiException.notFound("Address"));
        apply(a, r);
        if (Boolean.TRUE.equals(r.makeDefault()) && !a.isDefaultAddress()) {
            addresses.clearDefault(userId);
            a = addresses.findByIdAndUserId(id, userId).orElseThrow();
            apply(a, r);
            a.setDefaultAddress(true);
        }
        return AddressDto.of(addresses.save(a));
    }

    public void deleteAddress(UUID userId, UUID id) {
        addresses.delete(addresses.findByIdAndUserId(id, userId).orElseThrow(() -> ApiException.notFound("Address")));
    }

    /** Owner-scoped lookup used by order checkout; never returns someone else's address. */
    @Transactional(readOnly = true)
    public Address requireOwnedAddress(UUID userId, UUID addressId) {
        return addresses.findByIdAndUserId(addressId, userId).orElseThrow(() -> ApiException.notFound("Address"));
    }

    @Transactional(readOnly = true)
    public java.util.Optional<Address> defaultAddress(UUID userId) {
        return addresses.findByUserIdOrderByCreatedAtAsc(userId).stream().filter(Address::isDefaultAddress).findFirst();
    }

    public PreferencesDto preferences(UUID userId) {
        return PreferencesDto.of(prefsFor(userId));
    }

    public PreferencesDto updatePreferences(UUID userId, PreferencesRequest r) {
        UserPreferences p = prefsFor(userId);
        if (r.emailNotifications() != null) p.setEmailNotifications(r.emailNotifications());
        if (r.inAppNotifications() != null) p.setInAppNotifications(r.inAppNotifications());
        if (r.preferredCurrency() != null) p.setPreferredCurrency(Money.currency(r.preferredCurrency()).getCurrencyCode());
        if (r.locale() != null) p.setLocale(r.locale());
        return PreferencesDto.of(p);
    }

    /** Preferences are created lazily with defaults the first time they are needed. */
    public UserPreferences prefsFor(UUID userId) {
        return prefs.findByUserId(userId).orElseGet(() -> {
            prefs.insertDefault(UUID.randomUUID(), userId);   // no-op when a concurrent caller won; the re-read then sees its row
            return prefs.findByUserId(userId).orElseThrow();
        });
    }

    private void apply(Address a, AddressRequest r) {
        a.setLabel(r.label());
        a.setRecipientName(r.recipientName().trim());
        a.setLine1(r.line1().trim());
        a.setLine2(r.line2());
        a.setCity(r.city().trim());
        a.setRegion(r.region());
        a.setPostalCode(r.postalCode());
        a.setCountryCode(r.countryCode().toUpperCase());
        a.setPhone(r.phone());
    }
}
