# OpenCadCloud Android 1.1.0

Android DWG viewer and markup client. The production reader uses patched GNU LibreDWG 0.14. Drawing rendering requires Vulkan 1.1 or later, including graphics, compute and presentation on one queue family. The managed markup writer uses ACadSharp and CSUtilities.

## Build

Use JDK 17, Gradle 8.11.1, Android SDK 36, NDK 27.2.12479018, CMake 3.22.1 and .NET 10 with NativeAOT. The existing Android build helper uses Windows PowerShell and the Windows NDK host tools. There is no Windows application target.

From android-dwg, place or link the Android SDK at tools/sdk and set ANDROID_HOME to that SDK. Set JAVA_HOME to JDK 17 and put Gradle and dotnet on PATH. Run `gradle :app:assembleRelease`. Unsigned arm64-v8a and x86_64 Android APKs appear under app/build/outputs/apk/release. Use your own signing key. The application ID com.opencadcloud.android installs separately from earlier packages.

The service address is https://opencadcloud.com. Use a controlled test account and copies of drawings for validation.

## Verification

From `android-dwg`, run `gradle :app:testReleaseUnitTest` with JDK 17 and the Android SDK. Run `python app/src/test/cpp/run_portable.py` with a C++17 compiler. On Linux use `--compiler clang++ --libcxx` with libc++ and libc++abi development headers to match the Android hatch reference. Pass a test name after the script to run a single check. Use `--compiler` to select a compiler.

Run `gradle :app:verifyDebugWriterApks` on the writer build host. For device checks, build the debug application and its test APK with `gradle :app:assembleDebug :app:assembleDebugAndroidTest`. Install both on an isolated test device with Vulkan support. Use `adb shell pm list instrumentation` to identify the installed component and run `adb shell am instrument -w <component>`. Check the output for PASS, including the expected fixture names when testing writers.

The instrumentation exercises provider publication, conflicts, recovery, offline folders, session changes, simulated transfers and activity lifecycle. To compare batch and serial annotations, add disposable test drawings named by signature, for example `AC1027.dwg`, under the test APK's `assets/writer-checks`. The checks reject a truncated transaction, restore an unpublished result to a distinct file, read annotations back and edit one entry without changing its sibling. Keep test inputs and reports outside source control.

For an optional node selection check, open a DWG containing only one POINT at (100, 200, 37), with no font sidecar. Wait for the drawing cache to commit. Run `adb shell am instrument -w -e pointProbe <lowercase-sha256-of-dwg> <component>` on the same test installation. The check reads the verified scene and selects the node at its normalized center. A successful run reports its elevation in the `PointProbe` log.

## License

OpenCadCloud Android original code is free software under the GNU General Public License, version 3 or (at your option) any later version, without warranty. See [LICENSE](LICENSE). Third-party code, fonts and notices retain their respective terms. See android-dwg/app/src/main/assets, third-party, OpenCadCloud-Viewer/licenses and OpenCadCloud-Writer under android-dwg. The bundled LibreDWG source trees include local changes. Distribute matching source and build instructions alongside any binaries.

## Drawing modules

- [OpenCadCloud-core](android-dwg/OpenCadCloud-core) contains shared geometry. The Android version is the source of the two portable headers. The Android decoder bridge is shared by the reader and writer.
- [OpenCadCloud-Viewer](android-dwg/OpenCadCloud-Viewer) reads drawing data and prepares it for display.
- [OpenCadCloud-Writer](android-dwg/OpenCadCloud-Writer) saves drawing changes.

Viewer groups reader, geometry, images, scene, text and Vulkan sources separately. Keep third-party notices in Viewer/licenses. Kotlin sources under the application package are grouped by feature. Keep package names stable for JNI and existing installs.
