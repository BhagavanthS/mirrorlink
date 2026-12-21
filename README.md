# MirrorLink v3.0

Pure Wi-Fi continuity and screen-mirroring companion connecting **any Android 14+ phone** to your **Mac (Apple Silicon)**. No USB cable, no Wireless Debugging, no ADB, and no `scrcpy` required to mirror or control your devices.

## Features
- **Phone → Mac Screen Mirroring** — live display streaming over Wi-Fi using Android `MediaProjection`, with exact tap/swipe/scroll alignment and **Full Screen** mode (`⌘F` / `Ctrl+F`).
- **Mac → Phone Screen Mirroring** — view your Mac screen directly inside the Android **Mac** tab.
- **Remote Mac Control from Phone** — trackpad (move, tap, right-click, scroll), remote keyboard typing, Enter/Delete, volume/mute, Play/Pause, and display Lock.
- **Android ↔ Mac File Transfer (Files UI)** — clean, iPhone Files–style interface to send photos, videos, PDFs, documents, or any file (up to 25 MB per file) from Android to `~/Downloads/MirrorLink/` on Mac (and drag-and-drop Mac → Phone to `Downloads/MirrorLink/`).
- **Mac Gestures on Phone** — two-finger trackpad scroll maps to swipe gestures; `Escape`, `Enter`, and `Backspace` work while mirroring.
- **Instant Pairing** — UDP LAN Auto-Discovery (port `8766`) and QR-code pairing (`mirrorlink://<ip>:8765`).
- **Universal Clipboard, Live Notifications & Battery Status** — synced over your local Wi-Fi (port `8765`).

---

## User Manual (Read Before Extracting & Installing the APK)

### 1. System Requirements
- **Phone:** Any smartphone running **Android 14 or newer** (Android 14, 15, 16, 17+ / ColorOS, One UI, OxygenOS, Pixel UI, etc.).
- **Mac:** Apple Silicon Mac (`arm64`) running macOS 13+.
- **Network:** Both devices connected to the **same Wi-Fi network** (or your phone's hotspot).

### 2. Important: Google Play Protect Notice (Android)
Because MirrorLink requests **Accessibility Service** (to perform taps/swipes from your Mac) and **Notification Listener** (to show phone notifications on your Mac), Android's Google Play Protect may block the APK if you install it directly from a browser or file manager.

- **Keep Google Play Protect turned ON.** Do not disable Play Protect globally.
- **Recommended Safe Install (Free):** Connect your phone via USB once, enable **USB debugging** temporarily, and install using:
  ```bash
  adb install -r ~/Downloads/app-debug.apk
  ```
  You can turn USB debugging back off immediately after installation—MirrorLink itself runs 100% over Wi-Fi.

### 3. Important: macOS First-Launch Permissions
- **Unsigned app warning:** Because the `.dmg` is not notarized with a paid Apple Developer account, run this once after dragging **MirrorLink** to **Applications**:
  ```bash
  xattr -cr /Applications/MirrorLink.app
  ```
- **Required macOS permissions** (System Settings → Privacy & Security):
  - **Accessibility** — required for remote Mac mouse, scroll, and keyboard control from your phone.
  - **Screen Recording** — required to stream your Mac screen to your phone.

### 4. First-Time Setup & Daily Use
1. **Open MirrorLink on your Mac** first so it starts listening on your Wi-Fi network.
2. **Open MirrorLink on your Android 14+ phone** and go to the **Sync** tab:
   - Tap **Enable Mac Touch Control** and turn on **MirrorLink** in Accessibility settings.
   - Tap **Enable Notification Access** and allow **MirrorLink**.
3. **Pair both devices** (on the **Mirror** tab):
   - Tap **Auto-Find Mac (Wi-Fi)**, **Scan QR Code** (scan the QR shown in the Mac **Ecosystem** tab), or enter your Mac's local IP address.
4. **Mirror Phone → Mac:** Tap **Start Screen Mirroring** on your phone and confirm the Android screen-capture prompt. Use the `⤢ Full Screen` button (`⌘F`) on your Mac for full-screen view.
5. **Control & View Mac from Phone:** Switch to the **Mac** tab on your phone, tap **View Mac Screen**, or use the trackpad, keyboard, media, and Lock controls.
6. **Send Files (Android → Mac):** Switch to the **Files** tab on your phone, pick **Photos & Videos**, **Documents & PDFs**, or **Browse All Files** (or tap **+ Send**). Received files appear in the Mac **Files** tab with **Open** and **Finder** buttons and save to `~/Downloads/MirrorLink/`.

---

## Easiest Way to Download

Open the **Releases** section on the right side of this GitHub repository and select **Latest** (`v3.0.0`):
1. **`MirrorLink-3.0.0-arm64.dmg`** (for Mac — Apple Silicon)
   - Open the `.dmg`, drag **MirrorLink** into **Applications**, and run `xattr -cr /Applications/MirrorLink.app` once.
2. **`MirrorLink-3.0-android.apk`** (or `app-debug.apk` for **Android 14+**)
   - Read the [User Manual](#user-manual-read-before-extracting--installing-the-apk) above before extracting or installing.
   - Install safely over USB with `adb install -r ~/Downloads/app-debug.apk` (keeps Play Protect on).

*(If you ever download the zip directly from **GitHub Actions** → `build-apk`, unzip it first to get `app-debug.apk`.)*

---

## Build From Source (Developers)

### Mac App (Run Directly)
```bash
cd macos
npm install
npm start
```

### Build Mac `.dmg`
```bash
cd macos
npm run dist:mac
```
Output is generated at `macos/dist/MirrorLink-3.0.0-arm64.dmg`.

### Build Android `.apk`
Push to `main` and GitHub Actions (`build-apk`) automatically builds the latest Android 14+ APK on `ubuntu-latest`.
