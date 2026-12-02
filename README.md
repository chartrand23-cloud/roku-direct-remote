# Roku Direct Remote — build the APK on GitHub

Experimental Android app for the Philips 55" Roku TV (55PUL6673/F6).
It tries Wi-Fi Direct to find the TV, then sends Roku ECP commands on
port 8060. It also has a manual-IP fallback (default 10.213.212.221,
the TV's address on the Galaxy S25 FE hotspot).

> **Warning: this is experimental and probably will not work.**
> Roku does not officially support Wi-Fi Direct phone remote control.
> The TV's DIRECT-Roku presence is for its own physical remote and
> Miracast, not for a phone app. Build it to test it, not because
> success is expected. The manual-IP mode works when phone and TV
> share a hotspot / Wi-Fi network — that proves the buttons work.

## What you need

- A free GitHub account (github.com)
- Your Galaxy S25 FE, to install the finished .apk

No computer, no Android Studio needed — GitHub builds the app for you.

## Steps

1. On github.com, click **+ > New repository**.
   Name it `roku-direct-remote`, leave it Public, tick
   **Add a README file**, then **Create repository**.
2. On the new repo page, click **Add file > Upload files**.
   Upload **everything in this folder** — all files and folders,
   including the hidden `.github` folder (your file picker may hide
   it; if it does, upload `.github/workflows/build-apk.yml` by
   using **Add file > Create new file** and pasting its contents,
   or upload the zip and unzip it in the repo).
   Then click **Commit changes**.
3. Click the **Actions** tab. You should see a run called
   **Build APK** starting. Wait for it to finish — a few minutes.
   If it fails, click the failed run and read the red error at the
   bottom; the usual fix is to re-run it once.
4. When the run is green, click it, scroll to **Artifacts**, and
   download **roku-direct-remote-apk**. Unzip it on your phone —
   inside is `app-debug.apk`.
5. On your S25 FE, open the .apk file. Allow **Install unknown apps**
   for the app opening it (Files / Chrome) if asked, then Install.
6. Open **Roku Direct Remote**, grant the nearby-devices permission,
   tap **1. Discover Wi-Fi Direct peers**, tap the TV in the list,
   then try **Vol +**.
   If Direct fails, test the fallback: join the same hotspot as the
   TV, leave the IP as the TV's current address, tap **2. Probe**,
   then **Vol +**.

## If GitHub says the upload is too big / files are missing

Make sure the `.github/workflows/build-apk.yml` file is in the repo —
without it, no build runs. The whole project is small (no SDK or
build folders included).

## Sources

- Roku ECP: https://developer.roku.com/dev/docs/external-control-api
- Android Wi-Fi Direct: https://developer.android.com/develop/connectivity/wifi/wifi-direct
