# OpenCadCloud Android | Corresponding source

OpenCadCloud Android is distributed under GNU GPL version 3 or later.
See LICENSE and android-dwg/app/src/main/assets/licenses/INDEX.txt.
Individual components retain their own notices and terms. You may
modify, rebuild and redistribute under the applicable licenses.

Based on OpenCadCloud Android 1.1.0 at e1e7f67905a9f017c868f74b9da6ebc5a1be536b.
The ACadRust fork replaces DWG processing and changes editing, rendering,
caching and recovery. Changes on 2026-12-29 include the computed ACI palette,
runtime dependency notices and font notice separation. The UI follows the primary device language unless a language was explicitly chosen. Unsupported primary languages fall back to English. The 36 bundled UI catalogs match the web language registry. The Play build uses com.opencadcloud.dwgviewer,
version 1.1.0 (10100). Production disables lab capture, profiling, raw
diagnostic sharing and debug logging. This archive contains no signing
key, service login or user drawings.

## Release changes

The 1.1.0-lab.587 companion build uses the same drawing engine as the Play
candidate. This revision separates writable copies from recovery files,
retains pending font metadata, handles native resource failures and isolates
scene verification from the activity. The lab and Play application IDs,
signing keys and diagnostic capabilities differ.

## Build and install

On Windows use PowerShell 7.3+, JDK 17, Gradle 8.11.1, Android SDK 36,
build tools 35.0.0, CMake 3.22.1, NDK 27.2.12479018 and Rust/Cargo
1.100.0 with the aarch64-linux-android target. Set JAVA_HOME, GRADLE_HOME,
ANDROID_HOME and put cargo and rustc on PATH. Use a short checkout path.
From android-dwg run:

    gradle -PplayProduction=true :app:bundleRelease

The unsigned bundle is app/build/play/outputs/bundle/release/app-release.aab.
Gradle and Cargo fetch dependencies on first use. No account is required.
Use your own signing key for local installation. For example, sign the AAB
with jarsigner, then use bundletool build-apks and install-apks on a clean
ARM64 Vulkan 1.1 device profile. A different key cannot replace an existing
installation. The Play app signing key and developer upload key are separate.

Optional PowerShell signing on Windows: download bundletool-all-1.18.3.jar
from https://github.com/google/bundletool/releases/tag/1.18.3 into .local
at the root. sign-play.ps1 -Initialize creates a new upload key once under
the current Windows profile. Do not run it for an existing signing identity.
After building, run ./sign-play.ps1 to check and sign the bundle. Store
a secure independent backup before relying on this identity. The DPAPI
password file is tied to the original Windows user and machine.

The source-dependencies directory supplies the ACadRust library sources
at the locked revision and Cargo registry archives for this target.
Cargo uses its normal upstream sources by default. Android module versions
are in the Android-runtime notice. Source artifacts follow the standard
group/path/artifact/version/artifact-version-sources.jar layout in
Google Maven (https://dl.google.com/dl/android/maven2/) for AndroidX
and Maven Central (https://repo.maven.apache.org/maven2/) for other groups.

## Recheck

Run android-dwg/OpenCadCloud-Viewer/vulkan/Generate-AciPalette.ps1.
Use verification/rust-notices.ps1 -Check after fetching dependencies and
installing rust-docs. To check Maven licenses with Python 3.11+, make a
.local directory in the root and run from android-dwg in PowerShell:

    gradle -q -PplayProduction=true -I ../verification/runtime-licenses.gradle :app:runtimeLicenseInputs > ../.local/license-inputs.txt
    python ../verification/android-notices.py --check

Make the matching archive available with each distributed binary at
no extra charge. Provide the actual source download link alongside the
binary on the distribution page. A private repository alone is insufficient
for recipients without access.
