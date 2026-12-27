# Shomer — guide for AI coding agents (Claude, GPT, Gemini, …)

Read this first, then `docs/STATUS.md` (what works, what is next) and `docs/CAR-FACTS.md` (hard-won facts about the car).
`CLAUDE.md` points here, so every tool reads the same rules.

## What this is
Shomer replaces OverDrive on Meir's **BYD Seal U DM-i (DiLink 3.0, Android, Snapdragon 665, Adreno 610)**:
dashcam with the 4 surround cameras, reverse/turn camera views with BYD-style guide lines, parked Sentry (next),
remote dashboard on the phone. The one rule above all: **never slow down or freeze the car's own system.**

## The user
- Meir. **Always answer him in Hebrew**, short and in plain words (code, commands and paths can stay in English).
- Status reports use this shape: איפה אנחנו / נבנה / ללא שינוי / בדיקות / נמצא / הבא.
- UI style: his "clean-glass-ui" house style (see `docs/DESIGN.md`). Hebrew RTL, Heebo.

## Safety rules (do not break)
1. **Ask Meir before any action that changes the car** (install, delete, settings, killing processes). Reading is fine.
2. Install only in **P** — `tools/deploy.sh` checks the gear itself. Never `adb install` directly.
3. Delete anything on the car only with his explicit OK. Keep backups.
4. **Never close our AVM camera around a gear change** — it once crashed bmmcameraserver and the reverse view went black.
5. Inside `adb shell` never `pkill -f shomer.core` (kills the shell itself); use `pidof`.
6. No watchdog scripts, no synchronous broadcasts (`am broadcast -W`), no polling loops when the car is off — **one exception**: `parked/ParkedModule` ticks every 10 s while parked to keep the head unit awake (sleep-timer poke, ISP vote, controller re-wake), exactly as OverDrive does; Meir requires Shomer to work while the car is off. It stops at the battery limits. The app also has one persisted 15-minute job (`ReviveJob`): it only checks that the core is up and never wakes the head unit by itself.
7. The signing key (`../shomer-builds/signing`, GitHub secrets `SIGNING_KEYSTORE_B64`, `SIGNING_PASSWORD`) must never be lost or committed.

## Build & deploy
- No Android Studio / Java on the Mac. Build = push to GitHub → Actions (`.github/workflows/build.yml`) → release `v<ver>`. On other branches the APK is an artifact `shomer-apk` (3 days). The APK is kept once, not three times: do not bring back the rolling `latest` release.
  ```bash
  git push && R=$(gh run list -L 1 --json databaseId -q '.[0].databaseId') && gh run watch $R --exit-status
  gh release download v<ver> -D ../shomer-builds/<ver>
  tools/deploy.sh ../shomer-builds/<ver>/shomer-<ver>.apk      # P only; restarts the core safely
  ```
- Car ADB: at home `adb connect 10.0.0.142:5555` (was .144; the address can change; Wi-Fi "Home 3"); on Meir's phone hotspot `172.20.10.10:5555`. Car Wi-Fi may sleep — scans can miss it; ask Meir for the IP from the car's Wi-Fi screen. The car usually has its own SIM; remote access is the zrok tunnel (remote/TunnelModule.kt).
- Core status from the car: `adb shell 'T=$(cat /data/local/tmp/shomer/state/token); curl -s -H "x-shomer-token: $T" http://127.0.0.1:8080/api/status'`
- Core log: `/data/local/tmp/shomer/logs/core.log`.

## Architecture (short; details in docs/ARCHITECTURE.md)
- `com.shomer.app` — the Android app on the car screen; starts/stops the core over the car's own ADB (`AdbLink`), shows the reverse/turn overlay (`ReverseOverlay`).
- `com.shomer.core` — ONE process, run as `shell` with `app_process`, pinned to the efficient cores 0-3 at nice 10. Isolated `Module`s with `RestartPolicy`; `CrashJournal` → safe mode after 3 crashes; a stop flag that nothing overrides.
  - `vehicle/` BYD APIs by reflection (gear, power, speed, steering), `LocationModule` (fixes forwarded by the app sidecar; shell GPS is fallback only).
  - `camera/` AVMCamera strip 5120×960 (rear, left, right, front) → one GPU pass → 2560×1920 HEVC grid + overlay surface; `GuidePainter` draws BYD-style reverse lines from the steering angle.
  - `web/` tiny HTTP server on :8080 serving `assets/web` straight from the APK; PIN login (`Auth`).
  - `health/` CPU/temperature guard; lowers load when the car is busy.
  - Sentry lives inside `camera/RecorderModule` (parked: no time limit, encoder `holding` = memory pre-roll only, `Motion`, `Impact`, events/, `BatteryKeeper`).
  - `vehicle/CarHal.kt` raw BYD writes (remote-key frame, controller wake/sleep); `access/` phone + key-fob proximity lock.
  - `remote/TunnelModule.kt` zrok v2 (built by CI from a pinned source commit for GOOS=android with the NDK, as jniLibs/libzrok.so) or Cloudflare Tunnel (official linux-arm64 `cloudflared` as libcloudflared.so, SHA-256 pinned). Both share only 127.0.0.1:8081 — every request there is remote: PIN + Telegram code, no app token (`Auth.isRemote`).
  - Rule from Meir: build only what OverDrive has (done smarter) until he asks for new ideas.
  - `telegram/` alerts + commands; `vehicle/Controls.kt` car controls (mirrors/tailgate only in P; windows also while driving, from inside the car only);
    `trips/` trips, charging, 12V, tyres; `auto/` event-driven rules. `Core.emit(name)` feeds automations.
- `tools/cal/` Python calibration (lens, camera pose, steering model) — see `docs/CALIBRATION.md`.

## How to work here
- Several agents (Claude, Grok, …) work on this repo in turns. **Before starting, `git fetch` and check `git log HEAD..origin/main`; if there are new commits, pull and read what changed.** Push when done. GitHub `main` is the truth, not a local copy or zip.
- Small, clear modules; comments say *why*. Keep the code far smaller than OverDrive's. Facts from OverDrive (MIT) are fine, its code is not copied.
- Every install makes BYD block Shomer's autostart again. `AutostartSwitch` clears it on BYD's own screen (Meir's request, 27.12.2026): by itself only in P with the car on and the screen lit (or when Meir presses the button and the car stands), only the row "Shomer", three tries per drive. It counts as done only when the switch was read as off on that screen; until then the notice stays.
- Logs without the car: private repo `meir9884/shomer-logs` (once its token is set in the dashboard).
- Every change that touches cameras: test reverse (BYD view must appear instantly), start after parking, overnight parking.
- Verify on the car with `adb shell screencap` before saying something works.
- Commit messages in English; end with a co-author line for the model you are.
