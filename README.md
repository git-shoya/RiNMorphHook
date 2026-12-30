# RiN MorphIcon Hook

Scoped LSPosed module for `com.bbk.launcher2` (OriginOS 6) that unlocks MorphIcon checks without switching the entire launcher into China mode.

## Build
1. Unzip `RiNMorphHook.zip` and open the `RiNMorphHook` folder in Android Studio.
2. Let Gradle sync (uses Gradle 8.9 / AGP 8.7.3 / JDK 17).
3. Build the debug APK (`Build -> Build APK(s)`).

## Install & Test
1. Install `app-debug.apk` on your phone.
2. Open **LSPosed Manager -> Modules -> RiN MorphIcon Hook**, enable it, and make sure only **System Launcher (`com.bbk.launcher2`)** is selected.
3. Force-stop the launcher:
   ```bash
   su -c "am force-stop com.bbk.launcher2"
   ```
4. Long-press an app icon on the workspace (outside the bottom dock) and inspect **LSPosed Manager -> Logs** for `[RiN-MorphHook]`.
