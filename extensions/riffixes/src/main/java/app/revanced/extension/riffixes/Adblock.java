package app.revanced.extension.riffixes;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.util.Base64;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import java.io.ByteArrayInputStream;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/** Ad blocking in rif's own browser, with a "Block ads" item in its menu. On by default. */
@SuppressWarnings("unused")
public final class Adblock {
    /** For a log of every decision and for chrome://inspect: adb shell setprop log.tag.rifadblock DEBUG */
    private static final String TAG = "rifadblock";
    private static final String PREFERENCES = "riffixes";
    private static final String ENABLED = "browser_block_ads";
    /** Not a resource id (those start at 0x7f), so it can't clash with rif's items. */
    private static final int MENU_ITEM = 0x00adb10c;

    /** Address of the page each browser shows. Requests arrive on a background thread, page starts on the main one. */
    private static final Map<WebView, String> PAGES = Collections.synchronizedMap(new WeakHashMap<WebView, String>());

    /** The browsers whose web view can't run the page script by itself. */
    private static final Map<WebView, Boolean> SCRIPTED_BY_HAND =
            Collections.synchronizedMap(new WeakHashMap<WebView, Boolean>());

    /** Recently blocked addresses, so the page script can close the gaps they leave. */
    private static final Map<String, Boolean> BLOCKED = Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>() {
                @Override
                protected boolean removeEldestEntry(Entry<String, Boolean> eldest) {
                    return size() > 1000;
                }
            });

    private static volatile boolean enabled = true;
    private static boolean started;

    private static final class Lists {
        static final AdblockFilter FILTER =
                new AdblockFilter(AdblockLists.EVERYWHERE, AdblockLists.THIRD_PARTY, AdblockLists.RULES);
    }

    /** uBlock's harmless versions of ad scripts, for sites that don't work without the real ones. */
    private static final class StandIns {
        static final Map<String, byte[]> FILES = new HashMap<>();

        static {
            for (String line : AdblockPage.join(AdblockResources.FILES).split("\n")) {
                int tab = line.indexOf('\t');
                FILES.put(line.substring(0, tab), Base64.decode(line.substring(tab + 1), Base64.DEFAULT));
            }
        }
    }

    private Adblock() {
    }

    static AdblockFilter filter() {
        return Lists.FILTER;
    }

    static boolean isEnabled() {
        return enabled;
    }

    static boolean wasBlocked(String url) {
        return BLOCKED.containsKey(url);
    }

    /** Hooked into the constructor of rif's browser view, before it loads anything. */
    public static void attach(WebView view) {
        try {
            if (!started) {
                started = true;
                enabled = preferences(view.getContext()).getBoolean(ENABLED, true);
                new Thread(AdblockPage::preload, "rif-adblock").start();
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    WebView.setWebContentsDebuggingEnabled(true);
                }
                if (Build.VERSION.SDK_INT >= 24) {
                    interceptServiceWorkers();
                }
            }
            if (!AdblockPage.attach(view)) {
                SCRIPTED_BY_HAND.put(view, true);
            }
        } catch (RuntimeException | LinkageError e) {
            // The browser matters more than the ads.
        }
    }

    /** Requests made by a site's service worker don't go through the browser's client. */
    @TargetApi(24)
    private static void interceptServiceWorkers() {
        ServiceWorkerController.getInstance().setServiceWorkerClient(new ServiceWorkerClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                String page = header(request, "Referer");
                return intercept(page == null ? header(request, "Origin") : page, request);
            }
        });
    }

    /** Hooked in as the browser's WebViewClient.shouldInterceptRequest. Null loads the request as usual. */
    public static WebResourceResponse intercept(WebView view, WebResourceRequest request) {
        if (request.isForMainFrame()) {
            pageStarted(view, request.getUrl().toString());
            return null;
        }
        return intercept(PAGES.get(view), request);
    }

    private static WebResourceResponse intercept(String page, WebResourceRequest request) {
        try {
            if (!enabled) {
                return null;
            }
            String url = request.getUrl().toString();
            int types = types(request, AdblockFilter.host(page));
            String standIn = filter().decide(url, AdblockFilter.host(page), types, request.getMethod());
            if (standIn == AdblockFilter.ALLOW || page != null && filter().excepted(page, AdblockFilter.WHOLE_PAGE)) {
                standIn = AdblockFilter.ALLOW;
            }
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(TAG, (standIn == AdblockFilter.ALLOW ? "allow" : "block " + standIn) + " type " + types + " "
                        + url + " on " + page + " " + request.getMethod() + " " + request.getRequestHeaders());
            }
            if (standIn == AdblockFilter.ALLOW) {
                return null;
            }
            if (!standIn.equals(AdblockFilter.BLOCK)) {
                return standIn(standIn, request);
            }
            BLOCKED.put(url, true);
            // No contents: the web view reports a failed request, as uBlock's blocking does.
            return new WebResourceResponse(null, null, null);
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static WebResourceResponse standIn(String name, WebResourceRequest request) {
        byte[] file = StandIns.FILES.get(name);
        if (file == null) {
            file = new byte[0];
        }
        Map<String, String> headers = new HashMap<>();
        // no-store: otherwise it can be reused after blocking is turned off.
        headers.put("Cache-Control", "no-store");
        String origin = header(request, "Origin");
        headers.put("Access-Control-Allow-Origin", origin == null ? "*" : origin);
        if (origin != null) {
            headers.put("Access-Control-Allow-Credentials", "true");
        }
        String mime = name.endsWith(".js") ? "text/javascript" : name.endsWith(".html") ? "text/html"
                : name.endsWith(".css") ? "text/css" : name.endsWith(".json") ? "application/json"
                : name.endsWith(".xml") ? "text/xml" : name.endsWith(".gif") ? "image/gif"
                : name.endsWith(".png") ? "image/png" : name.endsWith(".mp3") ? "audio/mpeg"
                : name.endsWith(".mp4") ? "video/mp4" : "text/plain";
        return new WebResourceResponse(mime, mime.startsWith("text/") ? "utf-8" : null, 200, "OK", headers,
                new ByteArrayInputStream(file));
    }

    /** The web view doesn't say what a request is for. Its Accept header nearly does. */
    private static int types(WebResourceRequest request, String pageHost) {
        String accept = header(request, "Accept");
        if (accept == null) {
            accept = "";
        }
        if (accept.startsWith("text/html")) {
            return AdblockFilter.FRAME;
        }
        if (accept.startsWith("text/css")) {
            return AdblockFilter.CSS;
        }
        if (accept.startsWith("image/")) {
            return AdblockFilter.IMAGE;
        }
        if (!request.getMethod().equalsIgnoreCase("GET")) {
            // navigator.sendBeacon looks the same as any other request here, and the lists block nearly all of those
            // to other sites. Counting both as pings stops YouTube's videos, so the page script handles beacons.
            return "text/ping".equals(header(request, "Content-Type")) ? AdblockFilter.PING : AdblockFilter.XHR;
        }
        if (!accept.isEmpty() && !accept.equals("*/*")) {
            return AdblockFilter.XHR;
        }
        String path = String.valueOf(request.getUrl().getPath()).toLowerCase(Locale.ROOT);
        if (path.matches(".*\\.m?js")) {
            return AdblockFilter.SCRIPT;
        }
        if (path.matches(".*\\.(woff2?|ttf|otf|eot)")) {
            return AdblockFilter.FONT;
        }
        if (header(request, "Range") != null || path.matches(".*\\.(mp4|webm|m4[avs]|mp3|ogg|wav|ts|m3u8|mpd)")) {
            return AdblockFilter.MEDIA | AdblockFilter.XHR;
        }
        if (path.endsWith(".json")) {
            return AdblockFilter.XHR;
        }
        // To another site, a script's own requests say where they come from and <script> doesn't.
        if (header(request, "Origin") != null) {
            return AdblockFilter.XHR;
        }
        String host = AdblockFilter.host(request.getUrl().toString());
        if (host != null && pageHost != null && !AdblockFilter.site(host).equals(AdblockFilter.site(pageHost))) {
            return AdblockFilter.SCRIPT | AdblockFilter.OTHER;
        }
        return AdblockFilter.SCRIPT | AdblockFilter.XHR | AdblockFilter.OTHER;
    }

    private static String header(WebResourceRequest request, String name) {
        Map<String, String> headers = request.getRequestHeaders();
        if (headers != null) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                if (name.equalsIgnoreCase(header.getKey())) {
                    return header.getValue();
                }
            }
        }
        return null;
    }

    /** Hooked into the browser's onPageStarted: after a redirect, only this has the final address. */
    public static void pageStarted(WebView view, String url) {
        if (view != null && AdblockFilter.host(url) != null) {
            PAGES.put(view, url);
        }
    }

    /** Hooked into the browser's onPageCommitVisible. */
    public static void pageVisible(WebView view) {
        if (enabled && SCRIPTED_BY_HAND.containsKey(view)) {
            AdblockPage.run(view);
        }
    }

    /** Hooked into the start of rif's menu refresh. The menu is shared by all screens, so hide the item by default. */
    public static void hideMenuItem(Menu menu) {
        MenuItem item = menu == null ? null : menu.findItem(MENU_ITEM);
        if (item != null) {
            item.setVisible(false);
        }
    }

    /** Hooked into the browser's own part of the menu refresh, which runs after hideMenuItem. */
    public static void showMenuItem(Menu menu, WebView view) {
        if (menu == null || view == null) {
            return;
        }
        MenuItem item = menu.findItem(MENU_ITEM);
        if (item == null) {
            item = menu.add(Menu.NONE, MENU_ITEM, Menu.NONE, "Block ads");
            item.setCheckable(true);
        }
        item.setVisible(true);
        item.setChecked(enabled);
        final WeakReference<WebView> browser = new WeakReference<>(view);
        item.setOnMenuItemClickListener(clicked -> {
            WebView current = browser.get();
            if (current != null) {
                enabled = !enabled;
                preferences(current.getContext()).edit().putBoolean(ENABLED, enabled).apply();
                clicked.setChecked(enabled);
                // Files kept in memory from before the change skip intercept().
                current.clearCache(false);
                current.reload();
            }
            return true;
        });
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }
}
