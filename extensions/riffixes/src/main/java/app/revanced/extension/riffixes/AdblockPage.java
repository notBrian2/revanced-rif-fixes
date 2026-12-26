package app.revanced.extension.riffixes;

import android.annotation.SuppressLint;
import android.os.Build;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONException;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Puts the page script into every page and frame of a browser, and answers its questions. */
final class AdblockPage {
    /** Changes with every start of the app, so a page can't look for it. The script removes it at once anyway. */
    private static final String BRIDGE = "r" + UUID.randomUUID().toString().replace("-", "");

    /** What the page script can call. It only reads the public filter lists. */
    public static final class Bridge {
        /** Null leaves the page alone. */
        @JavascriptInterface
        public String rules(String url, String ancestorOrigins) {
            return AdblockPage.rules(url, ancestorOrigins);
        }

        /** Which of these addresses were just blocked. */
        @JavascriptInterface
        public String blocked(String urls) throws JSONException {
            JSONArray asked = new JSONArray(urls);
            JSONArray answer = new JSONArray();
            for (int i = 0; i < asked.length(); i++) {
                answer.put(Adblock.wasBlocked(asked.getString(i)));
            }
            return answer.toString();
        }

        @JavascriptInterface
        public boolean popup(String url, String pageUrl) {
            return isBlocked(url, pageUrl, AdblockFilter.POPUP, "get");
        }

        @JavascriptInterface
        public boolean beacon(String url, String pageUrl) {
            return isBlocked(url, pageUrl, AdblockFilter.PING, "post");
        }

        private static boolean isBlocked(String url, String pageUrl, int type, String method) {
            return Adblock.isEnabled() && Adblock.filter().decide(url, AdblockFilter.host(pageUrl), type, method)
                    != AdblockFilter.ALLOW;
        }
    }

    private static final class Sites {
        static final AdblockSites SITES = new AdblockSites(AdblockPageRules.SITES);
    }

    private static final class Script {
        static final String TEXT = join(AdblockPageScript.SCRIPT)
                .replace("'$BRIDGE$'", "'" + BRIDGE + "'")
                .replace("'$SIMPLE$'", AdblockSites.quote(lines(AdblockPageRules.GENERIC)))
                .replace("'$OTHERS$'", AdblockSites.quote(lines(AdblockPageRules.GENERIC_OTHER)));

        private static String lines(String[] chunks) {
            String text = join(chunks);
            return text.substring(0, text.length() - 1);
        }
    }

    private AdblockPage() {
    }

    static String join(String[] chunks) {
        StringBuilder result = new StringBuilder();
        for (String chunk : chunks) {
            result.append(chunk);
        }
        return result.toString();
    }

    /** Reads the lists, which takes a moment. Off the main thread, so the first page finds them ready. */
    static void preload() {
        Adblock.filter();
        Sites.SITES.getClass();
    }

    /** @return whether the script runs by itself in every page; if not, call {@link #run} as pages load */
    @SuppressLint("AddJavascriptInterface")
    static boolean attach(WebView view) {
        view.addJavascriptInterface(new Bridge(), BRIDGE);
        try {
            return runAtDocumentStart(view, Script.TEXT);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    /** For web views too old to do it themselves: later than ideal, and not in frames. */
    static void run(WebView view) {
        view.evaluateJavascript(Script.TEXT, null);
    }

    /**
     * androidx.webkit's WebViewCompat.addDocumentStartJavaScript. rif doesn't include it, and all it does is make
     * these calls into the web view's own code.
     */
    private static boolean runAtDocumentStart(WebView view, String script) throws ReflectiveOperationException {
        ClassLoader loader;
        if (Build.VERSION.SDK_INT >= 28) {
            loader = WebView.getWebViewClassLoader();
        } else {
            @SuppressLint("DiscouragedPrivateApi")
            Method factory = WebView.class.getDeclaredMethod("getFactory");
            factory.setAccessible(true);
            loader = factory.invoke(null).getClass().getClassLoader();
        }
        InvocationHandler provider = (InvocationHandler) Class
                .forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false, loader)
                .getDeclaredMethod("createWebViewProviderFactory").invoke(null);
        String boundary = "org.chromium.support_lib_boundary.";
        Class<?> factory = Class.forName(boundary + "WebViewProviderFactoryBoundaryInterface", false, loader);
        String[] features = (String[]) call(provider, factory.getMethod("getSupportedFeatures"));
        if (!Arrays.asList(features).contains("DOCUMENT_START_SCRIPT:1")
                && !Arrays.asList(features).contains("DOCUMENT_START_SCRIPT")) {
            return false;
        }
        InvocationHandler webView = (InvocationHandler) call(provider,
                factory.getMethod("createWebView", WebView.class), view);
        call(webView, Class.forName(boundary + "WebViewProviderBoundaryInterface", false, loader)
                .getMethod("addDocumentStartJavaScript", String.class, String[].class), script, new String[]{"*"});
        return true;
    }

    private static Object call(InvocationHandler target, Method method, Object... arguments)
            throws ReflectiveOperationException {
        try {
            return target.invoke(null, method, arguments);
        } catch (ReflectiveOperationException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new ReflectiveOperationException(e);
        }
    }

    private static String rules(String url, String ancestorOrigins) {
        try {
            if (!Adblock.isEnabled()) {
                return null;
            }
            List<String> ancestors = new ArrayList<>();
            String top = url;
            JSONArray origins = new JSONArray(ancestorOrigins);
            for (int i = 0; i < origins.length(); i++) {
                String ancestor = AdblockFilter.host(origins.getString(i));
                if (ancestor != null) {
                    ancestors.add(ancestor);
                    top = origins.getString(i) + "/";
                }
            }
            String host = AdblockFilter.host(url);
            if (host == null) {
                // A blank frame belongs to the page around it.
                if (ancestors.isEmpty()) {
                    return null;
                }
                host = ancestors.get(0);
                url = "https://" + host + "/";
            }
            AdblockFilter filter = Adblock.filter();
            if (filter.excepted(top, AdblockFilter.WHOLE_PAGE)) {
                return null;
            }
            return Sites.SITES.rules(url, host, ancestors,
                    !filter.excepted(url, AdblockFilter.NO_GENERIC_HIDING),
                    !filter.excepted(url, AdblockFilter.NO_SITE_HIDING));
        } catch (JSONException | RuntimeException | LinkageError e) {
            return null;
        }
    }
}
