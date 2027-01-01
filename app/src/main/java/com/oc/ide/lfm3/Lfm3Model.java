package com.oc.ide.lfm3;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.File;

/**
 * Single source of truth for the fixed local model used by LFCode (r6):
 * AtomicChat/LFM3-1.7B-Uncensored-GGUF / LFM3-1.7B-Uncensored-AD-Q4_K_M.gguf
 * (exact byte length 1,132,208,000; public repo, gated=false - no HF token needed).
 * The model is never substituted (the official censored LiquidAI/LFM3-1.7B is NOT accepted;
 * the exact file name AND exact byte length are both checked).
 *
 * An older Nanbeige GGUF the user still has on disk is never read, moved or deleted by this app.
 */
public final class Lfm3Model {

    public static final String FILE_NAME = "LFM3-1.7B-Uncensored-AD-Q4_K_M.gguf";
    public static final long EXPECTED_SIZE = 1132208000L;
    public static final String EXPECTED_SIZE_TEXT = "1,132,208,000";

    public static final String HF_REPO = "AtomicChat/LFM3-1.7B-Uncensored-GGUF";
    public static final String HF_URL =
            "https://huggingface.co/AtomicChat/LFM3-1.7B-Uncensored-GGUF/resolve/main/"
                    + FILE_NAME;
    public static final String HF_PAGE_URL =
            "https://huggingface.co/AtomicChat/LFM3-1.7B-Uncensored-GGUF";
    /** Verified live on the HF API: this repo is public (not gated), so no token is required. */
    public static final boolean HF_GATED = false;

    /** Local llama-server endpoint (OpenAI-compatible). */
    public static final String LOCAL_HOST = "127.0.0.1";
    public static final int LOCAL_PORT = 8080;
    public static final String LOCAL_BASE_URL = "http://" + LOCAL_HOST + ":" + LOCAL_PORT + "/v1";

    /** OpenCode provider/model reference seeded into opencode.json. */
    public static final String PROVIDER_ID = "nbcode-local";
    public static final String MODEL_ID = "lfm3-1.7b-uncensored";
    public static final String MODEL_REF = PROVIDER_ID + "/" + MODEL_ID;
    public static final String DISPLAY_NAME = "LFM3-1.7B-Uncensored";
    public static final String PROVIDER_LABEL = "LFCode Local (LFM3-1.7B-Uncensored)";
    /** Bundled OpenCode v2.7.0 provider package for OpenAI-compatible endpoints. */
    public static final String PROVIDER_PACKAGE = "@opencode/ai/providers/openai-compatible";
    public static final String LOCAL_API_KEY = "nbcode-local";
    /**
     * r5/r6: OpenCode's fixed overhead (system prompt + AGENTS.md + ~20 built-in tool JSON
     * schemas) needs far more input room than the old 8192 window left once output was
     * reserved. 16384 with q8_0 KV is tiny for LFM3 (only 11 attention layers of 24; the other
     * 13 are short-convolution recurrent layers, so KV cache is only ~110 MB instead of 1.56 GB).
     */
    public static final int LOCAL_CONTEXT = 16384;
    /** Output cap for the local model (reserved out of the context window by OpenCode). */
    public static final int LOCAL_MAX_OUTPUT = 2048;

    private Lfm3Model() {
    }

    /** /storage/emulated/0/Download/Operit/models/llama (where Operit keeps GGUFs). */
    public static File publicOperitModelFile() {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(new File(downloads, "Operit/models/llama"), FILE_NAME);
    }

    /** /storage/emulated/0/Download/LFM3-1.7B-Uncensored-AD-Q4_K_M.gguf */
    public static File publicDownloadsRootFile() {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(downloads, FILE_NAME);
    }

    /** App-private model directory (always readable/writable without extra permissions). */
    public static File appModelDir(Context context) {
        return new File(context.getFilesDir(), "models");
    }

    public static File appModelFile(Context context) {
        return new File(appModelDir(context), FILE_NAME);
    }

    /** All locations checked at startup, in priority order. */
    public static File[] candidates(Context context) {
        return new File[]{
                publicOperitModelFile(),
                publicDownloadsRootFile(),
                appModelFile(context)
        };
    }

    public static boolean isValidModel(File file) {
        try {
            return file != null && file.isFile() && file.length() == EXPECTED_SIZE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns the first existing model whose byte length is exactly EXPECTED_SIZE,
     * or null when the model is missing / incomplete.
     */
    public static File findReadyModel(Context context) {
        if (context == null) {
            return null;
        }
        for (File file : candidates(context)) {
            if (isValidModel(file)) {
                return file;
            }
        }
        return null;
    }

    /** True when the app may read shared storage (required to see files in Download/). */
    public static boolean hasStorageAccess(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when the app may also write into the public Download folder. */
    public static boolean canWritePublicDownloads(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                return Environment.isExternalStorageManager();
            }
            return context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Destination for a direct HF download: the shared Operit folder (so the file
     * survives uninstall and is shared with Operit) when storage access allows it,
     * otherwise the app-private model directory.
     */
    public static File downloadDestination(Context context) {
        if (canWritePublicDownloads(context)) {
            return publicOperitModelFile();
        }
        return appModelFile(context);
    }

    /** Decimal units (1 GB = 1,000,000,000 bytes) to match Hugging Face file listings. */
    public static String humanBytes(long bytes) {
        if (bytes >= 1000000000L) {
            return String.format(java.util.Locale.US, "%.2f GB", bytes / 1000000000.0);
        }
        if (bytes >= 1000000L) {
            return String.format(java.util.Locale.US, "%.1f MB", bytes / 1000000.0);
        }
        if (bytes >= 1000L) {
            return String.format(java.util.Locale.US, "%.1f KB", bytes / 1000.0);
        }
        return bytes + " B";
    }
}
