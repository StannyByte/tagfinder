<div align="center">
  <img src="assets/tag-finder.svg" width="96" alt="Tag Finder icon">
  <h1>Tag Finder — Tile App Alternative for Android</h1>
  <p><strong>Find and ring your existing Tile Bluetooth trackers — no Life360, no subscription.</strong></p>
  <p>An open-source, independent Tile app alternative for compatible trackers you already own.</p>
  <p><a href="https://github.com/StannyByte/tile-app-alternative/releases/latest"><strong>Download for Android</strong></a> · Android 13+ (64-bit), tested on Android 17</p>
</div>

<div align="center">
  <img src="assets/screenshots/trackers.png" width="190" alt="Tracker list with fictional Keys, Wallet and Luggage">
  <img src="assets/screenshots/grid.png" width="190" alt="Grid layout with fictional trackers">
  <img src="assets/screenshots/map.png" width="190" alt="Last-reported map with fictional demo points">
  <img src="assets/screenshots/detail.png" width="190" alt="Tracker details for a fictional Keys tracker">
</div>

<div align="center">
  <img src="assets/screenshots/manage.png" width="190" alt="Manage sheet for a tracker">
  <img src="assets/screenshots/ringtone.png" width="190" alt="Official Tile ringtone picker">
  <img src="assets/screenshots/history.png" width="190" alt="Location history page with fictional reports">
  <img src="assets/screenshots/settings.png" width="190" alt="Settings page">
</div>

<p align="center"><sub>Actual Android 17 screenshots of Tag Finder 0.5.5. The trackers, photos, acknowledgements and map reports are synthetic demo data for Keys, Wallet and Luggage in a public map area. Not live GPS and no real account or personal data is shown.</sub></p>

## A Tile app alternative for Android

Tag Finder is an open-source alternative to the official Tile app for Android. If you already own Tile Bluetooth trackers and do not want to move everything into Life360, sign in with your existing Tile account, select your trackers and keep using them from a small, local-first app. It is not a modified Tile APK, and it is not affiliated with or endorsed by Tile or Life360.

Use it as a Tile app replacement on Android to ring a Tile without Life360, check whether a tracker was seen nearby, view its last-reported location and request location history where your account supports it. Nearby ringing works offline after setup, and there is no Tag Finder subscription.

## Features

- **Find it nearby.** Tap **Ring** or **Stop**, even offline after setup. **Find nearby** shows a Bluetooth signal guide and whether you are getting warmer or colder. It does not show exact metres or direction.
- **Make it yours.** Use a comfortable list, compact list or grid. Rename trackers, add photos, reorder them, and choose light, dark or system appearance.
- **Tile Tones.** Pick one of Tile's official free ringtones and install it on a compatible tracker, with volume and automatic stop settings where supported.
- **See where it was last reported.** Enable optional Map to see last-reported positions on an OpenFreeMap basemap, with approximate accuracy when available. Tap **Update locations** to check for a newer report.
- **History and activity.** Tap a tracker for its latest location, acknowledged Ring/Stop, recent activity and optional 24-hour, 7-day or 30-day location history requests.
- **Alerts.** Enable optional alerts for a fresh nearby sighting, a nearby separation watch, a newer map report after a manual update, or a low battery reading. They are local and best-effort, not background monitoring.
- **Home-screen widgets.** Add a Tag Finder widget for a favourite tracker.
- **Local If found card and sharing.** Create a local contact card with a QR code, and use the experimental owner-side controls to invite or remove people from your Tile account.
- **Signed updates.** Release builds can check the public signed release channel and offer an update you approve in Android.

## Tag Finder and the original Tile app

| Feature | Original Tile | Tag Finder | Plain-English note |
|---|:---:|:---:|---|
| **Ring and stop a Tile** | ✅ | ✅ | Works nearby without internet after setup. |
| **Find nearby** | ✅ | ✅ | Shows a signal guide and whether you're getting warmer or colder. It does not show exact metres or direction. |
| **Map and last location** | ✅ | ✅ | Shows the last place Tile's network reported it. Tap **Update locations** to check for a newer report. |
| **Location history** | ✅ Premium: up to 30 days | 🟡 | You can request 24 hours, 7 days or 30 days; you get whatever Tile makes available for your account. |
| **Multiple phones** | ✅ | ✅ | Use the same account on more than one phone. |
| **Add an existing Tile** | ✅ | ✅ | Sign in to your Tile account and choose an already-activated Tile. |
| **Names, photos, order and layout** | ✅ | ✅ | Stored on your phone. |
| **Hide, restore or remove locally** | ✅ account-based | ✅ local | Tag Finder can hide, restore, replace or remove its own copy. This does not change your Tile account. |
| **Choose a ringtone** | ✅ | ✅ | Pick from Tile's official free tones and install it on a compatible Tile. |
| **Volume and when Ring stops** | ✅ | ✅ | Low, medium or high volume, with timed stop where the Tile supports it. |
| **Device and battery details** | ✅ | ✅ where supplied | Shows model, hardware, firmware and battery details when Tile provides them. |
| **Battery replacement reminder** | — | ✅ | A private note on your phone. It does not change the Tile's battery reading. |
| **Low-battery alert** | ✅ | 🟡 | Alerts when the app receives a fresh low reading. It does not monitor in the background. |
| **Notify when nearby** | — | ✅ | One alert after your phone sees the Tile nearby within 24 hours. Phone settings can delay it. |
| **Nearby separation watch** | ✅ Premium | 🟡 | A local Bluetooth watch you start yourself. It is not GPS and Android may pause it. |
| **Find my phone** | ✅ | 🟡 experimental | Works with a compatible older Tile already configured to ring your phone in the official app. Best-effort screen-off support; not fully tested. |
| **Notify on a new map report** | ✅ push/email | 🟡 | Only alerts when you manually refresh the Map and Tile has a newer report. No instant push. |
| **Share with another person** | ✅ | 🟡 experimental | You can invite or remove someone from your Tile account. Accepting or using a shared Tile inside Tag Finder is not available yet. |
| **Activate a brand-new Tile** | ✅ | ❌ | Still needs the official Tile/Life360 app. |
| **Transfer, reset or update firmware** | ✅ | ❌ | Still needs the official app. Tag Finder does not flash or update firmware. |
| **Lost-and-found QR** | ✅ Tile's registry | 🟡 local card | You can create your own contact note and QR. It does not use Tile's registry or send you found alerts. |
| **Scan for unwanted trackers** | ✅ Scan and Secure | ❌ | Use the official Tile or Android tools. |
| **Automatic location reporting** | ✅ | ❌ | Tag Finder does not send your phone's location to Tile. |
| **iPhone / iOS** | ✅ | ❌ | Android only. |

**Key:** ✅ available · 🟡 limited or experimental · ❌ not available

## Get started

1. [Download the latest signed APK](https://github.com/StannyByte/tile-app-alternative/releases/latest) and open it on Android. Approve the Android installation prompt.
2. Sign in with your Tile email and password and select the trackers you want to add. Setup uses an unofficial Tile account connection over HTTPS; your password is sent directly to Tile and is not stored by Tag Finder.
3. Allow **Nearby devices** for Bluetooth controls. Only previously activated compatible trackers and supported owner accounts can be added. Life360-only sign-ins are not verified.
4. Test **Ring** and **Stop** with each tracker detached and away from people, animals and ears.

Keep Bluetooth on. Nearby controls work offline after setup. Install updates over your existing app to keep your trackers and photos. Use **About & privacy → App updates** to check for a newer signed release, or wait for the quiet launch check.

### Using Map and history

Open **Map** and tap **Update locations**, signing in if asked. New reports and the optional basemap require internet. Choose **Keep me signed in** if you want the session to last until Tile requires it again. In a tracker's details, choose **24h**, **7d** or **30d** and load location history if it is available for your account. Tag Finder does not provide or bypass any vendor entitlement.

A Tile is a Bluetooth tracker, not a live GPS tracker. A map report can be old, approximate or missing. It is not a guarantee of where your item is now.

## Frequently asked questions

### Is there a Tile app alternative for Android?

Yes. Tag Finder is an independent, open-source Android app for existing Tile trackers. It connects to Tile's owner service using your existing Tile account and provides local Bluetooth Ring/Stop, Find nearby, map reports, location history requests, alerts, widgets and official Tile Tones on compatible trackers.

### Can I use my Tile trackers without Life360?

You can keep using compatible Tile trackers with Tag Finder without installing or signing in to Life360. Tag Finder uses the Tile account you already use for your trackers. Life360-only sign-ins are not currently verified.

### Did the Tile app get discontinued on Android?

The official Tile app has been moving into Life360. Tag Finder is not a copy of the old app and does not replace Tile's servers; it is an independent replacement for people who want to keep using existing Tile trackers without switching to the Life360 app.

### Is there a Tile app replacement APK?

Yes. Tag Finder publishes signed Android APKs on the [Releases page](https://github.com/StannyByte/tile-app-alternative/releases/latest). These are original Tag Finder builds, not patched or redistributed Tile APKs. Install the latest signed release over an older Tag Finder version to keep your trackers and photos.

### How do I ring a Tile without Life360?

Install Tag Finder, sign in with your existing Tile account, select the trackers you own and allow Nearby devices. Tap **Ring** on the tracker card or in its details, and **Stop** when you find it. After setup, Ring and Stop work nearby without an internet connection.

### Is Tag Finder free, and does it have a subscription?

Tag Finder has no subscription, ads or analytics. Some optional features depend on what Tile's service makes available for your account and tracker; Tag Finder does not sell or bypass vendor plans.

### Which Tile trackers and features are supported?

Previously activated, compatible Tile trackers on a supported owner account are supported. Brand-new activation, transfer, factory reset, firmware updates and iOS are not available in Tag Finder. Location history depends on what Tile returns for your account. See the comparison table above for the full list.

### Is Tag Finder open source?

Yes. The source is available under the [MIT licence](LICENSE). Bundled third-party components keep their own licences; see [Third-party notices](app/src/main/assets/THIRD_PARTY_LICENSES.txt).

## Privacy

Nearby controls work locally. Unofficial Tile sign-in sends your password directly to Tile over HTTPS and does not store it. Optional map reports contact Tile. When the map basemap is enabled, OpenFreeMap receives the viewed area and your internet address, not your tracker names, photos or Tile account. Quiet launch update checks and manual update checks contact GitHub; downloading and installing an update requires your approval. No ads, analytics or phone-location uploads.

Remembered sign-in, tracker authorisations and bounded activity/history are encrypted locally. You can clear tracker history or disable Map and erase its cached reports at any time without affecting Nearby controls. Contact notes and photos stay on your phone unless you explicitly share a card or export a diagnostic log.

Tag Finder is independent and not affiliated with or endorsed by Tile or Life360. Compatible accounts, models and features vary, and unofficial service access may change. Use only trackers you own or are authorised to use; not for safety-critical tracking.

## Help and development

- [Report a problem](https://github.com/StannyByte/tile-app-alternative/issues) — include app and Android versions, but no passwords, private locations, tracker IDs or personal screenshots.
- [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Third-party notices](app/src/main/assets/THIRD_PARTY_LICENSES.txt)
- [MIT licence](LICENSE) · [Provider terms](https://legal.corp.life360.com/hc/en-us/articles/16124856472471-Life360-Terms-of-Service)
