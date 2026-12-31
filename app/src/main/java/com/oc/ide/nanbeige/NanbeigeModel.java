package com.oc.ide.nanbeige;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;

import java.io.File;

/**
 * Single source of truth for the fixed local model used by NBCode:
 * hletrd/Nanbeige4.3-3B-Uncensored-GGUF / Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf
 * (exact byte length 2,574,808,416). The model is never substituted.
 */
public final class NanbeigeModel {

    public static final String FILE_NAME = "Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf";
    public static final long EXPECTED_SIZE = 2574808416L;
    public static final String EXPECTED_SIZE_TEXT = "2,574,808,416";

    public static final String HF_REPO = "hletrd/Nanbeige4.3-3B-Uncensored-GGUF";
    public static final String HF_URL =
            "https://huggingface.co/hletrd/Nanbeige4.3-3B-Uncensored-GGUF/resolve/main/"
                    + FILE_NAME;
    public static final String HF_PAGE_URL =
            "https://huggingface.co/hletrd/Nanbeige4.3-3B-Uncensored-GGUF";

    /** Local llama-server endpoint (OpenAI-compatible). */
    public static final String LOCAL_HOST = "127.0.0.1";
    public static final int LOCAL_PORT = 8080;
    public static final String LOCAL_BASE_URL = "http://" + LOCAL_HOST + ":" + LOCAL_PORT + "/v1";

    /** OpenCode provider/model reference seeded into opencode.json. */
    public static final String PROVIDER_ID = "nbcode-local";
    public static final String MODEL_ID = "nanbeige4.3-3b-uncensored";
    public static final String MODEL_REF = PROVIDER_ID + "/" + MODEL_ID;
    public static final String LOCAL_API_KEY = "nbcode-local";
    public static final int LOCAL_CONTEXT = 8192;

    private static final String PREFS = "nbcode_setup";
    private static final String KEY_SKIPPED = "skip_local_model_v1";

    private NanbeigeModel() {
    }

    /** /storage/emulated/0/Download/Operit/models/llama (where Operit keeps the GGUF). */
    public static File publicOperitModelFile() {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(new File(downloads, "Operit/models/llama"), FILE_NAME);
    }

    /** /storage/emulated/0/Download/Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf */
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

    public static boolean isSkipped(Context context) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            return prefs.getBoolean(KEY_SKIPPED, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void setSkipped(Context context, boolean skipped) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.edit().putBoolean(KEY_SKIPPED, skipped).apply();
        } catch (Throwable ignored) {
        }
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
