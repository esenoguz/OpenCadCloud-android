# Font provenance for the MPL review

The reviewed [font assets](../android-dwg/app/src/main/assets/fonts/) include the canonical `cad-strokes.json` with SHA-256 `9b5f97158addfc61e8af4ba3803d32980088fbd1add54d324c04fc09f4b673ad`. The local Play 1.1.0 (10100) AAB with SHA-256 prefix `fdb54282f73c` contains the two Roman sources and the active notices. Its CGS1 payload matched all 1,189 glyph records and 33,624 segments after float32 conversion.

## Roman sources

Both retained LFF files matched the linked LibreCAD revision byte for byte after converting local CRLF to LF. Lines 9–11 credit Hershey fonts and Adam Radlowski and declare public domain.

| Upstream file | SHA-256 of upstream bytes |
| --- | --- |
| [romand.lff](https://raw.githubusercontent.com/LibreCAD/LibreCAD/2af4873798fe5e2b4119720c351fc66835cad5bc/librecad/support/fonts/romand.lff) | `13f5dc0c9b9e17c2c97f6fcae71f560e2cde0900441233b6f26f6b650422ac2c` |
| [romant.lff](https://raw.githubusercontent.com/LibreCAD/LibreCAD/2af4873798fe5e2b4119720c351fc66835cad5bc/librecad/support/fonts/romant.lff) | `6871c5fed1e88a1fca564cf497a420ab1123d38021aec86a974a51dc5d6c1cca` |

Each family has 208 LFF characters plus a blank space with advance 6.75 / 9. For 207 characters the ordered segments matched after division by nine and removal of zero-length segments, within 1e-10. U+2075 preserves the source vertices with two arcs subdivided into 16 segments each. Intermediate arc vertices were not independently reproduced.

## Supplemental outlines and limits

Each family's 45 additions match `changedOutlineGlyphs` in [the provenance record](../android-dwg/app/src/main/assets/fonts/cad-strokes-provenance.json). None occurs in its primary LFF. An isolated replay of the archived `build_roman_accent_candidate.py` (SHA-256 `50400e1d9eba88aeb3b855def03302eaf67ac39bad385b8e5876925617b38b32`) with `--preserve-advances` reproduced 22 accented letters, 14 directly constructed symbols and nine transformations or combinations of primary glyphs per family. Removing all nonprimary contours from the generator input after classifying code points yielded byte-identical output.

The archived `roman-dotless-v4-20261118/candidate.json` and the replay both matched `romanSupplementSha256` (`6581aad1d947ac2866cb89817321c89a38ecfbd529f705f88ed8b3b04f261354`) after restoring only the two historical path strings in replay metadata. All 90 records matched the pre-fit bundle. Replaying `fit_preview_ink_metrics.py` on that bundle reproduced `simplification.parentBundleSha256` and all 508 active Roman records. The process retains legacy character coverage, advances and numeric ink bounds. The fitting step uses the legacy bounding boxes to scale and position the generated segments. The construction scripts and intermediate files were reviewed separately from the distributed font assets.

The [active notice](../android-dwg/app/src/main/assets/fonts/cad-strokes-ACTIVE-NOTICE.md) attributes Romans, Simplex and Standard to Relief SingleLine under OFL 1.1. [FONT-LICENSES.md](../android-dwg/app/src/main/assets/fonts/FONT-LICENSES.md) identifies the six TrueType assets. The [historical notices](legacy-font-notices/) refer to an earlier bundle. Preserve separate font notices during application license changes. This record documents technical evidence only.
