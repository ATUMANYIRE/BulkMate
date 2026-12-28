package com.bulkmate.ecommerce;

import java.util.Locale;

public final class Availability {
    private Availability() {}

    /** Maps schema.org / Open Graph / platform strings to IN_STOCK, OUT_OF_STOCK, PREORDER, BACKORDER, LIMITED, DISCONTINUED. Unknown -> null. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("^.*/", "").replaceAll("[^a-z]", "");
        return switch (s) {
            case "instock", "instoreonly", "onlineonly", "available", "true" -> "IN_STOCK";
            case "outofstock", "soldout", "unavailable", "oos", "false" -> "OUT_OF_STOCK";
            case "preorder", "presale" -> "PREORDER";
            case "backorder" -> "BACKORDER";
            case "limitedavailability" -> "LIMITED";
            case "discontinued" -> "DISCONTINUED";
            default -> null;
        };
    }
}
