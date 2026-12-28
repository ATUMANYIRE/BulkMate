package com.bulkmate.ecommerce;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pulls size/weight/volume and pack counts out of product text so "500 ml" and "2 L" become different variants of one
 * family, never the same purchasing unit. Metric units normalise to G / ML; imperial units stay separate (OZ, FLOZ, LB)
 * so we never "convert our way" into a false equivalence.
 */
public final class MeasureParser {
    private MeasureParser() {}

    public record Parsed(BigDecimal value, String unit, int packQuantity, boolean ambiguous, String stripped) {
        public boolean hasMeasure() {
            return value != null;
        }
    }

    private static final String UNITS = "kg|g|mg|ltrs?|litres?|liters?|lt|l|ml|cl|fl\\.?\\s?oz|oz|lbs?";
    private static final String NUM = "\\d+(?:[.,]\\d+)?";
    private static final Pattern MULTI = Pattern.compile("(?<![\\w.])(\\d{1,3})\\s*[x×*]\\s*(" + NUM + ")\\s*(" + UNITS + ")\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SINGLE = Pattern.compile("(?<![\\w.])(" + NUM + ")\\s*[- ]?\\s*(" + UNITS + ")\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PACK_OF = Pattern.compile("\\b(?:pack|set|box|case|carton|bundle)\\s+of\\s+(\\d{1,4})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PACK_N = Pattern.compile("(?<![\\w.])(\\d{1,4})\\s*[- ]?(?:pack|pk|pcs|pc|pieces|count|ct|units|rolls|bottles|cans|sachets)\\b", Pattern.CASE_INSENSITIVE);

    public static Parsed parse(String text) {
        if (text == null || text.isBlank()) return new Parsed(null, null, 1, false, text == null ? "" : text);
        String s = text;
        int pack = 1;
        BigDecimal value = null;
        String unit = null;
        boolean ambiguous = false;

        Matcher m = MULTI.matcher(s);
        if (m.find()) {
            pack = Integer.parseInt(m.group(1));
            Object[] mu = normalise(m.group(2), m.group(3));
            value = (BigDecimal) mu[0];
            unit = (String) mu[1];
            s = remove(s, m);
        }
        Matcher single = SINGLE.matcher(s);
        while (single.find()) {
            Object[] mu = normalise(single.group(1), single.group(2));
            if (value == null) {
                value = (BigDecimal) mu[0];
                unit = (String) mu[1];
            } else if (((BigDecimal) mu[0]).compareTo(value) != 0 || !mu[1].equals(unit)) {
                ambiguous = true;                       // two different sizes in one title: do not guess
            }
        }
        s = SINGLE.matcher(s).replaceAll(" ");
        Matcher po = PACK_OF.matcher(s);
        if (po.find()) {
            pack = pack == 1 ? Integer.parseInt(po.group(1)) : pack;
            s = remove(s, po);
        } else {
            Matcher pn = PACK_N.matcher(s);
            if (pn.find()) {
                pack = pack == 1 ? Integer.parseInt(pn.group(1)) : pack;
                s = remove(s, pn);
            }
        }
        if (ambiguous) return new Parsed(null, null, pack, true, s);
        return new Parsed(value, unit, Math.max(pack, 1), false, s);
    }

    private static String remove(String s, Matcher m) {
        return s.substring(0, m.start()) + " " + s.substring(m.end());
    }

    private static Object[] normalise(String num, String unitRaw) {
        BigDecimal v = new BigDecimal(num.replace(',', '.'));
        String u = unitRaw.toLowerCase(Locale.ROOT).replaceAll("[\\s.]", "");
        return switch (u) {
            case "kg" -> new Object[]{clean(v.multiply(BigDecimal.valueOf(1000))), "G"};
            case "g" -> new Object[]{clean(v), "G"};
            case "mg" -> new Object[]{clean(v.divide(BigDecimal.valueOf(1000), 4, RoundingMode.HALF_UP)), "G"};
            case "l", "lt", "ltr", "ltrs", "litre", "litres", "liter", "liters" -> new Object[]{clean(v.multiply(BigDecimal.valueOf(1000))), "ML"};
            case "cl" -> new Object[]{clean(v.multiply(BigDecimal.TEN)), "ML"};
            case "ml" -> new Object[]{clean(v), "ML"};
            case "floz" -> new Object[]{clean(v), "FLOZ"};
            case "oz" -> new Object[]{clean(v), "OZ"};
            default -> new Object[]{clean(v), "LB"};   // lb, lbs
        };
    }

    private static BigDecimal clean(BigDecimal v) {
        BigDecimal s = v.stripTrailingZeros();
        return s.scale() < 0 ? s.setScale(0) : s;
    }
}
