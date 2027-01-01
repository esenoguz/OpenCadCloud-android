# OpenCadCloud Android

Android DWG viewer and markup client using ACadRust and Vulkan.
Open local drawings, manage layers, measure distances, add annotations
and optionally sync with OpenCadCloud. The interface supports 36 languages.

## Release 1.1.7

[Download corresponding source](https://github.com/esenoguz/OpenCadCloud-android/releases/download/v1.1.7/OpenCadCloud-1.1.7-10107-source.zip)
including pinned ACadRust sources and Rust dependency archives.
See the [build instructions](verification/SOURCE-README.md). The Play target
is com.opencadcloud.dwgviewer (10107), Android 8 or newer, ARM64 and Vulkan 1.1.
This release distributes source only.

The original code in 1.1.7 is under [MPL-2.0](LICENSE). See [NOTICE.md](NOTICE.md)
for third-party licensing and exceptions. Earlier versions retain their
original terms.

## DWG diagnostics

Reporting is enabled by default. Turn it off in Settings > Privacy > Send anonymous error reports.
The viewer can automatically report selected opening and display problems,
including those affecting local drawings. Reports contain the app version,
DWG format revision, object type, issue code and a capped count. The service
keeps daily totals for 30 days. See the [privacy policy](https://opencadcloud.com/privacy).

The Play build uses NDK 30.0.16248370. The local test build defaults to NDK 27.2.12479018.

## Local test build

Use PowerShell 7 on Windows with JDK 17, Gradle 8.11.1, Android SDK 36, Build Tools 35.0.0, CMake 3.22.1, NDK 27.2.12479018, Rust with the aarch64-linux-android target and Cargo. ACadRust is pinned in cad-core/Cargo.lock.
Prepare the local tools as specified in check.ps1 and run ./check.ps1 -WriterOnly -LabRelease. This creates and verifies a locally signed ARM64 test APK. A different key cannot update an existing installation.
Private test drawings, device logs, reports and optional workstation test harnesses are excluded.

## Scope

The viewer uses a top projection. Known limits include font substitution, missing external references and foreground color differences on dense drawings. This snapshot does not establish full visual equivalence. See LICENSE and bundled third-party notices.
