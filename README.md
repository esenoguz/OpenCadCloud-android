# OpenCadCloud Android

Android DWG viewer and markup client using ACadRust and Vulkan.
Open local drawings, manage layers, measure distances, add annotations
and optionally sync with OpenCadCloud. The interface supports 36 languages.

## Release 1.1.1

[Download corresponding source](https://github.com/esenoguz/OpenCadCloud-android/releases/download/v1.1.1/OpenCadCloud-1.1.1-10101-source.zip)
including pinned ACadRust sources and Rust dependency archives.
See the [build instructions](verification/SOURCE-README.md). The Play target
is com.opencadcloud.dwgviewer (10101), Android 8 or newer, ARM64 and Vulkan 1.1.
This release distributes source only.

The original code in 1.1.1 is under [MPL-2.0](LICENSE). See [NOTICE.md](NOTICE.md)
for third-party licensing and exceptions. Earlier versions retain their
original terms. The [legacy LibreDWG project](https://github.com/esenoguz/OpenCadCloud-android-libredwg)
is maintained separately.

## Local test build

Use PowerShell 7 on Windows with JDK 17, Gradle 8.11.1, Android SDK 36, Build Tools 35.0.0, CMake 3.22.1, NDK 27.2.12479018, Rust with the aarch64-linux-android target and Cargo. ACadRust is pinned in cad-core/Cargo.lock.
Prepare the local tools as specified in check.ps1 and run ./check.ps1 -WriterOnly -LabRelease. This creates and verifies a locally signed ARM64 test APK. A different key cannot update an existing installation.
Private test drawings, device logs, reports and optional workstation test harnesses are excluded.

## Scope

The viewer uses a top projection. Known limits include font substitution, missing external references and foreground color differences on dense drawings. This snapshot does not establish full visual equivalence. See LICENSE and bundled third-party notices.
