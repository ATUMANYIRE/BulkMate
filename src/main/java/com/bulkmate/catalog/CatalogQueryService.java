package com.bulkmate.catalog;

import com.bulkmate.catalog.CatalogDtos.*;
import com.bulkmate.catalog.CatalogRepositories.*;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.common.api.PageResponse;
import com.bulkmate.common.api.SortGuard;
import com.bulkmate.productmatching.ProductMatchCandidate;
import com.bulkmate.productmatching.ProductMatchingService;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read side of the catalog: search, filtering, pagination, and DTO assembly (entities never leave this module). */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CatalogQueryService {
    private static final Map<String, String> SORTS = Map.of("name", "name", "brand", "brand", "createdAt", "createdAt");
    private final ProductRepository products;
    private final ProductVariantRepository variants;
    private final ProductIdentifierRepository identifiers;
    private final ProductListingRepository listings;
    private final CategoryRepository categories;
    private final ProductMatchingService matching;

    public record Filter(String q, String brand, UUID categoryId, String gtin, String store, VerificationStatus verification,
                         String currency, BigDecimal minPrice, BigDecimal maxPrice) {}

    public PageResponse<ProductDto> search(Filter f, Pageable pageable) {
        Pageable p = SortGuard.apply(pageable, SORTS, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Product> page = products.findAll(spec(f), p);
        return PageResponse.of(page.map(x -> x), assembleFunction(page.getContent()));
    }

    public ProductDto product(UUID id) {
        Product p = products.findById(id).orElseThrow(() -> ApiException.notFound("Product"));
        return assemble(List.of(p)).get(0);
    }

    public List<VariantDto> variantsOf(UUID productId) {
        return product(productId).variants();
    }

    public List<ListingDto> listingsOf(UUID productId) {
        products.findById(productId).orElseThrow(() -> ApiException.notFound("Product"));
        return listings.findByProductIdOrderByExtractedAtDesc(productId).stream().map(CatalogQueryService::listingDto).toList();
    }

    public List<ListingDto> listingDtos(Collection<ProductListing> ls) {
        return ls.stream().map(CatalogQueryService::listingDto).toList();
    }

    public ProductDto productDto(Product p) {
        return assemble(List.of(p)).get(0);
    }

    public List<SuggestionDto> suggestionsFor(UUID variantId) {
        variants.findById(variantId).orElseThrow(() -> ApiException.notFound("Variant"));
        return matching.forVariant(variantId).stream().map(c -> suggestionDto(c, variantId)).toList();
    }

    public SuggestionDto suggestionDto(ProductMatchCandidate c, UUID perspective) {
        UUID other = c.getSourceVariantId() != null && c.getSourceVariantId().equals(perspective) ? c.getCandidateVariantId() : c.getSourceVariantId();
        if (other == null) other = c.getCandidateVariantId();
        ProductVariant ov = variants.findById(other).orElseThrow();
        Product op = products.findById(ov.getProductId()).orElseThrow();
        return new SuggestionDto(c.getId(), c.getSourceVariantId(), c.getCandidateVariantId(), op.getId(), op.getName(), c.getMatchType(),
                c.getConfidence().doubleValue(), c.getStatus().name(), c.getExplanation());
    }

    /** Resolves a variant to its confirmed canonical root, so groups for "the same item" share one variant. */
    public ProductVariant canonicalVariant(UUID variantId) {
        ProductVariant v = variants.findById(variantId).orElseThrow(() -> ApiException.notFound("Variant"));
        return v.getCanonicalVariantId() == null ? v : variants.findById(v.getCanonicalVariantId()).orElse(v);
    }

    public List<CategoryDto> categories() {
        return categories.findAll(Sort.by("name")).stream().map(c -> new CategoryDto(c.getId(), c.getName(), c.getSlug(), c.getParentId())).toList();
    }

    // ---- internals ---------------------------------------------------------------------------------------------------------

    private Specification<Product> spec(Filter f) {
        return (root, query, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            if (f.q() != null && !f.q().isBlank()) {
                String like = "%" + f.q().trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                ps.add(cb.or(cb.like(cb.lower(root.get("name")), like, '\\'), cb.like(cb.lower(cb.coalesce(root.get("brand"), "")), like, '\\')));
            }
            if (f.brand() != null && !f.brand().isBlank()) ps.add(cb.equal(root.get("brandKey"), com.bulkmate.ecommerce.ProductNormalizer.key(f.brand())));
            if (f.categoryId() != null) ps.add(cb.equal(root.get("categoryId"), f.categoryId()));
            if (f.verification() != null) ps.add(cb.equal(root.get("verificationStatus"), f.verification()));
            if (f.gtin() != null && !f.gtin().isBlank()) {
                var g = com.bulkmate.ecommerce.Gtin.parse(f.gtin());
                if (g == null) return cb.disjunction();
                Subquery<UUID> sq = query.subquery(UUID.class);
                Root<ProductIdentifier> i = sq.from(ProductIdentifier.class);
                sq.select(i.get("productId")).where(cb.equal(i.get("idType"), ProductIdentifier.Type.GTIN), cb.equal(i.get("value"), g.canonical14()));
                ps.add(root.get("id").in(sq));
            }
            if ((f.store() != null && !f.store().isBlank()) || f.currency() != null || f.minPrice() != null || f.maxPrice() != null) {
                Subquery<UUID> sq = query.subquery(UUID.class);
                Root<ProductListing> l = sq.from(ProductListing.class);
                List<Predicate> lp = new ArrayList<>();
                if (f.store() != null && !f.store().isBlank()) lp.add(cb.equal(cb.lower(l.get("storeHost")), f.store().toLowerCase()));
                if (f.currency() != null) lp.add(cb.equal(l.get("currency"), f.currency().toUpperCase()));
                if (f.minPrice() != null) lp.add(cb.greaterThanOrEqualTo(l.get("advertisedPrice"), f.minPrice()));
                if (f.maxPrice() != null) lp.add(cb.lessThanOrEqualTo(l.get("advertisedPrice"), f.maxPrice()));
                sq.select(l.get("productId")).where(lp.toArray(new Predicate[0]));
                ps.add(root.get("id").in(sq));
            }
            return cb.and(ps.toArray(new Predicate[0]));
        };
    }

    private Function<Product, ProductDto> assembleFunction(List<Product> page) {
        Map<UUID, ProductDto> byId = assemble(page).stream().collect(Collectors.toMap(ProductDto::id, Function.identity()));
        return p -> byId.get(p.getId());
    }

    private List<ProductDto> assemble(List<Product> ps) {
        List<UUID> ids = ps.stream().map(Product::getId).toList();
        Map<UUID, List<ProductVariant>> vs = variants.findByProductIdIn(ids).stream().collect(Collectors.groupingBy(ProductVariant::getProductId));
        Map<UUID, List<ProductIdentifier>> idents = identifiers.findByProductIdIn(ids).stream().collect(Collectors.groupingBy(ProductIdentifier::getVariantId));
        Map<UUID, Long> listingCounts = listings.findByProductIdIn(ids).stream().collect(Collectors.groupingBy(ProductListing::getProductId, Collectors.counting()));
        Map<UUID, String> catNames = categories.findAllById(ps.stream().map(Product::getCategoryId).filter(java.util.Objects::nonNull).toList()).stream()
                .collect(Collectors.toMap(Category::getId, Category::getName));
        return ps.stream().map(p -> new ProductDto(p.getId(), p.getName(), p.getBrand(), p.getDescription(), p.getCategoryId(), catNames.get(p.getCategoryId()),
                p.getImages(), p.getSpecifications(), p.getVerificationStatus(), p.getCreatedAt(),
                vs.getOrDefault(p.getId(), List.of()).stream().sorted((a, b) -> a.getCreatedAt().compareTo(b.getCreatedAt()))
                        .map(v -> variantDto(v, idents.getOrDefault(v.getId(), List.of()))).toList(),
                listingCounts.getOrDefault(p.getId(), 0L).intValue())).toList();
    }

    private static VariantDto variantDto(ProductVariant v, List<ProductIdentifier> ids) {
        return new VariantDto(v.getId(), v.getProductId(), v.getCanonicalVariantId(), v.getName(), v.getSku(), v.getAttributes(), v.getMeasureValue(),
                v.getMeasureUnit(), v.getPackageQuantity(), v.getVariantKey(),
                ids.stream().map(i -> new IdentifierDto(i.getIdType().name(), i.getValue(), i.getFormat(), i.getScope())).toList());
    }

    static ListingDto listingDto(ProductListing l) {
        return new ListingDto(l.getId(), l.getProductId(), l.getVariantId(), l.getProviderCode(), l.getStoreHost(), l.getCanonicalUrl(), l.getTitle(),
                l.getAdvertisedPrice(), l.getCurrency(), "ADVERTISED_UNVERIFIED", l.getAvailability(), l.getExtractionSource(), l.getExtractionConfidence(),
                l.getVerificationStatus(), l.getExtractedAt(), l.getWarnings(), l.getFieldProvenance());
    }
}
