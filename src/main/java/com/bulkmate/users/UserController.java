package com.bulkmate.users;

import com.bulkmate.identity.AuthDtos.UserDto;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.users.UserDtos.*;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users/me")
@RequiredArgsConstructor
public class UserController {
    private final UserService service;

    @GetMapping
    public UserDto profile(@AuthenticationPrincipal AuthenticatedUser me) {
        return service.profile(me.id());
    }

    @PatchMapping
    public UserDto update(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody UpdateProfileRequest r) {
        return service.updateProfile(me.id(), r);
    }

    @GetMapping("/addresses")
    public List<AddressDto> addresses(@AuthenticationPrincipal AuthenticatedUser me) {
        return service.listAddresses(me.id());
    }

    @PostMapping("/addresses")
    @ResponseStatus(HttpStatus.CREATED)
    public AddressDto addAddress(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody AddressRequest r) {
        return service.addAddress(me.id(), r);
    }

    @PutMapping("/addresses/{id}")
    public AddressDto updateAddress(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id, @Valid @RequestBody AddressRequest r) {
        return service.updateAddress(me.id(), id, r);
    }

    @DeleteMapping("/addresses/{id}")
    public ResponseEntity<Void> deleteAddress(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        service.deleteAddress(me.id(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/preferences")
    public PreferencesDto preferences(@AuthenticationPrincipal AuthenticatedUser me) {
        return service.preferences(me.id());
    }

    @PutMapping("/preferences")
    public PreferencesDto updatePreferences(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody PreferencesRequest r) {
        return service.updatePreferences(me.id(), r);
    }
}
