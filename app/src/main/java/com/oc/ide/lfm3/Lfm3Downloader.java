package com.oc.ide.lfm3;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * Resumable direct downloader for the fixed LFM3-1.7B-Uncensored GGUF from Hugging Face.
 * The AtomicChat repo is public (gated=false), so NO Hugging Face token is ever requested,
 * sent or stored. Supports HTTP Range resume through a sibling ".part" file and verifies
 * the exact expected byte length before moving the file into its final place.
 */
public final class Lfm3Downloader {

    public interface Listener {
        void onProgress(long downloaded, long total, long bytesPerSec, boolean resumed);

        void onComplete(File file);

        /** gated=true means HTTP 401/403 (access refused - not expected for this public repo). */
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

    public void start(final File dest, final Listener listener) {
        cancelled = false;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                doDownload(dest, listener);
            }
        }, "Lfm3Download");
        thread.setDaemon(true);
        thread.start();
    }

    private void doDownload(File dest, Listener listener) {
        File part = new File(dest.getAbsolutePath() + ".part");
        HttpURLConnection conn = null;
        try {
            File parent = dest.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                listener.onError("저장 폴더를 만들 수 없습니다: " + parent.getAbsolutePath(), false);
                return;
            }
            long existing = (part.isFile() && part.length() < Lfm3Model.EXPECTED_SIZE) ? part.length() : 0L;
            if (part.isFile() && part.length() > Lfm3Model.EXPECTED_SIZE) {
                // Corrupt oversized partial file: start over.
                part.delete();
                existing = 0L;
            }
            boolean resumed = existing > 0L;
            String url = Lfm3Model.HF_URL;
            int redirects = 0;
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
                c.setRequestProperty("User-Agent", "LFCode-Android/2.7.0 (LFM3-Downloader)");
                c.setRequestProperty("Accept", "*/*");
                if (existing > 0L) {
                    c.setRequestProperty("Range", "bytes=" + existing + "-");
                }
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
            if (code == 401 || code == 403) {
                listener.onError("HTTP " + code + " · Hugging Face가 다운로드를 거부했습니다.\n"
                        + "잠시 후 다시 시도하거나, 모델 페이지에서 이미 받아 둔 GGUF 파일을 ‘파일 선택’으로 가져오세요.", true);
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
            long total = (contentLength > 0) ? (existing + contentLength) : Lfm3Model.EXPECTED_SIZE;
            if (total != Lfm3Model.EXPECTED_SIZE) {
                // Even if CDN reports a different total, the fixed model must be exact.
                // Keep going with the known expected size for progress; the final byte
                // check below is authoritative.
                total = Lfm3Model.EXPECTED_SIZE;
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
                    if (downloaded > Lfm3Model.EXPECTED_SIZE) {
                        out.close();
                        in.close();
                        part.delete();
                        listener.onError("받은 용량이 예상 크기(" + Lfm3Model.EXPECTED_SIZE_TEXT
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
            if (got != Lfm3Model.EXPECTED_SIZE) {
                listener.onError("다운로드가 완료되지 않았습니다 (" + got + " / "
                        + Lfm3Model.EXPECTED_SIZE_TEXT + " bytes). 다시 누르면 이어받습니다.", false);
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
            listener.onProgress(Lfm3Model.EXPECTED_SIZE, Lfm3Model.EXPECTED_SIZE, speed, resumed);
            listener.onComplete(dest);
        } catch (IOException e) {
            if (cancelled) {
                listener.onCancelled();
            } else {
                long partLen = part.isFile() ? part.length() : 0L;
                listener.onError("네트워크 오류: " + e.getMessage()
                        + (partLen > 0 ? "\n받은 용량 " + Lfm3Model.humanBytes(partLen)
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
