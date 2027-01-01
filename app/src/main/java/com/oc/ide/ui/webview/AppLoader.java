package com.oc.ide.ui.webview;

import android.content.Context;
import android.os.Build;
import android.util.Base64;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

import com.oc.ide.bridge.AndroidBridge;
import com.oc.ide.core.CoreRuntimeState;
import com.oc.ide.runtime.RuntimePaths;
import com.oc.ide.theme.ThemeColors;
import com.oc.ide.theme.ThemeManager;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Injects the verified OpenCode session credential into the WebView: it sets the
 * HttpOnly session cookie in CookieManager AND passes the same credential in-band via
 * the official {@code ?auth_token=} query parameter (base64url("opencode:<secret>")).
 * The OpenCode web app parses auth_token once, strips it from the URL, and sends
 * {@code Authorization: Basic opencode:<secret>} on every API/SSE request, so the UI
 * never depends on CookieManager timing or cookie persistence.
 */
public final class AppLoader {

    private static final String TAG = "WebViewHost";

    private AppLoader() {
    }

    public static void load(Context context, WebView webView, ThemeManager theme,
                            AndroidBridge bridge) {
        int port = bridge.getEnginePort();
        if (theme != null) {
            theme.applyToWebView(webView);
        }

        String sessionToken = CoreRuntimeState.sessionToken;
        if (sessionToken == null || sessionToken.isEmpty()) {
            // Defensive fallback: the server password itself is always a valid Basic-auth
            // credential (same one CoreReadyProbe uses), so never load the WebView without auth.
            sessionToken = CoreRuntimeState.csrfToken;
        }
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cm.setAcceptThirdPartyCookies(webView, true);
            }
            if (sessionToken != null && !sessionToken.isEmpty()) {
                String cookie = "opencode_session_" + port + "=" + sessionToken
                        + "; Path=/; Max-Age=2592000; HttpOnly; SameSite=Lax";
                String origin = "http://127.0.0.1:" + port;
                for (int attempt = 0; attempt < 3; attempt++) {
                    cm.setCookie(origin, cookie);
                    cm.setCookie("http://localhost:" + port, cookie);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        cm.flush();
                    }
                    String present = null;
                    try {
                        present = cm.getCookie(origin);
                    } catch (Throwable ignored) {
                    }
                    if (present != null && present.contains(sessionToken)) {
                        break;
                    }
                    try {
                        Thread.sleep(25L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "cookie injection warning: " + e.getMessage());
        }

        String hostTheme;
        if (theme != null && theme.mode() == ThemeColors.MODE_DARK) {
            hostTheme = "dark";
        } else if (theme != null && theme.mode() == ThemeColors.MODE_LIGHT) {
            hostTheme = "light";
        } else {
            hostTheme = "system";
        }

        LocalAssetServer.setHostThemeHint(hostTheme);
        LocalAssetServer.setHostLocaleHint(resolveOpenCodeLocale());
        bridge.setCoreOriginActive(true);
        try {
            File defaultWs = new RuntimePaths(context).getDefaultWorkspaceDir();
            if (defaultWs != null && !defaultWs.isDirectory()) {
                // Ensure default /storage/emulated/0/Documents/OpenCode folder exists on disk
                defaultWs.mkdirs();
            }
        } catch (Exception e) {
            Log.w(TAG, "default workspace mkdirs warning: " + e.getMessage());
        }
        String loadUrl = "http://127.0.0.1:" + port + "/";
        if (sessionToken != null && !sessionToken.isEmpty()) {
            loadUrl = loadUrl + "?auth_token=" + encodeAuthTokenParam(sessionToken);
        } else {
            Log.e(TAG, "no WebView auth credential available; loading without auth_token");
        }
        webView.loadUrl(loadUrl);
    }

    /**
     * OpenCode web app expects auth_token = base64url("opencode:<password-or-session-token>").
     * It decodes the value, takes everything after ':', and turns it into a Basic auth header.
     */
    static String encodeAuthTokenParam(String secret) {
        String raw = "opencode:" + secret;
        return Base64.encodeToString(raw.getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String resolveOpenCodeLocale() {
        try {
            java.util.Locale loc = java.util.Locale.getDefault();
            if (loc == null) return "en";
            String lang = loc.getLanguage() != null ? loc.getLanguage().toLowerCase(java.util.Locale.ROOT) : "";
            String country = loc.getCountry() != null ? loc.getCountry().toUpperCase(java.util.Locale.ROOT) : "";
            String script = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && loc.getScript() != null
                    ? loc.getScript() : "";
            if ("iw".equals(lang)) return "he";
            if ("in".equals(lang)) return "id";
            if ("nb".equals(lang) || "nn".equals(lang)) return "no";
            if ("pt".equals(lang)) return "br";
            if ("zh".equals(lang)) {
                if ("Hant".equalsIgnoreCase(script) || "TW".equals(country) || "HK".equals(country) || "MO".equals(country)) {
                    return "zht";
                }
                return "zh";
            }
            String[] supported = {
                    "en", "zh", "zht", "ko", "de", "es", "fr", "da", "ja", "pl", "ru", "uk",
                    "bs", "ar", "he", "no", "br", "th", "tr", "hi", "nl", "id", "vi", "it",
                    "ur", "pa", "az", "fi", "sv", "am", "bg", "bn", "ca", "cs", "dv", "dz",
                    "el", "et", "fa", "fo", "hr", "hu", "hy", "is", "ka", "km", "lo", "lt",
                    "lv", "mk", "mn", "ms", "my", "ne", "ro", "si", "sk", "sl", "sq", "sr",
                    "tg", "tk", "uz"
            };
            for (String s : supported) {
                if (s.equals(lang)) return s;
            }
        } catch (Throwable ignored) {
        }
        return "en";
    }
}
