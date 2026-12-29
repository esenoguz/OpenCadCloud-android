# OpenCadCloud ACadRust for Android

Source snapshot of the ARM64 lab application before the geometry pipeline redesign.
Application ID com.opencadcloud.acadrust.lab, internal version 1.1.0 (2).
The reference lab APK SHA-256 is A94AF110FC391C1FAF085CB1CBBA802741EB0FB1B8A2A83A8D0AE399F3A33C8C.
It is a standalone test package signed with a local development key. No private signing material is included.

## Build

Use PowerShell 7 on Windows with JDK 17, Gradle 8.11.1, Android SDK 36, Build Tools 35.0.0, CMake 3.22.1, NDK 27.2.12479018, Rust with the aarch64-linux-android target and Cargo. ACadRust is pinned in cad-core/Cargo.lock.
Prepare the local tools as specified in check.ps1 and run ./check.ps1 -WriterOnly -LabRelease. This creates and verifies a locally signed ARM64 test APK. A different key cannot update an existing installation.
Private test drawings, device logs, reports and optional workstation test harnesses are excluded.

## Scope

The viewer uses a top projection. Known limits include font substitution, missing external references and foreground color differences on dense drawings. This snapshot does not establish full visual equivalence. See LICENSE and bundled third-party notices.
