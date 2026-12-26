package app.revanced.extension.riffixes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Decides which requests are ads. No Android classes, so it can be tested on a PC. */
final class AdblockFilter {
    private static final long HASH_START = 0xcbf29ce484222325L;
    private static final long HASH_PRIME = 0x100000001b3L;

    /** Sorted hashes of the listed domains, a fraction of the memory a set of 100,000 strings takes. */
    private final long[] everywhere;
    private final long[] thirdParty;
    private final Map<String, List<Rule>> paths;
    private final Map<String, List<Rule>> allowed;

    private static final class Rule {
        final String path;
        final char party;
        final String[] sites;

        Rule(String path, char party, String[] sites) {
            this.path = path;
            this.party = party;
            this.sites = sites;
        }
    }

    AdblockFilter(String[] everywhere, String[] thirdParty, String[] paths, String[] allowed) {
        this.everywhere = hashes(everywhere);
        this.thirdParty = hashes(thirdParty);
        this.paths = rules(paths);
        this.allowed = rules(allowed);
    }

    private static Map<String, List<Rule>> rules(String[] chunks) {
        Map<String, List<Rule>> result = new HashMap<>();
        for (String chunk : chunks) {
            for (String line : chunk.split("\n")) {
                String[] parts = line.split("\t", -1);
                if (parts.length != 4) {
                    continue;
                }
                List<Rule> rules = result.get(parts[0]);
                if (rules == null) {
                    rules = new ArrayList<>(1);
                    result.put(parts[0], rules);
                }
                rules.add(new Rule(parts[1], parts[2].charAt(0),
                        parts[3].isEmpty() ? new String[0] : parts[3].split("\\|")));
            }
        }
        return result;
    }

    /**
     * @param url      the request
     * @param pageHost host of the page making it, or null if unknown
     */
    boolean blocks(String url, String pageHost) {
        String host = host(url);
        if (host == null) {
            return false;
        }
        String page = pageHost == null ? "" : pageHost.toLowerCase(Locale.ROOT);
        boolean sameSite = site(host).equals(site(page));
        return (listed(host, page, sameSite) || matches(paths, url, host, page, sameSite))
                && !matches(allowed, url, host, page, sameSite);
    }

    private boolean listed(String host, String page, boolean sameSite) {
        // Hashing from the end gives the hash of every parent domain on the way.
        long hash = HASH_START;
        for (int i = host.length() - 1; i >= 0; i--) {
            hash = (hash ^ host.charAt(i)) * HASH_PRIME;
            if ((i == 0 || host.charAt(i - 1) == '.')
                    && (contains(everywhere, hash) || !sameSite && contains(thirdParty, hash))
                    // Opening a listed site on purpose: leave its own files alone.
                    && !within(page, host.substring(i))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(Map<String, List<Rule>> byDomain, String url, String host, String page,
                                   boolean sameSite) {
        String rest = null;
        for (String domain = host; domain != null; domain = parent(domain)) {
            List<Rule> rules = byDomain.get(domain);
            if (rules == null) {
                continue;
            }
            for (Rule rule : rules) {
                if (rule.party == '1' && !sameSite || rule.party == '3' && sameSite || !onSite(rule.sites, page)) {
                    continue;
                }
                if (rest == null) {
                    rest = afterHost(url).toLowerCase(Locale.ROOT);
                }
                if (matches(rule.path, 0, rest, 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean onSite(String[] sites, String page) {
        boolean limited = false;
        boolean found = false;
        for (String site : sites) {
            if (site.startsWith("~")) {
                if (isSite(page, site.substring(1))) {
                    return false;
                }
            } else {
                limited = true;
                found |= isSite(page, site);
            }
        }
        return found || !limited;
    }

    /** "example.com" matches it and its subdomains; "example.*" any ending. */
    private static boolean isSite(String page, String site) {
        if (!site.endsWith(".*")) {
            return within(page, site);
        }
        String name = site.substring(0, site.length() - 1);
        return page.startsWith(name) || page.contains("." + name);
    }

    static boolean within(String host, String domain) {
        return host.endsWith(domain) && (host.length() == domain.length()
                || host.charAt(host.length() - domain.length() - 1) == '.');
    }

    /** Filter-list pattern from the start of the text: * is anything, ^ a separator or the end, a final | the end. */
    static boolean matches(String pattern, int p, String text, int t) {
        for (; p < pattern.length(); p++, t++) {
            char c = pattern.charAt(p);
            if (c == '*') {
                for (int next = t; next <= text.length(); next++) {
                    if (matches(pattern, p + 1, text, next)) {
                        return true;
                    }
                }
                return false;
            }
            if (c == '|' && p == pattern.length() - 1) {
                return t == text.length();
            }
            if (t >= text.length()) {
                return c == '^' && p == pattern.length() - 1;
            }
            char actual = text.charAt(t);
            boolean separator = !(Character.isLetterOrDigit(actual) || "_-.%".indexOf(actual) >= 0);
            if (c == '^' ? !separator : c != actual) {
                return false;
            }
        }
        return true;
    }

    /** Lower-case host of an http(s) URL, or null. */
    static String host(String url) {
        if (url == null || !(url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8))) {
            return null;
        }
        int start = url.indexOf("//") + 2;
        int end = authorityEnd(url, start);
        int user = url.lastIndexOf('@', end - 1);
        if (user >= start) {
            start = user + 1;
        }
        int port = url.indexOf(':', start);
        if (port >= 0 && port < end) {
            end = port;
        }
        while (end > start && url.charAt(end - 1) == '.') {
            end--;
        }
        return end > start ? url.substring(start, end).toLowerCase(Locale.ROOT) : null;
    }

    private static String afterHost(String url) {
        String rest = url.substring(authorityEnd(url, url.indexOf("//") + 2));
        return rest.startsWith("/") ? rest : "/" + rest;
    }

    private static int authorityEnd(String url, int start) {
        int end = start;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) {
            end++;
        }
        return end;
    }

    private static String parent(String host) {
        int dot = host.indexOf('.');
        return dot < 0 ? null : host.substring(dot + 1);
    }

    /** Roughly the registrable domain: two labels, or three for endings like co.uk and com.au. */
    static String site(String host) {
        int last = host.lastIndexOf('.');
        int second = host.lastIndexOf('.', last - 1);
        if (last < 0 || second < 0 || Character.isDigit(host.charAt(host.length() - 1))) {
            return host;
        }
        if (host.length() - last == 3 && last - second <= 4) {
            second = host.lastIndexOf('.', second - 1);
        }
        return host.substring(second + 1);
    }

    private static boolean contains(long[] sorted, long hash) {
        return Arrays.binarySearch(sorted, hash) >= 0;
    }

    private static long[] hashes(String[] chunks) {
        int count = 0;
        for (String chunk : chunks) {
            for (int i = 0; i < chunk.length(); i++) {
                if (chunk.charAt(i) == '\n') {
                    count++;
                }
            }
        }
        long[] result = new long[count];
        int n = 0;
        for (String chunk : chunks) {
            long hash = HASH_START;
            // Backwards, like listed(); every line ends in a newline.
            for (int i = chunk.length() - 2; i >= 0; i--) {
                char c = chunk.charAt(i);
                if (c == '\n') {
                    result[n++] = hash;
                    hash = HASH_START;
                } else {
                    hash = (hash ^ c) * HASH_PRIME;
                }
            }
            if (!chunk.isEmpty()) {
                result[n++] = hash;
            }
        }
        Arrays.sort(result);
        return result;
    }
}
