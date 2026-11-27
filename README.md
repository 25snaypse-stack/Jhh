# ZeroLag Audio (Offline Android-to-Android Ultra-Low Latency Audio)

Stream internal audio (YouTube, VLC, Browser, Games) from an Android Tablet to another Android Phone over a local offline 5 GHz Hotspot or Wi-Fi network with ~15-30ms latency, zero compression overhead, zero ads, and zero time limit.

## How to Build the APK (No PC Needed — GitHub Actions)
1. Create a new repository on GitHub.
2. Upload all files from this ZIP (keeping folder structure, including `.github/workflows/build-apk.yml`).
3. Go to the **Actions** tab -> click **Build ZeroLagAudio APK**.
4. Wait ~2 minutes -> download **ZeroLagAudio-APK** from Artifacts -> unzip and install `app-debug.apk` on both your Tablet and Phone.

## How to Use (100% Offline)
1. Turn ON **5 GHz Mobile Hotspot** on your Phone (Mobile Data can stay OFF).
2. Connect your Tablet to that Hotspot.
3. Plug wired earphones into your Phone -> open **ZeroLag Audio** -> tap **START RECEIVER (PHONE)**.
4. Open **ZeroLag Audio** on your Tablet -> wait 1 second for auto-IP (or type the IP shown on Phone) -> tap **START SENDER (TABLET)** and allow capture.
5. Play any video on your Tablet and tune the Latency Buffer slider (10ms–60ms) on your Phone.
