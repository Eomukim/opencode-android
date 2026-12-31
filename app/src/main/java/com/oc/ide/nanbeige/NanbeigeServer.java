package com.oc.ide.nanbeige;

import android.content.Context;
import android.util.Log;

import com.oc.ide.core.CoreLogWriter;
import com.oc.ide.runtime.RuntimeManager;
import com.oc.ide.util.ProcessUtils;

import java.io.BufferedReader;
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

            int attempt = 0;
            while (!stopping && attempt < 2) {
                attempt++;
                boolean useBundledTemplate = attempt == 2;
                List<String> cmd = buildCommand(bin, model, useBundledTemplate);
                CoreLogWriter.writeLine(log, "launch: " + join(cmd));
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
                File bundledTemplate = bundledTemplateFile();
                if (!useBundledTemplate && templateIssue && bundledTemplate != null && bundledTemplate.isFile()) {
                    CoreLogWriter.writeLine(log, "chat template issue detected; retrying with bundled template: "
                            + bundledTemplate.getAbsolutePath());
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

    private List<String> buildCommand(File bin, File model, boolean useBundledTemplate) {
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
        cmd.add("-t");
        cmd.add("4");
        cmd.add("-ctk");
        cmd.add("q8_0");
        cmd.add("-ctv");
        cmd.add("q8_0");
        cmd.add("-fa");
        cmd.add("on");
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

    /** Official Nanbeige chat template bundled in assets/runtime/seed (fallback only). */
    private File bundledTemplateFile() {
        return new File(runtime.getRuntimeDir(), "seed/nanbeige_chat_template.jinja");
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
