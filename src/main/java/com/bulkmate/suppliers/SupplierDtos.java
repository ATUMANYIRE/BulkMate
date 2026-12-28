package com.bulkmate.suppliers;

import com.bulkmate.pricing.PricingService.TierInput;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class SupplierDtos {
    private SupplierDtos() {}

    public record SupplierRequest(@NotBlank @Size(max = 200) String businessName, @Size(max = 100) String contactName,
                                  @NotBlank @Email @Size(max = 254) String contactEmail, @Size(max = 32) String contactPhone,
                                  @Pattern(regexp = "[A-Za-z]{2}") String countryCode, @Size(max = 1000) String addressText) {}

    public record SupplierDto(UUID id, String businessName, String contactName, String contactEmail, String contactPhone, String countryCode,
                              Supplier.Status status, Supplier.IntegrationMode integrationMode, int totalOrders, int completedOrders,
                              int failedOrders, Double reliability, Double averageRating, int reviewCount) {}

    public record PublicSupplierDto(UUID id, String businessName, String countryCode, Supplier.Status status, int completedOrders,
                                    int failedOrders, Double reliability, Double averageRating, int reviewCount) {}

    public record ListingRequest(@NotNull UUID variantId, @Size(max = 120) String supplierSku, @Min(1) @Max(1_000_000) Integer minOrderQuantity,
                                 @Min(0) @Max(730) Integer leadTimeDays) {}

    public record ListingDto(UUID id, UUID variantId, String supplierSku, int minOrderQuantity, Integer leadTimeDays, boolean active) {}

    public record TierDto(int minQuantity, BigDecimal unitPrice) {}

    public record QuoteRequest(@Min(1) Integer minOrderQuantity, @DecimalMin("0") @Digits(integer = 15, fraction = 4) BigDecimal sharedCost,
                               @Min(0) @Max(730) Integer leadTimeDays, @NotNull Instant validUntil, @Size(max = 1000) String notes,
                               @NotEmpty @Valid List<TierRequest> tiers) {}

    public record TierRequest(@Min(1) int minQuantity, @NotNull @DecimalMin("0.0001") @Digits(integer = 15, fraction = 4) BigDecimal unitPrice) {
        public TierInput input() {
            return new TierInput(minQuantity, unitPrice);
        }
    }

    public record QuoteDto(UUID id, UUID groupId, UUID supplierId, String supplierName, UUID variantId, String currency, int minOrderQuantity,
                           BigDecimal sharedCost, Integer leadTimeDays, Instant validUntil, String status, String notes, List<TierDto> tiers,
                           String priceBasis) {}

    public record ConfirmRequest(@NotNull @Min(1) Integer purchasedQuantity, @Size(max = 128) String supplierReference,
                                 @DecimalMin("0.0001") @Digits(integer = 15, fraction = 4) BigDecimal actualUnitCost) {}

    public record RejectRequest(@NotBlank @Size(max = 300) String reason) {}

    public record ManualPurchaseOrderRequest(@NotNull UUID supplierId, @NotNull @DecimalMin("0.0001") @Digits(integer = 15, fraction = 4) BigDecimal unitCost,
                                             @DecimalMin("0") @Digits(integer = 15, fraction = 4) BigDecimal sharedCost, @Size(max = 1000) String notes) {}

    public record PurchaseOrderDto(UUID id, UUID groupId, UUID supplierId, UUID quoteId, PurchaseOrder.Status status, String currency,
                                   int orderedQuantity, Integer purchasedQuantity, BigDecimal unitCost, BigDecimal sharedCost, BigDecimal totalCost,
                                   String supplierReference, String failureReason, Instant submittedAt, Instant purchasedAt) {}

    public static PurchaseOrderDto dto(PurchaseOrder p) {
        return new PurchaseOrderDto(p.getId(), p.getGroupId(), p.getSupplierId(), p.getQuoteId(), p.getStatus(), p.getCurrency(), p.getOrderedQuantity(),
                p.getPurchasedQuantity(), p.getUnitCost(), p.getSharedCost(), p.getTotalCost(), p.getSupplierReference(), p.getFailureReason(),
                p.getSubmittedAt(), p.getPurchasedAt());
    }
}
