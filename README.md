# MyMusic phone app (Android + iPhone)

Capacitor 9 wrapper around the live MyMusic site:
**https://musicwave.treblesagacrafts.com**

- App name: **MyMusic**
- Bundle / application ID: **com.treblesagacrafts.mymusic**
- The app loads the live site (`server.url` in `capacitor.config.json`), so
  site updates ship instantly — no app-store resubmission for web changes.
  `www/offline.html` is the no-connection fallback page.
- Same login, same library, same DJ features as the website.

## What's wired up

| Piece | How |
|---|---|
| Lock-screen / notification controls | `@capgo/capacitor-media-session` — Android media-session **foreground service** (`foregroundServiceType="mediaPlayback"`, merges from the plugin) + iOS Now Playing. The site calls it when `window.Capacitor` exists (MyMusic v1.6.1+); in a browser/PWA it's a no-op and the web Media Session API is used instead. |
| Background audio | Android: `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` + `POST_NOTIFICATIONS` + `WAKE_LOCK` in `AndroidManifest.xml`. iOS: `UIBackgroundModes = [audio]` in `Info.plist`. |
| Splash + status bar | `@capacitor/splash-screen`, `@capacitor/status-bar`, red-glass icon/splash generated from `resources/icon.png` / `resources/splash.png` via `@capacitor/assets`. |
| Network / files / share | `@capacitor/network`, `@capacitor/filesystem`, `@capacitor/share`, `@capacitor/app` installed and synced. |

## Fastest path today: install the PWA (no stores, both phones)

MyMusic v1.6.1+ is an installable PWA. On the phone open the site, then
**Settings → Phone app** inside MyMusic shows a QR + steps:

- **Android (Chrome/Brave):** ⋮ menu → **Install app** / Add to Home screen.
- **iPhone (Safari only):** Share → **Add to Home Screen**.

That gives home-screen icon, full-screen, lock-screen controls today.
The native apps below add reliable background playback + store presence.

## Easiest APK: GitHub Actions builds it for you (no Android Studio)

This project includes `.github/workflows/build-apk.yml`. Push the project
to GitHub and GitHub's computers compile the APK for free:

1. Create a free account at github.com if you don't have one, then
   **New repository** (name it e.g. `mymusic-app`; private is fine).
2. Push this folder to that repo. From a terminal in this folder:

   ```bash
   git init
   git add .
   git commit -m "MyMusic app"
   git branch -M main
   git remote add origin https://github.com/YOUR-USERNAME/mymusic-app.git
   git push -u origin main
   ```

   (No git? On the repo page use **uploading an existing file** and drag
   the unzipped folder contents in — make sure the hidden `.github`
   folder goes up too, that's the builder.)
3. On GitHub open the **Actions** tab. The **Build Android APK** run
   starts by itself on push (a few minutes). You can also start it by
   hand: **Build Android APK → Run workflow**.
4. When the run is green, click it and download the
   **mymusic-debug-apk** artifact at the bottom. Unzip it — inside is
   `app-debug.apk`.
5. Copy `app-debug.apk` to your Android phone and tap it. Allow
   "install unknown apps" for your browser/file app once if asked.
   That's the real app: icon, background playback, lock-screen controls.

Every later push rebuilds a fresh APK automatically. This is a *debug*
APK — perfect for your phone and anyone you send it to, no store and no
fee. Publishing to Google Play needs the signed release build below.

## Build the Android app locally

Needs: Node 24+, JDK 21, Android SDK (platform 37, build-tools 37).
Easiest: install **Android Studio** (bundles JDK + SDK), then:

```bash
npm install
npx cap sync
npx cap open android      # opens Android Studio
```

Debug APK (installable on your own phone, no store):

```bash
cd android && ./gradlew assembleDebug
# → android/app/build/outputs/apk/debug/app-debug.apk
```

Copy that APK to the phone and tap it (allow "install unknown apps" once).

### Sign + publish to Google Play

1. One-time **$25** Google Play developer account.
2. Create a keystore (keep it + passwords safe forever — losing it means
   you can never update the app):

   ```bash
   keytool -genkeypair -v -keystore mymusic-release.keystore \
     -alias mymusic -keyalg RSA -keysize 2048 -validity 10000
   ```

3. Add signing to `android/app/build.gradle` reading passwords from
   `android/keystore.properties` (git-ignored, never commit), then:

   ```bash
   cd android && ./gradlew bundleRelease
   # → android/app/build/outputs/bundle/release/app-release.aab
   ```

4. Upload the `.aab` in Play Console. Declare the **media playback
   foreground service** use (music streaming + lock-screen controls) in
   the foreground-service declaration form, and provide a demo login for
   reviewers (the library is login-gated).

## Build the iPhone app

Needs a **Mac with Xcode 27** (Capacitor 9 targets iOS 16+). This project
was scaffolded on Linux — the iOS project is complete and synced, but
**it cannot be compiled on Linux/Windows**; Xcode only runs on macOS.
Options: a Mac, a borrowed Mac, or a cloud Mac / CI (e.g. Codemagic,
GitHub Actions macOS runners, Capgo cloud build).

```bash
npm install
npx cap sync
npx cap open ios          # opens Xcode
```

In Xcode: select the **App** target → Signing & Capabilities → pick your
team (bundle ID `com.treblesagacrafts.mymusic`), confirm **Background
Modes → Audio** is ticked, then Product → Archive → Distribute.

### Publish to the App Store

- **Apple Developer Program: $99/year.**
- TestFlight first: upload the archive, invite testers by email/link.
- App Review notes: this is a personal music library streaming from the
  owner's server — provide a **demo account** with music in it, and
  explain background audio (music keeps playing with screen locked).
  Apple guideline 4.2 ("minimum functionality") is the usual risk for
  website wrappers; the native media controls, background audio, splash
  and offline page are the native functionality to point at. A private
  TestFlight-only distribution avoids review for family/friends use.

## Updating

- **Website change:** just deploy the site. Both apps pick it up on next
  launch (remote `server.url`).
- **Icon/splash change:** replace `resources/icon.png` (1024×1024) /
  `resources/splash.png` (2732×2732), run `npm run assets`, `npx cap sync`.
- **Plugin/native change:** `npm install`, `npx cap sync`, rebuild/republish.
- **Site URL change:** edit `server.url` + `allowNavigation` in
  `capacitor.config.json`, `npx cap sync`, republish both apps.

## Costs summary

| Item | Cost |
|---|---|
| PWA install (both phones) | Free, works today |
| Android APK on your own phone | Free |
| Google Play publishing | $25 one-time |
| iPhone on your own phone (Xcode, 7-day signing) | Free with a Mac |
| App Store / TestFlight | $99/year Apple Developer |
