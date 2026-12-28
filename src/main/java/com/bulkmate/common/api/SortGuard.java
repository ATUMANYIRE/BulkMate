package com.bulkmate.common.api;

import java.util.Map;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

/** Maps client sort keys to a whitelist of entity properties so callers can never sort by arbitrary columns. */
public final class SortGuard {
    private SortGuard() {}

    public static Pageable apply(Pageable in, Map<String, String> allowed, Sort defaultSort) {
        if (in.getSort().isUnsorted()) return PageRequest.of(in.getPageNumber(), in.getPageSize(), defaultSort);
        Sort out = Sort.unsorted();
        for (Sort.Order o : in.getSort()) {
            String prop = allowed.get(o.getProperty());
            if (prop == null) {
                throw ApiException.badRequest("INVALID_SORT", "Cannot sort by '" + o.getProperty() + "'. Allowed: " + allowed.keySet());
            }
            out = out.and(Sort.by(o.getDirection(), prop));
        }
        return PageRequest.of(in.getPageNumber(), in.getPageSize(), out);
    }
}
