# SleepStream

SleepStream is an audio-only live stream player for Twitch, built for falling asleep. Set a sleep timer and the sound fades out. If the stream ends, it can switch to the next live channel you follow (prioritized channels first), wait, or stop. It reconnects automatically after network drops and can be set to only play through headphones.

## Install

1. Download `app-release.apk` from the latest [release](../../releases).
2. Open it on your phone and allow installing from unknown sources.

Requires Android 10 or later.

Turn off battery optimization for the app when it asks, otherwise Android may stop playback during the night.

## Build

Open the project in Android Studio, or run:

```
./gradlew assembleRelease
```

The APK ends up in `app/build/outputs/apk/release/`.

## Note

SleepStream is not affiliated with or endorsed by Twitch. It uses an unofficial API that may change or break without notice.

Logging in happens on the service's own login page. The session is stored encrypted on the device and is only sent to the service itself.

## Support

If SleepStream helps you sleep, you can buy me a coffee:

<a href="https://buymeacoffee.com/limeduke"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me A Coffee" height="50"></a>

## License

[GPL-3.0](LICENSE)
