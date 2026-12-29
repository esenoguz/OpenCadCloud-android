# OpenCadCloud Android with ACadRust

Private ARM64 pre-release v1.1.0-lab.587. The lab APK is for internal testing
only. The Play candidate uses com.opencadcloud.dwgviewer 1.1.0 (10100).
See [production build instructions](verification/SOURCE-README.md) for
licensing and source distribution. Never upload the lab APK to Google Play.

The companion lab package uses com.opencadcloud.acadrust.lab 1.1.0 (2).
APK SHA-256 BDB1DF0B91C83DB1A085B54FDBC117CE747BF8E2CCD5B865F226414F11948F80.
No signing keys are included.

## Build

Use PowerShell 7 on Windows with JDK 17, Gradle 8.11.1, Android SDK 36, Build Tools 35.0.0, CMake 3.22.1, NDK 27.2.12479018, Rust with the aarch64-linux-android target and Cargo. ACadRust is pinned in cad-core/Cargo.lock.
Prepare the local tools as specified in check.ps1 and run ./check.ps1 -WriterOnly -LabRelease. This creates and verifies a locally signed ARM64 test APK. A different key cannot update an existing installation.
Private test drawings, device logs, reports and optional workstation test harnesses are excluded.

## Scope

The viewer uses a top projection. Known limits include font substitution, missing external references and foreground color differences on dense drawings. This snapshot does not establish full visual equivalence. See LICENSE and bundled third-party notices.
