package com.bulkmate.catalog;

import com.bulkmate.productmatching.MatchType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class CatalogDtos {
    private CatalogDtos() {}

    public record SubmitUrlRequest(@NotBlank @Size(max = 2048) String url) {}

    public record IdentifierDto(String type, String value, String format, String scope) {}

    public record VariantDto(UUID id, UUID productId, UUID canonicalVariantId, String name, String sku, Map<String, String> attributes,
                             BigDecimal measureValue, String measureUnit, int packageQuantity, String variantKey, List<IdentifierDto> identifiers) {}

    public record ListingDto(UUID id, UUID productId, UUID variantId, String providerCode, String storeHost, String canonicalUrl, String title,
                             BigDecimal advertisedPrice, String currency, String priceBasis, String availability, String extractionSource,
                             BigDecimal extractionConfidence, VerificationStatus verificationStatus, Instant extractedAt,
                             List<String> warnings, Map<String, Object> fieldProvenance) {}

    public record ProductDto(UUID id, String name, String brand, String description, UUID categoryId, String categoryName, List<String> images,
                             Map<String, Object> specifications, VerificationStatus verificationStatus, Instant createdAt,
                             List<VariantDto> variants, int listingCount) {}

    public record MatchSummary(MatchType type, double confidence, UUID matchedProductId, UUID matchedVariantId, List<String> explanation) {}

    public record SuggestionDto(UUID id, UUID sourceVariantId, UUID candidateVariantId, UUID candidateProductId, String candidateName,
                                MatchType type, double confidence, String status, List<String> explanation) {}

    public record ProviderInfo(String code, double detectionScore, List<String> detectionReasons) {}

    public record SubmitResult(ProductDto product, ListingDto selectedListing, List<ListingDto> listings, MatchSummary match,
                               List<SuggestionDto> suggestions, List<String> warnings, ProviderInfo provider, boolean fromCache) {}

    public record ExtractPreview(String name, String brand, String description, List<String> images, String category, String canonicalUrl,
                                 String storeHost, ProviderInfo provider, BigDecimal confidence, Map<String, Map<String, Object>> provenance,
                                 List<VariantPreview> variants, List<String> warnings, Instant extractedAt) {}

    public record VariantPreview(String name, String sku, String gtin, BigDecimal price, String currency, String availability,
                                 BigDecimal measureValue, String measureUnit, int packageQuantity, Map<String, String> attributes) {}

    public record CategoryRequest(@NotBlank @Size(max = 120) String name, UUID parentId) {}

    public record CategoryDto(UUID id, String name, String slug, UUID parentId) {}
}
