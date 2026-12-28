package com.bulkmate.ecommerce;

import java.net.URI;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Orchestrates URL -> page -> platform detection -> universal + platform extraction -> normalisation. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductExtractionService {
    private final ProductUrlResolver resolver;
    private final UniversalProductExtractor universal;
    private final StoreDetector detector;
    private final ProductNormalizer normalizer;

    public record ExtractionResult(NormalizedProduct product, String providerCode, double detectionScore, List<String> detectionReasons) {}

    public ExtractionResult extract(String url) {
        PageContext ctx = resolver.resolve(url);
        ExtractedProduct extracted = universal.extract(ctx.doc(), ctx.finalUri());
        StoreDetector.Detection d = detector.detect(ctx);
        try {
            d.provider().enrich(ctx, extracted);
        } catch (RuntimeException e) {
            // A misbehaving adapter must never lose the universal result.
            log.warn("Provider {} failed during enrichment: {}", d.provider().code(), e.getClass().getSimpleName());
            extracted.warn("Platform-specific extraction failed; used generic page data");
        }
        URI canonical = resolver.canonical(ctx, extracted);
        NormalizedProduct np = normalizer.normalize(extracted, ctx.finalUri(), canonical, d.provider().code());
        return new ExtractionResult(np, d.provider().code(), d.score(), d.reasons());
    }
}
