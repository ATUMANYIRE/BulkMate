package com.bulkmate.catalog;

import com.bulkmate.catalog.CatalogDtos.CategoryDto;
import com.bulkmate.ecommerce.ProviderRegistry;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class CategoryController {
    private final CatalogQueryService query;
    private final ProviderRegistry registry;

    @GetMapping("/categories")
    public List<CategoryDto> categories() {
        return query.categories();
    }

    /** Honest integration status per retailer platform, including which need credentials we do not have. */
    @GetMapping("/ecommerce/providers")
    public List<ProviderRegistry.ProviderStatus> providers() {
        return registry.status();
    }
}
