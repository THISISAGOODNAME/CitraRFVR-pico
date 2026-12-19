# PICO Space Pro build

The `pico` Android build type uses CitraVR's existing Android game browser and
OpenXR game interface. Only the game activity is immersive. Its application ID
is `org.citra.citra_emu.pico`, separate from the Quest, debug and playtest builds.

From `src/android`, build with `gradlew.bat :app:assemblePico` on Windows
or `./gradlew :app:assemblePico` on Linux. Use JDK 17 or later, Android Platform
35, NDK `27.3.13750724`, CMake 3.25 or later, Python 3 and initialized Git
submodules. On Windows, make sure CMake finds a real Python interpreter and
not the Microsoft Store `python3.exe` alias. For an existing CMake build
directory, override the OpenXR generator with `-DPYTHON_EXECUTABLE=<path>`.
The debug-signed APK is `app/build/outputs/apk/pico/app-pico.apk`.

Install with `adb install -r app/build/outputs/apk/pico/app-pico.apk`.
Open **CitraVR (PICO)**, select separate user-data and game folders, and launch a
game from the browser. Confirm any Full Space or boundary prompt in the headset.
On PICO controllers, hold the right stick click and move the left stick for
D-pad input (the original Quest shortcut uses a thumbrest sensor).

The game ribbon is drawn directly to its OpenXR surface on PICO. Its Android
Presentation still owns the button input, settings list and popup windows.
The keyboard and error overlays still use the standard display path.

The initial port uses an opaque VR background and does not request Meta
performance counters or install upstream Quest updates. The PICO 4 port by
[Gilleece](https://github.com/Gilleece/CitraVR-Pico) is the reference for
controller paths and activity separation; Space Pro additionally uses the
`pico_ultra_controller_bd` profile.
