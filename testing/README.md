# Testing on emulators

How to get the two test phones from [decision 20](../docs/decisions.md#20-the-rules-for-every-app). You still need a real phone before a release.

## Weak phone

Make an Android 8 (API 26, x86_64) emulator and start it like this. The `-qemu` part must be last.

```sh
emulator -avd <name> -cores 2 -skin 720x1280 -no-snapshot -qemu -append "mem=1024M"
```

`-memory 1024` is not enough, because the emulator raises it to 1.5 GB. Check it with `adb shell cat /proc/meminfo`. `MemTotal` must be about 1,016,000 kB.

The keyboard of this emulator asks for your contacts at some point, and its window then covers the app. Give it the permission before you run the tests:

```sh
adb shell pm grant com.android.inputmethod.latin android.permission.READ_CONTACTS
```

## TalkBack

The emulators do not have TalkBack, and they have no good voice for it. So we build it from the source of Google. `talkback.patch` makes it run on an x86_64 emulator and on Android 8. It also writes each spoken sentence to the log, so a script can read it.

```sh
git clone https://github.com/google/talkback && cd talkback
git checkout 229212fdf5842191d0a93fc95d9ca1423b346866
git apply <teaspoon>/testing/talkback.patch
echo "sdk.dir=$ANDROID_HOME" > local.properties
gradle assemblePhoneDebug   # Gradle 8.13, JDK 17, NDK 27.1.12297006
adb install -g build/outputs/apk/phone/debug/*.apk
```

Then install [eSpeak NG](https://f-droid.org/packages/com.reecedunn.espeak/) as the voice, open it once, and choose it:

```sh
adb shell settings put secure tts_default_synth com.reecedunn.espeak
```

Now `talkback.py` can use an app the way a blind person does:

```sh
testing/talkback.py 5554 on start:com.teaspoonapps.pdftools next next "until:Choose files" tap
testing/talkback.py 5554 off
```

- If TalkBack is silent, restart the emulator.
- If TalkBack does not read on by itself, the voice may be stuck. Stop eSpeak with `adb shell am force-stop com.reecedunn.espeak` and open it again.
- The first time, TalkBack opens its own lesson. Press Back.
- `adb shell input swipe` does not work here, because its touches do not go through TalkBack. The script sends touches through the emulator.
- Turn TalkBack off before you run the device tests.

## Memory pages of 16 KB

New phones can have memory pages of 16 KB, and Google Play refuses an app that does not fit them. `testing/check-bundle.py` checks a bundle or an APK. To run an app on such a phone, use the emulator image `system-images;android-36;google_apis_ps16k;x86_64`. There, `adb shell getconf PAGE_SIZE` must say 16384.
