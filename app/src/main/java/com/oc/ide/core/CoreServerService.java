package com.oc.ide.core;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.oc.ide.nanbeige.NanbeigeServer;
import com.oc.ide.runtime.RuntimeManager;
import com.oc.ide.shell.ShizukuBridge;

/**
 * Foreground host for the native Bionic OpenCode server. It starts the local
 * Nanbeige llama-server (127.0.0.1:8080) FIRST and launches the OpenCode core
 * supervisor only after GET /health returns HTTP 200 OK, so OpenCode never boots
 * into a state where the only allowed model is unavailable.
 * Holds a wake lock, streams stdout/stderr to files/logs/core.log, and publishes
 * serverUrl + sessionToken once ready.
 */
public final class CoreServerService extends Service {

    private static final String TAG = "CoreServer";
    public static final String ACTION_RESTART_LLAMA =
            "com.oc.ide.action.RESTART_LLAMA";

    private RuntimeManager runtime;
    private WakeLockHolder wakeLock;
    private OpenUrlWatcher openUrlWatcher;
    private CoreProcessSupervisor supervisor;
    private NanbeigeServer nanbeigeServer;
    private boolean supervisorStarted = false;

    @Override
    public void onCreate() {
        super.onCreate();
        runtime = new RuntimeManager(this);
        Log.i(TAG, "state paths: HOME=" + getFilesDir().getAbsolutePath()
                + " ocConfig=" + runtime.getOcConfigDir().getAbsolutePath()
                + " ocData=" + runtime.getOcDataDir().getAbsolutePath()
                + " runtime=" + runtime.getRuntimeDir().getAbsolutePath());
        CoreRuntimeState.httpsPort = runtime.getHttpsPort();
        CoreRuntimeState.csrfToken = runtime.getCsrfToken();
        CoreRuntimeState.sessionToken = null;
        CoreRuntimeState.restarting = false;
        CoreRuntimeState.lastError = null;
        CoreRuntimeState.serverUrl = null;

        ForegroundNotification.start(this);
        wakeLock = new WakeLockHolder();
        wakeLock.acquire(this);

        openUrlWatcher = new OpenUrlWatcher(this);
        openUrlWatcher.start();

        // Supervises the bundled llama.cpp v1.2.0 llama-server (127.0.0.1:8080) for the
        // fixed Nanbeige4.3-3B-Uncensored GGUF. Only after /health is OK does the
        // OpenCode core supervisor start.
        launchNanbeigeThenCore();

        new ShizukuBridge(this).applyBackgroundSurvivabilityTweaksAsync();
    }

    private synchronized void launchNanbeigeThenCore() {
        NanbeigeServer s = new NanbeigeServer(this, runtime, new NanbeigeServer.Listener() {
            @Override
            public void onReady() {
                startSupervisorOnce();
            }
        });
        nanbeigeServer = s;
        s.start();
    }

    private synchronized void startSupervisorOnce() {
        if (supervisorStarted) {
            return;
        }
        supervisorStarted = true;
        if (supervisor == null) {
            supervisor = new CoreProcessSupervisor(this, runtime, openUrlWatcher);
            supervisor.start();
        }
    }

    @Override
    public void onDestroy() {
        if (nanbeigeServer != null) {
            nanbeigeServer.stop();
        }
        if (supervisor != null) {
            supervisor.stop();
        }
        if (openUrlWatcher != null) {
            openUrlWatcher.stop();
        }
        if (wakeLock != null) {
            wakeLock.release();
        }
        CoreRuntimeState.serverUrl = null;
        CoreRuntimeState.sessionToken = null;
        CoreRuntimeState.lastError = null;
        CoreRuntimeState.restarting = false;
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ForegroundNotification.start(this);
        if (intent != null && ACTION_RESTART_LLAMA.equals(intent.getAction())) {
            restartNanbeigeServer();
        }
        return START_STICKY;
    }

    private synchronized void restartNanbeigeServer() {
        Log.i(TAG, "restarting llama-server on request");
        if (nanbeigeServer != null) {
            nanbeigeServer.stop();
        }
        NanbeigeServer.resetState();
        launchNanbeigeThenCore();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
