# Wear OS remote

`wearApp` is a Wear OS app that controls playback on the phone. Audio keeps playing on the phone, so Smart DJ, the equalizer and every other playback feature work as usual. The watch shows the current song, the queue and the library, and the bezel or crown changes the phone's media volume.

## How it connects

The two apps talk over the Wearable Data Layer (`play-services-wearable`) with the messages in `wearProtocol`. The Data Layer only connects apps that share an application ID and signing certificate, so `wearApp` uses `com.asteri.music` with the same `.debug` suffix as `androidApp`. Build both APKs on the same machine, or sign both with the same release keystore. A debug phone app cannot talk to a release watch app.

The phone declares the `asteri_phone` capability in `androidApp/src/main/res/values/wear.xml`, and the watch finds it through `CapabilityClient`. While the watch app is on screen, it sends `/asteri/hello` every 25 seconds. `WatchListenerService` passes each message to `WatchBridge`, which pushes the current state and queue to every watch that sent a heartbeat in the last 75 seconds, then disconnects when none remain.

`WatchBridge` connects a `MediaBrowser` to `MusicService` from inside the app process, like the Android Auto templates in `car/CarScreens.kt`. The watch therefore browses the same library tree as Android Auto (`AutomotiveMediaLibrary`). Commands also take the same path as other media controllers, including the custom like, shuffle and repeat commands that respect Listen Together's guest lock.

| Path | Direction | Payload |
| --- | --- | --- |
| `/asteri/hello`, `/asteri/bye` | watch → phone | empty |
| `/asteri/state` | phone → watch | `WearNowPlaying` |
| `/asteri/command` | watch → phone | `WearCommand` |
| `/asteri/queue/get`, `/asteri/queue` | both | empty, then `WearQueue` (100 songs around the current one) |
| `/asteri/browse/get`, `/asteri/browse` | both | `WearBrowseRequest`, then `WearBrowsePage` (40 items per page) |
| `/asteri/art/get`, `/asteri/art` | both | `WearArtRequest`, then a 200 px JPEG prefixed by its key |

The watch advances the progress ring from the last position it received, and the phone sends a new state on every player event. This keeps the Bluetooth link idle while a song plays.

## Strings

The watch app does not depend on `shared`, which would add the whole multiplatform module to a watch APK. Its strings are in `wearApp/src/main/res/values*/strings.xml` and are not synced through Weblate.

## Installing

Wear OS has no sideloading UI. Enable developer options on the watch (tap **Software version** seven times), turn on **ADB debugging** and **Wireless debugging**, pair from a computer with `adb pair`, then run `adb install wearApp-debug.apk`.
