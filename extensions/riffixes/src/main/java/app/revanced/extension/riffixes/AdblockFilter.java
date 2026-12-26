package app.revanced.extension.riffixes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** Decides which requests are ads, the way uBlock Origin does. No Android classes, so it can be tested on a PC. */
final class AdblockFilter {
    // Request types, matching update_filter_lists.mjs. A request can have several if its type isn't certain.
    static final int SCRIPT = 1;
    static final int IMAGE = 2;
    static final int CSS = 4;
    static final int XHR = 8;
    static final int FRAME = 16;
    static final int MEDIA = 32;
    static final int FONT = 64;
    static final int OBJECT = 128;
    static final int PING = 256;
    static final int OTHER = 512;
    static final int POPUP = 1024;
    /** Exceptions for a page: no hiding by rules for every site, no hiding by rules for this one, no blocking. */
    static final int NO_GENERIC_HIDING = 2048;
    static final int NO_SITE_HIDING = 4096;
    static final int WHOLE_PAGE = 8192;

    /** Let the request through. */
    static final String ALLOW = null;
    /** Block it, with nothing in its place. */
    static final String BLOCK = "";

    private static final long EVERY_REQUEST = AdblockTable.hash("");

    /** Hashes of the listed domains, sorted. */
    private final long[] everywhere;
    private final long[] thirdParty;
    private final AdblockTable table;
    /** Read from their lines when first needed. */
    private final Rule[] rules;

    private static final class Rule {
        final boolean exception;
        final boolean important;
        final boolean matchCase;
        final boolean hostStart;
        final boolean start;
        final boolean end;
        /** Only names a stand-in file for a request that another rule blocks, or as an exception, refuses it. */
        final boolean standInOnly;
        final char party;
        final String pattern;
        final boolean isRegex;
        final int types;
        final String[] sites;
        final String[] hosts;
        final String methods;
        final String standIn;
        final int priority;
        private Pattern regex;
        private boolean badRegex;

        Rule(String line) {
            String[] fields = line.split("\t", -1);
            String flags = fields[1];
            exception = flags.indexOf('@') >= 0;
            important = flags.indexOf('!') >= 0;
            matchCase = flags.indexOf('c') >= 0;
            hostStart = flags.indexOf('h') >= 0;
            start = flags.indexOf('|') >= 0;
            end = flags.indexOf('$') >= 0;
            standInOnly = flags.indexOf('r') >= 0;
            isRegex = flags.indexOf('x') >= 0;
            party = flags.indexOf('1') >= 0 ? '1' : flags.indexOf('3') >= 0 ? '3' : '*';
            pattern = fields[2];
            types = Integer.parseInt(fields[3], 16);
            sites = list(fields[4]);
            hosts = list(fields[5]);
            methods = fields[6];
            int colon = fields[7].lastIndexOf(':');
            standIn = colon < 0 ? "" : fields[7].substring(0, colon);
            priority = colon < 0 ? 0 : Integer.parseInt(fields[7].substring(colon + 1));
        }

        private static String[] list(String field) {
            return field.isEmpty() ? new String[0] : split(field);
        }

        /** By |, but not inside a /regular expression/. */
        private static String[] split(String field) {
            return field.indexOf('/') < 0 ? field.split("\\|") : field.split("\\|(?=~?(?:[\\w*-]+\\.|/))");
        }

        boolean matches(Request request) {
            return (types & request.types) != 0
                    && (party == '*' || party == '1' == request.sameSite)
                    && (methods.isEmpty() || Arrays.asList(methods.split("\\|")).contains(request.method))
                    && matchesPattern(request)
                    && listed(sites, request.page)
                    && listed(hosts, request.host);
        }

        private boolean matchesPattern(Request request) {
            if (pattern.isEmpty()) {
                return true;
            }
            if (isRegex) {
                if (regex == null && !badRegex) {
                    try {
                        regex = Pattern.compile(pattern, matchCase ? 0 : Pattern.CASE_INSENSITIVE);
                    } catch (PatternSyntaxException e) {
                        badRegex = true;
                    }
                }
                return regex != null && regex.matcher(request.url).find();
            }
            String url = matchCase ? request.url : request.lowerUrl;
            if (start) {
                return matchesAt(url, 0);
            }
            if (hostStart) {
                for (int i = request.hostStart; i < request.hostEnd; i++) {
                    if ((i == request.hostStart || url.charAt(i - 1) == '.') && matchesAt(url, i)) {
                        return true;
                    }
                }
                return false;
            }
            char first = pattern.charAt(0);
            for (int i = 0; i < url.length(); i++) {
                if ((first == '^' || first == '*' || first == url.charAt(i)) && matchesAt(url, i)) {
                    return true;
                }
            }
            return false;
        }

        private boolean matchesAt(String url, int at) {
            return AdblockFilter.matches(pattern, 0, url, at, end);
        }
    }

    private static final class Request {
        final String url;
        final String lowerUrl;
        final int hostStart;
        final int hostEnd;
        final String host;
        final String page;
        final boolean sameSite;
        final int types;
        final String method;

        Request(String url, String host, String page, int types, String method) {
            this.url = url;
            this.lowerUrl = url.toLowerCase(Locale.ROOT);
            this.host = host;
            this.page = page;
            this.hostStart = lowerUrl.indexOf(host, lowerUrl.indexOf("//") + 2);
            this.hostEnd = hostStart + host.length();
            this.sameSite = site(host).equals(site(page));
            this.types = types;
            this.method = method;
        }
    }

    AdblockFilter(String[] everywhere, String[] thirdParty, String[] rules) {
        this.everywhere = hashes(everywhere);
        this.thirdParty = hashes(thirdParty);
        this.table = new AdblockTable(rules);
        this.rules = new Rule[table.count()];
        for (int line = 0; line < table.count(); line++) {
            String chunk = table.chunk(line);
            int start = table.start(line);
            int tab = chunk.indexOf('\t', start);
            if (tab > start) {
                table.add(AdblockTable.hash(chunk, start, tab), line, false);
                continue;
            }
            // No word to go by. If it's for certain sites, file it under those.
            Rule rule = rule(line);
            boolean everySite = rule.sites.length == 0;
            for (String site : rule.sites) {
                everySite |= site.startsWith("~") || site.startsWith("/");
            }
            if (everySite) {
                table.add(EVERY_REQUEST, line, false);
            } else {
                for (String site : rule.sites) {
                    table.add(siteHash(site), line, false);
                }
            }
        }
        table.finish();
    }

    private Rule rule(int line) {
        Rule rule = rules[line];
        if (rule == null) {
            rule = new Rule(table.line(line));
            rules[line] = rule;
        }
        return rule;
    }

    private static long siteHash(String site) {
        return AdblockTable.hash("@" + site);
    }

    /**
     * @param pageHost host of the page making the request, or null if unknown
     * @return {@link #ALLOW}, {@link #BLOCK}, or the name of a file to answer with
     */
    String decide(String url, String pageHost, int types, String method) {
        String host = host(url);
        if (host == null) {
            return ALLOW;
        }
        Request request = new Request(url, host, pageHost == null ? "" : pageHost.toLowerCase(Locale.ROOT), types,
                method.toLowerCase(Locale.ROOT));
        Verdict verdict = new Verdict();
        verdict.blocked = listed(request);
        search(request, verdict);
        if (!verdict.important && (!verdict.blocked || verdict.allowed)) {
            return ALLOW;
        }
        return verdict.standIn();
    }

    /** Whether the lists make this exception for a page: {@link #WHOLE_PAGE} or one of the hiding ones. */
    boolean excepted(String pageUrl, int exception) {
        String host = host(pageUrl);
        if (host == null) {
            return false;
        }
        Verdict verdict = new Verdict();
        search(new Request(pageUrl, host, host, exception, "get"), verdict);
        return verdict.allowed;
    }

    private static final class Verdict {
        boolean blocked;
        boolean important;
        boolean allowed;
        /** Stand-ins offered and refused. A refusal without a name is for all of them. */
        final List<Rule> standIns = new ArrayList<>();
        final Set<String> refused = new HashSet<>();

        String standIn() {
            Rule best = null;
            for (Rule rule : standIns) {
                if (!refused.contains(rule.standIn) && (best == null || rule.priority > best.priority)) {
                    best = rule;
                }
            }
            return best == null || refused.contains("") ? BLOCK : best.standIn;
        }
    }

    private void search(Request request, Verdict verdict) {
        String url = request.lowerUrl;
        int start = -1;
        for (int i = 0; i <= url.length(); i++) {
            char c = i < url.length() ? url.charAt(i) : 0;
            if (c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '%') {
                if (start < 0) {
                    start = i;
                }
            } else if (start >= 0) {
                if (i - start > 1) {
                    check(AdblockTable.hash(url, start, i), request, verdict);
                }
                start = -1;
            }
        }
        for (String site : names(request.page)) {
            check(siteHash(site), request, verdict);
        }
        check(EVERY_REQUEST, request, verdict);
    }

    private void check(long word, Request request, Verdict verdict) {
        for (int i = table.find(word); table.is(i, word); i++) {
            Rule rule = rule(table.lineOf(i));
            if (!rule.matches(request)) {
                continue;
            }
            if (rule.exception) {
                if (rule.standInOnly) {
                    verdict.refused.add(rule.standIn);
                } else {
                    verdict.allowed = true;
                }
                continue;
            }
            if (!rule.standInOnly) {
                verdict.blocked = true;
                verdict.important |= rule.important;
            }
            if (!rule.standIn.isEmpty()) {
                verdict.standIns.add(rule);
            }
        }
    }

    private boolean listed(Request request) {
        // Hashing from the end gives the hash of every parent domain on the way.
        String host = request.host;
        long hash = DOMAIN_START;
        for (int i = host.length() - 1; i >= 0; i--) {
            hash = (hash ^ host.charAt(i)) * DOMAIN_PRIME;
            if ((i == 0 || host.charAt(i - 1) == '.')
                    && (contains(everywhere, hash) || !request.sameSite && contains(thirdParty, hash))
                    // Opening a listed site on purpose: leave its own files alone.
                    && !within(request.page, host.substring(i))) {
                return true;
            }
        }
        return false;
    }

    private static final long DOMAIN_START = 0xcbf29ce484222325L;
    private static final long DOMAIN_PRIME = 0x100000001b3L;

    /** Whether a host is in a list of names, where ~ excludes and nothing but exclusions means everywhere else. */
    static boolean listed(String[] names, String host) {
        boolean limited = false;
        boolean found = false;
        for (String name : names) {
            if (name.startsWith("~")) {
                if (isSite(host, name.substring(1))) {
                    return false;
                }
            } else {
                limited = true;
                found |= isSite(host, name);
            }
        }
        return found || !limited;
    }

    /** "example.com" matches it and its subdomains; "example.*" any ending; "/regex/" what it finds. */
    private static boolean isSite(String host, String name) {
        if (name.startsWith("/")) {
            try {
                return Pattern.compile(name.substring(1, name.length() - 1)).matcher(host).find();
            } catch (PatternSyntaxException e) {
                return false;
            }
        }
        return within(name.endsWith(".*") ? entity(host) : host, name);
    }

    static boolean within(String host, String domain) {
        return host.endsWith(domain) && (host.length() == domain.length()
                || host.charAt(host.length() - domain.length() - 1) == '.');
    }

    /** Every name a list can use for a host: a.example.co.uk, example.co.uk, co.uk, uk, a.example.*, example.* */
    static Set<String> names(String host) {
        Set<String> names = new HashSet<>();
        for (String name : new String[]{host, entity(host)}) {
            for (String part = name; !part.isEmpty() && !part.equals("*"); ) {
                names.add(part);
                int dot = part.indexOf('.');
                part = dot < 0 ? "" : part.substring(dot + 1);
            }
        }
        return names;
    }

    /** www.example.co.uk as www.example.* */
    private static String entity(String host) {
        String site = site(host);
        int dot = site.indexOf('.');
        return dot < 0 ? host : host.substring(0, host.length() - site.length() + dot + 1) + "*";
    }

    /**
     * Filter-list pattern from a place in the text: * is anything, ^ a separator or the end.
     *
     * @param toEnd whether the match has to reach the end of the text
     */
    static boolean matches(String pattern, int p, String text, int t, boolean toEnd) {
        for (; p < pattern.length(); p++, t++) {
            char c = pattern.charAt(p);
            if (c == '*') {
                if (p == pattern.length() - 1) {
                    return true;
                }
                for (int next = t; next <= text.length(); next++) {
                    if (matches(pattern, p + 1, text, next, toEnd)) {
                        return true;
                    }
                }
                return false;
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
        return !toEnd || t == text.length();
    }

    /** Lower-case host of an http(s) URL, or null. */
    static String host(String url) {
        if (url == null || !(url.regionMatches(true, 0, "http://", 0, 7) || url.regionMatches(true, 0, "https://", 0, 8))) {
            return null;
        }
        int start = url.indexOf("//") + 2;
        int end = start;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) {
            end++;
        }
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

    private static final Set<String> SHARED_ENDINGS = new HashSet<>(Arrays.asList(
            "ac", "asn", "co", "com", "ed", "edu", "go", "gob", "gouv", "gov", "gr", "govt", "id", "lg", "ltd", "me",
            "mil", "ne", "net", "nhs", "nom", "or", "org", "plc", "sch", "web"));

    /** The domain someone registered: two labels, or three for endings like co.uk and com.au. */
    static String site(String host) {
        int last = host.lastIndexOf('.');
        int second = host.lastIndexOf('.', last - 1);
        if (last < 0 || second < 0 || Character.isDigit(host.charAt(host.length() - 1))) {
            return host;
        }
        if (host.length() - last == 3 && SHARED_ENDINGS.contains(host.substring(second + 1, last))) {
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
            long hash = DOMAIN_START;
            // Backwards, like listed(); every line ends in a newline.
            for (int i = chunk.length() - 2; i >= 0; i--) {
                char c = chunk.charAt(i);
                if (c == '\n') {
                    result[n++] = hash;
                    hash = DOMAIN_START;
                } else {
                    hash = (hash ^ c) * DOMAIN_PRIME;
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
