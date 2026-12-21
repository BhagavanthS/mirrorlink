# MirrorLink v1.1

Unified Android-to-Mac mirroring and continuity companion built for Apple Silicon Macs and Android phones (including Realme 15 Pro).

## Features
- **Instant Pairing:**
  - **UDP LAN Auto-Discovery** (port `8766`) — tap **Auto-Find Mac (LAN)** on Android to discover and connect automatically.
  - **QR-Code Pairing** — scan the live `mirrorlink://<ip>:8765` QR code displayed on your Mac window.
- **Mirroring & full mouse/keyboard/audio control** (via `scrcpy`, including wireless `--tcpip` and screen-off mode)
- **Native macOS notifications** streamed from Android `NotificationListenerService`
- **Two-way clipboard sync** over local WebSocket (port `8765`)
- **Live phone battery status** on your Mac
- **Drag-and-drop file transfer** to `/sdcard/Download/` via `adb push`

## Build the `.apk` and `.dmg` Automatically (Free via GitHub Actions)
1. Unzip this folder and push it to a new GitHub repository:
   ```bash
   git init
   git add .
   git commit -m "MirrorLink v1.1"
   git branch -M main
   git remote add origin https://github.com/<your-username>/mirrorlink.git
   git push -u origin main
   ```
2. Open the **Actions** tab on GitHub and wait for **Build MirrorLink APK and DMG** to finish (~3 minutes).
3. Download both artifacts:
   - **`MirrorLink-Android-APK`** → install `app-debug.apk` on your Realme 15 Pro.
   - **`MirrorLink-macOS-DMG`** → open the `.dmg` on your MacBook Air (M5) and drag **MirrorLink** to **Applications**.

## One-Time Setup on Mac
Install `scrcpy` and `adb` once via Homebrew:
```bash
brew install scrcpy android-platform-tools
```
If macOS blocks the unsigned `.dmg` on first launch, right-click the app in Applications and click **Open** (or run `xattr -cr /Applications/MirrorLink.app`).

## One-Time Setup on Realme 15 Pro
1. Enable **Developer options** (Settings → About device → Version → tap Build number 7 times).
2. Enable **USB debugging** and **Wireless debugging** under Additional settings → Developer options.
3. Open **MirrorLink** on your phone, tap **Enable Notification Access**, and toggle it on.
4. Connect using **Auto-Find Mac (LAN)** or **Scan QR Code** (same Wi-Fi or phone hotspot).
5. Click **Start Mirroring** on your Mac.
