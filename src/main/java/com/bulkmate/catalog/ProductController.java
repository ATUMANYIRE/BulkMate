package com.bulkmate.catalog;

import com.bulkmate.catalog.CatalogDtos.*;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.productmatching.ProductMatchingService;
import jakarta.validation.Valid;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/products")
@RequiredArgsConstructor
public class ProductController {
    private final ProductSubmissionService submission;
    private final CatalogQueryService query;
    private final ProductMatchingService matching;

    /** Fetches and parses a store page and returns what was found. Nothing is stored. */
    @PostMapping("/extract")
    public ExtractPreview extract(@Valid @RequestBody SubmitUrlRequest r) {
        return submission.preview(r.url());
    }

    /** Extracts, stores the product/listing and reports how it matched existing catalog entries. */
    @PostMapping("/submit")
    @ResponseStatus(HttpStatus.CREATED)
    public SubmitResult submit(@AuthenticationPrincipal AuthenticatedUser me, @Valid @RequestBody SubmitUrlRequest r) {
        return submission.submit(r.url(), me.id());
    }

    @GetMapping
    public PageResponse<ProductDto> search(@RequestParam(required = false) String q, @RequestParam(required = false) String brand,
                                           @RequestParam(required = false) UUID categoryId, @RequestParam(required = false) String gtin,
                                           @RequestParam(required = false) String store, @RequestParam(required = false) VerificationStatus verification,
                                           @RequestParam(required = false) String currency, @RequestParam(required = false) BigDecimal minPrice,
                                           @RequestParam(required = false) BigDecimal maxPrice, Pageable pageable) {
        return query.search(new CatalogQueryService.Filter(q, brand, categoryId, gtin, store, verification, currency, minPrice, maxPrice), pageable);
    }

    @GetMapping("/{id}")
    public ProductDto get(@PathVariable UUID id) {
        return query.product(id);
    }

    @GetMapping("/{id}/variants")
    public List<VariantDto> variants(@PathVariable UUID id) {
        return query.variantsOf(id);
    }

    @GetMapping("/{id}/listings")
    public List<ListingDto> listings(@PathVariable UUID id) {
        return query.listingsOf(id);
    }

    /** Matching suggestions (with scores and reasons) for one variant of this product. */
    @GetMapping("/variants/{variantId}/matches")
    public List<SuggestionDto> matches(@PathVariable UUID variantId) {
        return query.suggestionsFor(variantId);
    }

    @PostMapping("/matches/{id}/confirm")
    public SuggestionDto confirm(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        var c = matching.confirm(id, me);
        return query.suggestionDto(c, c.getSourceVariantId());
    }

    @PostMapping("/matches/{id}/reject")
    public SuggestionDto reject(@AuthenticationPrincipal AuthenticatedUser me, @PathVariable UUID id) {
        var c = matching.reject(id, me);
        return query.suggestionDto(c, c.getSourceVariantId());
    }
}
