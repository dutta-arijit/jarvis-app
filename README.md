# J.A.R.V.I.S. Native Android App (Standalone APK)

A 100% free, standalone native Android AI assistant with:
- Pure-black 60fps 3D fiery plasma orb UI (zero visible clutter)
- Background **"Hello Jarvis"** / **"Hey Jarvis"** always-on standby service
- Instant **"Standby"** voice command (minimizes app and releases foreground mic)
- Smart mic protection (auto-pauses background listener during WhatsApp voice notes & phone calls)
- Native Android app launcher, direct contact calling, flashlight, volume, alarms, Kolkata weather, and notification read/clear
- Gemini (`gemini-3.5-flash-lite`) English J.A.R.V.I.S. persona

## Build `Jarvis.apk` for Free from Your Phone (No PC Needed)
1. Extract `JarvisAndroid.zip` on your phone (or upload its contents to a new **Private** GitHub repository).
2. Make sure `.github/workflows/build.yml` is included in the repository.
3. Open the **Actions** tab on GitHub -> click **Build Jarvis APK** -> wait ~2 minutes.
4. Download the **Jarvis-APK** artifact, unzip it, and install `app-debug.apk`.

## First-Time Setup Inside the App
1. Open **J.A.R.V.I.S.** and grant Microphone, Contacts, Phone, and Notification permissions.
2. Long-press the glowing orb for **1.2 seconds** to open the hidden Control Panel:
   - Paste your **Gemini API Key** and tap **Save**.
   - Tap **1. Allow Display Over Other Apps** (lets "Hello Jarvis" pop open from any screen).
   - Tap **2. Allow Notification Access** (lets JARVIS read & clear notifications).
   - Tap **3. Allow Unrestricted Battery** (keeps standby listening alive).
