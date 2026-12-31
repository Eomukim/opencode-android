package com.oc.ide.nanbeige;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Strict startup gate for NBCode. The app can only enter OpenCode when BOTH:
 *  1. the exact-size Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf (2,574,808,416 bytes) is present, and
 *  2. the bundled llama-server on 127.0.0.1:8080 is actually up (GET /health = HTTP 200 OK).
 *
 * Phase 1 (model missing): Hugging Face download with optional in-memory Read token,
 * re-check Download folders, or import a local .gguf via the system picker.
 * There is NO "continue without the local model" bypass.
 * Phase 2 (model present): loading panel while llama-server loads the 2.57 GB model;
 * on crash/timeout the gate stays on screen with the exit code, the last stderr lines
 * and a "다시 시도" button.
 */
public final class NanbeigeSetupView {

    private static final String TAG = "NanbeigeSetupView";

    public static final int REQUEST_PICK_GGUF = 3001;
    public static final int REQUEST_STORAGE_PERM = 3002;

    public interface Listener {
        /** Model file is present; the host should start llama-server and poll its state. */
        void onModelReady(File model);

        /** User tapped "다시 시도" after a llama-server failure. */
        void onRetryServer();
    }

    private static final int COLOR_BG = 0xFF0B1518;
    private static final int COLOR_CARD = 0xFF132428;
    private static final int COLOR_CARD_STROKE = 0xFF1E3A3E;
    private static final int COLOR_TEXT = 0xFFF2EFE8;
    private static final int COLOR_SUB = 0xFF9DB3B5;
    private static final int COLOR_ACCENT = 0xFF2FA49C;
    private static final int COLOR_WARN = 0xFFE6B45C;
    private static final int COLOR_ERROR = 0xFFF07C6C;
    private static final int COLOR_OK = 0xFF7AD6A6;

    private final Activity activity;
    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final FrameLayout rootView;
    // Phase 1: setup (model missing)
    private final ScrollView scroll;
    private final LinearLayout content;
    private final LinearLayout permissionCard;
    private final TextView statusView;
    private final TextView progressText;
    private final ProgressBar progressBar;
    private final EditText tokenInput;
    private final Button downloadBtn;
    private final Button cancelBtn;
    private final Button recheckBtn;
    private final Button pickBtn;
    private final Button openPageBtn;
    // Phase 2: llama-server loading / error gate
    private final ScrollView serverScroll;
    private final ProgressBar serverSpinner;
    private final TextView serverStatus;
    private final TextView serverDetail;
    private final TextView serverElapsed;
    private final LinearLayout serverErrorCard;
    private final TextView serverErrorText;
    private final TextView serverLogText;
    private final Button retryBtn;

    private NanbeigeDownloader downloader;
    private volatile boolean busy = false;
    private volatile boolean importing = false;
    private volatile boolean finished = false;
    private volatile boolean disposed = false;
    private boolean serverPhase = false;
    private boolean gateErrorShown = false;
    private long loadingStartMs = 0L;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (disposed || !serverPhase || gateErrorShown) {
                return;
            }
            updateElapsed();
            ui.postDelayed(this, 1000L);
        }
    };

    public NanbeigeSetupView(Activity activity, Listener listener) {
        this.activity = activity;
        this.ctx = activity.getApplicationContext();
        this.listener = listener;

        rootView = new FrameLayout(activity);
        rootView.setBackgroundColor(COLOR_BG);
        rootView.setClickable(true);

        // ---------------- Phase 1: setup view ----------------
        scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(COLOR_BG);
        scroll.setFitsSystemWindows(true);

        content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        content.setPadding(pad, dp(28), pad, dp(36));

        TextView title = textView("NBCode", 30, COLOR_TEXT, true);
        title.setLetterSpacing(0.02f);
        content.addView(title);
        TextView subtitle = textView("Nanbeige4.3-3B-Uncensored · 로컬 에이전트 설정", 14, COLOR_ACCENT, false);
        subtitle.setPadding(0, dp(4), 0, dp(16));
        content.addView(subtitle);

        LinearLayout infoCard = card();
        infoCard.addView(textView("고정 모델 파일", 13, COLOR_ACCENT, true));
        TextView info = textView(
                NanbeigeModel.FILE_NAME + "\n"
                        + "정확한 크기 " + NanbeigeModel.EXPECTED_SIZE_TEXT + " bytes (약 2.57 GB)\n"
                        + "확인 위치: Download/Operit/models/llama/ · Download/ · 앱 내부 models/",
                13, COLOR_SUB, false);
        info.setPadding(0, dp(6), 0, 0);
        info.setTextIsSelectable(true);
        infoCard.addView(info);
        addWithMargin(content, infoCard, 0, 0, 0, dp(14));

        permissionCard = card();
        permissionCard.addView(textView("저장소 접근 권한이 필요해요", 14, COLOR_WARN, true));
        TextView permDesc = textView("안드로이드 12에서는 ‘모든 파일 접근’ 권한이 있어야 Download 폴더에 이미 받아 둔 모델 파일을 읽을 수 있어요.",
                13, COLOR_SUB, false);
        permDesc.setPadding(0, dp(4), 0, dp(10));
        permissionCard.addView(permDesc);
        Button permBtn = button("저장소 권한 허용", COLOR_ACCENT, Color.WHITE);
        permBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestStoragePermission();
            }
        });
        permissionCard.addView(permBtn);
        addWithMargin(content, permissionCard, 0, 0, 0, dp(14));

        content.addView(sectionHeader("1 · Hugging Face에서 다운로드"));
        TextView gated = textView(
                "이 모델은 Hugging Face gated 저장소(hletrd/Nanbeige4.3-3B-Uncensored-GGUF)예요.\n"
                        + "① ‘모델 페이지 열기’ → 로그인 → 약관 동의(Accept and get access)\n"
                        + "② 토큰이 없거나 동의 전이면 HTTP 401/403이 나옵니다. Read 토큰을 넣으면 앱이 대신 받아요.\n"
                        + "토큰은 이 화면에서만 쓰이고 저장되지 않아요.",
                12, COLOR_SUB, false);
        addWithMargin(content, gated, 0, 0, 0, dp(8));

        tokenInput = new EditText(activity);
        tokenInput.setHint("Hugging Face Read 토큰 (선택, hf_...)");
        tokenInput.setHintTextColor(0xFF6D8689);
        tokenInput.setTextColor(COLOR_TEXT);
        tokenInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        tokenInput.setSingleLine(true);
        tokenInput.setSaveEnabled(false);
        tokenInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        tokenInput.setBackground(roundRect(0xFF0E1E21, 12, COLOR_CARD_STROKE, 1));
        tokenInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        addWithMargin(content, tokenInput, 0, 0, 0, dp(10));

        LinearLayout row1 = hRow();
        openPageBtn = button("모델 페이지 열기", 0xFF1C3337, COLOR_TEXT);
        downloadBtn = button("모델 다운로드", COLOR_ACCENT, Color.WHITE);
        openPageBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openModelPage();
            }
        });
        downloadBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startDownload();
            }
        });
        row1.addView(openPageBtn, weightParams(1, dp(8)));
        row1.addView(downloadBtn, weightParams(1, 0));
        content.addView(row1);

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(1000);
        progressBar.setProgress(0);
        progressBar.setProgressTintList(ColorStateList.valueOf(COLOR_ACCENT));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF1B3034));
        progressBar.setVisibility(View.GONE);
        addWithMargin(content, progressBar, 0, dp(8), 0, 0);

        progressText = textView("", 12, COLOR_SUB, false);
        progressText.setVisibility(View.GONE);
        progressText.setPadding(0, dp(4), 0, 0);
        content.addView(progressText);

        cancelBtn = button("다운로드 취소", 0xFF2A2320, COLOR_WARN);
        cancelBtn.setVisibility(View.GONE);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelCurrent();
            }
        });
        addWithMargin(content, cancelBtn, 0, dp(6), 0, dp(4));

        content.addView(sectionHeader("2 · 이미 받아 둔 파일 사용"));
        TextView localDesc = textView(
                "Download/Operit/models/llama/ 또는 Download/ 폴더에 파일이 있으면 자동으로 인식해요. "
                        + "다른 위치에 있으면 파일 선택기로 골라 앱 저장소로 가져오세요.",
                12, COLOR_SUB, false);
        addWithMargin(content, localDesc, 0, 0, 0, dp(8));
        LinearLayout row2 = hRow();
        recheckBtn = button("다운로드 폴더 다시 확인", 0xFF1C3337, COLOR_TEXT);
        pickBtn = button("GGUF 파일 선택·가져오기", 0xFF1C3337, COLOR_TEXT);
        recheckBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                recheckDownloads();
            }
        });
        pickBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickGguf();
            }
        });
        row2.addView(recheckBtn, weightParams(1, dp(8)));
        row2.addView(pickBtn, weightParams(1, 0));
        content.addView(row2);

        TextView gateNote = textView(
                "모델 파일이 있고 로컬 모델 서버(llama-server)의 /health가 정상(200 OK)일 때만 OpenCode로 들어갈 수 있어요. "
                        + "다른 모델·클라우드 모드로 우회하는 버튼은 없습니다.",
                12, COLOR_WARN, false);
        gateNote.setPadding(0, dp(18), 0, 0);
        content.addView(gateNote);

        statusView = textView("", 13, COLOR_TEXT, false);
        statusView.setPadding(0, dp(16), 0, 0);
        content.addView(statusView);

        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // ---------------- Phase 2: llama-server loading / error gate ----------------
        serverScroll = new ScrollView(activity);
        serverScroll.setFillViewport(true);
        serverScroll.setBackgroundColor(COLOR_BG);
        serverScroll.setFitsSystemWindows(true);
        serverScroll.setVisibility(View.GONE);

        LinearLayout serverContent = new LinearLayout(activity);
        serverContent.setOrientation(LinearLayout.VERTICAL);
        serverContent.setPadding(pad, dp(28), pad, dp(36));

        TextView sTitle = textView("NBCode", 30, COLOR_TEXT, true);
        sTitle.setLetterSpacing(0.02f);
        serverContent.addView(sTitle);
        TextView sSub = textView("Nanbeige4.3-3B-Uncensored · 로컬 모델 서버 확인", 14, COLOR_ACCENT, false);
        sSub.setPadding(0, dp(4), 0, dp(16));
        serverContent.addView(sSub);

        LinearLayout loadCard = card();
        LinearLayout loadRow = hRow();
        serverSpinner = new ProgressBar(activity);
        int spinnerSize = dp(36);
        loadRow.addView(serverSpinner, new LinearLayout.LayoutParams(spinnerSize, spinnerSize));
        LinearLayout loadTexts = new LinearLayout(activity);
        loadTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams loadTextsLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        loadTextsLp.leftMargin = dp(14);
        serverStatus = textView("llama-server 시작 중…", 16, COLOR_TEXT, true);
        loadTexts.addView(serverStatus);
        serverDetail = textView("", 12, COLOR_SUB, false);
        serverDetail.setPadding(0, dp(4), 0, 0);
        serverDetail.setMaxLines(4);
        loadTexts.addView(serverDetail);
        loadRow.addView(loadTexts, loadTextsLp);
        loadCard.addView(loadRow);
        serverElapsed = textView("경과 00:00", 12, COLOR_SUB, false);
        serverElapsed.setPadding(0, dp(12), 0, 0);
        loadCard.addView(serverElapsed);
        TextView loadNote = textView(
                "2.57 GB 모델을 메모리에 올려 /health가 200 OK를 반환할 때까지 기다립니다. "
                        + "기기에 따라 1~3분 걸릴 수 있고, 준비되면 OpenCode가 자동으로 열립니다.",
                12, COLOR_SUB, false);
        loadNote.setPadding(0, dp(10), 0, 0);
        loadCard.addView(loadNote);
        addWithMargin(serverContent, loadCard, 0, 0, 0, dp(14));

        serverErrorCard = card();
        serverErrorCard.addView(textView("로컬 모델 서버를 시작하지 못했습니다", 16, COLOR_ERROR, true));
        TextView errDesc = textView(
                "아래 오류와 llama-server 로그를 확인한 뒤 ‘다시 시도’를 눌러 주세요. "
                        + "서버가 정상이 아니면 OpenCode 화면으로 넘어가지 않습니다.",
                12, COLOR_SUB, false);
        errDesc.setPadding(0, dp(4), 0, dp(10));
        serverErrorCard.addView(errDesc);
        serverErrorText = textView("", 12, COLOR_ERROR, false);
        serverErrorText.setTextIsSelectable(true);
        serverErrorCard.addView(serverErrorText);
        TextView logLabel = textView("llama-server.log tail (files/logs/llama-server.log)", 11, COLOR_ACCENT, true);
        logLabel.setPadding(0, dp(12), 0, dp(4));
        serverErrorCard.addView(logLabel);
        serverLogText = textView("", 11, COLOR_SUB, false);
        serverLogText.setTypeface(Typeface.MONOSPACE);
        serverLogText.setTextIsSelectable(true);
        serverLogText.setBackground(roundRect(0xFF0E1E21, 10, COLOR_CARD_STROKE, 1));
        serverLogText.setPadding(dp(10), dp(8), dp(10), dp(8));
        serverErrorCard.addView(serverLogText);
        retryBtn = button("다시 시도", COLOR_ACCENT, Color.WHITE);
        retryBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                gateErrorShown = false;
                if (listener != null) {
                    listener.onRetryServer();
                }
            }
        });
        LinearLayout.LayoutParams retryLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        retryLp.topMargin = dp(14);
        serverErrorCard.addView(retryBtn, retryLp);
        serverErrorCard.setVisibility(View.GONE);
        addWithMargin(serverContent, serverErrorCard, 0, 0, 0, dp(14));

        serverScroll.addView(serverContent, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        rootView.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootView.addView(serverScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        refreshPermissionUi();
        applySystemBarColors();
    }

    /** Starts the gate: model present -> llama-server phase, otherwise setup UI. */
    public void begin() {
        if (finished || disposed) {
            return;
        }
        refreshPermissionUi();
        File ready = NanbeigeModel.findReadyModel(ctx);
        if (ready != null) {
            enterServerPhase(ready);
        } else {
            showSetupUi();
        }
    }

    /** True whenever the model file has the exact expected size (model gate only). */
    public static boolean hasModel(Context context) {
        return NanbeigeModel.findReadyModel(context) != null;
    }

    private void showSetupUi() {
        serverPhase = false;
        gateErrorShown = false;
        ui.removeCallbacks(ticker);
        serverScroll.setVisibility(View.GONE);
        scroll.setVisibility(View.VISIBLE);
    }

    private void enterServerPhase(File model) {
        if (finished || disposed || serverPhase) {
            return;
        }
        serverPhase = true;
        scroll.setVisibility(View.GONE);
        serverScroll.setVisibility(View.VISIBLE);
        showLoading();
        Log.i(TAG, "model present, entering llama-server gate: " + model.getAbsolutePath());
        if (listener != null) {
            listener.onModelReady(model);
        }
    }

    /** Shows the loading panel (initial start and retry). */
    public void showLoading() {
        if (finished || disposed) {
            return;
        }
        serverPhase = true;
        gateErrorShown = false;
        scroll.setVisibility(View.GONE);
        serverScroll.setVisibility(View.VISIBLE);
        serverErrorCard.setVisibility(View.GONE);
        retryBtn.setVisibility(View.GONE);
        serverSpinner.setVisibility(View.VISIBLE);
        serverStatus.setText("llama-server 시작 중…");
        serverStatus.setTextColor(COLOR_TEXT);
        serverDetail.setText("");
        serverLogText.setText("");
        serverErrorText.setText("");
        loadingStartMs = System.currentTimeMillis();
        updateElapsed();
        ui.removeCallbacks(ticker);
        ui.postDelayed(ticker, 1000L);
    }

    /** Called by the host polling loop while llama-server is starting/loading. */
    public void updateLoading(String status, String lastLogLine) {
        if (disposed || !serverPhase || gateErrorShown) {
            return;
        }
        String label;
        if (NanbeigeServer.STATUS_LOADING.equals(status)) {
            label = "모델 불러오는 중… (2.57 GB)";
        } else if (NanbeigeServer.STATUS_STARTING.equals(status)) {
            label = "llama-server 시작 중…";
        } else if (NanbeigeServer.STATUS_READY.equals(status)) {
            label = "모델 서버 준비 완료";
        } else {
            label = "로컬 모델 서버 준비 중…";
        }
        serverStatus.setText(label);
        if (lastLogLine != null && !lastLogLine.isEmpty()) {
            serverDetail.setText(lastLogLine);
        }
        updateElapsed();
    }

    /** Called by the host when llama-server exited, failed or timed out. */
    public void showServerError(String message, String logTail) {
        if (disposed) {
            return;
        }
        serverPhase = true;
        gateErrorShown = true;
        ui.removeCallbacks(ticker);
        scroll.setVisibility(View.GONE);
        serverScroll.setVisibility(View.VISIBLE);
        serverSpinner.setVisibility(View.GONE);
        serverStatus.setText("로컬 모델 서버를 시작하지 못했습니다");
        serverStatus.setTextColor(COLOR_ERROR);
        serverDetail.setText("");
        serverErrorText.setText(message == null || message.isEmpty() ? "알 수 없는 오류" : message);
        serverLogText.setText(logTail == null || logTail.isEmpty()
                ? "(llama-server.log 내용이 비어 있습니다)" : logTail);
        serverErrorCard.setVisibility(View.VISIBLE);
        retryBtn.setVisibility(View.VISIBLE);
        updateElapsed();
    }

    private void updateElapsed() {
        if (loadingStartMs <= 0L) {
            serverElapsed.setText("경과 00:00");
            return;
        }
        long secs = Math.max(0L, (System.currentTimeMillis() - loadingStartMs) / 1000L);
        serverElapsed.setText(String.format(Locale.US, "경과 %02d:%02d", secs / 60L, secs % 60L));
    }

    public View view() {
        return rootView;
    }

    public void dismiss() {
        finished = true;
        disposed = true;
        ui.removeCallbacks(ticker);
        cancelDownloaderQuietly();
        try {
            rootView.setVisibility(View.GONE);
            if (rootView.getParent() instanceof ViewGroup) {
                ((ViewGroup) rootView.getParent()).removeView(rootView);
            }
        } catch (Throwable ignored) {
        }
        try {
            tokenInput.setText("");
        } catch (Throwable ignored) {
        }
    }

    public void dispose() {
        dismiss();
    }

    public boolean handleBack() {
        if (busy && downloader != null && downloader.isRunning()) {
            cancelCurrent();
            return true;
        }
        return false;
    }

    /** Called from MainActivity.onResume; re-checks permission and model presence. */
    public void onHostResume() {
        if (finished || disposed) {
            return;
        }
        refreshPermissionUi();
        if (!busy && !serverPhase) {
            File ready = NanbeigeModel.findReadyModel(ctx);
            if (ready != null) {
                setStatus("모델 파일을 찾았습니다: " + ready.getAbsolutePath(), COLOR_OK);
                enterServerPhase(ready);
            }
        }
    }

    public void onStoragePermissionResult() {
        if (finished || disposed) {
            return;
        }
        refreshPermissionUi();
        if (NanbeigeModel.hasStorageAccess(ctx)) {
            setStatus("저장소 권한이 허용되었습니다.", COLOR_OK);
        } else {
            setStatus("저장소 권한이 아직 허용되지 않았어요. Download 폴더의 기존 모델을 읽으려면 권한이 필요합니다.", COLOR_WARN);
        }
        File ready = NanbeigeModel.findReadyModel(ctx);
        if (ready != null && !busy && !serverPhase) {
            enterServerPhase(ready);
        }
    }

    private void refreshPermissionUi() {
        boolean has = NanbeigeModel.hasStorageAccess(ctx);
        permissionCard.setVisibility(has ? View.GONE : View.VISIBLE);
    }

    private void openModelPage() {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(NanbeigeModel.HF_PAGE_URL));
            activity.startActivity(intent);
        } catch (Throwable t) {
            setStatus("브라우저를 열 수 없습니다. 주소: " + NanbeigeModel.HF_PAGE_URL, COLOR_WARN);
        }
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
            } catch (Throwable t) {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Throwable t2) {
                    setStatus("설정 화면을 열 수 없습니다: " + t2.getMessage(), COLOR_ERROR);
                }
            }
        } else {
            try {
                activity.requestPermissions(new String[]{
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                }, REQUEST_STORAGE_PERM);
            } catch (Throwable t) {
                setStatus("권한 요청을 보낼 수 없습니다: " + t.getMessage(), COLOR_ERROR);
            }
        }
    }

    private void startDownload() {
        if (busy || finished || disposed || serverPhase) {
            return;
        }
        final String token = tokenInput.getText() == null ? "" : tokenInput.getText().toString().trim();
        final File dest = NanbeigeModel.downloadDestination(ctx);
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            setStatus("저장 폴더를 만들 수 없습니다: " + parent.getAbsolutePath(), COLOR_ERROR);
            return;
        }
        try {
            long usable = parent != null ? parent.getUsableSpace() : 0L;
            if (usable > 0L && usable < NanbeigeModel.EXPECTED_SIZE + 250L * 1000L * 1000L) {
                setStatus("저장 공간이 부족합니다. 남은 공간 " + NanbeigeModel.humanBytes(usable)
                        + " · 필요 약 2.8 GB (모델 2.57 GB + 여유 공간)", COLOR_ERROR);
                return;
            }
        } catch (Throwable ignored) {
        }
        importing = false;
        busy = true;
        setBusyUi(true);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("연결 중…");
        setStatus("다운로드 준비 중 · 저장 위치: " + dest.getAbsolutePath(), COLOR_SUB);

        NanbeigeDownloader dl = new NanbeigeDownloader();
        downloader = dl;
        dl.start(dest, token, new NanbeigeDownloader.Listener() {
            @Override
            public void onProgress(final long downloaded, final long total, final long bytesPerSec,
                                   final boolean resumed) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (finished || disposed || importing) {
                            return;
                        }
                        int permille = total > 0 ? (int) Math.min(1000L, (downloaded * 1000L) / total) : 0;
                        progressBar.setProgress(permille);
                        String pct = String.format(Locale.US, "%.1f%%", permille / 10.0);
                        StringBuilder sb = new StringBuilder();
                        sb.append("다운로드 중 ").append(pct).append(" · ")
                                .append(NanbeigeModel.humanBytes(downloaded)).append(" / ")
                                .append(NanbeigeModel.humanBytes(total));
                        if (resumed) {
                            sb.append(" (이어받기)");
                        }
                        if (bytesPerSec > 0) {
                            sb.append(" · ").append(String.format(Locale.US, "%.1f MB/s",
                                    bytesPerSec / 1000000.0));
                            long remain = Math.max(0L, total - downloaded);
                            long secs = remain / bytesPerSec;
                            if (secs > 0 && secs < 86400) {
                                sb.append(" · 남은 시간 약 ").append(secs / 60).append("분 ")
                                        .append(secs % 60).append("초");
                            }
                        }
                        progressText.setText(sb.toString());
                    }
                });
            }

            @Override
            public void onComplete(final File file) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (finished || disposed) {
                            return;
                        }
                        busy = false;
                        progressBar.setProgress(1000);
                        progressText.setText("완료 · " + NanbeigeModel.humanBytes(file.length()));
                        setStatus("모델 확인 완료! 로컬 모델 서버를 시작합니다…", COLOR_OK);
                        try {
                            tokenInput.setText("");
                        } catch (Throwable ignored) {
                        }
                        finishWithModel(file);
                    }
                });
            }

            @Override
            public void onError(final String message, final boolean gated) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (finished || disposed) {
                            return;
                        }
                        busy = false;
                        setBusyUi(false);
                        setStatus(message, gated ? COLOR_WARN : COLOR_ERROR);
                        if (gated) {
                            try {
                                tokenInput.requestFocus();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
            }

            @Override
            public void onCancelled() {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (finished || disposed) {
                            return;
                        }
                        busy = false;
                        setBusyUi(false);
                        setStatus("다운로드가 취소되었습니다. 다시 누르면 받던 곳부터 이어받아요.", COLOR_WARN);
                    }
                });
            }
        });
    }

    private void cancelCurrent() {
        if (downloader != null && downloader.isRunning()) {
            setStatus("취소 중…", COLOR_SUB);
            downloader.cancel();
        }
    }

    private void recheckDownloads() {
        if (busy || finished || disposed || serverPhase) {
            return;
        }
        File ready = NanbeigeModel.findReadyModel(ctx);
        if (ready != null) {
            setStatus("모델 파일을 찾았습니다: " + ready.getAbsolutePath(), COLOR_OK);
            finishWithModel(ready);
            return;
        }
        if (!NanbeigeModel.hasStorageAccess(ctx)) {
            refreshPermissionUi();
            setStatus("저장소 권한이 없어 Download 폴더를 읽지 못했어요. 위의 ‘저장소 권한 허용’을 먼저 눌러 주세요.", COLOR_WARN);
            return;
        }
        StringBuilder sb = new StringBuilder("아직 사용할 수 있는 모델 파일이 없습니다.");
        for (File f : NanbeigeModel.candidates(ctx)) {
            try {
                if (f.isFile()) {
                    sb.append("\n· ").append(f.getAbsolutePath()).append(" — ")
                            .append(f.length()).append(" bytes (필요: ")
                            .append(NanbeigeModel.EXPECTED_SIZE_TEXT).append(")");
                }
            } catch (Throwable ignored) {
            }
        }
        File part = new File(NanbeigeModel.publicOperitModelFile().getAbsolutePath() + ".part");
        try {
            if (part.isFile() && part.length() > 0) {
                sb.append("\n받다 만 파일: ").append(NanbeigeModel.humanBytes(part.length()));
            }
        } catch (Throwable ignored) {
        }
        setStatus(sb.toString(), COLOR_WARN);
    }

    private void pickGguf() {
        if (busy || finished || disposed || serverPhase) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivityForResult(intent, REQUEST_PICK_GGUF);
        } catch (Throwable t) {
            try {
                Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                fallback.addCategory(Intent.CATEGORY_OPENABLE);
                fallback.setType("*/*");
                activity.startActivityForResult(fallback, REQUEST_PICK_GGUF);
            } catch (Throwable t2) {
                setStatus("파일 선택기를 열 수 없습니다: " + t2.getMessage(), COLOR_ERROR);
            }
        }
    }

    /** Called from MainActivity.onActivityResult for REQUEST_PICK_GGUF. */
    public void onFilePicked(int resultCode, Intent data) {
        if (finished || disposed || busy || serverPhase) {
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        String name = null;
        long size = -1L;
        Cursor c = null;
        try {
            ContentResolver cr = ctx.getContentResolver();
            c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0 && !c.isNull(ni)) {
                    name = c.getString(ni);
                }
                if (si >= 0 && !c.isNull(si)) {
                    size = c.getLong(si);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (size > 0 && size != NanbeigeModel.EXPECTED_SIZE) {
            setStatus("선택한 파일의 크기가 달라요.\n" + (name == null ? "" : name + " · ")
                    + size + " bytes (필요: " + NanbeigeModel.EXPECTED_SIZE_TEXT + " bytes)", COLOR_ERROR);
            return;
        }
        startImport(uri, name);
    }

    private void startImport(final Uri uri, final String displayName) {
        final File dir = NanbeigeModel.appModelDir(ctx);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            setStatus("앱 저장소 폴더를 만들 수 없습니다: " + dir.getAbsolutePath(), COLOR_ERROR);
            return;
        }
        final File tmp = new File(dir, NanbeigeModel.FILE_NAME + ".importing");
        final File dest = NanbeigeModel.appModelFile(ctx);
        if (tmp.exists()) {
            tmp.delete();
        }
        importing = true;
        busy = true;
        setBusyUi(true);
        cancelBtn.setVisibility(View.GONE);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("가져오는 중…");
        setStatus("파일을 앱 저장소로 복사합니다 (약 2.57 GB, 공간이 충분해야 해요)…", COLOR_SUB);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                InputStream in = null;
                FileOutputStream out = null;
                try {
                    ContentResolver cr = ctx.getContentResolver();
                    in = cr.openInputStream(uri);
                    if (in == null) {
                        throw new java.io.IOException("선택한 파일을 열 수 없습니다");
                    }
                    out = new FileOutputStream(tmp);
                    byte[] buf = new byte[256 * 1024];
                    long copied = 0L;
                    long lastReport = 0L;
                    while (true) {
                        if (disposed || finished) {
                            throw new java.io.IOException("가져오기가 취소되었습니다");
                        }
                        int n = in.read(buf);
                        if (n < 0) {
                            break;
                        }
                        out.write(buf, 0, n);
                        copied += n;
                        if (copied > NanbeigeModel.EXPECTED_SIZE) {
                            throw new java.io.IOException("파일이 예상 크기보다 큽니다");
                        }
                        long now = System.currentTimeMillis();
                        if (now - lastReport >= 300L) {
                            lastReport = now;
                            final long copiedF = copied;
                            ui.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (finished || disposed) {
                                        return;
                                    }
                                    int permille = (int) Math.min(1000L,
                                            (copiedF * 1000L) / NanbeigeModel.EXPECTED_SIZE);
                                    progressBar.setProgress(permille);
                                    progressText.setText("가져오는 중 "
                                            + String.format(Locale.US, "%.1f%%", permille / 10.0) + " · "
                                            + NanbeigeModel.humanBytes(copiedF) + " / "
                                            + NanbeigeModel.humanBytes(NanbeigeModel.EXPECTED_SIZE));
                                }
                            });
                        }
                    }
                    out.flush();
                    try {
                        out.getFD().sync();
                    } catch (Throwable ignored) {
                    }
                    out.close();
                    out = null;
                    in.close();
                    in = null;

                    long got = tmp.length();
                    if (got != NanbeigeModel.EXPECTED_SIZE) {
                        tmp.delete();
                        final long gotF = got;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                finishImportError("파일 크기가 맞지 않습니다 (" + gotF + " / "
                                        + NanbeigeModel.EXPECTED_SIZE_TEXT + " bytes). 올바른 GGUF 파일을 선택하세요.");
                            }
                        });
                        return;
                    }
                    if (dest.exists() && !dest.delete()) {
                        tmp.delete();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                finishImportError("기존 모델 파일을 교체할 수 없습니다: " + dest.getAbsolutePath());
                            }
                        });
                        return;
                    }
                    if (!tmp.renameTo(dest)) {
                        tmp.delete();
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                finishImportError("가져온 파일을 최종 위치로 옮기지 못했습니다.");
                            }
                        });
                        return;
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (finished || disposed) {
                                return;
                            }
                            importing = false;
                            busy = false;
                            progressBar.setProgress(1000);
                            progressText.setText("완료 · " + NanbeigeModel.humanBytes(dest.length()));
                            setStatus("가져오기 완료! 로컬 모델 서버를 시작합니다…", COLOR_OK);
                            finishWithModel(dest);
                        }
                    });
                } catch (final Throwable e) {
                    if (out != null) {
                        try {
                            out.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (in != null) {
                        try {
                            in.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    try {
                        tmp.delete();
                    } catch (Throwable ignored) {
                    }
                    final String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            finishImportError("가져오기 실패: " + msg);
                        }
                    });
                }
            }
        }, "NanbeigeImport");
        t.setDaemon(true);
        t.start();
    }

    private void finishImportError(String message) {
        if (finished || disposed) {
            return;
        }
        importing = false;
        busy = false;
        setBusyUi(false);
        setStatus(message, COLOR_ERROR);
    }

    private void finishWithModel(File file) {
        if (finished || disposed || serverPhase) {
            return;
        }
        cancelDownloaderQuietly();
        Log.i(TAG, "local model ready: " + file.getAbsolutePath() + " (" + file.length() + " bytes)");
        enterServerPhase(file);
    }

    private void cancelDownloaderQuietly() {
        try {
            if (downloader != null) {
                downloader.cancel();
            }
        } catch (Throwable ignored) {
        }
    }

    private void setBusyUi(boolean isBusy) {
        boolean enabled = !isBusy;
        downloadBtn.setEnabled(enabled);
        recheckBtn.setEnabled(enabled);
        pickBtn.setEnabled(enabled);
        openPageBtn.setEnabled(enabled);
        tokenInput.setEnabled(enabled);
        downloadBtn.setAlpha(enabled ? 1f : 0.45f);
        recheckBtn.setAlpha(enabled ? 1f : 0.45f);
        pickBtn.setAlpha(enabled ? 1f : 0.45f);
        cancelBtn.setVisibility(isBusy && !importing ? View.VISIBLE : View.GONE);
        if (!isBusy) {
            cancelBtn.setVisibility(View.GONE);
            progressBar.setVisibility(View.GONE);
            progressText.setVisibility(View.GONE);
        }
    }

    private void setStatus(String message, int color) {
        statusView.setText(message);
        statusView.setTextColor(color);
        if (message != null && message.length() > 0) {
            statusView.setVisibility(View.VISIBLE);
        }
    }

    // ---------- view helpers ----------

    private void applySystemBarColors() {
        try {
            android.view.Window win = activity.getWindow();
            if (win != null) {
                win.setStatusBarColor(COLOR_BG);
                win.setNavigationBarColor(COLOR_BG);
                int flags = win.getDecorView().getSystemUiVisibility();
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                win.getDecorView().setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                activity.getResources().getDisplayMetrics()));
    }

    private TextView textView(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        tv.setLineSpacing(dp(3), 1f);
        return tv;
    }

    private TextView sectionHeader(String text) {
        TextView tv = textView(text, 16, COLOR_TEXT, true);
        tv.setPadding(0, dp(18), 0, dp(6));
        return tv;
    }

    private LinearLayout card() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(roundRect(COLOR_CARD, 16, COLOR_CARD_STROKE, 1));
        int p = dp(14);
        box.setPadding(p, p, p, p);
        return box;
    }

    private LinearLayout hRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout.LayoutParams weightParams(int weight, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.rightMargin = rightMargin;
        return lp;
    }

    private void addWithMargin(LinearLayout parent, View child, int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(left, top, right, bottom);
        parent.addView(child, lp);
    }

    private Button button(String text, int bgColor, int textColor) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(roundRect(bgColor, 14, 0, 0));
        b.setBackgroundTintList(ColorStateList.valueOf(bgColor));
        b.setMinHeight(dp(46));
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setElevation(0f);
        return b;
    }

    private GradientDrawable roundRect(int fillColor, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) {
            d.setStroke(dp(strokeDp), strokeColor);
        }
        return d;
    }
}
