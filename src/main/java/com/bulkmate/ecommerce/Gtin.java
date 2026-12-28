package com.bulkmate.ecommerce;

/** GTIN-8/12/13/14 validation (mod-10 check digit) and canonical 14-digit form so UPC-A, EAN-13 and GTIN-14 compare equal. */
public final class Gtin {
    private Gtin() {}

    public record Parsed(String canonical14, String format) {}

    /** @return parsed GTIN, or null if not 8/12/13/14 digits or the check digit is wrong. */
    public static Parsed parse(String raw) {
        if (raw == null) return null;
        String d = raw.replaceAll("[\\s-]", "");
        if (!d.matches("\\d{8}|\\d{12}|\\d{13}|\\d{14}") || !validCheckDigit(d)) return null;
        String format = switch (d.length()) {
            case 8 -> "EAN_8";
            case 12 -> "UPC_A";
            case 13 -> "EAN_13";
            default -> "GTIN_14";
        };
        return new Parsed("0".repeat(14 - d.length()) + d, format);
    }

    static boolean validCheckDigit(String d) {
        int sum = 0;
        for (int i = 0; i < d.length() - 1; i++) {
            int digit = d.charAt(d.length() - 2 - i) - '0';
            sum += digit * (i % 2 == 0 ? 3 : 1);
        }
        return (10 - sum % 10) % 10 == d.charAt(d.length() - 1) - '0';
    }
}
