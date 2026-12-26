/**
 * Runs in every page and frame of rif's browser, before the page's own scripts. Hides what the filter lists say
 * to hide, runs uBlock Origin's scriptlets, stops ad pop-ups and closes the gaps blocked ads leave.
 *
 * A template: update_filter_lists.mjs fills in the upper-case comments, and AdblockPage.java replaces
 * $BRIDGE$, $SIMPLE$ and $OTHERS$.
 */
(function rifAdblock() {
'use strict';

const bridge = window['$BRIDGE$'];
// Pages shouldn't find it. It's gone before their scripts start.
try { delete window['$BRIDGE$']; } catch { }
if ( !bridge ) { return; }

let rules;
try {
    rules = JSON.parse(bridge.rules(location.href, JSON.stringify([...(location.ancestorOrigins ?? [])])));
} catch { }
// Null when blocking is off or the lists leave this page alone.
if ( !rules ) { return; }

const { addEventListener } = EventTarget.prototype;
const listen = (target, type, handler) => addEventListener.call(target, type, handler, true);

/******************************************************************************/
// Scriptlets first: they have to be in place before the page's scripts.

if ( rules.scriptlets.length !== 0 ) {
    runScriptlets(rules.scriptlets);
}

/******************************************************************************/
// Hiding. Constructed style sheets work whatever the page's security policy says about inline styles.

const sheets = [];
const layered = css => typeof CSSLayerBlockRule === 'function' ? `@layer rif{${css}}` : css;
let everySheet = '';
const sheetsProperty = Object.getOwnPropertyDescriptor(Document.prototype, 'adoptedStyleSheets');

function attachSheets() {
    const current = [...sheetsProperty.get.call(document)];
    const missing = sheets.filter(sheet => current.includes(sheet) === false);
    if ( missing.length !== 0 ) {
        sheetsProperty.set.call(document, [...current, ...missing]);
    }
}

function insertCss(css) {
    const sheet = new CSSStyleSheet();
    // !important in a layer beats the page's own !important.
    sheet.replaceSync(layered(css));
    sheets.push(sheet);
    everySheet += `${css}\n`;
    attachSheets();
}

const HIDE = '{display:none!important}';

function hideEverywhere() {
    let simple = '$SIMPLE$';
    let others = '$OTHERS$';
    if ( rules.exceptions.length !== 0 ) {
        const except = new Set(rules.exceptions);
        const keep = text => text.split('\n').filter(selector => except.has(selector) === false).join('\n');
        simple = keep(simple);
        others = keep(others);
    }
    // One selector the web view can't read voids its whole rule, so only simple ones share a rule.
    insertCss(`${simple.replaceAll('\n', ',')}${HIDE}\n${others.replaceAll('\n', `${HIDE}\n`)}${HIDE}`);
}

try {
    if ( rules.generic ) { hideEverywhere(); }
    if ( rules.css.length !== 0 ) { insertCss(rules.css.map(selector => selector + HIDE).join('\n')); }

    // A page that sets its own list of sheets would drop these.
    Object.defineProperty(document, 'adoptedStyleSheets', {
        configurable: true,
        enumerable: true,
        get() { return sheetsProperty.get.call(document); },
        set(value) {
            sheetsProperty.set.call(document, value);
            attachSheets();
        },
    });
    // document.open() empties the list.
    listen(document, 'readystatechange', attachSheets);
    listen(window, 'load', attachSheets);
} catch { }

/******************************************************************************/

if ( rules.procedural.length !== 0 ) {
    try {
        const Filterer = proceduralFilterer();
        const filterer = new Filterer();
        filterer.addDeclaratives(rules.procedural.filter(rule => rule.cssable));
        const rest = rules.procedural.filter(rule => !rule.cssable);
        if ( rest.length !== 0 ) { filterer.addProcedurals(rest); }
    } catch { }
}

/******************************************************************************/
// Blocked images and frames leave a hole: hide the element. Same idea as uBlock's collapser.

const SOURCES = { IMG: 'currentSrc', IFRAME: 'src', EMBED: 'src', OBJECT: 'data', VIDEO: 'currentSrc' };
const hiddenToken = `r${Math.random().toString(36).slice(2, 12)}`;
let pending = new Set();
let collapseTimer;
let collapseReady = false;

function collapse() {
    collapseTimer = undefined;
    const elements = [...pending];
    pending = new Set();
    let blocked;
    try {
        blocked = JSON.parse(bridge.blocked(JSON.stringify(
            elements.map(element => element[SOURCES[element.tagName]] || element.src || ''))));
    } catch {
        return;
    }
    elements.forEach((element, i) => {
        if ( blocked[i] !== true ) { return; }
        if ( collapseReady === false ) {
            collapseReady = true;
            insertCss(`[${hiddenToken}]${HIDE}`);
        }
        element.setAttribute(hiddenToken, '');
    });
}

/** An empty frame that the page fills in itself never gets this script, so give it the style sheets from here. */
function dressEmptyFrame(frame) {
    try {
        const inner = frame.contentDocument;
        if ( inner === null || inner.URL !== 'about:blank' || inner.adoptedStyleSheets.length !== 0 ) { return; }
        const sheet = new frame.contentWindow.CSSStyleSheet();
        sheet.replaceSync(layered(everySheet));
        inner.adoptedStyleSheets = [sheet];
    } catch { }
}

function check(element) {
    if ( element.tagName === 'IFRAME' ) { dressEmptyFrame(element); }
    pending.add(element);
    collapseTimer ??= setTimeout(collapse, 0);
}

function mayBeBlocked(event) {
    const element = event.target;
    if ( !(element instanceof Element) || SOURCES[element.tagName] === undefined ) { return; }
    // Frames never report an error, only that they loaded.
    if ( event.type === 'load' && element.tagName !== 'IFRAME' && element.tagName !== 'OBJECT' ) { return; }
    check(element);
}

listen(document, 'error', mayBeBlocked);
listen(document, 'load', mayBeBlocked);
// In an old web view the script starts late, so some may have been blocked already.
document.querySelectorAll(Object.keys(SOURCES).join()).forEach(check);

/******************************************************************************/
// This browser has no tabs: a pop-up replaces the page being read. Stop the ones that go to ads.

function isAdPopup(url) {
    try {
        const target = new URL(String(url), document.baseURI);
        return /^https?:$/.test(target.protocol) && target.hostname !== location.hostname &&
            bridge.popup(target.href, location.href);
    } catch {
        return false;
    }
}

function wrap(owner, name, handler) {
    if ( typeof owner[name] === 'function' ) {
        owner[name] = new Proxy(owner[name], { apply: handler });
    }
}

wrap(window, 'open', (target, self, args) =>
    args.length !== 0 && isAdPopup(args[0]) ? null : Reflect.apply(target, self, args));
// Scripts "click" links they made up; a real tap doesn't come through here.
wrap(HTMLElement.prototype, 'click', (target, self, args) =>
    self instanceof HTMLAnchorElement && isAdPopup(self.href) ? undefined : Reflect.apply(target, self, args));

/******************************************************************************/
// Beacons only send data to trackers and the like. The app can't tell them from other requests, so ask it here.

wrap(Navigator.prototype, 'sendBeacon', (target, self, args) => {
    let blocked = false;
    try {
        blocked = args.length !== 0 && bridge.beacon(new URL(String(args[0]), document.baseURI).href, location.href);
    } catch { }
    // True is what a page gets when it was sent.
    return blocked || Reflect.apply(target, self, args);
});

/******************************************************************************/

function proceduralFilterer() {
    // uBlock Origin Lite's engine, with this page's style sheets in place of the extension's.
    const shim = {
        cssAPI: { insert: insertCss },
        requestAnimationFrame: callback => window.requestAnimationFrame(callback),
        cancelAnimationFrame: id => window.cancelAnimationFrame(id),
        navigation: window.navigation,
        location: window.location,
        chrome: { runtime: { sendMessage: () => Promise.resolve() } },
    };
    (function(self) {
/*PROCEDURAL*/
    })(shim);
    return shim.ProceduralFiltererAPI;
}

function runScriptlets(list) {
    const scriptletGlobals = {};
/*SCRIPTLETS*/
    const functions = {
/*SCRIPTLET_TABLE*/
    };
    for ( const [name, ...args] of list ) {
        try { functions[name](...args); } catch { }
    }
}

})();
