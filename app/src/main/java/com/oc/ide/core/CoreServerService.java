package com.oc.ide.core;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.oc.ide.lfm3.Lfm3Server;
import com.oc.ide.runtime.RuntimeManager;
import com.oc.ide.shell.ShizukuBridge;

/**
 * Foreground host for the native Bionic OpenCode server. It starts the local
 * LFM3 llama-server (127.0.0.1:8080) FIRST and launches the OpenCode core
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
    private Lfm3Server lfm3Server;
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
        // fixed LFM3-1.7B-Uncensored-AD-Q4_K_M.gguf. Only after /health is OK does the
        // OpenCode core supervisor start.
        launchLfm3ThenCore();

        new ShizukuBridge(this).applyBackgroundSurvivabilityTweaksAsync();
    }

    private synchronized void launchLfm3ThenCore() {
        Lfm3Server s = new Lfm3Server(this, runtime, new Lfm3Server.Listener() {
            @Override
            public void onReady() {
                startSupervisorOnce();
            }
        });
        lfm3Server = s;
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
        if (lfm3Server != null) {
            lfm3Server.stop();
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
            restartLfm3Server();
        }
        return START_STICKY;
    }

    private synchronized void restartLfm3Server() {
        Log.i(TAG, "restarting llama-server on request");
        if (lfm3Server != null) {
            lfm3Server.stop();
        }
        Lfm3Server.resetState();
        launchLfm3ThenCore();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
