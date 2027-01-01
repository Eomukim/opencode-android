package com.oc.ide.core;

import android.util.Base64;
import android.util.Log;

import com.oc.ide.util.IoUtil;
import com.oc.ide.util.ProcessUtils;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Probes OpenCode v2's local HTTP server (/api/info) and mints a 30-day
 * WebView session cookie token via /api/pair -> /auth/connect/:code.
 */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 35000;
    private static final long RETRY_SLEEP_MS = 80;

    private CoreReadyProbe() {
    }

    public static String basicAuthHeader(String password) {
        String cred = "opencode:" + (password == null ? "" : password);
        return "Basic " + Base64.encodeToString(cred.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    public static boolean probeOnce(int port, String password) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + "/api/info");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(350);
            conn.setReadTimeout(750);
            conn.setInstanceFollowRedirects(false);
            if (password != null && !password.isEmpty()) {
                conn.setRequestProperty("Authorization", basicAuthHeader(password));
            }
            conn.setRequestProperty("Accept", "application/json");
            int status = conn.getResponseCode();
            if (status == 200) {
                return true;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        ProcessUtils.sleep(RETRY_SLEEP_MS);
        return false;
    }

    /**
     * Warms OpenCode's default workspace (/storage/emulated/0/Documents/OpenCode, or
     * app-private OpenCode fallback) via /api/location so it is registered in OpenCode's
     * project table before the SolidJS UI opens its first New Session chat screen.
     */
    public static void warmDefaultWorkspace(int port, String password, File workspaceDir) {
        if (workspaceDir == null) return;
        HttpURLConnection conn = null;
        try {
            if (!workspaceDir.isDirectory()) {
                workspaceDir.mkdirs();
            }
            String absPath = workspaceDir.getAbsolutePath();
            CoreRuntimeState.defaultWorkspaceDir = absPath;
            String q = URLEncoder.encode(absPath, "UTF-8");
            URL url = new URL("http://127.0.0.1:" + port + "/api/location?location%5Bdirectory%5D=" + q);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(3000);
            if (password != null && !password.isEmpty()) {
                conn.setRequestProperty("Authorization", basicAuthHeader(password));
            }
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() == 200) {
                try (InputStream in = conn.getInputStream()) {
                    String body = IoUtil.readAll(in, "UTF-8");
                    JSONObject root = new JSONObject(body);
                    JSONObject proj = root.optJSONObject("project");
                    if (proj != null) {
                        String pid = proj.optString("id", "");
                        String wt = proj.optString("worktree", absPath);
                        if (!pid.isEmpty()) {
                            CoreRuntimeState.defaultProjectId = pid;
                        }
                        if (!wt.isEmpty()) {
                            CoreRuntimeState.defaultWorkspaceDir = wt;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "warmDefaultWorkspace warning: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Returns true only when the authenticated {@code GET /api/info} endpoint accepts
     * {@code secret} (either the server password or a minted session token) as Basic auth.
     * {@code /api/info} is NOT a public route on OpenCode v2.7.0, so HTTP 200 proves the
     * credential is valid.
     */
    public static boolean verifySecret(int port, String secret) {
        if (secret == null || secret.isEmpty()) {
            return false;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://127.0.0.1:" + port + "/api/info");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(4000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Authorization", basicAuthHeader(secret));
            conn.setRequestProperty("Accept", "application/json");
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            Log.w(TAG, "verifySecret failed: " + e.getMessage());
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * Creates a verified WebView auth secret before the UI is shown.
     * 1) Prefer a minted 30-day session token (POST /api/pair -> GET /auth/connect/:code)
     *    and verify it against the authenticated /api/info route.
     * 2) If minting fails (slow phone, pairing endpoint error, policy...), fall back to the
     *    server password itself as the Basic-auth secret - the exact credential probeOnce()
     *    already used. Every API request the WebView makes is then authenticated in-band
     *    (Authorization header) and the UI never depends on CookieManager timing.
     * Returns null only when neither credential is accepted.
     */
    public static String establishAuthSecret(int port, String password) {
        if (password == null || password.isEmpty()) {
            return null;
        }
        String token = mintSessionToken(port, password);
        if (token != null && !token.isEmpty()) {
            if (verifySecret(port, token)) {
                return token;
            }
            Log.w(TAG, "minted session token was rejected by /api/info");
        } else {
            Log.w(TAG, "mintSessionToken returned no token; falling back to password auth");
        }
        if (verifySecret(port, password)) {
            Log.i(TAG, "using server password as WebView auth secret (password mode)");
            return password;
        }
        // Transient failure: retry once after a short pause before giving up this round.
        ProcessUtils.sleep(400);
        token = mintSessionToken(port, password);
        if (token != null && !token.isEmpty() && verifySecret(port, token)) {
            return token;
        }
        return verifySecret(port, password) ? password : null;
    }

    /**
     * Exchanges the deterministic Basic-Auth password for an HttpOnly WebView session
     * cookie token so the SolidJS UI opens immediately with zero password modal.
     */
    public static String mintSessionToken(int port, String password) {
        HttpURLConnection pairConn = null;
        HttpURLConnection connectConn = null;
        try {
            URL pairUrl = new URL("http://127.0.0.1:" + port + "/api/pair");
            pairConn = (HttpURLConnection) pairUrl.openConnection();
            pairConn.setRequestMethod("POST");
            pairConn.setConnectTimeout(3000);
            pairConn.setReadTimeout(6000);
            pairConn.setDoOutput(true);
            if (password != null && !password.isEmpty()) {
                pairConn.setRequestProperty("Authorization", basicAuthHeader(password));
            }
            pairConn.setRequestProperty("Accept", "application/json");
            pairConn.setFixedLengthStreamingMode(0);
            if (pairConn.getResponseCode() != 200) {
                Log.w(TAG, "/api/pair returned HTTP " + pairConn.getResponseCode());
                return null;
            }
            String pairBody;
            try (InputStream in = pairConn.getInputStream()) {
                pairBody = IoUtil.readAll(in, "UTF-8");
            }
            String code = new JSONObject(pairBody).optString("code", "");
            if (code.isEmpty()) {
                return null;
            }

            URL connectUrl = new URL("http://127.0.0.1:" + port + "/auth/connect/" + code);
            connectConn = (HttpURLConnection) connectUrl.openConnection();
            connectConn.setRequestMethod("GET");
            connectConn.setConnectTimeout(3000);
            connectConn.setReadTimeout(6000);
            connectConn.setInstanceFollowRedirects(false);
            connectConn.setRequestProperty("Accept", "application/json");
            int codeStatus = connectConn.getResponseCode();
            if (codeStatus == 200) {
                try (InputStream in = connectConn.getInputStream()) {
                    String tokenBody = IoUtil.readAll(in, "UTF-8");
                    String token = new JSONObject(tokenBody).optString("token", "");
                    if (!token.isEmpty()) {
                        return token;
                    }
                }
            }
            String setCookie = connectConn.getHeaderField("Set-Cookie");
            if (setCookie != null) {
                String prefix = "opencode_session_" + port + "=";
                int idx = setCookie.indexOf(prefix);
                if (idx >= 0) {
                    int start = idx + prefix.length();
                    int semi = setCookie.indexOf(';', start);
                    return semi > start ? setCookie.substring(start, semi) : setCookie.substring(start);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "mintSessionToken failed: " + e.getMessage());
        } finally {
            if (pairConn != null) pairConn.disconnect();
            if (connectConn != null) connectConn.disconnect();
        }
        return null;
    }
}
