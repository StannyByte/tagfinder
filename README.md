<div align="center">
  <img src="assets/tag-finder.svg" width="96" alt="Tag Finder icon">
  <h1>Tag Finder — Tile App Alternative for Android</h1>
  <p><strong>Find and ring your existing Tile Bluetooth trackers — no Life360, no subscription.</strong></p>
  <p>An open-source, independent Tile app alternative for compatible trackers you already own.</p>
  <p><a href="https://github.com/StannyByte/tile-app-alternative/releases/latest"><strong>Download for Android</strong></a> · Android 13+ (64-bit), tested on Android 17</p>
</div>

<div align="center">
  <img src="assets/screenshots/trackers.png" width="140" alt="Tracker list with fictional Keys, Wallet and Luggage">
  <img src="assets/screenshots/grid.png" width="140" alt="Grid layout with fictional trackers">
  <img src="assets/screenshots/map.png" width="140" alt="Last-reported map with fictional demo points">
  <img src="assets/screenshots/detail.png" width="140" alt="Tracker details for a fictional Keys tracker">
</div>

<div align="center">
  <img src="assets/screenshots/manage.png" width="140" alt="Manage sheet for a tracker">
  <img src="assets/screenshots/ringtone.png" width="140" alt="Official Tile ringtone picker">
  <img src="assets/screenshots/history.png" width="140" alt="Location history page with fictional reports">
  <img src="assets/screenshots/settings.png" width="140" alt="Settings page">
</div>

## Get started

Tag Finder is a free, open-source alternative to the Tile app for trackers you already own. No Life360, ads or subscription.

1. [Download the latest signed APK](https://github.com/StannyByte/tile-app-alternative/releases/latest) and install it.
2. Sign in with your existing Tile account and select your previously activated trackers.
3. Allow **Nearby devices** and keep Bluetooth on.
4. Test **Ring** and **Stop** with a tracker detached and away from ears.

Nearby ringing works offline after setup. Life360-only sign-ins are not verified. Install future updates over your existing app to keep your trackers and photos.

## What you can do

- Ring and find your Tiles nearby using a Bluetooth signal guide.
- View the last-reported location and request location history.
- Personalise names, photos, layouts, themes and supported ringtones.
- Add home-screen widgets and optional alerts.

## Tag Finder and the original Tile app

| Feature | Original Tile | Tag Finder | Note |
|---|:---:|:---:|---|
| **Ring and stop a Tile** | ✅ | ✅ | Offline after setup. |
| **Find nearby** | ✅ | ✅ | Bluetooth signal guide; no exact distance or direction. |
| **Map and last location** | ✅ | ✅ | Last report from Tile’s network; refresh manually. |
| **Location history** | ✅ Premium: up to 30 days | 🟡 | 24h, 7-day or 30-day requests, subject to account access. |
| **Multiple phones** | ✅ | ✅ | Same Tile account. |
| **Add an existing Tile** | ✅ | ✅ | Previously activated trackers. |
| **Names, photos, order and layout** | ✅ | ✅ | Stored on your phone. |
| **Hide, restore or remove locally** | ✅ account-based | ✅ local | Local changes only; Tile account unchanged. |
| **Choose a ringtone** | ✅ | ✅ | Official free tones on compatible trackers. |
| **Volume and when Ring stops** | ✅ | ✅ | Three volume levels and timed stop on supported models. |
| **Device and battery details** | ✅ | ✅ where supplied | Model, hardware, firmware and battery, where available. |
| **Battery replacement reminder** | — | ✅ | Local reminder, not a measured battery reading. |
| **Low-battery alert** | ✅ | 🟡 | Fresh low reading only; no background monitoring. |
| **Notify when nearby** | — | ✅ | One nearby alert within 24h; Android may delay it. |
| **Nearby separation watch** | ✅ Premium | 🟡 | Manually started Bluetooth watch; Android may pause it. |
| **Find my phone** | ✅ | 🟡 experimental | Compatible older, preconfigured Tiles; screen-off support experimental. |
| **Notify on a new map report** | ✅ push/email | 🟡 | Manual map refresh only. |
| **Share with another person** | ✅ | 🟡 experimental | Invite/remove only; accepting shared Tiles not supported. |
| **Activate a brand-new Tile** | ✅ | ❌ | Requires the official app. |
| **Transfer, reset or update firmware** | ✅ | ❌ | Requires the official app. |
| **Lost-and-found QR** | ✅ Tile's registry | 🟡 local card | Local contact card/QR; no Tile registry or found alerts. |
| **Scan for unwanted trackers** | ✅ Scan and Secure | ❌ | Use official Tile or Android tools. |
| **Automatic location reporting** | ✅ | ❌ | No phone location uploads to Tile. |
| **iPhone / iOS** | ✅ | ❌ | Android only. |

**Key:** ✅ Supported · 🟡 Limited or experimental · ❌ Not available

## Privacy

Nearby controls work locally. Your Tile password goes directly to Tile over HTTPS and isn't stored. Map reports use Tile's service; OpenFreeMap receives the viewed map area and IP address. Update checks contact GitHub.

Saved sessions, tracker authorisations and activity/history are encrypted locally. No ads, analytics or phone-location uploads.

Tag Finder is independent and not affiliated with Tile or Life360. Map reports may be old or approximate; Bluetooth trackers are not live GPS devices. Only use trackers you own or have permission to use, and don't rely on them for safety-critical tracking.

## Help

- [Report a problem](https://github.com/StannyByte/tile-app-alternative/issues) — include app and Android versions, but no personal data.
- [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [MIT licence](LICENSE) · [Third-party notices](app/src/main/assets/THIRD_PARTY_LICENSES.txt) · [Provider terms](https://legal.corp.life360.com/hc/en-us/articles/16124856472471-Life360-Terms-of-Service)
