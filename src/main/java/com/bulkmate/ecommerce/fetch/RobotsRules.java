package com.bulkmate.ecommerce.fetch;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Minimal RFC 9309 robots.txt evaluation: most specific user-agent group, longest matching rule wins, Allow wins ties. */
public final class RobotsRules {
    private record Rule(boolean allow, Pattern pattern, int length) {}

    private final List<Rule> rules;

    private RobotsRules(List<Rule> rules) {
        this.rules = rules;
    }

    public static RobotsRules allowAll() {
        return new RobotsRules(List.of());
    }

    public static RobotsRules disallowAll() {
        return new RobotsRules(List.of(new Rule(false, Pattern.compile("^/"), 1)));
    }

    public static RobotsRules parse(String body, String agentToken) {
        String token = agentToken.toLowerCase(Locale.ROOT);
        List<Rule> specific = new ArrayList<>(), wildcard = new ArrayList<>();
        List<String> groupAgents = new ArrayList<>();
        boolean lastWasAgent = false;
        for (String rawLine : body.split("\\R")) {
            String line = rawLine;
            int hash = line.indexOf('#');
            if (hash >= 0) line = line.substring(0, hash);
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String val = line.substring(colon + 1).trim();
            if (key.equals("user-agent")) {
                if (!lastWasAgent) groupAgents.clear();
                groupAgents.add(val.toLowerCase(Locale.ROOT));
                lastWasAgent = true;
                continue;
            }
            lastWasAgent = false;
            if (!key.equals("allow") && !key.equals("disallow")) continue;
            if (val.isEmpty()) continue;                       // "Disallow:" with no value allows everything
            Rule r = new Rule(key.equals("allow"), toPattern(val), val.length());
            if (groupAgents.stream().anyMatch(a -> !a.equals("*") && token.contains(a))) specific.add(r);
            else if (groupAgents.contains("*")) wildcard.add(r);
        }
        return new RobotsRules(specific.isEmpty() ? wildcard : specific);
    }

    public boolean allows(String pathAndQuery) {
        Rule best = null;
        for (Rule r : rules) {
            if (!r.pattern.matcher(pathAndQuery).find()) continue;
            if (best == null || r.length > best.length || (r.length == best.length && r.allow)) best = r;
        }
        return best == null || best.allow;
    }

    private static Pattern toPattern(String robotsPath) {
        StringBuilder sb = new StringBuilder("^");
        for (char c : robotsPath.toCharArray()) {
            if (c == '*') sb.append(".*");
            else if (c == '$') sb.append("$");
            else sb.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(sb.toString());
    }
}
