package com.bulkmate.catalog;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/** Spring Data interfaces for the catalog aggregates, grouped in one file to keep the module small. */
public final class CatalogRepositories {
    private CatalogRepositories() {}

    public interface ProductRepository extends JpaRepository<Product, UUID>, JpaSpecificationExecutor<Product> {
        List<Product> findByBrandKeyAndFamilyKeyOrderByCreatedAtAsc(String brandKey, String familyKey);

        List<Product> findByBrandKeyOrderByCreatedAtAsc(String brandKey, Pageable page);

        @Query("select p from Product p where p.familyKey like concat('%', :token, '%') order by p.createdAt")
        List<Product> findByFamilyToken(String token, Pageable page);
    }

    public interface ProductVariantRepository extends JpaRepository<ProductVariant, UUID> {
        List<ProductVariant> findByProductIdIn(Collection<UUID> productIds);

        List<ProductVariant> findByProductIdOrderByCreatedAtAsc(UUID productId);

        Optional<ProductVariant> findByProductIdAndVariantKey(UUID productId, String variantKey);

        List<ProductVariant> findByCanonicalVariantId(UUID canonicalVariantId);

        @Modifying
        @Query("update ProductVariant v set v.canonicalVariantId = :root where v.canonicalVariantId = :old")
        void repoint(UUID old, UUID root);
    }

    public interface ProductIdentifierRepository extends JpaRepository<ProductIdentifier, UUID> {
        Optional<ProductIdentifier> findByIdTypeAndValueAndScope(ProductIdentifier.Type type, String value, String scope);

        List<ProductIdentifier> findByProductIdIn(Collection<UUID> productIds);

        List<ProductIdentifier> findByVariantId(UUID variantId);
    }

    public interface ProductListingRepository extends JpaRepository<ProductListing, UUID> {
        Optional<ProductListing> findByCanonicalUrlAndVariantId(String canonicalUrl, UUID variantId);

        List<ProductListing> findByProductIdIn(Collection<UUID> productIds);

        List<ProductListing> findByProductIdOrderByExtractedAtDesc(UUID productId);

        List<ProductListing> findByVariantIdIn(Collection<UUID> variantIds);

        /** Listings previously stored for a URL as submitted or canonicalised: lets repeat submissions skip a fetch. */
        @Query("select l from ProductListing l where l.sourceUrl = :url or l.canonicalUrl = :url order by l.extractedAt desc")
        List<ProductListing> findByUrl(String url);
    }
}
