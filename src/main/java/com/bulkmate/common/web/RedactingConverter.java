package com.bulkmate.common.web;

import ch.qos.logback.core.pattern.CompositeConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.regex.Pattern;

/** Logback converter: masks bearer tokens, key=value secrets, e-mail addresses, international phone numbers and payment card numbers in log messages. */
public class RedactingConverter extends CompositeConverter<ILoggingEvent> {
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{12,}");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)(password|passwd|secret|token|api[_-]?key|authorization|signature)(\"?\\s*[:=]\\s*\"?)[^\\s,\"'&}]+");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    private static final Pattern PHONE = Pattern.compile("\\+\\d{8,15}");
    private static final Pattern CARD = Pattern.compile("(?<![\\d-])(?:\\d[ -]?){12,18}\\d(?![\\d-])");

    @Override
    protected String transform(ILoggingEvent event, String in) {
        return redact(in);
    }

    public static String redact(String s) {
        if (s == null || s.isEmpty()) return s;
        s = BEARER.matcher(s).replaceAll("$1***");
        s = SECRET.matcher(s).replaceAll("$1$2***");
        s = EMAIL.matcher(s).replaceAll("***@***");
        s = PHONE.matcher(s).replaceAll("+***");
        return CARD.matcher(s).replaceAll(m -> luhn(m.group().replaceAll("[ -]", "")) ? "****" : java.util.regex.Matcher.quoteReplacement(m.group()));
    }

    /** Only digit runs that pass the Luhn check are treated as card numbers, so ids and timestamps of the same length are left alone. */
    static boolean luhn(String digits) {
        if (digits.length() < 13 || digits.length() > 19) return false;
        int sum = 0;
        boolean dbl = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (dbl && (d *= 2) > 9) d -= 9;
            sum += d;
            dbl = !dbl;
        }
        return sum % 10 == 0;
    }
}
