Teen Gotiyan - Android project
Game developer: Basharat Ahmad Hassan

Build the APK:
1. Install Android Studio (free) and open this folder (File > Open > TeenGotiyanAndroid).
2. Let Gradle sync finish (it downloads the Android tools once).
3. Build > Build Bundle(s) / APK(s) > Build APK(s).
4. The APK is at app/build/outputs/apk/debug/app-debug.apk - copy it to your phone and install.

Works in the APK: vs Computer (Easy/Medium/Hard), 2 Players, sounds, score.
Online mode, the online players list, invites and Talk need Claude's servers,
so they only work in the version published inside Claude.
To update the game, replace app/src/main/assets/index.html and build again.

Build on GitHub (no Android Studio needed):
1. Create a new repository on github.com and upload all files of this folder
   (including the hidden .github folder).
2. Open the Actions tab: "Build APK" runs by itself after each upload
   (or press "Run workflow").
3. When it shows a green tick, open the run and download "TeenGotiyan-apk"
   under Artifacts. Unzip it to get app-debug.apk.
