/**
 * Rebuilds the ad blocker's generated files from uBlock Origin's default filter lists and its page scripts.
 *
 *     node scripts/update_filter_lists.mjs [folder for downloads, reused if the files are already there]
 *
 * uBlock Origin itself is downloaded too: its parser reads the lists, and its scriptlets and procedural filter
 * engine go into the page script. Both projects are GPLv3. Needs Node 22+, git and curl.
 *
 * Written: AdblockLists.java (requests), AdblockPageRules.java (page rules), AdblockPageScript.java (the script run
 * in every page: scripts/adblock-page.js with uBlock's code filled in) and AdblockResources.java (stand-in files).
 *
 * Left out, because a WebView can't do it: rewriting responses or addresses (csp, replace, removeparam, urlskip,
 * HTML filters, response headers), and rules on IP addresses or CNAMEs. Peter Lowe's list, also a uBlock default,
 * is left out because its licence forbids commercial use, which the GPL doesn't allow.
 */
import { execFile, execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { promisify } from 'node:util';

const UBLOCK = '1.78.2';
const UASSETS = 'https://ublockorigin.github.io/uAssetsCDN/filters/';
const THIRD = 'https://ublockorigin.pages.dev/thirdparties/';
const LISTS = [
    // name, address, may use uBlock's "trusted" scripts (only its own lists may)
    ['filters.min.txt', UASSETS, true],
    ['badware.min.txt', UASSETS, true],
    ['privacy.min.txt', UASSETS, true],
    ['unbreak.min.txt', UASSETS, true],
    ['quick-fixes.min.txt', UASSETS, true],
    ['easylist.txt', THIRD, false],
    ['easyprivacy.txt', THIRD, false],
    ['urlhaus-filter-agh-online.txt', 'https://malware-filter.gitlab.io/urlhaus-filter/', false],
];
/** What uBlock's "!#if" lines see here: a mobile Chromium browser. */
const ENVIRONMENT = ['chromium', 'mobile', 'ublock', 'native_css_has'];

const SCRIPTS = dirname(fileURLToPath(import.meta.url));
const OUT = resolve(SCRIPTS, '../extensions/riffixes/src/main/java/app/revanced/extension/riffixes');
/** A Java string constant holds at most 65535 bytes. */
const CHUNK = 60_000;

// Request types, matching AdblockFilter.
const TYPES = {
    SCRIPT: 1, IMAGE: 2, CSS: 4, XHR: 8, FRAME: 16, MEDIA: 32, FONT: 64, OBJECT: 128, PING: 256, OTHER: 512,
    POPUP: 1024, GHIDE: 2048, SHIDE: 4096, PAGE: 8192,
};
const ANY_REQUEST = 1023;

const folder = process.argv[2] ? resolve(process.argv[2]) : mkdtempSync(join(tmpdir(), 'rif-lists-'));
mkdirSync(folder, { recursive: true });
const texts = await download();
const ublock = join(folder, `uBlock-${UBLOCK}`);
const load = path => import(pathToFileURL(join(ublock, path)).href);
const sfp = await load('src/js/static-filtering-parser.js');
const { getTrustedTokens } = await load('src/js/trusted-tokens.js');
const { registeredScriptlets } = await load('src/js/resources/base.js');
await load('src/js/resources/scriptlets.js');
const redirects = (await load('src/js/redirect-resources.js')).default;

/** Names of uBlock's option constants, for the report of what was skipped. */
const optionNames = new Map(Object.entries(sfp)
    .filter(([name]) => name.startsWith('NODE_TYPE_NET_OPTION_NAME_'))
    .map(([name, type]) => [type, name.slice(26).toLowerCase()]));
const skipped = new Map();
const network = new Map();
const badNetwork = new Set();
const page = new Map();
const generic = new Set();
const genericExceptions = new Set();
const usedScriptlets = new Set();
const usedResources = new Set();

const scriptletNames = new Map();
for ( const details of registeredScriptlets ) {
    for ( const name of [details.name, ...(details.aliases ?? [])] ) {
        scriptletNames.set(name, details);
    }
}
const resourceNames = new Map();
for ( const [name, { alias }] of redirects ) {
    for ( const other of [name, ...(alias === undefined ? [] : [alias].flat())] ) {
        if ( resourceNames.has(other) === false ) { resourceNames.set(other, name); }
    }
}

// Lists may also run the stand-in scripts in a page.
for ( const [name, file] of resourceNames ) {
    if ( file.endsWith('.js') === false ) { continue; }
    const details = { name: file, dependencies: [], requiresTrust: redirects.get(file).requiresTrust, resource: true };
    for ( const other of [name, `${name}.js`] ) {
        if ( scriptletNames.has(other) === false ) { scriptletNames.set(other, details); }
    }
}

for ( const [name, , trusted] of LISTS ) {
    read(texts.get(name), trusted);
}
const written = [writeLists(), writePageRules(), writeScript(), writeResources()];
console.log(written.join('\n'));
console.log(`skipped: ${[...skipped].sort((a, b) => b[1] - a[1]).map(([k, n]) => `${k} ${n}`).join(', ')}`);

/******************************************************************************/

async function download() {
    const run = promisify(execFile);
    const result = new Map();
    const jobs = LISTS.map(async ([name, base]) => {
        const file = join(folder, name);
        if ( existsSync(file) === false ) {
            await run('curl', ['-sfL', '--max-time', '90', '-o', file, base + name]);
        }
        const text = readFileSync(file, 'utf8');
        if ( text.length < 10_000 ) { throw new Error(`${name} looks wrong`); }
        result.set(name, text);
    });
    if ( existsSync(join(folder, `uBlock-${UBLOCK}`)) === false ) {
        jobs.push(run('git', ['clone', '-q', '-c', 'advice.detachedHead=false', '--depth', '1', '--branch', UBLOCK,
            'https://github.com/gorhill/uBlock', join(folder, `uBlock-${UBLOCK}`)]));
    }
    await Promise.all(jobs);
    return result;
}

function skip(reason) {
    skipped.set(reason, (skipped.get(reason) ?? 0) + 1);
}

function read(text, trustedSource) {
    const parser = new sfp.AstFilterParser({
        nativeCssHas: true,
        trustedSource,
        trustedTokens: getTrustedTokens(),
    });
    const lines = sfp.utils.preparser.prune(text, ENVIRONMENT).split(/\r?\n/);
    for ( let i = 0; i < lines.length; i++ ) {
        let line = lines[i];
        while ( line.endsWith(' \\') && lines[i + 1]?.startsWith('    ') ) {
            line = line.slice(0, -2).trim() + lines[++i].trim();
        }
        parser.parse(line);
        if ( parser.isFilter() === false ) { continue; }
        if ( parser.hasError() ) {
            skip('rejected by uBlock\'s parser');
        } else if ( parser.isExtendedFilter() ) {
            readPageRule(parser);
        } else {
            readNetworkRule(parser);
        }
    }
}

function domains(iterator) {
    const result = [];
    for ( const { hn, not, bad } of iterator ) {
        if ( bad === false || bad === undefined ) { result.push({ hn, not: Boolean(not) }); }
    }
    return result;
}

function readPageRule(parser) {
    if ( parser.isResponseheaderFilter() ) { return skip('response header'); }
    if ( parser.isHtmlFilter() ) { return skip('HTML filter'); }
    const exception = parser.isException();
    let rule;
    if ( parser.isScriptletFilter() ) {
        const args = parser.getScriptletArgs();
        if ( args.length === 0 ) {
            if ( exception === false ) { return skip('empty scriptlet'); }
            rule = 'J[]';
        } else {
            const details = scriptletNames.get(`${args[0]}.js`) ?? scriptletNames.get(args[0]);
            if ( details === undefined ) { return skip('unknown scriptlet'); }
            if ( details.requiresTrust && parser.options.trustedSource !== true ) { return skip('untrusted scriptlet'); }
            args[0] = details.name;
            if ( exception === false ) { usedScriptlets.add(details.name); }
            rule = `J${JSON.stringify(args)}`;
        }
    } else {
        const { compiled } = parser.result;
        if ( compiled === undefined || compiled.length <= 1 ) { return skip('unusable selector'); }
        rule = compiled.startsWith('{') ? `P${compiled}` : `C${compiled}`;
    }
    if ( /[\t\n]/.test(rule) ) { return skip('unusual characters'); }

    const isGenericCss = rule.startsWith('C');
    const listed = parser.hasOptions() ? domains(parser.getExtFilterDomainIterator()) : [];
    if ( listed.length === 0 ) {
        if ( parser.hasOptions() ) { return; }
        if ( isGenericCss ) {
            (exception ? genericExceptions : generic).add(rule.slice(1));
        } else if ( exception ) {
            entry(rule).add('-*');
        } else {
            // As in uBlock: only plain selectors may apply everywhere.
            skip('generic procedural or scriptlet');
        }
        return;
    }
    for ( const { hn, not } of listed ) {
        if ( exception && not ) { continue; }
        entry(rule).add(`${exception || not ? '-' : '+'}${hn}`);
    }
    if ( exception === false && isGenericCss && listed.every(a => a.not) ) {
        generic.add(rule.slice(1));
    }
}

function entry(rule) {
    let hosts = page.get(rule);
    if ( hosts === undefined ) { page.set(rule, hosts = new Set()); }
    return hosts;
}

/** One rule: flags, pattern, types, sites, request hosts, methods, stand-in file. See AdblockFilter.Rule. */
function readNetworkRule(parser) {
    const T = sfp;
    const typeNodes = new Map([
        [T.NODE_TYPE_NET_OPTION_NAME_SCRIPT, TYPES.SCRIPT],
        [T.NODE_TYPE_NET_OPTION_NAME_IMAGE, TYPES.IMAGE],
        [T.NODE_TYPE_NET_OPTION_NAME_CSS, TYPES.CSS],
        [T.NODE_TYPE_NET_OPTION_NAME_XHR, TYPES.XHR],
        [T.NODE_TYPE_NET_OPTION_NAME_FRAME, TYPES.FRAME],
        [T.NODE_TYPE_NET_OPTION_NAME_MEDIA, TYPES.MEDIA],
        [T.NODE_TYPE_NET_OPTION_NAME_FONT, TYPES.FONT],
        [T.NODE_TYPE_NET_OPTION_NAME_OBJECT, TYPES.OBJECT],
        [T.NODE_TYPE_NET_OPTION_NAME_PING, TYPES.PING],
        [T.NODE_TYPE_NET_OPTION_NAME_OTHER, TYPES.OTHER],
        [T.NODE_TYPE_NET_OPTION_NAME_POPUP, TYPES.POPUP],
        [T.NODE_TYPE_NET_OPTION_NAME_GHIDE, TYPES.GHIDE],
        [T.NODE_TYPE_NET_OPTION_NAME_EHIDE, TYPES.GHIDE | TYPES.SHIDE],
        [T.NODE_TYPE_NET_OPTION_NAME_SHIDE, TYPES.SHIDE],
    ]);
    const exception = parser.isException();
    let flags = exception ? '@' : '';
    let types = 0, notTypes = 0, typed = false, all = false, bad = false;
    let sites = [], hosts = [], methods = '', redirect = '';
    for ( const type of parser.getNodeTypes() ) {
        const negated = parser.isNegatedOption(type);
        const value = () => parser.getNetOptionValue(type);
        if ( typeNodes.has(type) ) {
            typed = true;
            if ( negated ) { notTypes |= typeNodes.get(type); } else { types |= typeNodes.get(type); }
            continue;
        }
        switch ( type ) {
        case T.NODE_TYPE_NET_OPTION_NAME_ALL:
            all = true;
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_DOC:
            typed = true;
            // Opening a page is never stopped, but an exception for a page switches everything off on it.
            if ( negated ) { notTypes |= TYPES.PAGE; } else if ( exception ) { types |= TYPES.PAGE; }
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_BADFILTER:
            bad = true;
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_IMPORTANT:
            flags += '!';
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_MATCHCASE:
            flags += 'c';
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_1P:
        case T.NODE_TYPE_NET_OPTION_NAME_STRICT1P:
            flags += negated ? '3' : '1';
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_3P:
        case T.NODE_TYPE_NET_OPTION_NAME_STRICT3P:
            flags += negated ? '1' : '3';
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_FROM:
            sites = domains(parser.getNetFilterFromOptionIterator()).map(a => (a.not ? '~' : '') + a.hn);
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_TOP:
            sites = domains(parser.getNetFilterTopOptionIterator()).map(a => (a.not ? '~' : '') + a.hn);
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_TO:
            hosts.push(...domains(parser.getNetFilterToOptionIterator()).map(a => (a.not ? '~' : '') + a.hn));
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_DENYALLOW:
            hosts.push(...domains(parser.getNetFilterDenyallowOptionIterator()).map(a => '~' + a.hn));
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_METHOD:
            methods = value().toLowerCase();
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_MP4:
            types |= TYPES.MEDIA;
            typed = true;
            redirect = 'noop-1s.mp4';
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_EMPTY:
            redirect = 'empty';
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_REDIRECTRULE:
            flags += 'r';
            // fall through
        case T.NODE_TYPE_NET_OPTION_NAME_REDIRECT:
            redirect = value();
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_NOOP:
        case T.NODE_TYPE_NET_OPTION_NAME_REASON:
            break;
        case T.NODE_TYPE_NET_OPTION_NAME_WEBSOCKET:
        case T.NODE_TYPE_NET_OPTION_NAME_WEBRTC:
            // Not visible to a WebView. Only matters if the rule names nothing else.
            typed = true;
            break;
        default:
            if ( optionNames.has(type) ) { return skip(`$${optionNames.get(type)}`); }
        }
    }
    if ( all ) {
        types = ANY_REQUEST | TYPES.POPUP;
    } else if ( typed ) {
        if ( types === 0 && notTypes !== 0 ) { types = ANY_REQUEST; }
        types &= ~notTypes;
        if ( types === 0 ) { return skip('for whole pages or sockets only'); }
    } else {
        types = ANY_REQUEST;
    }

    let pattern = parser.getNetPattern();
    if ( parser.isAnyPattern() ) {
        pattern = '';
    } else if ( parser.isRegexPattern() ) {
        flags += 'x';
    } else {
        if ( parser.isLeftHnAnchored() ) { flags += 'h'; } else if ( parser.isLeftAnchored() ) { flags += '|'; }
        if ( parser.isRightAnchored() ) { flags += '$'; }
        // uBlock reads a bare host name as ||host^.
        if ( parser.isHostnamePattern() && /[|h]/.test(flags) === false ) { flags += 'h'; }
        if ( parser.isHostnamePattern() && pattern.endsWith('^') === false ) { pattern += '^'; }
        if ( flags.includes('c') === false ) { pattern = pattern.toLowerCase(); }
    }
    if ( redirect !== '' ) {
        const [, token, priority] = /^(.*?)(?::(-?\d+))?$/.exec(redirect);
        const name = resourceNames.get(token);
        if ( name === undefined ) {
            if ( token !== 'none' ) { skip(`stand-in ${token}`); }
            if ( flags.includes('r') || exception ) { return; }
            redirect = '';
        } else {
            if ( exception === false ) { usedResources.add(name); }
            redirect = `${name}:${priority ?? 0}`;
        }
    } else if ( flags.includes('r') && exception === false ) {
        return;
    }
    if ( exception && redirect !== '' ) {
        // Only takes that stand-in away; the request stays blocked.
        flags += 'r';
    }
    const rule = [
        [...new Set(flags)].sort().join(''), pattern, types.toString(16),
        sites.sort().join('|'), hosts.sort().join('|'), methods, redirect,
    ];
    if ( rule.some(a => /[\t\n]/.test(a)) ) { return skip('unusual characters'); }
    const key = rule.join('\t');
    if ( bad ) { badNetwork.add(key); } else { network.set(key, rule); }
}

/******************************************************************************/

function parents(host) {
    const labels = host.split('.');
    return labels.slice(1, -1).map((_, i) => labels.slice(i + 1).join('.'));
}

/** Words in a pattern that must appear, whole, in every address it matches. */
function tokens([flags, pattern]) {
    if ( flags.includes('x') || pattern === '' ) { return []; }
    const text = pattern.toLowerCase();
    const result = [];
    for ( const match of text.matchAll(/[a-z0-9%]+/g) ) {
        const before = match.index === 0 ? (/[h|]/.test(flags) ? '/' : '*') : text[match.index - 1];
        const end = match.index + match[0].length;
        const after = end === text.length ? (flags.includes('$') ? '/' : '*') : text[end];
        if ( before !== '*' && after !== '*' && match[0].length > 1 ) { result.push(match[0]); }
    }
    return result;
}

function writeLists() {
    for ( const key of badNetwork ) { network.delete(key); }
    const everywhere = new Set(), third = new Set(), rules = [];
    for ( const rule of network.values() ) {
        const [flags, pattern, types, ...rest] = rule;
        const plain = types === ANY_REQUEST.toString(16) && rest.every(a => a === '') &&
            /^[a-z0-9_-]+(\.[a-z0-9_-]+)+\^$/.test(pattern);
        if ( plain && flags === 'h' ) {
            everywhere.add(pattern.slice(0, -1));
        } else if ( plain && flags === '3h' ) {
            third.add(pattern.slice(0, -1));
        } else {
            rules.push(rule);
        }
    }
    // A listed parent domain already covers its subdomains.
    for ( const host of [...everywhere] ) {
        if ( parents(host).some(a => everywhere.has(a)) ) { everywhere.delete(host); }
    }
    for ( const host of [...third] ) {
        if ( everywhere.has(host) || parents(host).some(a => everywhere.has(a) || third.has(a)) ) { third.delete(host); }
    }
    if ( everywhere.size < 80_000 ) { throw new Error(`only ${everywhere.size} domains: a list changed format`); }

    const counts = new Map();
    for ( const rule of rules ) {
        for ( const token of new Set(tokens(rule)) ) { counts.set(token, (counts.get(token) ?? 0) + 1); }
    }
    for ( const common of ['http', 'https', 'www', 'com', 'js', 'net', 'html', 'php', 'jpg', 'png', 'css', 'api'] ) {
        counts.set(common, 1e6 + (counts.get(common) ?? 0));
    }
    let untokenized = 0;
    const lines = rules.map(rule => {
        const token = tokens(rule).sort((a, b) => counts.get(a) - counts.get(b) || b.length - a.length)[0] ?? '';
        if ( token === '' && (rule[3] === '' || /(^|\|)[~/]/.test(rule[3])) ) { untokenized += 1; }
        return [token, ...rule].join('\t');
    });
    return write('AdblockLists', 'Request rules from uBlock Origin\'s default lists.', [
        ['EVERYWHERE', 'Domains blocked on every site.', [...everywhere].sort()],
        ['THIRD_PARTY', 'Domains blocked only on other sites.', [...third].sort()],
        ['RULES', 'Everything else: a word the address must have, then the fields of AdblockFilter.Rule.', lines.sort()],
    ]) + `: ${everywhere.size} domains, ${third.size} third-party only, ${rules.length} rules ` +
        `(${untokenized} checked on every request)`;
}

function writePageRules() {
    const plain = [...generic].filter(a => genericExceptions.has(a) === false).sort();
    const lines = [];
    const counts = { C: 0, P: 0, J: 0 };
    for ( const [rule, hosts] of [...page].sort((a, b) => a[0] < b[0] ? -1 : 1) ) {
        counts[rule[0]] += 1;
        // Some rules name thousands of sites, too many for one string: repeat the rule.
        const sorted = [...hosts].sort();
        for ( let i = 0; i < sorted.length; i += 1000 ) {
            lines.push(`${rule}\t${sorted.slice(i, i + 1000).join('\t')}`);
        }
    }
    // Simple selectors can share one CSS rule. One the web view doesn't know would void its whole rule, so the
    // others get their own.
    const simple = plain.filter(a => /^[.#][\w-]+$/.test(a));
    const others = plain.filter(a => /^[.#][\w-]+$/.test(a) === false);
    return write('AdblockPageRules', 'Page rules from uBlock Origin\'s default lists.', [
        ['GENERIC', 'Class and id selectors hidden on every site.', simple],
        ['GENERIC_OTHER', 'Other selectors hidden on every site.', others],
        ['SITES', 'C selector, P procedural rule or J scriptlet; then the sites it applies (+) or doesn\'t apply (-) to.',
            lines],
    ]) + `: ${plain.length} everywhere, for some sites ${counts.C} plain, ${counts.P} procedural, ${counts.J} scriptlets`;
}

function writeScript() {
    const functions = new Map();
    const add = name => {
        if ( functions.has(name) ) { return; }
        const details = registeredScriptlets.find(a => a.name === name);
        if ( details === undefined ) { throw new Error(`scriptlet part ${name} is missing`); }
        functions.set(name, details.fn);
        (details.dependencies ?? []).forEach(a => add(typeof a === 'function' ? a.details.name : a));
    };
    const used = [...usedScriptlets].sort();
    const isResource = name => registeredScriptlets.some(a => a.name === name) === false;
    used.filter(a => isResource(a) === false).forEach(add);
    const code = [...functions.values()].map(a => a.toString()).join('\n');
    const table = used.map(a => `${JSON.stringify(a)}: ${isResource(a)
        ? `function() {\n${readFileSync(join(ublock, 'src/web_accessible_resources', a), 'utf8')}\n}`
        : functions.get(a).name}`).join(',\n');
    const procedural = readFileSync(
        join(ublock, 'platform/mv3/extension/js/scripting/css-procedural-api.js'), 'utf8');
    const script = readFileSync(join(SCRIPTS, 'adblock-page.js'), 'utf8')
        .replace('/*PROCEDURAL*/', () => procedural)
        .replace('/*SCRIPTLETS*/', () => code)
        .replace('/*SCRIPTLET_TABLE*/', () => table)
        .replace(/\r\n/g, '\n');
    const check = join(folder, 'adblock-page.built.js');
    writeFileSync(check, script);
    execFileSync(process.execPath, ['--check', check]);
    return write('AdblockPageScript', 'scripts/adblock-page.js with uBlock Origin\'s scriptlets and procedural filters.', [
        ['SCRIPT', 'Join the parts.', script],
    ]) + `: ${usedScriptlets.size} scriptlets, ${script.length} characters`;
}

function writeResources() {
    const lines = [...usedResources].sort().map(name =>
        `${name}\t${readFileSync(join(ublock, 'src/web_accessible_resources', name)).toString('base64')}`);
    return write('AdblockResources', 'Harmless stand-ins from uBlock Origin for scripts that sites insist on.', [
        ['FILES', 'Name and Base64 contents. Join the parts.', `${lines.join('\n')}\n`],
    ]) + `: ${lines.length} files`;
}

/** @param constants name, comment, and either lines (never split over two strings) or a text (split anywhere) */
function write(name, about, constants) {
    let source = `package app.revanced.extension.riffixes;

/**
 * Generated by scripts/update_filter_lists.mjs. Do not edit.
 *
 * ${about}
 * Sources: uBlock Origin ${UBLOCK} and its uBlock filters (GPLv3, github.com/gorhill/uBlock and
 * github.com/uBlockOrigin/uAssets), EasyList and EasyPrivacy (GPLv3 / CC BY-SA 3.0, easylist.to), URLhaus filter
 * (CC0 / MIT, gitlab.com/malware-filter/urlhaus-filter).
 */
final class ${name} {
    private ${name}() {
    }
`;
    for ( const [constant, comment, content] of constants ) {
        const chunks = [];
        if ( typeof content === 'string' ) {
            let current = '', size = 0;
            for ( const c of content ) {
                const bytes = Buffer.byteLength(c) + (c === '\0' ? 1 : 0) + (c.length > 1 ? 2 : 0);
                if ( size + bytes > CHUNK ) { chunks.push(current); current = ''; size = 0; }
                current += c;
                size += bytes;
            }
            chunks.push(current);
        } else {
            let current = [], size = 0;
            for ( const line of content ) {
                const bytes = Buffer.byteLength(line) + 1;
                if ( bytes > CHUNK ) { throw new Error(`rule too long: ${line.slice(0, 80)}`); }
                if ( size + bytes > CHUNK ) { chunks.push(current.join('')); current = []; size = 0; }
                current.push(`${line}\n`);
                size += bytes;
            }
            chunks.push(current.join(''));
        }
        source += `\n    /** ${comment} */\n    static final String[] ${constant} = {\n`;
        source += chunks.map(a => `            ${javaString(a)},\n`).join('');
        source += '    };\n';
    }
    source += '}\n';
    writeFileSync(join(OUT, `${name}.java`), source);
    return `${name}.java ${source.length} bytes`;
}

function javaString(text) {
    const escapes = { '\\': '\\\\', '"': '\\"', '\n': '\\n', '\r': '\\r', '\t': '\\t' };
    return `"${text.replace(/[^ !#-[\]-~]/g, c =>
        escapes[c] ?? `\\u${c.charCodeAt(0).toString(16).padStart(4, '0')}`)}"`;
}
