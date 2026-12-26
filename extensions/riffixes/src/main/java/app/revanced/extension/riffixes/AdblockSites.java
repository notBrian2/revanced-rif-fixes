package app.revanced.extension.riffixes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Finds the hiding rules and scriptlets for a page. No Android classes, so it can be tested on a PC. */
final class AdblockSites {
    private final AdblockTable table;
    /** The few rules for part of a site or for hosts given by a regular expression. */
    private final List<Target> targets = new ArrayList<>();

    private static final class Target {
        final int line;
        final boolean exception;
        final String host;
        final String path;
        final boolean isRegex;
        private Pattern hostPattern;
        private Pattern pathPattern;

        Target(String text, int line, boolean exception) throws PatternSyntaxException {
            this.line = line;
            this.exception = exception;
            this.isRegex = text.startsWith("/");
            // As in uBlock: in a regular expression, the first \/ is where the path starts.
            int slash = isRegex ? text.indexOf("\\/") : text.indexOf('/');
            if (isRegex) {
                int end = text.length() - 1;
                host = null;
                path = null;
                hostPattern = Pattern.compile(slash < 0 ? text.substring(1, end) : text.substring(1, slash) + "$");
                pathPattern = slash < 0 ? null : Pattern.compile("^" + text.substring(slash, end));
            } else {
                host = text.substring(0, slash);
                path = text.substring(slash);
            }
        }

        boolean matches(String pageHost, String pagePath) {
            if (isRegex) {
                return hostPattern.matcher(pageHost).find()
                        && (pathPattern == null || pathPattern.matcher(pagePath).find());
            }
            return pagePath.startsWith(path) && AdblockFilter.listed(new String[]{host}, pageHost);
        }
    }

    AdblockSites(String[] sites) {
        table = new AdblockTable(sites);
        for (int line = 0; line < table.count(); line++) {
            String chunk = table.chunk(line);
            int end = chunk.indexOf('\n', table.start(line));
            int start = chunk.indexOf('\t', table.start(line)) + 1;
            while (start < end) {
                int next = chunk.indexOf('\t', start);
                if (next < 0 || next > end) {
                    next = end;
                }
                boolean exception = chunk.charAt(start) == '-';
                int slash = chunk.indexOf('/', start);
                if (slash >= 0 && slash < next) {
                    try {
                        targets.add(new Target(chunk.substring(start + 1, next), line, exception));
                    } catch (PatternSyntaxException e) {
                        // Written for JavaScript, and Java reads it differently: do without.
                    }
                } else {
                    table.add(AdblockTable.hash(chunk, start + 1, next), line, exception);
                }
                start = next + 1;
            }
        }
        table.finish();
    }

    /**
     * The page's rules as JSON, in the form adblock-page.js reads.
     *
     * @param url       address of the page or frame
     * @param host      its host; for a blank frame, that of the page it's in
     * @param ancestors hosts of the pages it's in
     * @param generic   whether to use the rules for every site
     * @param specific  whether to use hiding rules for this site
     */
    String rules(String url, String host, List<String> ancestors, boolean generic, boolean specific) {
        Map<String, Boolean> found = new HashMap<>();
        find("*", found);
        for (String name : AdblockFilter.names(host)) {
            find(name, found);
        }
        for (String ancestor : ancestors) {
            for (String name : AdblockFilter.names(ancestor)) {
                find(name + ">>", found);
            }
        }
        String path = path(url);
        for (Target target : targets) {
            if (target.matches(host, path)) {
                put(target.line, target.exception, found);
            }
        }

        Set<String> css = new LinkedHashSet<>();
        Set<String> procedural = new LinkedHashSet<>();
        Set<String> scriptlets = new LinkedHashSet<>();
        Set<String> exceptions = new LinkedHashSet<>();
        for (Map.Entry<String, Boolean> rule : found.entrySet()) {
            String text = rule.getKey().substring(1);
            char kind = rule.getKey().charAt(0);
            if (rule.getValue()) {
                if (kind == 'C') {
                    exceptions.add(quote(text));
                }
            } else if (kind == 'J') {
                scriptlets.add(text);
            } else if (specific) {
                // Procedural rules are JSON already.
                (kind == 'C' ? css : procedural).add(kind == 'C' ? quote(text) : text);
            }
        }
        if (Boolean.TRUE.equals(found.get("J[]"))) {
            scriptlets.clear();
        }
        return "{\"generic\":" + generic + ",\"exceptions\":" + exceptions + ",\"css\":" + css
                + ",\"procedural\":" + procedural + ",\"scriptlets\":" + scriptlets + "}";
    }

    private void find(String name, Map<String, Boolean> found) {
        long hash = AdblockTable.hash(name);
        for (int i = table.find(hash); table.is(i, hash); i++) {
            put(table.lineOf(i), table.flagOf(i), found);
        }
    }

    /** An exception wins over the same rule. */
    private void put(int line, boolean exception, Map<String, Boolean> found) {
        String chunk = table.chunk(line);
        int start = table.start(line);
        String rule = chunk.substring(start, chunk.indexOf('\t', start));
        Boolean before = found.get(rule);
        found.put(rule, exception || Boolean.TRUE.equals(before));
    }

    private static String path(String url) {
        int host = url.indexOf("://");
        int path = host < 0 ? -1 : url.indexOf('/', host + 3);
        return path < 0 ? "/" : url.substring(path);
    }

    static String quote(String text) {
        StringBuilder result = new StringBuilder(text.length() + 16).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                result.append('\\').append(c);
            } else if (c == '\n') {
                result.append("\\n");
            } else if (c < ' ' || c == '\u2028' || c == '\u2029') {
                result.append(String.format("\\u%04x", (int) c));
            } else {
                result.append(c);
            }
        }
        return result.append('"').toString();
    }
}
