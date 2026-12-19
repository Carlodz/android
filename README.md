# SPEEDING for Android

Video / audio downloader for the phone (yt-dlp + FFmpeg inside the app, same quality and format choices as SPEEDING for Windows)
+ **Send to PC**: paste a link, press *Send to PC*, SPEEDING on Windows downloads it and you watch the progress on the phone.

## Build the APK (no Android Studio needed)
1. Create a free GitHub repository and upload everything in this folder (keep the `.github` folder).
2. Open the repository > **Actions** > **Build APK** > **Run workflow**.
3. After ~5-8 minutes download the artifact **SPEEDING-Android-apk**, unzip it, copy `app-debug.apk` to the phone and install it
   (allow "install unknown apps" when Android asks).

Or with Android Studio: open this folder, wait for Gradle, press Run (JDK 17).

## Link with Windows
1. Deploy the new website files first (the zip with `relay.js`), then install SPEEDING for Windows 2.3.0.
2. Windows: **Phone** page shows a QR code.
3. Android: **PC** tab > **Scan QR code**.
4. Paste a link on the first tab: **Download on phone** or **Send to PC**.

You can also share a link from YouTube/browser to SPEEDING (Share > SPEEDING) and it lands in the link box.

## Notes
- Finished files go to `Downloads/Speeding`.
- yt-dlp updates itself (twice a day at most) or with Settings > Update the video engine, because sites change often.
- Not on Android: torrents / magnet (send them to the PC) and auto-extract of archives.
- The PC link goes through your website; the QR contains a secret key. "Unlink all phones" in Windows makes a new one.
