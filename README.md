# MyMusic phone app (Android + iPhone)

Capacitor 9 wrapper around the live MyMusic site:
**https://musicwave.treblesagacrafts.com**
## App v1.4 — native playback
ExoPlayer + MediaSessionService (`PlaybackService`) owns the queue so songs auto-advance with the screen off; the WebView only syncs queue/controls via the `MyMusicNative` JS bridge (cookies forwarded for stream auth). Duck-instead-of-pause honoured natively. Site v1.12.9+ required; older sites just use the WebView player.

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

The iOS platform is already in this project (`ios/`, bundle ID
`com.treblesagacrafts.mymusic`, iOS 16+, background audio on). It was
scaffolded on Linux — compiling needs Xcode, which only runs on macOS.
You do **not** need a Mac: GitHub Actions builds it for you.

### Easiest: GitHub Actions unsigned IPA (no Mac, free)

This project includes `.github/workflows/build-ios.yml`. It runs on a
GitHub macOS runner on every push (or by hand: Actions → **Build iOS
IPA (unsigned)** → Run workflow), syncs Capacitor, archives with
`CODE_SIGNING_ALLOWED=NO`, and uploads a **mymusic-unsigned-ipa**
artifact. Download it from the finished run and unzip to get
`MyMusic-unsigned.ipa`.

Unsigned means Apple has not signed it — iPhones will not install it
by tapping it. Sideload it instead:

- **AltStore** (altstore.io) or **SideStore** (sidestore.io): install
  the store app on the iPhone using your free Apple ID, then open the
  `.ipa` in it. It re-signs MyMusic with your Apple ID on install.
- Free Apple ID signing **expires after 7 days**. AltStore refreshes
  automatically when the phone is on the same Wi-Fi as the computer
  running AltServer; SideStore refreshes on-device with its VPN
  trick. If it lapses, just refresh/reinstall — data/settings stay.
- Free accounts are limited to 3 sideloaded apps at a time.

That is the full native app: background audio, lock-screen controls,
Connect transfers play without a tap. Site updates still ship
instantly (the app loads the live site); only native/plugin changes
need a new IPA.

### Build locally on a Mac

Needs a **Mac with Xcode 27** (Capacitor 9 targets iOS 16+):

```bash
npm install
npx cap sync ios
npx cap open ios          # opens Xcode
```

In Xcode: select the **App** target → Signing & Capabilities → pick
your team (bundle ID `com.treblesagacrafts.mymusic`), confirm
**Background Modes → Audio** is ticked, then run on your iPhone.
Free Apple ID = 7-day signing, same as sideloading.

### TestFlight / App Store (paid, signed)

This needs the **Apple Developer Program: $99/year**. Nothing here is
faked — the unsigned workflow above cannot produce a store build.
Exact steps once enrolled:

1. In the Apple Developer portal, register App ID
   `com.treblesagacrafts.mymusic` with Background Modes (audio).
2. Create an **Apple Distribution** certificate and an **App Store**
   provisioning profile for that App ID (Xcode → Settings → Accounts
   → Manage Certificates, or the portal). Export the certificate as
   a password-protected `.p12`.
3. In App Store Connect, create the MyMusic app record (same bundle
   ID) and an **App Store Connect API key** (Users and Access →
   Integrations → App Store Connect API; note Issuer ID + Key ID,
   download the `.p8` once).
4. For CI signing, add these GitHub repo secrets (Settings → Secrets
   and variables → Actions): `APPLE_CERTIFICATE_P12_BASE64`,
   `APPLE_CERTIFICATE_PASSWORD`, `APPLE_PROVISIONING_PROFILE_BASE64`,
   `APPLE_TEAM_ID`, `APP_STORE_CONNECT_KEY_ID`,
   `APP_STORE_CONNECT_ISSUER_ID`, `APP_STORE_CONNECT_API_KEY_P8`.
   A signed workflow then imports the cert/profile into a temporary
   keychain, archives with manual signing, exports with
   `xcodebuild -exportArchive` (method `app-store-connect`), and
   uploads with `xcrun altool` / `notarytool` tooling or Fastlane.
   Ask before building that workflow — it is only worth it once the
   developer account exists.
5. TestFlight first: upload the signed archive, invite testers by
   email/link (internal testers skip review; external need a beta
   review). App Review notes: personal music library streaming from
   the owner's server — provide a **demo account** with music in it,
   explain background audio. Guideline 4.2 ("minimum functionality")
   is the usual risk for website wrappers; point at native media
   controls, background audio, splash, and the offline page.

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
| iPhone on your own phone (unsigned IPA + AltStore/SideStore, 7-day refresh) | Free, no Mac needed |
| App Store / TestFlight | $99/year Apple Developer |
