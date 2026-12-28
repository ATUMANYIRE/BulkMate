package com.bulkmate.ecommerce;

import java.math.BigDecimal;

/** Parses human/market formatted amounts ("1,299.00", "1.299,00", "1 299,5", "$12") into BigDecimal. Never throws. */
public final class PriceParser {
    private static final BigDecimal MAX = new BigDecimal("1000000000000");

    private PriceParser() {}

    public static BigDecimal parse(String raw) {
        if (raw == null) return null;
        String s = raw.replaceAll("[^0-9.,]", "");
        if (s.isEmpty() || !s.matches(".*\\d.*")) return null;
        int lastDot = s.lastIndexOf('.'), lastComma = s.lastIndexOf(',');
        String normalized;
        if (lastDot >= 0 && lastComma >= 0) {
            char dec = lastDot > lastComma ? '.' : ',';
            normalized = s.replace(dec == '.' ? "," : ".", "");
            if (dec == ',') normalized = normalized.replace(',', '.');
        } else if (lastComma >= 0) {
            boolean single = s.indexOf(',') == lastComma;
            normalized = single && s.length() - lastComma - 1 <= 2 ? s.replace(',', '.') : s.replace(",", "");
        } else if (lastDot >= 0 && s.indexOf('.') != lastDot) {
            normalized = s.replace(".", "");           // 1.299.000 -> thousands separators
        } else {
            normalized = s;
        }
        try {
            BigDecimal v = new BigDecimal(normalized);
            return v.signum() < 0 || v.compareTo(MAX) > 0 ? null : v;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
