# OpenCadCloud Android 1.0.0

Android DWG viewer and markup client. The production reader uses patched GNU LibreDWG 0.14. Drawing rendering requires Vulkan 1.1 or later, including graphics, compute and presentation on one queue family. The managed markup writer uses ACadSharp and CSUtilities.

## Build

Use JDK 17, Gradle 8.11.1, Android SDK 36, NDK 27.2.12479018, CMake 3.22.1 and .NET 10 with NativeAOT. The existing Android build helper uses Windows PowerShell and the Windows NDK host tools. There is no Windows application target.

From android-dwg, place or link the Android SDK at tools/sdk and set ANDROID_HOME to that SDK. Set JAVA_HOME to JDK 17 and put Gradle and dotnet on PATH. Run `gradle :app:assembleRelease`. Unsigned arm64-v8a and x86_64 Android APKs appear under app/build/outputs/apk/release. Use your own signing key. The application ID com.opencadcloud.android installs separately from earlier packages.

The existing service address remains configured pending the domain migration. Use a controlled test account and copies of drawings for validation.

## License

OpenCadCloud Android original code is free software under the GNU General Public License, version 3 or (at your option) any later version, without warranty. See [LICENSE](LICENSE). Third-party code, fonts and notices retain their respective terms. See android-dwg/app/src/main/assets, third-party, independent-engine and markup-writer under android-dwg. The bundled LibreDWG source trees include local changes. Distribute matching source and build instructions alongside any binaries.
