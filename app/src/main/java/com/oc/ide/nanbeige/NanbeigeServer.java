package com.oc.ide.nanbeige;

import android.content.Context;
import android.util.Log;

import com.oc.ide.core.CoreLogWriter;
import com.oc.ide.runtime.RuntimeManager;
import com.oc.ide.util.ProcessUtils;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Supervises the bundled Pure Bionic ARM64 llama-server (llama.cpp v1.2.0 with
 * Nanbeige Looped-Transformer support) on 127.0.0.1:8080 when the fixed
 * Nanbeige4.3-3B-Uncensored Q4_K_M model file is present.
 *
 * Startup happens on a background thread, /health is polled with a bounded
 * timeout, and both stdout and stderr (redirectErrorStream) are streamed into
 * files/logs/llama-server.log plus a static last-line/tail that the startup
 * gate reads to show live progress or the exact crash/flag error on screen.
 *
 * A {@link Listener} is notified on the worker thread only after
 * GET http://127.0.0.1:8080/health answered HTTP 200 OK with status "ok".
 */
public final class NanbeigeServer {

    private static final String TAG = "NanbeigeServer";
    private static final long HEALTH_TIMEOUT_MS = 240000L;
    private static final long HEALTH_POLL_MS = 600L;
    private static final int RING_LINES = 200;

    // ---- r4 extreme-speed tuning (every flag verified against llama.cpp v1.2.0 common/arg.cpp) ----
    /**
     * Logical batch size for prompt processing (-b, default 2048). Must be a multiple of ubatch.
     * r5: 1024 (== ubatch) so llama-server returns to its task loop after every 1024-token block
     * and answers the /slots status poll (progress updates at least every block) and lowers the
     * peak compute-buffer size for the 16K context.
     */
    private static final int TUNED_BATCH = 1024;
    /** Physical micro-batch for prompt processing (-ub, default 512): fewer ubatch steps per prefill turn. */
    private static final int TUNED_UBATCH = 1024;
    /** Minimum matching chunk (tokens) reused from cached prompt via KV shift (--cache-reuse, default 0=off). */
    private static final int TUNED_CACHE_REUSE = 256;
    /**
     * Hard cap on <think> tokens per reasoning block (--reasoning-budget, -1 = unlimited).
     * r5: 384 (was 768 in r4). On a phone the looped 3B model decodes a few tokens per second, so
     * 768 thinking tokens delayed the first answer by minutes; 384 keeps visible thinking while
     * roughly halving that wait.
     */
    private static final int TUNED_REASONING_BUDGET = 384;
    /** r3-proven thread count used only by the last-resort baseline fallback. */
    private static final int BASELINE_THREADS = 4;

    public static final String STATUS_IDLE = "idle";
    public static final String STATUS_STARTING = "starting";
    public static final String STATUS_LOADING = "loading";
    public static final String STATUS_READY = "ready";
    public static final String STATUS_EXITED = "exited";
    public static final String STATUS_ERROR = "error";
    public static final String STATUS_NO_MODEL = "no_model";
    public static final String STATUS_STOPPED = "stopped";

    public interface Listener {
        /** Called once on a background thread after /health returns 200 OK. */
        void onReady();
    }

    public static volatile boolean ready = false;
    public static volatile String status = STATUS_IDLE;
    public static volatile String lastError = null;
    /** Last non-empty line written by llama-server (stdout+stderr), for the gate UI. */
    public static volatile String lastLogLine = "";
    private static volatile File logFile = null;

    // ---- r5: live llama-server /slots snapshot (updated by the status poller every 500 ms) ----
    private static volatile boolean slotPolled = false;
    private static volatile boolean slotProcessing = false;
    private static volatile int slotNCtx = 0;
    private static volatile int slotPromptTokens = 0;
    private static volatile int slotPromptProcessed = 0;
    private static volatile int slotCached = 0;
    private static volatile int slotDecoded = 0;
    private static volatile boolean slotHasNext = false;
    private static volatile long slotUpdatedAt = 0L;
    private volatile boolean polling = false;

    private final Context appContext;
    private final RuntimeManager runtime;
    private final Listener listener;
    private volatile boolean stopping = false;
    private volatile Process process;
    private Thread worker;

    private final Object ringLock = new Object();
    private final ArrayDeque<String> ring = new ArrayDeque<>();

    public NanbeigeServer(Context context, RuntimeManager runtime) {
        this(context, runtime, null);
    }

    public NanbeigeServer(Context context, RuntimeManager runtime, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.runtime = runtime;
        this.listener = listener;
    }

    /** Resets the static gate state before a fresh start/restart. */
    public static void resetState() {
        ready = false;
        status = STATUS_IDLE;
        lastError = null;
        lastLogLine = "";
        slotPolled = false;
        slotProcessing = false;
        slotNCtx = 0;
        slotPromptTokens = 0;
        slotPromptProcessed = 0;
        slotCached = 0;
        slotDecoded = 0;
        slotHasNext = false;
        slotUpdatedAt = 0L;
    }

    /**
     * r5: compact JSON snapshot of the local llama-server for the WebView status pill
     * (AndroidBridge.getLlamaStatusAuth). Only reads cached volatile fields - never does network I/O
     * on the JS bridge thread.
     */
    public static String bridgeStatusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("ready", ready);
            o.put("status", status == null ? "" : status);
            o.put("lastError", clip(lastError, 500));
            o.put("lastLogLine", clip(lastLogLine, 240));
            o.put("polled", slotPolled);
            o.put("processing", slotProcessing);
            o.put("nCtx", slotNCtx);
            o.put("promptTokens", slotPromptTokens);
            o.put("promptProcessed", slotPromptProcessed);
            o.put("cached", slotCached);
            o.put("decoded", slotDecoded);
            o.put("hasNext", slotHasNext);
            o.put("updatedAt", slotUpdatedAt);
            o.put("now", System.currentTimeMillis());
            return o.toString();
        } catch (Throwable t) {
            return "{}";
        }
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\r', ' ').replace('\n', ' ').trim();
        return one.length() > max ? one.substring(0, max) : one;
    }

    /** Last {@code maxLines} lines of files/logs/llama-server.log (for error display). */
    public static String tailLog(int maxLines) {
        File f = logFile;
        if (f == null || !f.isFile()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), Charset.forName("UTF-8")))) {
            String line;
            while ((line = br.readLine()) != null) {
                lines.add(line);
                if (lines.size() > maxLines) {
                    lines.remove(0);
                }
            }
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    public void start() {
        stopping = false;
        ready = false;
        status = STATUS_STARTING;
        lastError = null;
        lastLogLine = "";
        worker = new Thread(this::run, "NanbeigeServerThread");
        worker.setDaemon(true);
        worker.start();
    }

    public void stop() {
        stopping = true;
        polling = false;
        ready = false;
        if (STATUS_READY.equals(status) || STATUS_LOADING.equals(status) || STATUS_STARTING.equals(status)) {
            status = STATUS_STOPPED;
        }
        destroy(process);
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isReady() {
        return ready;
    }

    private void run() {
        Writer log = openLog();
        try {
            // Ensures assets/runtime (including runtime/bin/llama-server) is
            // extracted + manifest-verified, and seeds/migrates opencode.json.
            // Synchronized on RuntimeManager, so it is safe to race with CoreProcessSupervisor.
            runtime.installCore();
            if (stopping) {
                return;
            }

            File model = NanbeigeModel.findReadyModel(appContext);
            if (model == null) {
                status = STATUS_NO_MODEL;
                lastError = "모델 파일을 찾을 수 없습니다: " + NanbeigeModel.FILE_NAME
                        + " (" + NanbeigeModel.EXPECTED_SIZE_TEXT + " bytes)";
                Log.i(TAG, "Nanbeige model not found; local llama-server stays off");
                CoreLogWriter.writeLine(log, "model not found; llama-server not started");
                return;
            }
            File bin = new File(runtime.getBinDir(), "llama-server");
            if (!bin.isFile()) {
                status = STATUS_ERROR;
                lastError = "번들된 llama-server 실행 파일이 없습니다: " + bin.getAbsolutePath();
                CoreLogWriter.writeLine(log, lastError);
                return;
            }
            try {
                bin.setExecutable(true, false);
            } catch (Throwable ignored) {
            }
            CoreLogWriter.writeLine(log, "model: " + model.getAbsolutePath()
                    + " (" + model.length() + " bytes)");

            CpuPlan cpuPlan = detectCpuPlan();
            CoreLogWriter.writeLine(log, "cpu-plan: " + cpuPlan.describe());

            int attempt = 0;
            boolean useBundledTemplate = false;
            boolean useBaselineFlags = false;
            while (!stopping && attempt < 3) {
                attempt++;
                List<String> cmd = buildCommand(bin, model, useBundledTemplate, useBaselineFlags, cpuPlan);
                CoreLogWriter.writeLine(log, "launch:" + (useBaselineFlags ? " [baseline]" : " [tuned]")
                        + " " + join(cmd));
                synchronized (ringLock) {
                    ring.clear();
                }

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(appContext.getFilesDir());
                pb.redirectErrorStream(true);
                Map<String, String> env = pb.environment();
                // Static Bionic binary: never inherit Termux LD_PRELOAD/LD_LIBRARY_PATH.
                env.remove("LD_PRELOAD");
                env.remove("LD_LIBRARY_PATH");
                env.put("HOME", appContext.getFilesDir().getAbsolutePath());
                env.put("PATH", "/system/bin");
                File tmp = new File(appContext.getFilesDir(), "usr/tmp");
                if (!tmp.isDirectory()) {
                    tmp.mkdirs();
                }
                env.put("TMPDIR", tmp.getAbsolutePath());

                Process proc = pb.start();
                process = proc;
                startLogStreamer(proc, log);
                status = STATUS_LOADING;
                Log.i(TAG, "llama-server launched (attempt " + attempt + "): " + model.getAbsolutePath());

                boolean healthy = waitForHealth(proc);
                if (stopping) {
                    ready = false;
                    destroy(proc);
                    return;
                }
                if (healthy) {
                    ready = true;
                    status = STATUS_READY;
                    lastError = null;
                    lastLogLine = "llama-server ready on http://" + NanbeigeModel.LOCAL_HOST + ":"
                            + NanbeigeModel.LOCAL_PORT;
                    Log.i(TAG, "llama-server ready on http://" + NanbeigeModel.LOCAL_HOST + ":"
                            + NanbeigeModel.LOCAL_PORT);
                    CoreLogWriter.writeLine(log, "llama-server ready on http://"
                            + NanbeigeModel.LOCAL_HOST + ":" + NanbeigeModel.LOCAL_PORT);
                    startStatusPoller();
                    if (listener != null) {
                        try {
                            listener.onReady();
                        } catch (Throwable t) {
                            Log.w(TAG, "ready listener failed: " + t.getMessage());
                        }
                    }
                    try {
                        proc.waitFor();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    polling = false;
                    slotPolled = false;
                    slotProcessing = false;
                    slotUpdatedAt = System.currentTimeMillis();
                    ready = false;
                    if (!stopping) {
                        int code = ProcessUtils.exitCode(proc);
                        status = STATUS_EXITED;
                        String tail = ringTail();
                        lastError = "llama-server가 종료되었습니다 (exit code " + code + ").\n"
                                + "로그: files/logs/llama-server.log"
                                + (tail.isEmpty() ? "" : "\n--- llama-server.log tail ---\n" + tail);
                        CoreLogWriter.writeLine(log, lastError);
                        Log.w(TAG, lastError);
                    }
                    return;
                }

                // Exited or timed out before /health became OK.
                ready = false;
                destroy(proc);
                String tail = ringTail();
                String low = tail.toLowerCase(Locale.ROOT);
                boolean templateIssue = low.contains("chat template") || low.contains("jinja")
                        || low.contains("template");
                boolean argIssue = looksLikeArgumentFailure(low);
                File bundledTemplate = bundledTemplateFile();
                if (!useBundledTemplate && templateIssue && bundledTemplate != null && bundledTemplate.isFile()) {
                    CoreLogWriter.writeLine(log, "chat template issue detected; retrying with bundled template: "
                            + bundledTemplate.getAbsolutePath());
                    useBundledTemplate = true;
                    status = STATUS_STARTING;
                    continue;
                }
                if (!useBaselineFlags && argIssue) {
                    // Safety net: a rejected r4 tuning flag must never brick the app. Retry once with the
                    // exact r3-proven flag set (still strict model + /health gate, same template choice).
                    CoreLogWriter.writeLine(log, "llama-server rejected a r4 tuning flag; retrying with r3 baseline flags");
                    useBaselineFlags = true;
                    status = STATUS_STARTING;
                    continue;
                }
                status = STATUS_ERROR;
                int code = ProcessUtils.exitCode(proc);
                lastError = "llama-server가 준비되지 않았습니다"
                        + (code != -1 ? " (exit code " + code + ")" : " (시간 초과 " + (HEALTH_TIMEOUT_MS / 1000) + "초)")
                        + (tail.isEmpty() ? "" : "\n--- llama-server.log tail ---\n" + tail);
                CoreLogWriter.writeLine(log, lastError);
                Log.e(TAG, lastError);
                return;
            }
        } catch (Throwable t) {
            if (!stopping) {
                status = STATUS_ERROR;
                lastError = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " · " + t.getMessage())
                        + (lastLogLine.isEmpty() ? "" : "\n--- last log line ---\n" + lastLogLine);
                CoreLogWriter.writeLine(log, "llama-server start failed: " + lastError);
                Log.e(TAG, "llama-server start failed", t);
            }
        } finally {
            CoreLogWriter.closeQuietly(log);
        }
    }

    private List<String> buildCommand(File bin, File model, boolean useBundledTemplate,
                                       boolean useBaselineFlags, CpuPlan cpuPlan) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("-m");
        cmd.add(model.getAbsolutePath());
        cmd.add("--host");
        cmd.add(NanbeigeModel.LOCAL_HOST);
        cmd.add("--port");
        cmd.add(String.valueOf(NanbeigeModel.LOCAL_PORT));
        cmd.add("-c");
        cmd.add(String.valueOf(NanbeigeModel.LOCAL_CONTEXT));
        cmd.add("--jinja");
        if (useBaselineFlags) {
            // Exact r3-proven command (last-resort fallback only).
            cmd.add("-t");
            cmd.add(String.valueOf(BASELINE_THREADS));
        } else {
            // Dynamic big.LITTLE plan: decode on the fast (big/prime) cores only, prefill on all cores.
            cmd.add("-t");
            cmd.add(String.valueOf(cpuPlan.decodeThreads));
            cmd.add("-tb");
            cmd.add(String.valueOf(cpuPlan.batchThreads));
            // Prompt prefill batching: 2048 logical / 1024 physical (default 2048 / 512).
            cmd.add("-b");
            cmd.add(String.valueOf(TUNED_BATCH));
            cmd.add("-ub");
            cmd.add(String.valueOf(TUNED_UBATCH));
        }
        cmd.add("-ctk");
        cmd.add("q8_0");
        cmd.add("-ctv");
        cmd.add("q8_0");
        cmd.add("-fa");
        cmd.add("on");
        if (!useBaselineFlags) {
            // Reuse matching middle chunks of the cached prompt (OpenCode's long system prompt + tool
            // schemas) via KV shifting instead of re-prefilling them from scratch.
            cmd.add("--cache-reuse");
            cmd.add(String.valueOf(TUNED_CACHE_REUSE));
            // Keep prompt caching explicitly on (llama-server default).
            cmd.add("--cache-prompt");
            // Return <think>…</think> as OpenAI delta.reasoning_content (streamed while thinking).
            cmd.add("--reasoning-format");
            cmd.add("deepseek");
            // Thinking stays ON (user wants to see it), but bounded so a 3B model cannot burn minutes
            // inside one <think> block: once the budget is hit llama-server forces </think>.
            cmd.add("--reasoning-budget");
            cmd.add(String.valueOf(TUNED_REASONING_BUDGET));
        }
        if (!useBaselineFlags) {
            // r5: expose GET /slots (v1.2.0 default is already enabled; pinned explicitly) so the
            // native status poller can show REAL prompt-processing progress and keep a progress log.
            cmd.add("--slots");
        }
        cmd.add("--no-webui");
        cmd.add("-np");
        cmd.add("1");
        cmd.add("-a");
        cmd.add(NanbeigeModel.MODEL_ID);
        if (useBundledTemplate) {
            File tpl = bundledTemplateFile();
            if (tpl != null && tpl.isFile()) {
                cmd.add("--chat-template-file");
                cmd.add(tpl.getAbsolutePath());
            }
        }
        return cmd;
    }

    /** True when the llama-server log tail looks like an argument/flag parsing rejection. */
    private static boolean looksLikeArgumentFailure(String lowTail) {
        return lowTail.contains("invalid argument") || lowTail.contains("unknown argument")
                || lowTail.contains("unrecognized") || lowTail.contains("unexpected argument")
                || lowTail.contains("invalid value") || lowTail.contains("error: invalid")
                || lowTail.contains("failed to parse") || lowTail.contains("usage:");
    }

    /**
     * Resolved CPU thread plan for big.LITTLE phones. Reads per-core maximum frequencies from
     * /sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_max_freq (kHz) with a safe fallback to
     * Runtime.availableProcessors() when sysfs is unreadable.
     *
     * Decode (-t) is memory-bandwidth bound, so it uses only the fast (big + prime) cores whose
     * max frequency is >= 80% of the fastest core (stricter than 75%, which would misclassify
     * 2.2 GHz LITTLE cores of e.g. Exynos 2100 / Snapdragon 7-series as fast); prefill (-tb) is
     * compute bound and uses every online core.
     */
    static final class CpuPlan {
        final int totalCores;
        final int fastCores;
        final int decodeThreads;
        final int batchThreads;
        final String source;
        final String freqs;

        CpuPlan(int totalCores, int fastCores, int decodeThreads, int batchThreads, String source, String freqs) {
            this.totalCores = totalCores;
            this.fastCores = fastCores;
            this.decodeThreads = decodeThreads;
            this.batchThreads = batchThreads;
            this.source = source;
            this.freqs = freqs;
        }

        String describe() {
            return "cores=" + totalCores + " fast=" + fastCores + " decodeThreads(-t)=" + decodeThreads
                    + " batchThreads(-tb)=" + batchThreads + " source=" + source
                    + (freqs.isEmpty() ? "" : " freqsKhz=" + freqs);
        }
    }

    private static final int MAX_CPU_SLOTS = 32;

    static CpuPlan detectCpuPlan() {
        try {
            long[] freqs = new long[MAX_CPU_SLOTS];
            boolean[] present = new boolean[MAX_CPU_SLOTS];
            int found = 0;
            long maxFreq = 0L;
            for (int cpu = 0; cpu < MAX_CPU_SLOTS; cpu++) {
                if (!isCpuOnline(cpu)) {
                    continue;
                }
                long f = readCpuMaxFreqKhz(cpu);
                if (f <= 0L) {
                    continue;
                }
                freqs[cpu] = f;
                present[cpu] = true;
                found++;
                if (f > maxFreq) {
                    maxFreq = f;
                }
            }
            if (found > 0 && maxFreq > 0L) {
                int fast = 0;
                StringBuilder sb = new StringBuilder();
                for (int cpu = 0; cpu < MAX_CPU_SLOTS; cpu++) {
                    if (!present[cpu]) {
                        continue;
                    }
                    if (freqs[cpu] * 5L >= maxFreq * 4L) { // >= 80% of the fastest core
                        fast++;
                    }
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(cpu).append('=').append(freqs[cpu]);
                }
                int total = found;
                int decode = Math.max(1, Math.min(fast, total));
                if (total >= 2 && decode < 2) {
                    decode = Math.min(2, total);
                }
                int batch = Math.max(1, Math.min(total, 16));
                return new CpuPlan(total, fast, decode, batch, "cpufreq", sb.toString());
            }
        } catch (Throwable ignored) {
        }
        int total = Math.max(1, Runtime.getRuntime().availableProcessors());
        int decode = total <= 4 ? total : Math.max(2, Math.min(4, total / 2));
        int batch = Math.max(1, Math.min(total, 16));
        return new CpuPlan(total, decode, decode, batch, "availableProcessors", "");
    }

    private static boolean isCpuOnline(int cpu) {
        if (cpu == 0) {
            return true; // cpu0 has no online node on Linux/Android and is always online
        }
        String s = readSmallText("/sys/devices/system/cpu/cpu" + cpu + "/online");
        if (s == null) {
            // Node absent: treat as online (some kernels omit it); the cpufreq read decides presence.
            return true;
        }
        return s.trim().startsWith("1");
    }

    private static long readCpuMaxFreqKhz(int cpu) {
        String base = "/sys/devices/system/cpu/cpu" + cpu + "/cpufreq/";
        long f = parseLongQuiet(readSmallText(base + "cpuinfo_max_freq"));
        if (f <= 0L) {
            f = parseLongQuiet(readSmallText(base + "scaling_max_freq"));
        }
        return f;
    }

    private static long parseLongQuiet(String s) {
        if (s == null) {
            return -1L;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /** Reads a tiny sysfs text file (max 16 KiB); returns null on any failure. */
    private static String readSmallText(String path) {
        InputStream in = null;
        try {
            in = new FileInputStream(path);
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n <= 0) {
                return null;
            }
            return new String(buf, 0, n, Charset.forName("US-ASCII"));
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Official Nanbeige chat template bundled in assets/runtime/seed (fallback only). */
    private File bundledTemplateFile() {
        return new File(runtime.getRuntimeDir(), "seed/nanbeige_chat_template.jinja");
    }

    // ------------------------------------------------------------------------------------------
    // r5: live slot status poller (GET /slots every 500 ms while llama-server is healthy)
    // ------------------------------------------------------------------------------------------

    private static final class SlotSnapshot {
        boolean processing;
        int nCtx;
        int promptTokens;
        int promptProcessed;
        int cached;
        int decoded;
        boolean hasNext;
    }

    private void startStatusPoller() {
        if (polling) {
            return;
        }
        polling = true;
        Thread t = new Thread(this::runStatusPoller, "NanbeigeStatusPoller");
        t.setDaemon(true);
        t.start();
    }

    private Writer openStatusLog() {
        try {
            File dir = new File(appContext.getFilesDir(), "logs");
            dir.mkdirs();
            File f = new File(dir, "llama-status.log");
            return new OutputStreamWriter(new FileOutputStream(f, false), Charset.forName("UTF-8"));
        } catch (Throwable e) {
            return null;
        }
    }

    private void runStatusPoller() {
        Writer slog = openStatusLog();
        CoreLogWriter.writeLine(slog, "poller start");
        boolean wasBusy = false;
        long busyStart = 0L;
        long lastBusyLog = 0L;
        boolean firstTokenLogged = false;
        while (polling && !stopping) {
            SlotSnapshot s = pollSlots();
            long now = System.currentTimeMillis();
            if (s != null) {
                slotPolled = true;
                slotProcessing = s.processing;
                slotNCtx = s.nCtx;
                slotPromptTokens = s.promptTokens;
                slotPromptProcessed = s.promptProcessed;
                slotCached = s.cached;
                slotDecoded = s.decoded;
                slotHasNext = s.hasNext;
                slotUpdatedAt = now;
                if (s.processing && !wasBusy) {
                    busyStart = now;
                    lastBusyLog = 0L;
                    firstTokenLogged = false;
                    CoreLogWriter.writeLine(slog, "slot busy: promptTokens=" + s.promptTokens
                            + " processed=" + s.promptProcessed + " cached=" + s.cached
                            + " nCtx=" + s.nCtx);
                }
                if (s.processing && now - lastBusyLog >= 2000L) {
                    lastBusyLog = now;
                    CoreLogWriter.writeLine(slog, "  t=" + ((now - busyStart) / 1000L) + "s promptTokens="
                            + s.promptTokens + " processed=" + s.promptProcessed + " cached=" + s.cached
                            + " decoded=" + s.decoded);
                }
                if (s.processing && s.decoded > 0 && !firstTokenLogged) {
                    firstTokenLogged = true;
                    CoreLogWriter.writeLine(slog, "  first token after " + ((now - busyStart) / 1000L)
                            + "s (promptTokens=" + s.promptTokens + " processed=" + s.promptProcessed
                            + " cached=" + s.cached + ")");
                }
                if (!s.processing && wasBusy) {
                    CoreLogWriter.writeLine(slog, "slot idle after " + ((now - busyStart) / 1000L)
                            + "s (decoded=" + s.decoded + ")");
                }
                wasBusy = s.processing;
            }
            try {
                // Fast polling while a request is processed; gentle polling while idle (the /slots
                // payload still carries the previous prompt text, so avoid hammering it).
                Thread.sleep(s != null && s.processing ? 500L : 1500L);
            } catch (InterruptedException ie) {
                break;
            }
        }
        CoreLogWriter.writeLine(slog, "poller stop");
        CoreLogWriter.closeQuietly(slog);
    }

    /** GET http://127.0.0.1:8080/slots and parse slot 0 (v1.2.0 server_slot::to_json fields). */
    private static SlotSnapshot pollSlots() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + NanbeigeModel.LOCAL_HOST + ":" + NanbeigeModel.LOCAL_PORT + "/slots");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(400);
            // llama-server only services /slots between prompt-processing blocks, so a poll can wait
            // for a whole block on a phone. A longer read timeout gives fresh data right after the
            // block and keeps at most one pending status request on the server thread.
            conn.setReadTimeout(15000);
            conn.setInstanceFollowRedirects(false);
            if (conn.getResponseCode() != 200) {
                return null;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 2000000) {
                        break;
                    }
                }
            }
            JSONArray arr = new JSONArray(new String(bos.toByteArray(), Charset.forName("UTF-8")));
            if (arr.length() == 0) {
                return null;
            }
            JSONObject s = arr.getJSONObject(0);
            SlotSnapshot snap = new SlotSnapshot();
            snap.processing = s.optBoolean("is_processing", false);
            snap.nCtx = s.optInt("n_ctx", 0);
            snap.promptTokens = s.optInt("n_prompt_tokens", 0);
            snap.promptProcessed = s.optInt("n_prompt_tokens_processed", 0);
            snap.cached = s.optInt("n_prompt_tokens_cache", 0);
            JSONArray nt = s.optJSONArray("next_token");
            if (nt != null && nt.length() > 0) {
                JSONObject o = nt.getJSONObject(0);
                snap.decoded = o.optInt("n_decoded", 0);
                snap.hasNext = o.optBoolean("has_next_token", false);
            }
            return snap;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private boolean waitForHealth(Process proc) {
        long start = System.currentTimeMillis();
        while (!stopping && System.currentTimeMillis() - start < HEALTH_TIMEOUT_MS) {
            if (!ProcessUtils.isAlive(proc)) {
                return false;
            }
            if (probeHealth()) {
                return ProcessUtils.isAlive(proc);
            }
            ProcessUtils.sleep(HEALTH_POLL_MS);
        }
        return false;
    }

    private static boolean probeHealth() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("http://" + NanbeigeModel.LOCAL_HOST + ":" + NanbeigeModel.LOCAL_PORT + "/health");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(500);
            conn.setReadTimeout(1500);
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            if (code == 200) {
                try (InputStream in = conn.getInputStream()) {
                    byte[] buf = new byte[512];
                    int n = in.read(buf);
                    if (n > 0) {
                        String body = new String(buf, 0, n, Charset.forName("UTF-8"));
                        return body.contains("ok") || body.contains("OK");
                    }
                } catch (Throwable ignored) {
                }
                return true;
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return false;
    }

    private void startLogStreamer(final Process proc, final Writer log) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), Charset.forName("UTF-8")))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    CoreLogWriter.writeLine(log, line);
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        lastLogLine = trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
                    }
                    synchronized (ringLock) {
                        ring.addLast(line);
                        while (ring.size() > RING_LINES) {
                            ring.removeFirst();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }, "NanbeigeLogThread");
        t.setDaemon(true);
        t.start();
    }

    private String ringTail() {
        StringBuilder sb = new StringBuilder();
        synchronized (ringLock) {
            for (String line : ring) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
        }
        String s = sb.toString();
        if (s.length() > 4000) {
            s = s.substring(s.length() - 4000);
        }
        return s;
    }

    private Writer openLog() {
        try {
            File dir = new File(appContext.getFilesDir(), "logs");
            dir.mkdirs();
            File f = new File(dir, "llama-server.log");
            logFile = f;
            return new OutputStreamWriter(new FileOutputStream(f, false),
                    Charset.forName("UTF-8"));
        } catch (Throwable e) {
            Log.w(TAG, "cannot open llama-server.log", e);
            return null;
        }
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            if (s.contains(" ")) {
                sb.append('"').append(s).append('"');
            } else {
                sb.append(s);
            }
        }
        return sb.toString();
    }

    private static void destroy(Process proc) {
        if (proc == null) {
            return;
        }
        try {
            proc.destroy();
        } catch (Throwable ignored) {
        }
        try {
            if (proc.isAlive()) {
                boolean exited = proc.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (!exited) {
                    proc.destroyForcibly();
                }
            }
        } catch (Throwable ignored) {
            try {
                proc.destroyForcibly();
            } catch (Throwable ignored2) {
            }
        }
    }
}
