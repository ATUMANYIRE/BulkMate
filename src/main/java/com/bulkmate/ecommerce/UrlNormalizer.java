package com.bulkmate.ecommerce;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Canonical form of a store URL: lower-case host, no fragment, no default port, tracking parameters removed, query sorted. */
@Component
public class UrlNormalizer {
    private static final Set<String> TRACKING = Set.of("fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid", "yclid", "mc_cid", "mc_eid",
            "_ga", "_gl", "igshid", "ref", "ref_", "ref_src", "srsltid", "spm", "scid", "cmpid", "trk", "trkid", "ttclid", "twclid", "li_fat_id",
            "_hsenc", "_hsmi", "hsctatracking", "affid", "aff", "affiliate", "campaignid", "adgroupid", "pf_rd_r", "pf_rd_p", "pd_rd_r", "pd_rd_w", "pd_rd_wg", "gad_source");

    public URI normalize(URI in) {
        String scheme = in.getScheme().toLowerCase(Locale.ROOT);
        String host = in.getHost().toLowerCase(Locale.ROOT);
        int port = in.getPort();
        if ((scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443)) port = -1;
        String path = in.getRawPath() == null || in.getRawPath().isEmpty() ? "/" : in.getRawPath().replaceAll(";jsessionid=[^/?]*", "");
        String query = cleanQuery(in.getRawQuery());
        String s = scheme + "://" + host + (port == -1 ? "" : ":" + port) + path + (query.isEmpty() ? "" : "?" + query);
        return URI.create(s);
    }

    private String cleanQuery(String raw) {
        if (raw == null || raw.isBlank()) return "";
        List<String> kept = new ArrayList<>();
        for (String pair : raw.split("&")) {
            if (pair.isBlank()) continue;
            String name = URLDecoder.decode(pair.split("=", 2)[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (name.startsWith("utm_") || name.startsWith("hsa_") || name.startsWith("mkt_") || name.startsWith("pk_") || TRACKING.contains(name)) continue;
            kept.add(pair);
        }
        return kept.stream().sorted(Comparator.naturalOrder()).collect(Collectors.joining("&"));
    }

    public static String queryParam(URI uri, String name) {
        if (uri.getRawQuery() == null) return null;
        for (String pair : uri.getRawQuery().split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv[0].equalsIgnoreCase(name) && kv.length == 2) return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
        }
        return null;
    }
}
