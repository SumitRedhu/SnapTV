# SnapTV — Leanback Smart TV & Mobile Streaming Platform

SnapTV is a lightweight, responsive streaming application designed for **Android TV / Google TV** (TCL, Sony, Mi, Fire TV) as well as **Smartphones, Tablets, and Desktops**.

---

## Features
- **10-Foot Leanback Remote Navigation**: Full D-Pad keyboard/remote navigation with spatial focus, zero scroll lag, and audio feedback.
- **Dual-Device Phone Remote**: Pair any smartphone via QR code or secure 6-character pairing code to navigate your TV, control playback (play/pause, seek, mute), type searches, and cast stream links.
- **Budget-TV Optimized (Locked 60fps)**:
  - 30MB capped HLS video buffer (prevents low-RAM crashes on 1GB TV sticks).
  - Zero heavy CSS backdrop-blur filters.
  - DOM virtualization batching and code-split lazy routes.
  - Hardware compositor acceleration (`translateZ(0)`).
- **IPTV Live TV Guide**:
  - Verified Free-to-Air HLS broadcasts with background health verification.
  - Regional filters: **Haryanvi**, **Hindi**, **Punjabi**, **English & Global**, **Sports & Kabaddi**.
  - Dual-tier category sub-filters (News, Sports, Music, Cinema, Spiritual).
- **Movies & Web Series Providers**:
  - **HDHub4u Ultra**: Bollywood, South Hindi dubbed, Hollywood dual-audio, and Hindi OTT web series with automatic mirror failover.
  - **VegaMovies Vault**: Bollywood, South Indian, Hollywood, and Web Series collections.
  - **BollyStream OTT Vault**: Curated Indian web series and cinema catalog.
  - **Golden Hindi Classics**: Internet Archive restored cinema.
- **Web Stream Extractor**: Paste any direct `.m3u8` or video URL to watch with audio boost (+3dB / +6dB), sleep timer, and aspect ratio controls.

---

## Quick Start

Requires **Node.js 22.18+** (uses native TypeScript execution for production start).

### 1. Install Dependencies
```bash
npm install
```

### 2. Run in Development
```bash
npm run dev
```
Open [http://localhost:3000](http://localhost:3000) in your browser.

### 3. Build & Run in Production
```bash
npm run build
npm start
```
`npm start` runs `node server.ts` and automatically serves the built `dist/` bundle when `dist/index.html` exists.

---

## Deploying on Cloud

Deploy on **Render**, **Railway**, **Google Cloud Run**, or **Fly.io** (Node.js 22+ runtime):
- **Build Command**: `npm ci && npm run build`
- **Start Command**: `npm start` (runs `node server.ts`)
- **Port**: `3000`
- **Optional Environment Variables** (see `.env.example`):
  - `APP_URL`: Public URL of your deployment (used for QR pairing links).
  - `ALLOWED_ORIGIN`: Allowed CORS origin for the HLS proxy (defaults to same-origin).

---

## Building & Signing the Android TV / Mobile APK

Every push to GitHub builds a downloadable `SnapTV.apk` workflow artifact. **GitHub Releases** are automatically published when you push a version tag (e.g., `git tag v1.0.1 && git push --tags`) or trigger the workflow manually from the Actions tab.

### Enable Seamless In-Place APK Upgrades (Recommended)
To allow newer APK versions to install directly over older builds without uninstalling, configure a persistent Android signing keystore in your repository **Settings → Secrets and variables → Actions**:

1. Generate a keystore once locally:
   ```bash
   keytool -genkeypair -v -keystore snaptv-release.keystore -alias snaptv -keyalg RSA -keysize 2048 -validity 10000
   ```
2. Base64-encode the keystore:
   ```bash
   base64 -w 0 snaptv-release.keystore
   ```
3. Add these four repository secrets in GitHub:
   - `ANDROID_KEYSTORE_BASE64` — the base64 output from step 2
   - `ANDROID_KEYSTORE_PASSWORD` — your keystore password
   - `ANDROID_KEY_ALIAS` — `snaptv`
   - `ANDROID_KEY_PASSWORD` — your key password

If these secrets are not set, GitHub Actions automatically falls back to a debug keystore so builds still succeed.

---

## License
Apache-2.0 — see [LICENSE](./LICENSE).
