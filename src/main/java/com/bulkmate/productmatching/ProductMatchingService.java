package com.bulkmate.productmatching;

import com.bulkmate.catalog.CatalogRepositories.*;
import com.bulkmate.catalog.Product;
import com.bulkmate.catalog.ProductIdentifier;
import com.bulkmate.catalog.ProductListing;
import com.bulkmate.catalog.ProductVariant;
import com.bulkmate.common.api.ApiException;
import com.bulkmate.ecommerce.NormalizedProduct;
import com.bulkmate.ecommerce.NormalizedProduct.NormalizedVariant;
import com.bulkmate.identity.AuthenticatedUser;
import com.bulkmate.productmatching.ProductMatchCandidate.Status;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Layered matching, strongest evidence first:
 * 1 exact identifier (GTIN; MPN+brand; same-store SKU)  2 exact brand + product + identical variant  3 same product, different
 * variant (kept distinct)  4/5 attribute/similarity candidates, which are ONLY suggestions until a human confirms.
 * Different brands or different sizes/pack counts are never suggested as the same purchasing unit.
 */
@Service
@RequiredArgsConstructor
public class ProductMatchingService {
    static final double SUGGEST_THRESHOLD = 0.60;
    static final double MIN_NAME_SIMILARITY = 0.50;
    private static final int POOL = 200;

    private final ProductRepository products;
    private final ProductVariantRepository variants;
    private final ProductIdentifierRepository identifiers;
    private final ProductListingRepository listings;
    private final ProductMatchCandidateRepository candidates;
    private final Clock clock;

    /** An existing catalog entry that provably corresponds to the incoming variant (or its product). */
    public record Match(MatchType type, double confidence, UUID productId, UUID variantId, List<String> explanation) {
        public static Match none() {
            return new Match(MatchType.NONE, 0, null, null, List.of("no existing product matches"));
        }
    }

    public record Suggestion(UUID candidateVariantId, UUID candidateProductId, String candidateName, MatchType type, double confidence, List<String> explanation) {}

    // ---- tiers 1-3: deterministic matches usable for automatic linking ---------------------------------------------------

    @Transactional(readOnly = true)
    public Match findExisting(NormalizedProduct np, NormalizedVariant nv) {
        if (nv.gtin() != null) {
            Optional<ProductIdentifier> id = identifiers.findByIdTypeAndValueAndScope(ProductIdentifier.Type.GTIN, nv.gtin(), "");
            if (id.isPresent()) return identifierMatch(id.get(), 1.0, "same GTIN " + nv.gtin() + " (" + nv.gtinFormat() + ")");
        }
        if (nv.mpn() != null && np.brandKey() != null) {
            Optional<ProductIdentifier> id = identifiers.findByIdTypeAndValueAndScope(ProductIdentifier.Type.MPN, nv.mpn(), np.brandKey());
            if (id.isPresent()) return identifierMatch(id.get(), 0.97, "same manufacturer part number " + nv.mpn() + " for brand " + np.brand());
        }
        if (nv.sku() != null) {
            Optional<ProductIdentifier> id = identifiers.findByIdTypeAndValueAndScope(ProductIdentifier.Type.SKU, nv.sku(), np.storeHost());
            if (id.isPresent()) return identifierMatch(id.get(), 0.95, "same SKU " + nv.sku() + " at the same store");
        }
        if (np.brandKey() == null || np.brandKey().isBlank()) return Match.none();   // never match on name alone
        for (Product p : products.findByBrandKeyAndFamilyKeyOrderByCreatedAtAsc(np.brandKey(), np.familyKey())) {
            Optional<ProductVariant> v = variants.findByProductIdAndVariantKey(p.getId(), nv.variantKey());
            if (v.isPresent()) {
                return new Match(MatchType.EXACT_BRAND_PRODUCT, 0.92, p.getId(), v.get().rootId(),
                        List.of("same brand '" + np.brand() + "'", "same product '" + np.familyKey() + "'", "identical variant " + nv.variantKey()));
            }
        }
        List<Product> sameFamily = products.findByBrandKeyAndFamilyKeyOrderByCreatedAtAsc(np.brandKey(), np.familyKey());
        if (!sameFamily.isEmpty()) {
            Product p = sameFamily.get(0);
            return new Match(MatchType.NEW_VARIANT_OF_KNOWN_PRODUCT, 0.85, p.getId(), null,
                    List.of("same brand and product '" + np.familyKey() + "'", "but a different variant (" + nv.variantKey() + "), kept as a separate purchasable unit"));
        }
        return Match.none();
    }

    private Match identifierMatch(ProductIdentifier id, double confidence, String why) {
        ProductVariant v = variants.findById(id.getVariantId()).orElseThrow();
        return new Match(MatchType.EXACT_IDENTIFIER, confidence, v.getProductId(), v.rootId(), List.of(why));
    }

    // ---- tiers 4-5: probable matches, suggestions only -------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<Suggestion> probable(NormalizedProduct np, NormalizedVariant nv, UUID excludeProductId) {
        List<Product> pool = new ArrayList<>();
        if (np.brandKey() != null) pool.addAll(products.findByBrandKeyOrderByCreatedAtAsc(np.brandKey(), PageRequest.of(0, POOL)));
        else for (String t : topTokens(np.familyKey(), 2)) pool.addAll(products.findByFamilyToken(t, PageRequest.of(0, POOL / 2)));
        Set<UUID> seen = new HashSet<>();
        List<Suggestion> out = new ArrayList<>();
        for (Product cand : pool) {
            if (cand.getId().equals(excludeProductId) || !seen.add(cand.getId())) continue;
            if (np.brandKey() != null && cand.getBrandKey() != null && !np.brandKey().equals(cand.getBrandKey())) continue;   // different brand: never
            for (ProductVariant cv : variants.findByProductIdOrderByCreatedAtAsc(cand.getId())) {
                if (cv.getCanonicalVariantId() != null) continue;
                score(np, nv, cand, cv).ifPresent(out::add);
            }
        }
        out.sort((a, b) -> Double.compare(b.confidence(), a.confidence()));
        return out.stream().limit(5).toList();
    }

    private Optional<Suggestion> score(NormalizedProduct np, NormalizedVariant nv, Product cand, ProductVariant cv) {
        // Hard incompatibilities: a probable match must still be the same purchasing unit.
        if (nv.measureValue() != null && cv.getMeasureValue() != null
                && (nv.measureValue().compareTo(cv.getMeasureValue()) != 0 || !Objects.equals(nv.measureUnit(), cv.getMeasureUnit()))) return Optional.empty();
        if (nv.packageQuantity() != cv.getPackageQuantity()) return Optional.empty();
        double nameSim = dice(tokens(np.familyKey()), tokens(cand.getFamilyKey()));
        if (nameSim < MIN_NAME_SIMILARITY) return Optional.empty();
        List<String> why = new ArrayList<>();
        double brand;
        if (np.brandKey() != null && np.brandKey().equals(cand.getBrandKey())) { brand = 1; why.add("same brand '" + np.brand() + "'"); }
        else { brand = 0.3; why.add("brand unknown on one side (weak evidence)"); }
        double measure;
        if (nv.measureValue() != null && cv.getMeasureValue() != null) { measure = 1; why.add("same size " + nv.measureValue().stripTrailingZeros().toPlainString() + " " + nv.measureUnit()); }
        else if (nv.measureValue() == null && cv.getMeasureValue() == null) measure = 0.5;
        else { measure = 0.2; why.add("size known on only one side"); }
        double attrs = attributeOverlap(nv.attributes(), cv.getAttributes());
        if (!nv.attributes().isEmpty() && attrs == 1) why.add("same attributes " + nv.attributes());
        if (!nv.attributes().isEmpty() && !cv.getAttributes().isEmpty() && attrs < 1 && nv.attributes().keySet().equals(cv.getAttributes().keySet())) return Optional.empty();  // e.g. colour differs
        why.add(String.format("name similarity %.2f ('%s' vs '%s')", nameSim, np.familyKey(), cand.getFamilyKey()));
        double confidence = 0.5 * nameSim + 0.2 * brand + 0.2 * measure + 0.1 * attrs;
        if (confidence < SUGGEST_THRESHOLD) return Optional.empty();
        MatchType type = nameSim >= 0.9 ? MatchType.ATTRIBUTE_MATCH : MatchType.SIMILARITY;
        return Optional.of(new Suggestion(cv.getId(), cand.getId(), cand.getName(), type, round(confidence), why));
    }

    // ---- persistence of results ------------------------------------------------------------------------------------------

    @Transactional
    public void recordAutoMatch(ProductListing listing, Match m) {
        ProductMatchCandidate c = new ProductMatchCandidate();
        c.setSourceListingId(listing.getId());
        c.setCandidateVariantId(m.variantId());
        c.setMatchType(m.type());
        c.setConfidence(BigDecimal.valueOf(m.confidence()));
        c.setStatus(Status.AUTO_MATCHED);
        c.setExplanation(new ArrayList<>(m.explanation()));
        candidates.save(c);
    }

    @Transactional
    public void recordSuggestions(ProductVariant source, List<Suggestion> suggestions) {
        for (Suggestion s : suggestions) {
            if (s.candidateVariantId().equals(source.getId()) || candidates.existsBySourceVariantIdAndCandidateVariantId(source.getId(), s.candidateVariantId())) continue;
            ProductMatchCandidate c = new ProductMatchCandidate();
            c.setSourceVariantId(source.getId());
            c.setCandidateVariantId(s.candidateVariantId());
            c.setMatchType(s.type());
            c.setConfidence(BigDecimal.valueOf(s.confidence()));
            c.setStatus(Status.SUGGESTED);
            c.setExplanation(new ArrayList<>(s.explanation()));
            candidates.save(c);
        }
    }

    @Transactional(readOnly = true)
    public List<ProductMatchCandidate> forVariant(UUID variantId) {
        return candidates.findBySourceVariantIdOrCandidateVariantIdOrderByConfidenceDesc(variantId, variantId);
    }

    /** Human confirmation of an uncertain match. Only the submitter of the new listing or an admin may confirm; incompatible variants are refused. */
    @Transactional
    public ProductMatchCandidate confirm(UUID candidateId, AuthenticatedUser user) {
        ProductMatchCandidate c = suggested(candidateId, user);
        ProductVariant source = variants.findById(c.getSourceVariantId()).orElseThrow();
        ProductVariant target = variants.findById(c.getCandidateVariantId()).orElseThrow();
        UUID root = target.rootId();
        if (root.equals(source.getId())) throw ApiException.conflict("MATCH_CYCLE", "Confirming would create a circular match");
        ProductVariant rootVariant = variants.findById(root).orElseThrow();
        Product sp = products.findById(source.getProductId()).orElseThrow();
        Product tp = products.findById(rootVariant.getProductId()).orElseThrow();
        List<String> conflicts = conflicts(sp, source, tp, rootVariant);
        if (!conflicts.isEmpty()) {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "INCOMPATIBLE_VARIANTS",
                    "These variants cannot be the same purchasing unit: " + String.join("; ", conflicts));
        }
        variants.repoint(source.getId(), root);
        source.setCanonicalVariantId(root);
        variants.save(source);
        c.setStatus(Status.CONFIRMED);
        c.setResolvedBy(user.id());
        c.setResolvedAt(Instant.now(clock));
        return candidates.save(c);
    }

    @Transactional
    public ProductMatchCandidate reject(UUID candidateId, AuthenticatedUser user) {
        ProductMatchCandidate c = suggested(candidateId, user);
        c.setStatus(Status.REJECTED);
        c.setResolvedBy(user.id());
        c.setResolvedAt(Instant.now(clock));
        return candidates.save(c);
    }

    private ProductMatchCandidate suggested(UUID id, AuthenticatedUser user) {
        ProductMatchCandidate c = candidates.findById(id).orElseThrow(() -> ApiException.notFound("Match suggestion"));
        if (c.getStatus() != Status.SUGGESTED) throw ApiException.conflict("MATCH_ALREADY_RESOLVED", "This suggestion was already resolved");
        boolean owner = listings.findByVariantIdIn(List.of(c.getSourceVariantId())).stream().anyMatch(l -> user.id().equals(l.getSubmittedBy()));
        if (!owner && !user.isAdmin()) throw ApiException.forbidden("Only the submitter of the listing or an admin can resolve this suggestion");
        return c;
    }

    private List<String> conflicts(Product a, ProductVariant av, Product b, ProductVariant bv) {
        List<String> out = new ArrayList<>();
        if (a.getBrandKey() != null && b.getBrandKey() != null && !a.getBrandKey().equals(b.getBrandKey())) out.add("different brands");
        if (av.getMeasureValue() != null && bv.getMeasureValue() != null
                && (av.getMeasureValue().compareTo(bv.getMeasureValue()) != 0 || !Objects.equals(av.getMeasureUnit(), bv.getMeasureUnit()))) out.add("different sizes");
        if (av.getPackageQuantity() != bv.getPackageQuantity()) out.add("different pack quantities");
        if (!av.getAttributes().isEmpty() && !bv.getAttributes().isEmpty() && av.getAttributes().keySet().equals(bv.getAttributes().keySet())
                && !av.getAttributes().equals(bv.getAttributes())) out.add("different attributes " + av.getAttributes() + " vs " + bv.getAttributes());
        return out;
    }

    // ---- similarity helpers -----------------------------------------------------------------------------------------------

    static Set<String> tokens(String s) {
        Set<String> t = new HashSet<>();
        if (s != null) for (String x : s.split(" ")) if (!x.isBlank()) t.add(x);
        return t;
    }

    /** Sørensen–Dice coefficient on token sets: order-insensitive, 1.0 for identical bags of words. */
    static double dice(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        return 2.0 * inter.size() / (a.size() + b.size());
    }

    static double attributeOverlap(Map<String, String> a, Map<String, String> b) {
        if (a.isEmpty() && b.isEmpty()) return 0.5;
        Set<Map.Entry<String, String>> union = new HashSet<>(a.entrySet());
        union.addAll(b.entrySet());
        Set<Map.Entry<String, String>> inter = new HashSet<>(a.entrySet());
        inter.retainAll(b.entrySet());
        return union.isEmpty() ? 0.5 : (double) inter.size() / union.size();
    }

    private static List<String> topTokens(String family, int n) {
        return tokens(family).stream().sorted((x, y) -> y.length() - x.length()).limit(n).toList();
    }

    private static double round(double v) {
        return BigDecimal.valueOf(v).setScale(3, RoundingMode.HALF_UP).doubleValue();
    }
}
