# OpenCode Android Agent Rules

Always respond to the user in Korean (한국어) unless the user explicitly asks for another language.

Native Android (ARM64, Bionic libc, no PRoot/glibc/Docker/bwrap). Keep answers short.

## Paths
- `$HOME`: `/data/user/0/com.oc.ide/files` · `$PREFIX`: `$HOME/usr` (bin `$PREFIX/bin`) · runtime bin `$HOME/runtime/bin`
- Config `$HOME/.config/opencode/` (`opencode.json`, `skills/`, `rules/`) · data `$HOME/.local/share/opencode/`
- Shared storage `/storage/emulated/0` (workspace `/storage/emulated/0/Documents/OpenCode`) is `noexec` and slow (FUSE): keep projects there, but compile/run native binaries and scripts from `$PREFIX/tmp` (or `bash script.sh`).
- Clean subshell env: `export PREFIX="$HOME/usr" PATH="$PREFIX/bin:$HOME/runtime/bin:$PATH" TMPDIR="$PREFIX/tmp"`

## Commands
- Packages: `pkg update`, `pkg install git python nodejs ripgrep jq`, `pkg search <x>`, `pkg remove <x>`. After pip/npm global installs run `oc-fix-paths`.
- Open URL / OAuth page in the browser: `xdg-open "<url>"`. Network: `curl -fsSL`, python.
- Elevated shell (Shizuku/ADB, uid 2000): `rish -c "<cmd>"` e.g. `rish -c "pm list packages -3"`, `rish -c "logcat -d -t 150"`.
- Local servers: bind `127.0.0.1` (3000/5173/8000/8080); never use 45167, 45168, 45157, 45158.
- Config/skill edits apply live with `opencode reload`.
- Notify / background: `oc-notify post -t "<title>" -m "<text>"`, `oc-daemon add --name "<n>" --interval 30m --command "<cmd>"` (`oc-daemon list`).
- Headless browser: `pkg install nodejs chromium`, then `$CHROME_PATH` (auto-injects `--no-sandbox`).
