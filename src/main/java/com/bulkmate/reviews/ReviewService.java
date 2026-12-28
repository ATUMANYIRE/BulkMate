package com.bulkmate.reviews;

import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.groups.GroupRepositories.BuyingGroupRepository;
import com.bulkmate.orders.CustomerOrder;
import com.bulkmate.orders.OrderRepositories.OrderRepository;
import com.bulkmate.suppliers.SupplierRepositories.SupplierRepository;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Only buyers of a delivered order can rate the supplier that fulfilled it, once. */
@Service
@RequiredArgsConstructor
public class ReviewService {
    private final ReviewRepository reviews;
    private final OrderRepository orders;
    private final BuyingGroupRepository groups;
    private final SupplierRepository suppliers;

    public record ReviewRequest(@Min(1) @Max(5) int rating, @Size(max = 2000) String comment) {}

    public record ReviewDto(UUID id, UUID orderId, UUID supplierId, int rating, String comment, Instant createdAt) {}

    @Transactional
    public ReviewDto create(UUID userId, UUID orderId, ReviewRequest r) {
        CustomerOrder o = orders.findById(orderId).filter(x -> x.getUserId().equals(userId)).orElseThrow(() -> ApiException.notFound("Order"));
        if (o.getStatus() != CustomerOrder.Status.DELIVERED) throw ApiException.conflict("ORDER_NOT_DELIVERED", "You can review a supplier once your order is delivered");
        UUID supplierId = groups.findById(o.getGroupId()).orElseThrow().getSupplierId();
        if (supplierId == null || suppliers.findById(supplierId).isEmpty()) throw ApiException.conflict("NO_SUPPLIER", "This order has no supplier to review");
        if (reviews.existsByOrderId(orderId)) throw ApiException.conflict("ALREADY_REVIEWED", "You already reviewed this order");
        Review v = new Review();
        v.setOrderId(orderId);
        v.setReviewerId(userId);
        v.setSupplierId(supplierId);
        v.setRating(r.rating());
        v.setComment(r.comment());
        try {
            reviews.saveAndFlush(v);
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("ALREADY_REVIEWED", "You already reviewed this order");
        }
        return dto(v);
    }

    @Transactional(readOnly = true)
    public PageResponse<ReviewDto> forSupplier(UUID supplierId, Pageable p) {
        suppliers.findById(supplierId).orElseThrow(() -> ApiException.notFound("Supplier"));
        return PageResponse.of(reviews.findBySupplierId(supplierId, p), ReviewService::dto);
    }

    static ReviewDto dto(Review v) {
        return new ReviewDto(v.getId(), v.getOrderId(), v.getSupplierId(), v.getRating(), v.getComment(), v.getCreatedAt());
    }
}
