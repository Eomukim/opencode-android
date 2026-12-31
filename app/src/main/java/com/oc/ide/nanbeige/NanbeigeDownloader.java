package com.oc.ide.nanbeige;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Resumable direct downloader for the fixed Nanbeige GGUF from Hugging Face.
 * The optional HF Read token is only kept in memory for the lifetime of one
 * download attempt and is never persisted. Supports HTTP Range resume through
 * a sibling ".part" file and verifies the exact expected byte length.
 */
public final class NanbeigeDownloader {

    public interface Listener {
        void onProgress(long downloaded, long total, long bytesPerSec, boolean resumed);

        void onComplete(File file);

        /** gated=true means HTTP 401/403 (HF token / terms acceptance needed). */
        void onError(String message, boolean gated);

        void onCancelled();
    }

    private static final int MAX_REDIRECTS = 8;
    private static final int BUFFER_SIZE = 256 * 1024;

    private volatile boolean cancelled = false;
    private volatile HttpURLConnection activeConnection;
    private Thread thread;

    public boolean isRunning() {
        return thread != null && thread.isAlive();
    }

    public void cancel() {
        cancelled = true;
        HttpURLConnection c = activeConnection;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
    }

    public void start(final File dest, final String token, final Listener listener) {
        cancelled = false;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                doDownload(dest, token, listener);
            }
        }, "NanbeigeDownload");
        thread.setDaemon(true);
        thread.start();
    }

    private void doDownload(File dest, String token, Listener listener) {
        File part = new File(dest.getAbsolutePath() + ".part");
        HttpURLConnection conn = null;
        try {
            File parent = dest.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                listener.onError("저장 폴더를 만들 수 없습니다: " + parent.getAbsolutePath(), false);
                return;
            }
            long existing = (part.isFile() && part.length() < NanbeigeModel.EXPECTED_SIZE) ? part.length() : 0L;
            if (part.isFile() && part.length() > NanbeigeModel.EXPECTED_SIZE) {
                // Corrupt oversized partial file: start over.
                part.delete();
                existing = 0L;
            }
            boolean resumed = existing > 0L;
            String url = NanbeigeModel.HF_URL;
            int redirects = 0;
            boolean firstRequest = true;
            HttpURLConnection opened = null;
            while (true) {
                if (cancelled) {
                    listener.onCancelled();
                    return;
                }
                URL u = new URL(url);
                HttpURLConnection c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(30000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", "NBCode-Android/2.7.0 (Nanbeige-Downloader)");
                c.setRequestProperty("Accept", "*/*");
                if (existing > 0L) {
                    c.setRequestProperty("Range", "bytes=" + existing + "-");
                }
                String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
                // Only the initial huggingface.co request needs the token; the signed
                // CDN redirect target must not receive it.
                if (firstRequest && token != null && !token.isEmpty()
                        && (host.equals("huggingface.co") || host.endsWith(".huggingface.co")
                        || host.equals("hf.co") || host.endsWith(".hf.co"))) {
                    c.setRequestProperty("Authorization", "Bearer " + token);
                }
                firstRequest = false;
                opened = c;
                activeConnection = c;
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    c.disconnect();
                    if (location == null || location.isEmpty() || ++redirects > MAX_REDIRECTS) {
                        listener.onError("리다이렉트를 따라갈 수 없습니다 (HTTP " + code + ")", false);
                        return;
                    }
                    url = new URL(u, location).toString();
                    continue;
                }
                break;
            }
            conn = opened;
            if (conn == null) {
                listener.onError("서버에 연결하지 못했습니다.", false);
                return;
            }
            int code = conn.getResponseCode();
            if (cancelled) {
                listener.onCancelled();
                return;
            }
            if (code == 401) {
                listener.onError("HTTP 401 · Hugging Face 인증이 필요합니다.\n"
                        + "이 모델은 gated 저장소입니다. 모델 페이지에서 로그인한 뒤 Read 토큰을 붙여넣거나,\n"
                        + "이미 받아 둔 GGUF 파일을 아래 ‘파일 선택’으로 가져오세요.", true);
                return;
            }
            if (code == 403) {
                listener.onError("HTTP 403 · 접근이 허용되지 않았습니다.\n"
                        + "모델 페이지에서 약관에 동의(Accept)했는지와 토큰 권한이 Read인지 확인하세요.", true);
                return;
            }
            if (code == 416) {
                // Range not satisfiable: drop the partial file and let the user retry cleanly.
                part.delete();
                listener.onError("이어받기 위치가 맞지 않아 임시 파일을 지웠습니다. 다시 눌러 처음부터 받으세요.", false);
                return;
            }
            if (code == 200) {
                // Server ignored Range (or fresh download): restart from zero.
                existing = 0L;
                resumed = false;
            } else if (code != 206) {
                listener.onError("다운로드 실패: HTTP " + code, false);
                return;
            }
            long contentLength = -1L;
            String cl = conn.getHeaderField("Content-Length");
            if (cl != null) {
                try {
                    contentLength = Long.parseLong(cl.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            long total = (contentLength > 0) ? (existing + contentLength) : NanbeigeModel.EXPECTED_SIZE;
            if (total != NanbeigeModel.EXPECTED_SIZE) {
                // Even if CDN reports a different total, the fixed model must be exact.
                // Keep going with the known expected size for progress; the final byte
                // check below is authoritative.
                total = NanbeigeModel.EXPECTED_SIZE;
            }

            long downloaded = existing;
            long lastReport = 0L;
            long windowStart = System.currentTimeMillis();
            long windowBytes = 0L;
            long speed = 0L;
            listener.onProgress(downloaded, total, 0L, resumed);

            InputStream in = conn.getInputStream();
            FileOutputStream out = new FileOutputStream(part, existing > 0L);
            byte[] buf = new byte[BUFFER_SIZE];
            try {
                while (true) {
                    if (cancelled) {
                        out.flush();
                        out.close();
                        listener.onCancelled();
                        return;
                    }
                    int n = in.read(buf);
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    downloaded += n;
                    windowBytes += n;
                    if (downloaded > NanbeigeModel.EXPECTED_SIZE) {
                        out.close();
                        in.close();
                        part.delete();
                        listener.onError("받은 용량이 예상 크기(" + NanbeigeModel.EXPECTED_SIZE_TEXT
                                + " bytes)를 넘었습니다. 파일을 지우고 다시 시도하세요.", false);
                        return;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastReport >= 300L) {
                        long dt = now - windowStart;
                        if (dt >= 1000L) {
                            speed = (windowBytes * 1000L) / dt;
                            windowStart = now;
                            windowBytes = 0L;
                        }
                        lastReport = now;
                        listener.onProgress(downloaded, total, speed, resumed);
                    }
                }
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Throwable ignored) {
                }
                out.close();
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }

            if (cancelled) {
                listener.onCancelled();
                return;
            }
            long got = part.length();
            if (got != NanbeigeModel.EXPECTED_SIZE) {
                listener.onError("다운로드가 완료되지 않았습니다 (" + got + " / "
                        + NanbeigeModel.EXPECTED_SIZE_TEXT + " bytes). 다시 누르면 이어받습니다.", false);
                return;
            }
            if (dest.exists() && !dest.delete()) {
                listener.onError("기존 파일을 교체할 수 없습니다: " + dest.getAbsolutePath(), false);
                return;
            }
            if (!part.renameTo(dest)) {
                listener.onError("받은 파일을 최종 위치로 옮기지 못했습니다: " + dest.getAbsolutePath(), false);
                return;
            }
            listener.onProgress(NanbeigeModel.EXPECTED_SIZE, NanbeigeModel.EXPECTED_SIZE, speed, resumed);
            listener.onComplete(dest);
        } catch (IOException e) {
            if (cancelled) {
                listener.onCancelled();
            } else {
                long partLen = part.isFile() ? part.length() : 0L;
                listener.onError("네트워크 오류: " + e.getMessage()
                        + (partLen > 0 ? "\n받은 용량 " + NanbeigeModel.humanBytes(partLen)
                        + " · 다시 누르면 이어받습니다." : ""), false);
            }
        } catch (Throwable t) {
            if (cancelled) {
                listener.onCancelled();
            } else {
                listener.onError("다운로드 오류: " + t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : " · " + t.getMessage()), false);
            }
        } finally {
            activeConnection = null;
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
