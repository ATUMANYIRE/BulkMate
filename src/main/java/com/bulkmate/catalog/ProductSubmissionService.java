package com.bulkmate.catalog;

import com.bulkmate.catalog.CatalogDtos.*;
import com.bulkmate.common.audit.AuditService;
import com.bulkmate.common.config.BulkMateProperties;
import com.bulkmate.ecommerce.NormalizedProduct;
import com.bulkmate.ecommerce.ProductExtractionService;
import com.bulkmate.ecommerce.ProductExtractionService.ExtractionResult;
import com.bulkmate.ecommerce.ProductUrlResolver;
import com.bulkmate.catalog.CatalogRepositories.ProductListingRepository;
import com.bulkmate.productmatching.ProductMatchCandidate;
import com.bulkmate.productmatching.ProductMatchCandidateRepository;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/** "Submit a product URL": normalise, reuse a fresh stored listing, or fetch + extract + ingest. Not transactional itself (network I/O must not hold a DB transaction). */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductSubmissionService {
    private final ProductUrlResolver resolver;
    private final ProductExtractionService extraction;
    private final CatalogIngestionService ingestion;
    private final CatalogQueryService query;
    private final ProductListingRepository listings;
    private final ProductMatchCandidateRepository candidates;
    private final BulkMateProperties props;
    private final AuditService audit;
    private final Clock clock;

    public ExtractPreview preview(String url) {
        ExtractionResult r = extraction.extract(url);
        NormalizedProduct p = r.product();
        return new ExtractPreview(p.name(), p.brand(), p.description(), p.images(), p.categoryHint(), p.canonicalUrl(), p.storeHost(),
                new ProviderInfo(r.providerCode(), r.detectionScore(), r.detectionReasons()), p.confidence(), p.provenance(),
                p.variants().stream().map(v -> new VariantPreview(v.name(), v.sku(), v.gtin(), v.price(), v.currency(), v.availability(),
                        v.measureValue(), v.measureUnit(), v.packageQuantity(), v.attributes())).toList(), p.warnings(), p.extractedAt());
    }

    public SubmitResult submit(String url, UUID userId) {
        URI normalized = resolver.normalize(url);                    // validates + SSRF pre-checks before any lookup
        List<ProductListing> known = listings.findByUrl(normalized.toString());
        if (!known.isEmpty() && known.get(0).getExtractedAt().isAfter(Instant.now(clock).minus(props.fetch().listingFreshness()))) {
            return cached(known);
        }
        ExtractionResult r = extraction.extract(url);
        CatalogIngestionService.Ingested in;
        try {
            in = ingestion.ingest(r.product(), userId);
        } catch (DataIntegrityViolationException e) {
            // Two users submitted the same new product at once: the second run sees the first one's rows and links to them.
            log.debug("Concurrent ingestion detected, retrying once");
            in = ingestion.ingest(r.product(), userId);
        }
        audit.recordIndependent(userId, "PRODUCT_SUBMITTED", "Product", in.product().getId(),
                Map.of("host", r.product().storeHost(), "provider", r.providerCode(), "match", in.match().type().name()));
        List<SuggestionDto> suggestions = in.suggestions().isEmpty() ? List.of() : suggestionRows(in.selected().getVariantId());
        return new SubmitResult(query.productDto(in.product()), CatalogQueryService.listingDto(in.selected()), query.listingDtos(in.listings()),
                new MatchSummary(in.match().type(), in.match().confidence(), in.match().productId(), in.match().variantId(), in.match().explanation()),
                suggestions, r.product().warnings(), new ProviderInfo(r.providerCode(), r.detectionScore(), r.detectionReasons()), false);
    }

    private List<SuggestionDto> suggestionRows(UUID variantId) {
        return candidates.findBySourceVariantIdAndStatusOrderByConfidenceDesc(variantId, ProductMatchCandidate.Status.SUGGESTED).stream()
                .map(c -> query.suggestionDto(c, variantId)).toList();
    }

    private SubmitResult cached(List<ProductListing> known) {
        ProductListing first = known.get(0);
        List<ProductListing> all = known.stream().filter(l -> l.getCanonicalUrl().equals(first.getCanonicalUrl())).toList();
        return new SubmitResult(query.product(first.getProductId()), CatalogQueryService.listingDto(first), query.listingDtos(all),
                new MatchSummary(com.bulkmate.productmatching.MatchType.EXACT_IDENTIFIER, 1.0, first.getProductId(), first.getVariantId(),
                        List.of("this exact URL was already submitted and is still fresh")),
                suggestionRows(first.getVariantId()), first.getWarnings(), new ProviderInfo(first.getProviderCode(), 0, List.of("served from stored listing")), true);
    }
}
