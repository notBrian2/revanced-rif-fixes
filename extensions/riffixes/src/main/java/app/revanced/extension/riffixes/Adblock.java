package app.revanced.extension.riffixes;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.Menu;
import android.view.MenuItem;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import java.io.ByteArrayInputStream;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** Ad blocking in rif's own browser, with a "Block ads" item in its menu. On by default. */
@SuppressWarnings("unused")
public final class Adblock {
    private static final String PREFERENCES = "riffixes";
    private static final String ENABLED = "browser_block_ads";
    /** Not a resource id (those start at 0x7f), so it can't clash with rif's items. */
    private static final int MENU_ITEM = 0x00adb10c;

    /** Host of the page each browser is showing. Requests arrive on a background thread, page starts on the main one. */
    private static final Map<WebView, String> PAGE_HOSTS =
            Collections.synchronizedMap(new WeakHashMap<WebView, String>());

    private static volatile Boolean enabled;

    /** Loaded on the first request, which is off the main thread. */
    private static final class Lists {
        static final AdblockFilter FILTER = new AdblockFilter(
                AdblockLists.EVERYWHERE, AdblockLists.THIRD_PARTY, AdblockLists.PATHS, AdblockLists.ALLOWED);
    }

    private Adblock() {
    }

    /** Hooked in as the browser's WebViewClient.shouldInterceptRequest. Null loads the request as usual. */
    public static WebResourceResponse intercept(WebView view, WebResourceRequest request) {
        try {
            String url = request.getUrl().toString();
            if (request.isForMainFrame()) {
                pageStarted(view, url);
                return null;
            }
            if (!isEnabled(view.getContext()) || !Lists.FILTER.blocks(url, PAGE_HOSTS.get(view))) {
                return null;
            }
            // no-store: otherwise the empty file can be reused after blocking is turned off.
            return new WebResourceResponse("text/plain", "utf-8", 200, "OK",
                    Collections.singletonMap("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** Hooked into the browser's onPageStarted: after a redirect, only this has the final address. */
    public static void pageStarted(WebView view, String url) {
        String host = AdblockFilter.host(url);
        if (view != null && host != null) {
            PAGE_HOSTS.put(view, host);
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
        item.setChecked(isEnabled(view.getContext()));
        final WeakReference<WebView> browser = new WeakReference<>(view);
        item.setOnMenuItemClickListener(clicked -> {
            WebView current = browser.get();
            if (current != null) {
                boolean on = !isEnabled(current.getContext());
                enabled = on;
                preferences(current.getContext()).edit().putBoolean(ENABLED, on).apply();
                clicked.setChecked(on);
                // Files kept in memory from before the change skip intercept().
                current.clearCache(false);
                current.reload();
            }
            return true;
        });
    }

    private static boolean isEnabled(Context context) {
        Boolean value = enabled;
        if (value == null) {
            value = preferences(context).getBoolean(ENABLED, true);
            enabled = value;
        }
        return value;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }
}
