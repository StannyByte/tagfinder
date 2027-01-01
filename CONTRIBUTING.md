# Contributing

Tag Finder focuses on reliable local control of compatible, owned trackers. Preserve the application ID, vault format, owner authentication and Stop-only recovery. Use synthetic fixtures for tests; never change vendor service identity, evade access checks or initiate an unauthorised real-device or account action.

## Build

Install JDK 21, Python 3.14 and Android SDK Platform 37 / Build Tools 37.0.0. Set `JAVA_HOME` and `ANDROID_HOME`.

```sh
./gradlew --no-daemon --max-workers=2 :app:testDebugUnitTest :app:assembleDebugAndroidTest :app:assembleRelease :app:lintRelease
```

The instrumentation build generates disposable, non-executable APK fixtures for signature/archive tests. GitHub Actions also exercises the synthetic virtual Bluetooth harness and owner/account fixtures. Debug builds never enable production installer privileges. Do not publish unsigned CI artifacts as installable releases.

## Report a problem

Include the app version, Android and phone model, tracker model or firmware if known, exact steps and expected/observed behaviour. Distinguish simulated data, authenticated acknowledgement and an audible hardware result. Remove credentials, identifiers, private locations and personal images from logs. Report vulnerabilities via [SECURITY.md](SECURITY.md).

Original source is MIT-licensed. Bundled components retain their respective licences; service access is subject to provider terms.
