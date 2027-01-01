package com.oc.ide.runtime;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import com.oc.ide.util.AtomicFileWriter;
import com.oc.ide.util.IoUtil;
import com.oc.ide.util.JsoncUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * Seeds OpenCode v2 configuration, service-stable.json password registration,
 * Android AGENTS.md rules, default workspace, and safe Git configuration.
 */
public final class OnboardingSeeder {

    private static final String TAG = "OnboardingSeeder";

    private OnboardingSeeder() {
    }

    public static void seed(Context appContext, File ocConfigDir, File projectsDir) {
        seed(appContext, ocConfigDir, projectsDir, RuntimeConfig.httpsPort(appContext), "");
    }

    public static void seed(Context appContext, File ocConfigDir, File projectsDir,
                            int port, String serverPassword) {
        try {
            File filesDir = appContext.getFilesDir();
            mkdirsQuiet(ocConfigDir);
            mkdirsQuiet(new File(ocConfigDir, "skills"));
            mkdirsQuiet(new File(ocConfigDir, "rules"));
            mkdirsQuiet(new File(ocConfigDir, "plugins"));
            mkdirsQuiet(new File(filesDir, ".local/share/opencode"));
            mkdirsQuiet(new File(filesDir, ".local/state/opencode"));
            mkdirsQuiet(new File(filesDir, ".cache/opencode"));
            mkdirsQuiet(new File(filesDir, "usr/tmp"));
            mkdirsQuiet(new File(filesDir, "workspace"));
            mkdirsQuiet(projectsDir);

            try {
                File extWs = new File(Environment.getExternalStorageDirectory(), "Documents/OpenCode");
                mkdirsQuiet(extWs);
            } catch (Throwable ignored) {
            }

            // 1. Seed/merge deterministic service-stable.json so `opencode serve --service`
            //    uses our exact serverPassword AND CLI commands (`opencode reload`, `pair --remote`,
            //    `service set hostname/cors/env`) preserve user settings across restarts.
            if (serverPassword != null && !serverPassword.isEmpty()) {
                File serviceFile = new File(ocConfigDir, "service-stable.json");
                JSONObject svc = new JSONObject();
                if (serviceFile.isFile() && serviceFile.length() > 0) {
                    try (FileInputStream fis = new FileInputStream(serviceFile)) {
                        String existing = IoUtil.readAll(fis, "UTF-8").trim();
                        if (!existing.isEmpty()) {
                            svc = new JSONObject(existing);
                        }
                    } catch (Exception ignored) {
                        svc = new JSONObject();
                    }
                }
                if (svc.optString("hostname", "").trim().isEmpty()) {
                    svc.put("hostname", "127.0.0.1");
                }
                svc.put("port", port);
                svc.put("password", serverPassword);
                AtomicFileWriter.writeText(serviceFile, svc.toString(2) + "\n");
            }

            // 2. Seed bundled Android AGENTS.md into ~/.config/opencode/AGENTS.md
            File agentsFile = new File(ocConfigDir, "AGENTS.md");
            seedBundledAgentsMd(appContext, agentsFile);

            // 3. Ensure ~/.config/opencode/opencode.json loads AGENTS.md + rules/*.md
            //    and registers the local LFCode llama-server provider/default model.
            ensureOpenCodeConfigJson(appContext, ocConfigDir, agentsFile);

            // 4. Ensure ~/.gitconfig trusts Android shared storage (/sdcard/*)
            ensureGitSafeDirectory(filesDir);
        } catch (Exception e) {
            Log.w(TAG, "OnboardingSeeder notice: " + e.getMessage());
        }
    }

    private static void seedBundledAgentsMd(Context ctx, File dst) {
        try (InputStream in = ctx.getAssets().open(RuntimePaths.SEED_ASSET + "/AGENTS.md")) {
            String raw = IoUtil.readAll(in, "UTF-8");
            String pkg = ctx.getPackageName();
            if (!"com.oc.ide".equals(pkg)) {
                raw = raw.replace("com.oc.ide", pkg);
            }
            if (!dst.isFile() || dst.length() == 0) {
                AtomicFileWriter.writeText(dst, raw);
                return;
            }
            try (FileInputStream fis = new FileInputStream(dst)) {
                String existing = IoUtil.readAll(fis, "UTF-8");
                if (existing.contains("OpenCode Android Agent Rules") && !existing.equals(raw)) {
                    AtomicFileWriter.writeText(dst, raw);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot seed AGENTS.md: " + e.getMessage());
        }
    }

    private static void ensureOpenCodeConfigJson(Context appContext, File ocConfigDir, File agentsFile) {
        try {
            File cfgFile = new File(ocConfigDir, "opencode.json");
            JSONObject root = new JSONObject();
            if (cfgFile.isFile() && cfgFile.length() > 0) {
                try (FileInputStream fis = new FileInputStream(cfgFile)) {
                    String txt = IoUtil.readAll(fis, "UTF-8").trim();
                    if (!txt.isEmpty()) {
                        root = JsoncUtil.parseObject(txt);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Refusing to overwrite unparseable opencode.json: " + e.getMessage());
                    return;
                }
            }
            boolean dirty = false;
            if (!root.has("$schema")) {
                root.put("$schema", "https://opencode.ai/config.json");
                dirty = true;
            }
            JSONArray instructions = root.optJSONArray("instructions");
            if (instructions == null) {
                instructions = new JSONArray();
                root.put("instructions", instructions);
                dirty = true;
            }
            String agentsPath = agentsFile.getAbsolutePath();
            String rulesGlob = new File(ocConfigDir, "rules/*.md").getAbsolutePath();
            if (!jsonArrayContains(instructions, agentsPath)) {
                instructions.put(agentsPath);
                dirty = true;
            }
            if (!jsonArrayContains(instructions, rulesGlob)) {
                instructions.put(rulesGlob);
                dirty = true;
            }
            String skillsDirPath = new File(ocConfigDir, "skills").getAbsolutePath();
            JSONObject skillsObj = root.optJSONObject("skills");
            if (skillsObj == null) {
                JSONArray legacyArr = root.optJSONArray("skills");
                skillsObj = new JSONObject();
                JSONArray paths = legacyArr != null ? legacyArr : new JSONArray();
                skillsObj.put("paths", paths);
                root.put("skills", skillsObj);
                dirty = true;
            }
            JSONArray skillPaths = skillsObj.optJSONArray("paths");
            if (skillPaths == null) {
                skillPaths = new JSONArray();
                skillsObj.put("paths", skillPaths);
                dirty = true;
            }
            if (!jsonArrayContains(skillPaths, skillsDirPath)) {
                skillPaths.put(skillsDirPath);
                dirty = true;
            }
            if (ensureLocalLfm3Provider(root)) {
                dirty = true;
            }
            if (ensureLocalSpeedTuning(root)) {
                dirty = true;
            }
            if (dirty || !cfgFile.isFile()) {
                AtomicFileWriter.writeText(cfgFile, root.toString(2) + "\n");
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureOpenCodeConfigJson notice: " + e.getMessage());
        }
    }

    /**
     * Registers (and keeps up to date) the local OpenAI-compatible provider pointing at the
     * bundled llama-server (http://127.0.0.1:8080/v1) with the fixed LFM3-1.7B-Uncensored model,
     * makes it OpenCode's ONLY visible provider/model, and migrates older opencode.json files
     * automatically (r1 legacy provider entry, r2-r5 Nanbeige model entries).
     *
     * r1 wrote the deprecated "provider" block with options.chunkTimeout=false. OpenCode v2.7.0
     * validates the legacy ProviderConfig.chunkTimeout as a number >= 0 (only timeout and
     * headerTimeout accept false), so the whole nbcode-local entry failed validation and was
     * silently dropped from the model selector.
     * r2 writes the v2.7.0 "providers" format (Config.ProviderEncoded), whose settings schema
     * accepts false for timeout/headerTimeout/chunkTimeout, removes the stale legacy entry,
     * sets "enabled_providers": ["nbcode-local"] so every cloud provider is denied by policy,
     * and pins model + small_model to nbcode-local/lfm3-1.7b-uncensored.
     * r6 replaces the whole provider entry with the LFM3 model definition, so any stale
     * nanbeige4.3-3b-uncensored model entry from r2-r5 is dropped cleanly.
     */
    private static boolean ensureLocalLfm3Provider(JSONObject root) {
        try {
            boolean dirty = false;
            final String providerId = com.oc.ide.lfm3.Lfm3Model.PROVIDER_ID;

            // 1. Drop the stale r1 legacy provider entry (deprecated "provider" key).
            JSONObject legacy = root.optJSONObject("provider");
            if (legacy != null && legacy.has(providerId)) {
                legacy.remove(providerId);
                if (legacy.length() == 0) {
                    root.remove("provider");
                }
                dirty = true;
            }

            // 2. Write the v2.7.0 "providers" entry (Config.ProviderEncoded).
            JSONObject providers = root.optJSONObject("providers");
            if (providers == null) {
                providers = new JSONObject();
                root.put("providers", providers);
                dirty = true;
            }
            JSONObject fresh = new JSONObject();
            fresh.put("name", com.oc.ide.lfm3.Lfm3Model.PROVIDER_LABEL);
            fresh.put("package", com.oc.ide.lfm3.Lfm3Model.PROVIDER_PACKAGE);
            JSONObject settings = new JSONObject();
            settings.put("baseURL", com.oc.ide.lfm3.Lfm3Model.LOCAL_BASE_URL);
            settings.put("apiKey", com.oc.ide.lfm3.Lfm3Model.LOCAL_API_KEY);
            // Local inference can be slow on a phone: never time out a request overall, and keep
            // the header timeout off. r5/r6: a 30-minute no-data chunk timeout is the only backstop
            // so a truly dead stream eventually fails with a visible error instead of waiting forever.
            settings.put("timeout", false);
            settings.put("headerTimeout", false);
            settings.put("chunkTimeout", 1800000);
            fresh.put("settings", settings);
            JSONObject models = new JSONObject();
            JSONObject model = new JSONObject();
            model.put("modelID", com.oc.ide.lfm3.Lfm3Model.MODEL_ID);
            model.put("name", com.oc.ide.lfm3.Lfm3Model.DISPLAY_NAME);
            JSONObject capabilities = new JSONObject();
            capabilities.put("tools", true);
            JSONArray capIn = new JSONArray();
            capIn.put("text");
            JSONArray capOut = new JSONArray();
            capOut.put("text");
            capabilities.put("input", capIn);
            capabilities.put("output", capOut);
            model.put("capabilities", capabilities);
            JSONObject limit = new JSONObject();
            limit.put("context", com.oc.ide.lfm3.Lfm3Model.LOCAL_CONTEXT);
            limit.put("output", com.oc.ide.lfm3.Lfm3Model.LOCAL_MAX_OUTPUT);
            model.put("limit", limit);
            models.put(com.oc.ide.lfm3.Lfm3Model.MODEL_ID, model);
            fresh.put("models", models);

            JSONObject existing = providers.optJSONObject(providerId);
            if (existing == null || !existing.toString().equals(fresh.toString())) {
                providers.put(providerId, fresh);
                dirty = true;
            }

            // 3. Restrict the model selector to ONLY nbcode-local.
            JSONArray enabled = new JSONArray();
            enabled.put(providerId);
            Object currentEnabled = root.opt("enabled_providers");
            if (!(currentEnabled instanceof JSONArray)
                    || !currentEnabled.toString().equals(enabled.toString())) {
                root.put("enabled_providers", enabled);
                dirty = true;
            }
            if (root.has("disabled_providers")) {
                // disabled_providers rules are applied after enabled_providers and would win.
                root.remove("disabled_providers");
                dirty = true;
            }

            // 4. Pin the default model (and title/small model) to the only allowed provider.
            String ref = com.oc.ide.lfm3.Lfm3Model.MODEL_REF;
            if (!ref.equals(root.optString("model", ""))) {
                root.put("model", ref);
                dirty = true;
            }
            if (!ref.equals(root.optString("small_model", ""))) {
                root.put("small_model", ref);
                dirty = true;
            }
            return dirty;
        } catch (Exception e) {
            Log.w(TAG, "ensureLocalLfm3Provider notice: " + e.getMessage());
            return false;
        }
    }

    /**
     * r4/r5 local-model config hardening for the single (-np 1) local llama-server slot.
     *
     * OpenCode v2.7.0 runs hidden background agents on the same local model. Verified in the
     * bundled v2.7.0 binary (chunk-dy4vrger config/agent plugin + SessionTitle.selectTitle):
     *   - `agents.title.disabled = true` removes the built-in `title` agent from the agent
     *     registry ("if let q in R { D.remove(L) }"), and SessionTitle.selectTitle() then returns
     *     undefined so SessionTitle.generate() exits before issuing any request. Without this, the
     *     session-title completion is queued on the single llama-server slot right when the user's
     *     first message is sent, delaying the real answer.
     *   - `warming` stays explicitly false (default) so no transient warm-up requests are sent.
     *
     * r5 adds: `default_agent` = "build" when unset (normal full-access agent), `tool_output`
     * limits (12000 bytes / 400 lines) sized for the 16K local window, and keeps the provider's
     * 30-minute chunkTimeout backstop.
     *
     * Schema-valid per https://opencode.ai/config.json (agents.*.disabled: boolean, warming: boolean,
     * default_agent: string, tool_output.max_bytes/max_lines: integer > 0).
     */
    private static boolean ensureLocalSpeedTuning(JSONObject root) {
        try {
            boolean dirty = false;
            JSONObject agents = root.optJSONObject("agents");
            if (agents == null) {
                agents = new JSONObject();
                root.put("agents", agents);
                dirty = true;
            }
            JSONObject title = agents.optJSONObject("title");
            if (title == null) {
                title = new JSONObject();
                agents.put("title", title);
                dirty = true;
            }
            if (!title.optBoolean("disabled", false)) {
                title.put("disabled", true);
                dirty = true;
            }
            Object warming = root.opt("warming");
            if (!(warming instanceof Boolean) || ((Boolean) warming)) {
                root.put("warming", false);
                dirty = true;
            }
            // A legacy `agent.title.disable` entry would be merged into the same title agent.
            JSONObject legacyAgent = root.optJSONObject("agent");
            if (legacyAgent != null && legacyAgent.has("title")) {
                legacyAgent.remove("title");
                if (legacyAgent.length() == 0) {
                    root.remove("agent");
                }
                dirty = true;
            }

            // r5: default to OpenCode's normal full-access primary agent ("build") when the user
            // has not chosen a default agent, so a fresh session is not stuck in read-only Plan mode.
            String defAgent = root.optString("default_agent", "").trim();
            if (defAgent.isEmpty()) {
                root.put("default_agent", "build");
                dirty = true;
            }

            // r5: keep tool outputs small enough for the 16K local window. Content over these limits
            // is still saved in full to a file whose path the tool returns.
            JSONObject toolOutput = root.optJSONObject("tool_output");
            if (toolOutput == null) {
                toolOutput = new JSONObject();
                root.put("tool_output", toolOutput);
                dirty = true;
            }
            int maxBytes = toolOutput.optInt("max_bytes", 0);
            if (maxBytes <= 0 || maxBytes > 12000) {
                toolOutput.put("max_bytes", 12000);
                dirty = true;
            }
            int maxLines = toolOutput.optInt("max_lines", 0);
            if (maxLines <= 0 || maxLines > 400) {
                toolOutput.put("max_lines", 400);
                dirty = true;
            }
            return dirty;
        } catch (Exception e) {
            Log.w(TAG, "ensureLocalSpeedTuning notice: " + e.getMessage());
            return false;
        }
    }

    private static boolean jsonArrayContains(JSONArray arr, String target) {
        for (int i = 0; i < arr.length(); i++) {
            if (target.equals(arr.optString(i))) {
                return true;
            }
        }
        return false;
    }

    private static void ensureGitSafeDirectory(File filesDir) {
        try {
            File gitConfig = new File(filesDir, ".gitconfig");
            if (!gitConfig.isFile()) {
                AtomicFileWriter.writeText(gitConfig, "[safe]\n\tdirectory = *\n");
            }
        } catch (Exception ignored) {
        }
    }

    private static void mkdirsQuiet(File dir) {
        if (dir != null && !dir.isDirectory()) {
            dir.mkdirs();
        }
    }
}
