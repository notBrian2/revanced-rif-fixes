"""Rebuild AdblockLists.java from uBlock Origin's default filter lists.

    python scripts/update_filter_lists.py [folder with already downloaded lists]

rif's browser is a WebView, which can only block whole requests, so this keeps what the extension can apply:
- rules that block a whole domain (||example.com^)
- either of them only on other sites ($third-party)
- rules that block an address under a domain (||example.com/ads.js)
- the exceptions (@@) that touch those domains, so sites uBlock keeps working keep working here too
Hiding page elements, scripts, pop-ups and whole-domain rules for request types other than scripts are left out.
So is Peter Lowe's list, also a uBlock default: its licence forbids commercial use, which the GPL doesn't allow.
"""
import re
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

UASSETS = "https://ublockorigin.github.io/uAssetsCDN/filters/"
THIRD = "https://ublockorigin.pages.dev/thirdparties/"
LISTS = {
    "filters.min.txt": UASSETS + "filters.min.txt",
    "badware.min.txt": UASSETS + "badware.min.txt",
    "privacy.min.txt": UASSETS + "privacy.min.txt",
    "unbreak.min.txt": UASSETS + "unbreak.min.txt",
    "quick-fixes.min.txt": UASSETS + "quick-fixes.min.txt",
    "easylist.txt": THIRD + "easylist.txt",
    "easyprivacy.txt": THIRD + "easyprivacy.txt",
    "urlhaus-filter-agh-online.txt": "https://malware-filter.gitlab.io/urlhaus-filter/urlhaus-filter-agh-online.txt",
}
OUT = Path(__file__).resolve().parent.parent / (
    "extensions/riffixes/src/main/java/app/revanced/extension/riffixes/AdblockLists.java")

# What uBlock's "!#if" lines see here: a mobile Chromium without extension powers.
TRUE_FLAGS = {"env_mobile", "env_chromium", "ext_ublock"}

RULE = re.compile(r"^\|\|([a-z0-9_-]+(?:\.[a-z0-9_-]+)+)([/^*][^$]*?)?(?:\$([^/]*))?$", re.I)
THIRD_PARTY = {"third-party", "3p", "strict3p"}
FIRST_PARTY = {"~third-party", "first-party", "1p", "strict1p", "~3p"}
TYPES = {"script", "image", "stylesheet", "css", "xhr", "xmlhttprequest", "subdocument", "frame", "media", "font",
         "object", "ping", "beacon", "other", "websocket"}
MIN_BLOCKED = 80_000
CHUNK = 60_000  # a Java string constant holds at most 65535 bytes


def fetch(name):
    if len(sys.argv) > 1:
        return (Path(sys.argv[1]) / name).read_text("utf-8")
    # curl instead of urllib: Python 3.10 on Windows can fail to verify some of these certificates.
    done = subprocess.run(["curl", "-sfL", "--max-time", "90", LISTS[name]], capture_output=True)
    if done.returncode or not done.stdout:
        raise SystemExit(f"could not download {name}: curl exit {done.returncode}")
    return done.stdout.decode("utf-8")


def condition(text):
    text = text.strip().strip("()")
    if "||" in text:
        return any(condition(part) for part in text.split("||"))
    if "&&" in text:
        return all(condition(part) for part in text.split("&&"))
    return not condition(text[1:]) if text.startswith("!") else text in TRUE_FLAGS


def rules(text):
    """Active lines of a list, following its !#if / !#else / !#endif blocks."""
    stack = []
    for line in text.splitlines():
        line = line.strip()
        if line.startswith("!#if"):
            stack.append(condition(line[4:]))
        elif line.startswith("!#else") and stack:
            stack[-1] = not stack[-1]
        elif line.startswith("!#endif") and stack:
            stack.pop()
        elif line and line[0] not in "![" and all(stack):
            yield line


def main():
    with ThreadPoolExecutor(len(LISTS)) as pool:
        texts = dict(zip(LISTS, pool.map(fetch, LISTS)))

    blocks, cancelled, paths, cancelled_paths, allows = set(), set(), set(), set(), []
    for text in texts.values():
        for line in rules(text):
            allow = line.startswith("@@")
            match = RULE.match(line[2:] if allow else line)
            if not match:
                continue
            host, path = match[1].lower(), (match[2] or "").lower()
            options = [o.strip() for o in (match[3] or "").split(",") if o.strip()]
            if allow:
                rule = parse_allow(host, path, options)
                if rule:
                    allows.append(rule)
                continue
            names = set(options) - {"important", "all"}
            bad = "badfilter" in names
            names.discard("badfilter")
            if path not in ("^", ""):
                # The path already says what kind of file it is, so a request type can be ignored.
                if names <= THIRD_PARTY | TYPES and len(re.findall(r"[a-z0-9]", path)) >= 2:
                    party = "3" if names & THIRD_PARTY else "*"
                    (cancelled_paths if bad else paths).add((host, path, party, ""))
                continue
            # "Only scripts from this domain" is how trackers like Google Analytics are listed: take the whole domain.
            if names - THIRD_PARTY and not ("script" in names and names <= THIRD_PARTY | TYPES):
                continue
            (cancelled if bad else blocks).add((host, bool(names & THIRD_PARTY)))

    blocks -= cancelled
    everywhere = {h for h, third in blocks if not third}
    third = {h for h, t in blocks if t}
    # A listed parent domain already covers its subdomains.
    everywhere = {h for h in everywhere if not any(p in everywhere for p in parents(h))}
    third = {h for h in third if h not in everywhere and not any(p in everywhere or p in third for p in parents(h))}
    listed = everywhere | third
    children = {p for h in listed for p in parents(h)}
    paths = sorted(p for p in paths - cancelled_paths
                   if p[0] not in everywhere and not any(d in everywhere for d in parents(p[0])))
    for p in paths:
        listed.add(p[0])
        children.update(parents(p[0]))
    allows = sorted({a for a in allows
                     if a[0] in listed or a[0] in children or any(p in listed for p in parents(a[0]))})
    if len(everywhere) < MIN_BLOCKED:
        raise SystemExit(f"only {len(everywhere)} domains: a list is missing or changed format")

    write(sorted(everywhere), sorted(third), ["\t".join(p) for p in paths], ["\t".join(a) for a in allows])
    print(f"{len(everywhere)} domains, {len(third)} third-party only, {len(paths)} paths, {len(allows)} exceptions, "
          f"{OUT.stat().st_size} bytes")


def parents(host):
    labels = host.split(".")
    return [".".join(labels[i:]) for i in range(1, len(labels) - 1)]


def parse_allow(host, path, options):
    party, sites = "*", ""
    for option in options:
        key, _, value = option.partition("=")
        if key in ("domain", "from"):
            if "/" in value:
                return None
            sites = value.lower()
        elif option in THIRD_PARTY:
            party = "3"
        elif option in FIRST_PARTY:
            party = "1"
        elif key.lstrip("~") not in TYPES and key != "important":
            return None  # pop-ups, cosmetic exceptions, rewrites: nothing here to undo
    return host, path, party, sites


def write(everywhere, third, paths, allows):
    def constant(name, lines):
        chunks, current, size = [], [], 0
        for line in lines:
            if size + len(line) + 1 > CHUNK:
                chunks.append(current)
                current, size = [], 0
            current.append(line)
            size += len(line) + 1
        chunks.append(current)
        body = "".join('            "' + "".join(l + "\n" for l in c).replace("\\", "\\\\").replace('"', '\\"')
                       .replace("\t", "\\t").replace("\n", "\\n") + '",\n' for c in chunks)
        return f"    static final String[] {name} = {{\n{body}    }};\n"

    text = (
        "package app.revanced.extension.riffixes;\n\n"
        "/**\n"
        " * Generated by scripts/update_filter_lists.py. Do not edit.\n *\n"
        " * Domain rules from uBlock Origin's default lists: uBlock filters (GPLv3, github.com/uBlockOrigin/uAssets),\n"
        " * EasyList and EasyPrivacy (GPLv3 / CC BY-SA 3.0, easylist.to), URLhaus filter (CC0 / MIT,\n"
        " * gitlab.com/malware-filter/urlhaus-filter).\n"
        " */\n"
        "final class AdblockLists {\n    private AdblockLists() {\n    }\n\n"
        "    /** Blocked on every site. */\n" + constant("EVERYWHERE", everywhere) +
        "\n    /** Blocked only on other sites. */\n" + constant("THIRD_PARTY", third) +
        "\n    /** Blocked addresses, in the same form as ALLOWED. */\n" + constant("PATHS", paths) +
        "\n    /** Exceptions: host, path pattern, party (* any, 1 first, 3 third), sites split by |. */\n" +
        constant("ALLOWED", allows) + "}\n")
    if not text.isascii():
        raise SystemExit("unexpected non-ASCII text in the lists")
    OUT.write_bytes(text.encode("ascii"))


if __name__ == "__main__":
    main()
