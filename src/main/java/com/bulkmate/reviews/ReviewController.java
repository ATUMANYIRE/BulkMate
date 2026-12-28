package com.bulkmate.reviews;

import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.reviews.ReviewService.*;
import jakarta.validation.Valid;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ReviewController {
    private final ReviewService reviews;

    @PostMapping("/orders/{orderId}/review")
    @ResponseStatus(HttpStatus.CREATED)
    public ReviewDto create(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID orderId, @Valid @RequestBody ReviewRequest r) {
        return reviews.create(me.id(), orderId, r);
    }

    @GetMapping("/suppliers/{supplierId}/reviews")
    public PageResponse<ReviewDto> forSupplier(@PathVariable UUID supplierId, Pageable p) {
        return reviews.forSupplier(supplierId, SortGuard.apply(p, Map.of("createdAt", "createdAt", "rating", "rating"), Sort.by(Sort.Direction.DESC, "createdAt")));
    }
}
