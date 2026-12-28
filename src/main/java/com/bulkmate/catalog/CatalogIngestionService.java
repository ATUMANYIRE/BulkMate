package com.bulkmate.catalog;

import com.bulkmate.catalog.CatalogRepositories.*;
import com.bulkmate.ecommerce.NormalizedProduct;
import com.bulkmate.ecommerce.NormalizedProduct.NormalizedVariant;
import com.bulkmate.productmatching.MatchType;
import com.bulkmate.productmatching.ProductMatchingService;
import com.bulkmate.productmatching.ProductMatchingService.Match;
import com.bulkmate.productmatching.ProductMatchingService.Suggestion;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Persists a {@link NormalizedProduct}: reuses existing products/variants only on EXACT evidence, otherwise creates new ones and records suggestions. */
@Service
@RequiredArgsConstructor
public class CatalogIngestionService {
    private final ProductRepository products;
    private final ProductVariantRepository variants;
    private final ProductIdentifierRepository identifiers;
    private final ProductListingRepository listings;
    private final CategoryRepository categories;
    private final ProductMatchingService matching;

    public record Ingested(Product product, List<ProductListing> listings, ProductListing selected, Match match, List<Suggestion> suggestions) {}

    @Transactional
    public Ingested ingest(NormalizedProduct np, UUID userId) {
        List<Match> matches = np.variants().stream().map(v -> matching.findExisting(np, v)).toList();
        Match best = matches.stream().filter(m -> m.productId() != null).max((a, b) -> Double.compare(a.confidence(), b.confidence())).orElse(Match.none());
        Product product = best.productId() != null ? products.findById(best.productId()).orElseThrow() : createProduct(np, userId);
        boolean created = best.productId() == null;
        if (!created) enrichExisting(product, np);

        List<ProductListing> saved = new ArrayList<>();
        List<Suggestion> suggestions = new ArrayList<>();
        for (int i = 0; i < np.variants().size(); i++) {
            NormalizedVariant nv = np.variants().get(i);
            Match m = matches.get(i);
            ProductVariant variant;
            boolean newVariant = false;
            if (m.variantId() != null) {
                variant = variants.findById(m.variantId()).orElseThrow();
            } else {
                variant = variants.findByProductIdAndVariantKey(product.getId(), nv.variantKey()).orElse(null);
                if (variant == null) {
                    variant = createVariant(product, nv);
                    newVariant = true;
                }
            }
            saveIdentifiers(product.getId(), variant.getId(), np, nv);
            ProductListing listing = upsertListing(np, nv, variant, userId);
            saved.add(listing);
            if (m.type() == MatchType.EXACT_IDENTIFIER || m.type() == MatchType.EXACT_BRAND_PRODUCT) matching.recordAutoMatch(listing, m);
            if (newVariant && created) {
                List<Suggestion> s = matching.probable(np, nv, product.getId());
                matching.recordSuggestions(variant, s);
                suggestions.addAll(s);
            }
        }
        ProductListing selected = saved.get(Math.min(np.selectedVariant(), saved.size() - 1));
        return new Ingested(product, saved, selected, best, suggestions);
    }

    private Product createProduct(NormalizedProduct np, UUID userId) {
        Product p = new Product();
        p.setName(np.name());
        p.setFamilyKey(np.familyKey());
        p.setBrand(np.brand());
        p.setBrandKey(np.brandKey());
        p.setDescription(np.description());
        p.setImages(new ArrayList<>(np.images()));
        p.setSpecifications(new LinkedHashMap<>(np.specifications()));
        p.setCreatedBy(userId);
        if (np.categoryHint() != null) categories.findFirstByNameIgnoreCase(np.categoryHint()).ifPresent(c -> p.setCategoryId(c.getId()));
        return products.save(p);
    }

    /** Existing products only gain missing information; nothing already known is overwritten by a lower-trust page. */
    private void enrichExisting(Product p, NormalizedProduct np) {
        if (p.getDescription() == null && np.description() != null) p.setDescription(np.description());
        if (p.getImages().isEmpty() && !np.images().isEmpty()) p.setImages(new ArrayList<>(np.images()));
        if (p.getBrand() == null && np.brand() != null) {
            p.setBrand(np.brand());
            p.setBrandKey(np.brandKey());
        }
    }

    private ProductVariant createVariant(Product product, NormalizedVariant nv) {
        ProductVariant v = new ProductVariant();
        v.setProductId(product.getId());
        v.setName(nv.name());
        v.setSku(nv.sku());
        v.setAttributes(new LinkedHashMap<>(nv.attributes()));
        v.setVariantKey(nv.variantKey());
        v.setMeasureValue(nv.measureValue());
        v.setMeasureUnit(nv.measureUnit());
        v.setPackageQuantity(nv.packageQuantity());
        return variants.save(v);
    }

    private void saveIdentifiers(UUID productId, UUID variantId, NormalizedProduct np, NormalizedVariant nv) {
        add(productId, variantId, ProductIdentifier.Type.GTIN, nv.gtin(), nv.gtinFormat(), "");
        add(productId, variantId, ProductIdentifier.Type.SKU, nv.sku(), null, np.storeHost());
        if (np.brandKey() != null) add(productId, variantId, ProductIdentifier.Type.MPN, nv.mpn(), null, np.brandKey());
    }

    private void add(UUID productId, UUID variantId, ProductIdentifier.Type type, String value, String format, String scope) {
        if (value == null || value.isBlank() || identifiers.findByIdTypeAndValueAndScope(type, value, scope).isPresent()) return;
        ProductIdentifier id = new ProductIdentifier();
        id.setProductId(productId);
        id.setVariantId(variantId);
        id.setIdType(type);
        id.setValue(value);
        id.setFormat(format);
        id.setScope(scope);
        identifiers.save(id);
    }

    private ProductListing upsertListing(NormalizedProduct np, NormalizedVariant nv, ProductVariant variant, UUID userId) {
        ProductListing l = listings.findByCanonicalUrlAndVariantId(np.canonicalUrl(), variant.getId()).orElseGet(() -> {
            ProductListing n = new ProductListing();
            n.setSubmittedBy(userId);
            return n;
        });
        l.setProductId(variant.getProductId());
        l.setVariantId(variant.getId());
        l.setProviderCode(np.providerCode());
        l.setStoreHost(np.storeHost());
        l.setCanonicalUrl(np.canonicalUrl());
        l.setSourceUrl(np.sourceUrl());
        l.setTitle(nv.name());
        l.setAdvertisedPrice(nv.price());
        l.setCurrency(nv.price() == null ? null : nv.currency());
        l.setAvailability(nv.availability());
        l.setExtractionSource(np.extractionSource());
        l.setExtractionConfidence(np.confidence());
        l.setFieldProvenance(new LinkedHashMap<>(np.provenance()));
        l.setWarnings(new ArrayList<>(np.warnings()));
        l.setExtractedAt(np.extractedAt());
        return listings.save(l);
    }
}
