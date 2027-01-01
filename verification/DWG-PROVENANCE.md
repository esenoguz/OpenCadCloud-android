# DWG source provenance for Android 1.1.7

The 587 snapshot (`30412bc4`) pins [ACadRust 855065a2](https://github.com/hakanaktt/acadrust/tree/855065a2b1edf520de254648a0af27902e5f1392) in `cad-core/Cargo.lock`. The upstream manifest declares MPL-2.0. The following observations cover that revision and the viewer sources. They do not establish clearance for relicensing.

## DWG reader and writer

ACadRust's `THIRD_PARTY_NOTICES.md` credits ACadSharp (MIT) for DWG code ports and describes the ODA specification and native drawings as format references. Two additional findings matter when reviewing the history.

- **CADCraft.** Commit `f30cfd97` explicitly credits [CADCraft](https://github.com/storytold/cadcraft) #1051 and #1650 under MIT OR Apache-2.0. In `src/io/dwg/dwg_reader.rs` lines 4803–4804, `current_style_names` resolves text and dimension style handles to names. The inverse lookup starts at `dwg_writer.rs` line 1929. The attribution comes from those source comments. The upstream notice does not list CADCraft. The application includes the [MIT text](../android-dwg/app/src/main/assets/licenses/CADCraft-MIT.txt) separately.
- **LibreDWG.** A case-insensitive search of `src/io/dwg` finds 18 matching lines, all comments. Examples include the ACIS block layout and 3D solid wire fields in `dwg_stream_readers/object_reader/entities.rs` lines 5739, 5762 and 6311, with corresponding writer references at lines 5967 and 6097 of `dwg_stream_writers/object_writer/entities.rs`. Outside that directory, `src/classes/aec/record.rs` lines 30–32 describe checking field order against LibreDWG and real records.

The closest named implementation reference is `dwg_stream_writers/object_writer/objects.rs` lines 21–83, introduced in `0831995f`. Its Rust group-code match explicitly cites LibreDWG's `dwg_resbuf_value_type`. LibreDWG 0.14 `src/dwg.c` line 1918 uses nested comparisons. The mappings also differ for codes 480–481 and 1005, which Rust treats as handles and LibreDWG classifies as invalid and string respectively. The group-code work predates [the upstream provenance review](https://github.com/hakanaktt/acadrust/blob/c71e7d5312aefa66a88dec9a6cbf234c440021ba/THIRD_PARTY_NOTICES.md). That review reported no port of LibreDWG routines and described the format cross-checks. The review is evidence for the revision it covered, not a guarantee for later edits. No code transfer was identified from the overlapping field descriptions. Historical notice `c71e7d53` also discussed Reed–Solomon test vectors. Commit `fbff0c09` revised that notice and removed the cited comparison tests.

## Indexed colors

The viewer's `vulkan/Generate-AciPalette.ps1` computes 24 hues at full and half saturation with values of 100, 65, 50, 30 and 15 percent. It records inspection of the earlier palette and identifies a separate reference for gray levels 251 and 254. Running the script without arguments verified all 256 entries of `table_ink.glsl`, shared by `scene/scene.h` and `vulkan/scene.frag`.

Comparison by index and RGB value gave the following results.

| Reference | Entries differing from 587 |
| --- | ---: |
| Earlier Android ACadRust snapshot `ca09fc65`, whose shader header credited LibreDWG | 0 |
| LibreDWG 0.14 `src/dwg.c` line 3140, `rgb_palette` | 220 |
| ACadRust `src/types/aci_table.rs` line 17, `ACI_COLORS` | 196 |

ACadRust's original table comment in `23940b70` mentioned ezdxf and LibreCAD. Commit `2a2e7efc` revised indices 10–249 to use intensity levels of 100, 80, 60, 50 and 30 percent. The viewer generator reads no external palette as input. Its exact match with the earlier viewer establishes continuity of output, without resolving the origin of every historical value.
