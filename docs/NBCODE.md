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
| Minimal setup screen | Only when the model is missing: (1) direct HF download with optional in-memory Read token (`hf_…`, never persisted) + model page link + 401/403 gated guidance, (2) re-check Downloads / import a local `.gguf` via the system picker, (3) continue without the local model (cloud-only). |
| Local inference | Bundled Pure-Bionic ARM64 `llama-server` built from **llama.cpp v1.2.0** (includes `src/models/nanbeige.cpp`, Looped Transformer `num_loops=2`). `NanbeigeServer` supervises it on `127.0.0.1:8080`: `-m <model> --host 127.0.0.1 --port 8080 -c 8192 --jinja -t 4 -ctk q8_0 -ctv q8_0 -fa on --no-webui -np 1 -a nanbeige4.3-3b-uncensored`. Polls `/health` with a bounded timeout on a background thread and stops the process when `CoreServerService` is destroyed. |
| OpenCode config | `OnboardingSeeder` seeds a `provider` entry `nbcode-local` (`@ai-sdk/openai-compatible`, baseURL `http://127.0.0.1:8080/v1`) with model `nanbeige4.3-3b-uncensored` and sets it as the default `model` when the GGUF is present (a user-chosen model is never overwritten). All other providers, plugins, MCP, tools and settings stay untouched. |
| Storage permission | `MANAGE_EXTERNAL_STORAGE` is declared; the setup screen routes Android 11+ users to All-files-access settings and re-checks on resume (Android 9–10 uses `READ/WRITE_EXTERNAL_STORAGE`). |

## Build

The upstream Gradle-free pipeline is used unchanged:

```bash
bash build.sh --dev
# → dist/OpenCode-Dev-v2.7.0-r1.apk
```

Inputs added for NBCode:

- `core/tools/llama-server` — stripped ARM64 Android 28 ELF (llama.cpp v1.2.0,
  `-march=armv8.2-a+dotprod+fp16`, static libc++, NEEDED: `libc.so`, `libm.so`, `libdl.so`).
- `core/seed/nanbeige_chat_template.jinja` — official Nanbeige chat template (fallback only,
  used via `--chat-template-file` if the GGUF template fails to apply).
- `app/src/main/java/com/oc/ide/nanbeige/` — `NanbeigeModel`, `NanbeigeDownloader`,
  `NanbeigeServer`, `NanbeigeSetupView`.
