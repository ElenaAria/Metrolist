# Wear OS remote

`wearApp` is a Wear OS app that controls playback on the phone. Audio keeps playing on the phone, so Smart DJ, the equalizer and every other playback feature work as usual. The watch shows the current song, the queue and the library, and the bezel or crown changes the phone's media volume.

## How it connects

The two apps talk over the Wearable Data Layer (`play-services-wearable`) with the messages in `wearProtocol`. The Data Layer only connects apps that share an application ID and signing certificate, so `wearApp` uses `com.asteri.music` with the same `.debug` suffix as `androidApp`. A debug phone app cannot talk to a release watch app.

Debug APKs are signed with one permanent key, whose certificate starts with `80c690f6`. It is the `debug.keystore` in `%USERPROFILE%\.android` on the owner's computer. `asteri-android.yml` reads the same file from the `ASTERI_DEBUG_KEYSTORE` repository secret (Base64) and checks both APKs against the certificate, so local and GitHub builds update each other in place. Without the secret, the run warns and names its artifact `asteri-debug-apk-one-time-signature`, because those APKs do not pair with installed ones. Keep a copy of the key: with a new one, both apps have to be uninstalled and installed again.

The phone and the watch are updated separately, so an installed watch app has to keep working with newer phone apps. In `wearProtocol`, only add fields and enum values, give new fields a default, and never change an existing path, name or default (defaults are not sent). Unknown fields are ignored and unknown enum values fall back to the field's default.

The phone declares the `asteri_phone` capability in `androidApp/src/main/res/values/wear.xml`, and the watch finds it through `CapabilityClient`. The capability can be missing for a while after the phone app was updated, so the watch then asks any connected phone. When a phone is connected but three requests stay unanswered, the watch says that Asteri does not answer, which usually means the signatures differ. While the watch app is on screen, it sends `/asteri/hello` every 25 seconds. `WatchListenerService` passes each message to `WatchBridge`, which pushes the current state and queue to every watch that sent a heartbeat in the last 75 seconds, then disconnects when none remain.

`WatchBridge` connects a `MediaBrowser` to `MusicService` from inside the app process, like the Android Auto templates in `car/CarScreens.kt`. The watch therefore browses the same library tree as Android Auto (`AutomotiveMediaLibrary`). Commands also take the same path as other media controllers, including the custom like, shuffle and repeat commands that respect Listen Together's guest lock.

| Path | Direction | Payload |
| --- | --- | --- |
| `/asteri/hello`, `/asteri/bye` | watch → phone | empty |
| `/asteri/state` | phone → watch | `WearNowPlaying` |
| `/asteri/command` | watch → phone | `WearCommand` |
| `/asteri/queue/get`, `/asteri/queue` | both | empty, then `WearQueue` (100 songs around the current one), only while the queue screen is open |
| `/asteri/browse/get`, `/asteri/browse` | both | `WearBrowseRequest`, then `WearBrowsePage` (40 items per page) |
| `/asteri/art/get`, `/asteri/art` | both | `WearArtRequest`, then a 200 px JPEG prefixed by its key |
| `/asteri/wake` | phone → watch | empty, when playback starts and no remote is open |

The watch advances the progress ring from the last position it received, and the phone sends a new state on every player event. This keeps the Bluetooth link idle while a song plays.

Buttons update the watch screen before the phone answers. Each command carries a sequence number that the phone echoes as `ackSeq`, and the watch holds back for up to two seconds any snapshot taken before its latest command, so a late reply cannot undo the button press. Bezel turns are batched into one volume command every 120 ms.

Artwork is the largest traffic. The watch requests at most two images at a time, newest first, and drops requests for rows that scrolled away. The phone caches encoded images and loads at most two at once, so state messages are not stuck behind images. Messages are decoded on a background thread on the watch.

The watch's debug build is not debuggable and is shrunk with R8, because a debuggable Compose app stutters on watch hardware. It keeps the `.debug` suffix and debug key, so it still pairs with the phone's debug build.

## Smart DJ

The Smart DJ screen on the watch turns Smart DJ on and off (mixing the queue that plays, like the player menu), starts the next mix, switches beatmatching and picks the next transition style. `WearNowPlaying.smartDj` carries the session from `SmartDj.state`, `SmartDj.live` and `SmartDj.nextStyle`. The phone pushes it when anything but the countdown changes; the watch counts the time to the next mix down itself.

## Staying open, closing and opening

The remote's settings screen holds four switches, kept in `WatchSettings`:

- **Always-on display** registers an `AmbientLifecycleObserver`, so the remote dims on the always-on display instead of returning to the watch face. The ambient screen is black with grey title and artist and no artwork or progress ring. The phone keeps sending updates while it shows, since the activity stays started.
- **Close when stopped** finishes the remote five minutes after playback stops.
- **Open when playing**: when playback starts on the phone and no remote is subscribed, `WatchBridge.onPlaybackStarted` sends `/asteri/wake` to nodes with the `asteri_watch` capability, at most every 20 seconds. `WakeListenerService` then opens the remote through a full-screen notification, the only way Wear OS lets an app start an activity from the background. Without the full-screen permission, the notification opens the remote on a tap.
- **Close off the wrist** finishes the remote when the low-latency off-body sensor reports the watch was taken off, and stops it from opening by itself while the watch is off. Opened by hand while the watch is off, it stays open. Watches without the sensor always count as worn.

When the remote leaves the screen while the phone plays, `PlaybackChip` posts an ongoing notification with an `OngoingActivity`, which puts an Asteri icon on the watch face and the remote at the front of recent apps. Opening the remote removes it, and it times out after two hours. Notifications need the permission the remote asks for on first launch.

## Strings

The watch app does not depend on `shared`, which would add the whole multiplatform module to a watch APK. Its strings are in `wearApp/src/main/res/values*/strings.xml` and are not synced through Weblate.

## Installing

Wear OS has no sideloading UI. Enable developer options on the watch (tap **Software version** seven times), turn on **ADB debugging** and **Wireless debugging**, pair from a computer with `adb pair`, then run `adb install wearApp-debug.apk`.
