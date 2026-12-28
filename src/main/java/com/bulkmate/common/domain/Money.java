package com.bulkmate.common.domain;

import com.bulkmate.common.api.ApiException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Currency;
import java.util.Comparator;
import java.util.stream.IntStream;

/** BigDecimal-only money helpers. Totals use the currency's minor-unit scale; unit prices keep 4 decimals. */
public final class Money {
    public static final int UNIT_PRICE_SCALE = 4;

    private Money() {}

    public static Currency currency(String code) {
        try {
            if (code == null || code.length() != 3) throw new IllegalArgumentException();
            return Currency.getInstance(code.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_CURRENCY", "Unknown ISO-4217 currency: " + code);
        }
    }

    public static int scale(String currencyCode) {
        return Math.max(currency(currencyCode).getDefaultFractionDigits(), 0);
    }

    /** Rounds a monetary total to the currency's minor unit (HALF_UP). */
    public static BigDecimal round(BigDecimal amount, String currencyCode) {
        return amount.setScale(scale(currencyCode), RoundingMode.HALF_UP);
    }

    public static BigDecimal unitPrice(BigDecimal amount) {
        return amount.setScale(UNIT_PRICE_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Splits {@code total} across weights proportionally using the largest-remainder method, so the parts always
     * sum exactly to the total in minor units. Zero total weight is rejected.
     */
    public static BigDecimal[] allocate(BigDecimal total, long[] weights, String currencyCode) {
        int scale = scale(currencyCode);
        BigInteger minor = round(total, currencyCode).movePointRight(scale).toBigIntegerExact();
        BigInteger sumW = Arrays.stream(weights).mapToObj(BigInteger::valueOf).reduce(BigInteger.ZERO, BigInteger::add);
        if (sumW.signum() <= 0) throw new IllegalArgumentException("total weight must be positive");
        BigInteger[] base = new BigInteger[weights.length];
        BigInteger[] rem = new BigInteger[weights.length];
        BigInteger assigned = BigInteger.ZERO;
        for (int i = 0; i < weights.length; i++) {
            BigInteger[] qr = minor.multiply(BigInteger.valueOf(weights[i])).divideAndRemainder(sumW);
            base[i] = qr[0];
            rem[i] = qr[1];
            assigned = assigned.add(qr[0]);
        }
        int leftover = minor.subtract(assigned).intValueExact();
        Integer[] order = IntStream.range(0, weights.length).boxed().toArray(Integer[]::new);
        Arrays.sort(order, Comparator.<Integer, BigInteger>comparing(i -> rem[i]).reversed().thenComparing(i -> i));
        for (int k = 0; k < leftover; k++) base[order[k]] = base[order[k]].add(BigInteger.ONE);
        BigDecimal[] out = new BigDecimal[weights.length];
        for (int i = 0; i < weights.length; i++) out[i] = new BigDecimal(base[i]).movePointLeft(scale);
        return out;
    }
}
