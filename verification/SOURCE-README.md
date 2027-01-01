# OpenCadCloud Android 1.1.7 | Corresponding source

Original OpenCadCloud code in this release is licensed under MPL-2.0.
See LICENSE, NOTICE.md and android-dwg/app/src/main/assets/licenses/INDEX.txt.
Individual components retain their own notices and terms. The DWG and font
provenance records are in verification/. The source archive includes the
pinned ACadRust library sources and Rust dependency archives.

The main action bar hides while the keyboard is visible. The cloud
browser excludes the current folder from its own children. Temporary
cloud downloads and photo previews have tighter lifecycle controls.

The viewer includes display recovery for damaged geometry, support for
near-planar multiline text and hatch planes, and calibrated Arial Narrow
fallback widths. Write verification remains strict. Keep the R8 mapping
with the signed bundle for crash analysis.

Automatic diagnostic reporting is on by default. To disable it, turn off
Settings > Privacy > Send anonymous error reports. This also cancels
pending reports. It does not affect manual submissions.

Fresh DWG opens with selected failures or omissions may send automatic
diagnostic counts over HTTPS, including for local files. Each payload
contains only the app version, format revision, object category, issue
code and capped count. The service keeps daily totals for 30 days.
See https://opencadcloud.com/privacy for details.

The Play build uses com.opencadcloud.dwgviewer 1.1.7 (10107). The lab
package is com.opencadcloud.acadrust.lab 1.1.7 (2). The lab and Play
application IDs, signing keys and diagnostic capabilities differ.

## Build and install

On Windows use PowerShell 7.3+, JDK 17, Gradle 8.11.1, Android SDK 36,
build tools 35.0.0, CMake 3.22.1, NDK 30.0.16248370 and Rust/Cargo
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
After building, run ./sign-play.ps1 to check and sign the bundle in output/play-mpl/. Store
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

For lab packages only, use separate inputs and an asset overlay. Omit
--check to regenerate the lab inventory without changing Play notices.

    gradle -q -I ../verification/runtime-licenses.gradle :app:runtimeLicenseInputs > ../.local/license-inputs-lab.txt
    python ../verification/android-notices.py --lab --check

Make the matching archive available with each distributed binary at
no extra charge. Provide the actual source download link alongside the
binary on the distribution page. A private repository alone is insufficient
for recipients without access.
