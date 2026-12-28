# Media Status

A tiny Android TV / Google TV app that reports what is playing on the device (app, playback state, title) over a local HTTP endpoint, so Home Assistant can read it as a REST sensor.

It was built for the Chromecast with Google TV (Android 14), where the usual options fall short:

- The Android TV Remote integration reports the active app, but not play/pause state.
- Google Cast goes offline in standby.
- ADB is unreliable on recent Google TV versions (wireless debugging uses randomized ports).
- The Home Assistant Companion App gets throttled in the background and only exposes a "music active" sensor.

Media Status uses Android's `MediaSessionManager` through a notification listener. Notification listeners are managed by the system and are not killed by battery optimization like regular background apps.

## Features

- Reports `playing`, `paused`, `buffering`, `stopped` or `idle`
- Reports the app (package name and display name), title and artist when the app provides them
- Reachable by name (`mediastatus.local`) through mDNS, so no fixed IP address is needed
- Checks for updates and installs them from within the app, only when you ask for it
- No cloud, no accounts, no configuration inside the app (it only goes online, to GitHub, when you check for or install an update)
- No third-party dependencies

## How it works

The app registers a notification listener service. While it is enabled, it watches all active media sessions on the device and serves the current state as JSON on port `8099`. If several sessions exist, a playing session wins, then paused or buffering, then the first one.

```
GET http://mediastatus.local:8099/
```

```json
{
  "state": "playing",
  "app": "com.netflix.ninja",
  "app_name": "Netflix",
  "title": "Some title",
  "artist": "null"
}
```

The TV's IP address works too: `http://<tv-ip>:8099/`. If another device on the network already uses the name, the app takes `mediastatus-2.local`, then `mediastatus-3.local` and so on. The main screen shows the name in use.

When nothing is active, the response is `{"state":"idle"}`. Fields that an app does not provide may be missing or the string `"null"`.

## Download

Download the latest `mediastatus.apk` from the [Releases](../../releases) page of this repository.

## Build it yourself

The project builds without a local Android SDK by using GitHub Actions.

1. Fork this repository.
2. Open the **Actions** tab of your fork and enable workflows if GitHub asks.
3. Select **Build APK** and click **Run workflow**.
4. When the run finishes, download the **mediastatus-apk** artifact (requires being logged in to GitHub). It contains `mediastatus.apk`.

A normal build only produces the artifact above; it does not create a release. A release (with `mediastatus.apk` attached) is made in two cases:

- **Bump `versionName`** in `app/build.gradle` (and `versionCode`) and push or merge that to `main`. The workflow then creates release `v<versionName>`, for example `v1.2`.
- **Push a tag** starting with `v`, for example `git tag v1.2` and then `git push origin v1.2`, or create a release with a new `v…` tag on GitHub's Releases page.

To build locally instead, use Gradle 8.7 with JDK 17 and the Android SDK (API 34), then run `gradle assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Signing key

Android only installs an update that is signed with the same key as the installed app. The workflow takes that key from two repository secrets and refuses to make a release without them. Create the key once, on a computer with OpenSSL (on Windows, use Git Bash):

```
openssl req -x509 -newkey rsa:3072 -nodes -days 10000 -subj "/CN=Media Status" -keyout key.pem -out cert.pem
openssl pkcs12 -export -name mediastatus -inkey key.pem -in cert.pem -out mediastatus.p12
openssl base64 -A -in mediastatus.p12 -out mediastatus.txt
```

The second command asks for a password that you choose. Then add these under **Settings → Secrets and variables → Actions** in your repository:

- `KEYSTORE_BASE64`: the contents of `mediastatus.txt`
- `KEYSTORE_PASSWORD`: the password

Keep `mediastatus.p12` and the password somewhere safe and never commit them. Without them you can't make updates for apps that are already installed. If you use a fork, also change the repository name in `Updater.java`, so the app looks for updates in your fork.

## Install

1. Sideload `mediastatus.apk` on the TV (for example with the Downloader app or `adb install`).
2. If installation is blocked, allow **Install unknown apps** for the app you used to open the APK. If Play Protect blocks it, choose **More details → Install anyway**, or disable Play Protect in Play Store > Profile icon > Play Protect settings
3. Open **Media Status**.

## Grant notification access

The app needs notification access to read media sessions.

1. In the app, select **Open app settings**. This opens **Settings → Apps** on the TV.
2. Go to **Special app access → Notification access** and enable **Media Status**.
3. Some Google TV builds do not have this settings screen. In that case, run this once from a computer with ADB access:

```
adb shell cmd notification allow_listener nl.xornop.mediastatus/nl.xornop.mediastatus.MediaListener
```

The main screen shows whether notification access is on, the current media status and both URLs: one with the IP address and one with the mDNS name. It updates live. Open one of the URLs in a browser to verify it works.

## Updates

Select **Check for updates** in the app. If GitHub has a newer release, the button changes to **Install update**; select it again to download and install it. The app never checks on its own. Android asks you to confirm, and the first time also to allow Media Status to install apps.

Version 1.4.1 and older can't update themselves and were signed with other keys. Uninstall those once and install the new version by hand.

## Home Assistant

Add to `configuration.yaml`:

```yaml
rest:
  - resource: http://mediastatus.local:8099
    scan_interval: 3
    sensor:
      - name: Chromecast media
        value_template: "{{ value_json.state }}"
        json_attributes:
          - app
          - app_name
          - title
          - artist
```

If Home Assistant cannot resolve the `.local` name, give the TV a fixed IP address (DHCP reservation) and use that instead. Do the same if you run the app on several TVs, because which TV gets which name can change after a restart.

A first-time `rest:` entry requires a full Home Assistant restart. Reloading YAML is not enough.

This creates `sensor.chromecast_media`. The state is the playback state, and the app is available in the `app` and `app_name` attributes.

Example condition:

```yaml
condition: state
entity_id: sensor.chromecast_media
attribute: app
state:
  - com.netflix.ninja
  - com.google.android.youtube.tv
```

Combine this with the Android TV Remote integration for power and button control.

## Limitations

- When the TV is in deep sleep, the endpoint is unreachable and the REST sensor becomes `unavailable`. Handle this in a template if you need a clean `off` state.
- Some apps leave a stale session in `paused` after you close them.
- Only apps that publish a media session are reported. Apps that do not use Android's media session API will not show up.
- The endpoint has no authentication and no encryption. Only expose it on a trusted local network.
- This project is untested on devices other than the Chromecast with Google TV.

## Troubleshooting

- **Browser cannot reach the URL:** check that notification access is enabled (the main screen shows this), that the TV is awake, and that you use one of the URLs on the main screen.
- **The IP address works but `mediastatus.local` does not:** mDNS only works within one network segment. A separate VLAN, a guest network or a router that blocks multicast stops it, and so does Home Assistant in Docker without host networking. Use the IP address in that case.
- **Sensor missing in Home Assistant:** run *Developer tools → YAML → Check configuration*, restart Home Assistant and check the logs for `rest` errors.
- **State always `idle`:** the app you are using may not publish a media session. Try another app, such as YouTube or Netflix.

