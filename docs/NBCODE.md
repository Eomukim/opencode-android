# NBCode — OpenCode for Android + Nanbeige4.3-3B (local `llama-server`)

NBCode is a personal, non-commercial modification of **OpenCode for Android**
(`v2.7.0-r1`) by **Yhoanes** (https://github.com/Yhoanes/opencode-android).
It keeps the upstream licence and attribution intact — see the repository-root
[`LICENSE`](../LICENSE) and [`NOTICE`](../NOTICE), which are also bundled
unmodified inside the APK at `assets/runtime/seed/LICENSE.txt` and
`assets/runtime/seed/NOTICE.txt`.

## What is different from upstream

| Area | Change |
| --- | --- |
| App identity | Launcher label `NBCode`, new slate-teal `NB` icon set (legacy + adaptive + splash + notification + web icon). Built with `--dev` → package `com.oc.dev` (port `45168`), installs side-by-side with standard `com.oc.ide`. |
| Fixed local model | `hletrd/Nanbeige4.3-3B-Uncensored-GGUF` · `Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf` · exact size `2,574,808,416` bytes. The model is never substituted. |
| Skip-if-present | At launch the app checks `/storage/emulated/0/Download/Operit/models/llama/`, `/storage/emulated/0/Download/` and the app-private `files/models/` folder. On an exact-size match it skips setup completely and boots straight into OpenCode. |
| Minimal setup screen | Only when the model is missing: (1) direct HF download with optional in-memory Read token (`hf_…`, never persisted) + model page link + 401/403 gated guidance, (2) re-check Downloads / import a local `.gguf` via the system picker. There is **no** "continue without the local model" bypass in r2. |
| Local inference | Bundled Pure-Bionic ARM64 `llama-server` built from **llama.cpp v1.2.0** (includes `src/models/nanbeige.cpp`, Looped Transformer `num_loops=2`). `NanbeigeServer` supervises it on `127.0.0.1:8080`: `-m <model> --host 127.0.0.1 --port 8080 -c 8192 --jinja -t 4 -ctk q8_0 -ctv q8_0 -fa on --no-webui -np 1 -a nanbeige4.3-3b-uncensored`. stdout+stderr are streamed to `files/logs/llama-server.log`; `/health` is polled with a bounded timeout on a background thread and the process is stopped when `CoreServerService` is destroyed. |
| Strict startup gate (r2) | `CoreServerService` launches `llama-server` first and starts the OpenCode core supervisor **only after** `GET http://127.0.0.1:8080/health` returns HTTP 200 OK. While loading, the native gate shows a progress panel; on crash/timeout it stays on screen with the exit code, the last `llama-server.log` lines and a `다시 시도` button (service action `ACTION_RESTART_LLAMA`). OpenCode is never loaded unless both the exact-size GGUF and a healthy local server are present. |
| OpenCode config (r2 fix) | r1 wrote the deprecated `provider` block with `options.chunkTimeout=false`, which OpenCode v2.7.0 rejects (legacy `ProviderConfig.chunkTimeout` is number ≥ 0; only `timeout`/`headerTimeout` allow `false`) — so `nbcode-local` was silently dropped and Nanbeige never appeared in the model selector. r2 writes the v2.7.0 `providers` format (`package: @opencode/ai/providers/openai-compatible`, `settings.baseURL: http://127.0.0.1:8080/v1`, `settings.apiKey: nbcode-local`, `timeout/headerTimeout/chunkTimeout: false`), removes the stale legacy entry, sets `"enabled_providers": ["nbcode-local"]` (denies every other/cloud provider), and pins `"model"` + `"small_model"` to `nbcode-local/nanbeige4.3-3b-uncensored` (display name `Nanbeige4.3-3B-Uncensored`). Existing r1 configs are migrated in place on upgrade; unrelated settings/MCP stay untouched. |
| WebView auth (r3 fix) | r2 could land on OpenCode's `서버에 연결` (pairing) screen: the WebView only got in through an HttpOnly cookie injected from `/api/pair` → `/auth/connect/:code`, `CoreProcessSupervisor` published `serverUrl` even when that mint returned `null`, and nothing verified the credential before loading the UI. r3 (`CoreReadyProbe.establishAuthSecret`) now **verifies** the credential against the authenticated `GET /api/info` before publishing `serverUrl` (retrying, and falling back to the server password itself if minting fails), and `AppLoader` passes it **in-band** via the official `?auth_token=base64url("opencode:<secret>")` query parameter — the OpenCode web app strips it from the URL and sends `Authorization: Basic` on every API/SSE request — while still setting/flushing the session cookie as a fallback. Desktop-mode reloads go through `AppLoader` again so the credential is never lost. |
| Storage permission | `MANAGE_EXTERNAL_STORAGE` is declared; the setup screen routes Android 11+ users to All-files-access settings and re-checks on resume (Android 9–10 uses `READ/WRITE_EXTERNAL_STORAGE`). |

## Build

The upstream Gradle-free pipeline is used unchanged:

```bash
bash build.sh --dev
# → dist/OpenCode-Dev-v2.7.0-r3.apk
```

Inputs added for NBCode:

- `core/tools/llama-server` — stripped ARM64 Android 28 ELF (llama.cpp v1.2.0,
  `-march=armv8.2-a+dotprod+fp16`, static libc++, NEEDED: `libc.so`, `libm.so`, `libdl.so`).
- `core/seed/nanbeige_chat_template.jinja` — official Nanbeige chat template (fallback only,
  used via `--chat-template-file` if the GGUF template fails to apply).
- `app/src/main/java/com/oc/ide/nanbeige/` — `NanbeigeModel`, `NanbeigeDownloader`,
  `NanbeigeServer`, `NanbeigeSetupView`.
