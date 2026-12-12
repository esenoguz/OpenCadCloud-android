# Implementation provenance

## AC1024/27/32 STYLE font requests

`src/paged_style.cpp` uses the already pinned pristine MIT DwgObjectReader
`readCommonNonEntityData`, `readReactorsAndDictionaryHandle`, `readTextStyle`
and post-2007 `readXrefDependantBit` field ordering. The packed xref word is
retained without speculative interpretation. UTF-16 parsing uses the independently
bounded string reader documented below. Existing ACadSharp MIT notice retained;
no original fonts are bundled or replaced by this decoder.

## Paged object string streams and UTF-16

`read_paged_object_streams` uses the already pinned pristine MIT
`DwgStreamReaderBase.SetPositionByFlag/applyFlagToPosition` bit-length trailer
layout. `src/paged_strings.cpp` uses BS code-unit length and UTF-16LE units from
[DwgStreamReaderAC21.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamReaders/DwgStreamReaderAC21.cs),
SHA-256 `c825eefb337f0fa4c950e4cd2498a896bcbb8bd5dbfc5a17bf2613efa79f3f29`.
Retain the existing ACadSharp MIT notice. Unlike the reference's text cleanup,
this decoder preserves NUL code units, uses checked lengths and strictly rejects
unpaired surrogates. No GPL codec was used.

## AC1024/27/32 entity prefix and LINE

`src/paged_entity.cpp` uses the already pinned pristine MIT `DwgObjectReader.cs`
common entity, reactor/dictionary, material/shadow/visual-style, 2013+ data-store
flag and LINE ordering. Proxy BLL length follows the already pinned pristine
`DwgStreamReaderBase.ReadBitLongLong`. These are the same ACadSharp commit and
notices recorded below. The bounded C++ decoder preserves raw unsupported
appearance fields and opaque spans rather than resolving or discarding them.
Explicit bit fixtures are locally authored, not translated GPL decoder tests.

## Shared paged-container version routing

`read_paged_header_data` / `read_paged_archive` extend the existing independent
AC1018 container implementation to AC1024/27/32. Version routing is supported by
the already pinned pristine MIT `DwgReader.cs` header/section dispatch, SHA-256
`be1ffc64e9f0a84dc951d2ad4c8c341b02163b67e73e4a763c2cb03dfa74aa49` at commit
`2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`. The existing version-specific object
envelope reader is reused; no entity layout equivalence is assumed. Retain the
ACadSharp MIT notice. AC1021 remains separate; no GPL codec was translated.

## Windows-1252/1254 MTEXT character mapping

`src/mtext_encoding.cpp` implements strict Windows-1252/1254 scalar conversion using
the numeric character assignments in Microsoft's CP1252 and CP1254 mappings published by
Unicode: https://www.unicode.org/Public/MAPPINGS/VENDORS/MICSFT/WINDOWS/CP1254.TXT
and https://www.unicode.org/Public/MAPPINGS/VENDORS/MICSFT/WINDOWS/CP1252.TXT
(table version 2.01, dated 1998-04-15; consulted 2026-11-15). Only character
assignments are used; no external decoder implementation was copied. Undefined
bytes reject without substitution. This API takes Windows codepage number 1252/1254,
not the DWG codepage enumeration. Annotation listing maps physical-header indices
30/33 to Windows-1252/1254 using `_pageCodes` in the pristine MIT ACadSharp `CadUtils.cs`
at pinned commit `2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`; retain the existing
ACadSharp MIT notice. Other raw-byte codepages remain unimplemented.

## AC1018 common entity and geometry readers

Annotation list projection separates the indexed ENC color from its independent
0x2000 transparency flag using the pinned pristine MIT `ReadEnColor` layout below.
The original transparency word is retained, not converted or written by listing.
RGB/book colors and unknown flags remain unsupported in the index-only list schema.
No legacy GPL color decoder was translated.

`src/ac18_entity.cpp` references/adapts the common-entity, reactor/dictionary,
LINE/LWPOLYLINE, SOLID/TRACE/3DFACE/SPLINE, TEXT/MTEXT, STYLE/LAYER/LTYPE, BLOCK_CONTROL/BLOCK_HEADER, INSERT, CIRCLE/ARC, ELLIPSE, POINT, RAY/XLINE and entity/background-color layouts in pristine MIT ACadSharp, pinned commit
`2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`. The already documented
`DwgObjectReader.cs` is supplemented by
[DwgStreamReaderAC18.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamReaders/DwgStreamReaderAC18.cs),
SHA-256 `af2e8256c8403f292d969b710e4565cb0d2e0a807dd802d5c3b9971c5cf24c99`.
Copyright (c) 2021 Albert Domenech; retain the full
[MIT notice](licenses/ACadSharp-MIT.txt). Raw color/transparency words are retained
without applying the reference's display conversions. No LibreDWG implementation
was used for this reader.

SOLID/TRACE retain the pinned reader's BT thickness, BD shared elevation, four
2RD corners and BE normal layout, but preserve TRACE identity separately.
Scene corners remain in native record order; no reference fill triangulation
was copied. Autodesk's [SOLID](https://help.autodesk.com/cloudhelp/2024/ENU/AutoCAD-DXF/files/GUID-E0C5F04E-D0C5-48F5-AC09-32733E8848F2.htm)
and [TRACE](https://help.autodesk.com/cloudhelp/2020/ENU/AutoCAD-DXF/files/GUID-EA6FBCA8-1AD6-4FB2-B149-770313E93511.htm)
DXF field descriptions were consulted for authored fixture semantics on
2026-11-15. No additional implementation source was copied.
3DFACE uses the same pinned reader's R2000+ no-flags/first-Z-omitted bits,
RD first corner, chained DD remaining corners and optional BS edge word.
The independent decoder preserves the complete unsigned edge word and both
encoding bits. Scene corners use WCS before block transform. The derived edge
helper applies the four documented bits and rejects unknown ones, while the
raw document retains them. See Autodesk's [3DFACE field description](https://help.autodesk.com/cloudhelp/2020/ENU/AutoCAD-DXF/files/GUID-747865D5-51F0-45F2-BEFE-9572DBC5B151.htm).
SPLINE uses the pinned reader's AC1018 scenario 1 (control points/knots/optional
weights) and scenario 2 (fit points/tangents) layouts. The independent reader
retains those alternatives distinctly without deriving control polygons or
normalizing weights, and adds shared element budgets and finite/count checks.
No reference spline evaluator or external tessellator is copied.
## AC1015 auxiliary-header prefix

The read-only prefix parser references pristine ACadSharp at commit
`2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`:

- [DwgAuxHeaderReader.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamReaders/DwgAuxHeaderReader.cs), SHA-256 `9e0fc4a9e14f5d6bc16f324d60dd501d29b1605e3a6ccca32e9f52a2ef32a20c`.
- [DwgAuxHeaderWriter.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamWriters/DwgAuxHeaderWriter.cs), SHA-256 `744bc1099edec5f7fde184f65c4493f60e59de3e4134ffafbd490716e8c107fd`.

Copyright (c) 2021 Albert Domenech; the full existing
[MIT notice](licenses/ACadSharp-MIT.txt) applies to this referenced layout.
Also consulted the public [ODA specification](https://www.opendesign.com/files/guestdownloads/OpenDesign_Specification_for_.dwg_files.pdf),
version 5.4.1, chapter 27, printed pages 259-260, on 2026-11-14. This is a layout
reference, not ODA implementation code. The implementation retains all raw bytes
and decodes only the first 91 bytes; it does not copy reference default-writing
behavior or assume that the documented trailing layout fits every fixture.
The synthetic fixture's 115-byte section differs from the reference's longer
layout. This mismatch remains explicit; no interpretation of the tail is claimed.

## Record finalization

`src/ac15_second_header.cpp` additionally implements a read-only observed
AC1015 recovery-header profile. ODA chapter 26 supplies conceptual section and
handle structure and sentinel values, but its R13/R14-oriented field description
does not fully describe the observed AC1015 bit layout. The implementation's
BL self-pointer, version/opaque-prefix span, six counted section locators, counted
handle records, CRC extent and eight-byte suffix were checked against our own
AutoCAD-generated synthetic file (hash and creation evidence in
`docs/engine-migration/CAD_QUALIFICATION.md` at repository root). The 90-bit opaque
span after the six version bytes is retained, not assigned inferred semantics.
The fixture header's raw bytes in the unit test are generated drawing data, not
third-party implementation code. This single observed profile does not establish
universal AC1015 or R13/R14 support and does not authorize recovery-header writes.

The experimental append-only planner's conservative second-header sentinel scan
uses the beginning/ending recovery markers documented in chapter 26 (printed
pages 256-258) of the ODA specification linked above. The scan does not decode,
rewrite or certify that header. Absence of a marker does not qualify unknown or
damaged recovery structures. No LibreDWG implementation source was used here.

Record finalization references the pinned pristine MIT `DwgObjectWriter.cs`
and `src/ACadSharp/IO/DWG/DwgStreamWriters/DwgStreamWriterBase.cs` at that same
commit. The latter has SHA-256
`30c17efc78edbcb1b192c0b9c753b9bc6ae2337c6f69637e6ee82c5d2b9fd7a1`;
`WriteSpearShift` confirms zero byte-boundary padding. LINE rewriting preserves
original common/handle/extrusion bits instead of translating a managed writer.

AC1015 lineweight-index values and special markers reference pristine
`src/ACadSharp/CadUtils.cs` at the pinned ACadSharp commit below, SHA-256
`ad2a8ad14c02f60f5a2c330eef45d2b36d0f4e7004d1d7edb0dd2bcef4b4114d`.
Linetype selector meanings reference the previously pinned `DwgObjectReader.cs`.
The existing ACadSharp MIT notice remains retained; unknown indices are rejected
rather than reproducing the upstream fallback to default.

Indexed-color marker meanings were checked against Autodesk's
[Common Group Codes for Entities](https://help.autodesk.com/cloudhelp/2024/ENU/AutoCAD-DXF/files/GUID-3610039E-27D1-4E23-B6D3-7E60B22BB5BD.htm)
on 2026-11-14. This is a specification reference, not copied implementation code.

## AC1015 entity prefix and LINE geometry

AC18 decompression control flow and opcode interpretation reference/adapt the
MIT ACadSharp `DwgLZ77AC18Decompressor.cs` at pinned commit
`2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`, SHA-256
`20605333ee631ac1adac2e862230acdff63b1f98401470c63fc039ff07b0fe0d`.
The retained ACadSharp MIT notice applies. The C++ implementation adds explicit
input/output budgets, overlapping-copy bounds, cancellation and consumed-byte
reporting. It does not copy LibreDWG code. Full opcode/native qualification is
still pending.

AC1018 system-page envelope fields and two-stage checksum reference ODA v5.4.1
sections 4.2/4.3. The checksum implementation uses per-byte modular sums rather
than copying the published chunk-loop code. Compressed data is retained opaque.

AC1018 header-data unmasking and CRC follow ODA v5.4.1 chapter 4.1 and 2.14.2:
108 bytes at 0x80, linear-congruential byte mask, standard reflected CRC32 with
the stored checksum bytes treated as zero. This is distinct from password
decryption. Native 2004 fixture validates the field identity and checksum.

`modern_prefix.cpp` reads the physical prefix fields described by ODA v5.4.1
chapters 4/5 (security flags at 0x18, summary address at 0x20, VBA address at
0x24). It contains no decryption or copied implementation. Later-version native
qualification remains required; zero prefix flags are not save authorization.

RAY/XLINE layout and object codes reference `readRay`, `readXLine` and
`ObjectType.cs` in the pinned MIT reference. Origin/direction remain unnormalized
raw finite doubles; no finite endpoint approximation is introduced.

POINT layout references `readPoint` in the same pinned MIT DwgObjectReader.cs:
3BD location, BT thickness, BE extrusion and BD rotation. No glyph or point
display-mode implementation is incorporated.

TEXT field ordering and presence flags reference `readCommonTextData` and
`readText` in the pinned pristine MIT `DwgObjectReader.cs` identified below.
The parser retains raw codepage bytes rather than importing text decoding or
font code. Scene placement composes the existing published OCS basis with block
transforms; it does not implement glyph shaping or aligned/fit layout.

STYLE layout references `readTextStyle` in the pinned pristine MIT
`DwgObjectReader.cs`. Font filenames remain raw byte arrays; no font lookup or
glyph implementation is incorporated by this parser.

MTEXT field layout references `readMText` in the pinned pristine MIT
`DwgObjectReader.cs`. The implementation retains raw AC1015 text bytes and fields
that the reference reader skips (extents and unknown bit); it does not copy text
layout or font implementation code.

LTYPE field layout references `readLType` in the pinned pristine MIT
`DwgObjectReader.cs`, including the AC1015 256-byte text area. The C++ reader
retains text indices, flags and raw bytes without copying the reference text
decoding implementation.

ELLIPSE field layout and WCS-coordinate semantics reference `readEllipse` in
the same pinned pristine MIT `DwgObjectReader.cs`. Object type 0x23 is from the
previously recorded `ObjectType.cs`; the existing MIT notice remains retained.

LWPOLYLINE field layout references `readLWPolyline` in the pinned pristine
`DwgObjectReader.cs`. The object type value was checked in pristine
`src/ACadSharp/Types/ObjectType.cs` at the same commit (SHA-256
`09d983ee368905e6cd5fa90f662eff66e172678f3579d5d78ebd918accbd86e7`).
The bounded C++ implementation rejects malformed data rather than returning a
partially populated polyline after an exception.

The same pinned `DwgObjectReader.cs` additionally supplies field-layout references
for BLOCK_CONTROL, BLOCK_HEADER, LAYER, INSERT, CIRCLE and ARC. CIRCLE/ARC parsing
retains raw angle values and rejects invalid radii; it does not reproduce the
reference reader's radius-replacement policy. The existing MIT notice is retained.

`ac15_entity.cpp` references common entity, EED, reactor/owner and LINE behavior
in the already pinned pristine MIT `DwgObjectReader.cs`; thickness/extrusion
behavior also references `DwgStreamReaderAC15.cs` at the same commit, SHA-256
`84490b97676b70bac73ca792662900c69c2c4f34ced78eb9c83cae99ea826497`.
Default-double behavior references the previously recorded
`DwgStreamReaderBase.cs`. The existing ACadSharp MIT notice applies.

The implementation preserves EED and proxy-graphics bit ranges without decoding
or copying them, bounds references by an explicit budget, separates data/handle
readers and validates finite geometry. The independent geometry oracle is the
hand-authored synthetic `visibility.dxf`, compared against its previously encoded
DWG; this does not establish complete rendering or editing qualification.

## Object record envelope and common identity prefix

Pinned pristine MIT ACadSharp references (same commit as below):

| File relative to `src/ACadSharp/IO/DWG/` | SHA-256 |
| --- | --- |
| `DwgStreamReaders/DwgObjectReader.cs` | `818228cbaad86add8f43f743c948909e9622ac1d62a5a06c299650bbe4242ac4` |
| `DwgStreamWriters/DwgObjectWriter.cs` | `4e55fa25fb93dcff1396ffa7ea459720641b92d8db967761c1506c45412e2330` |
| `DwgStreamReaders/DwgStreamReaderAC24.cs` | `a2b2829f1a4e50c8043a3a039b37960782412d884c51b413f20917cf04ce890b` |

The envelope implementation retains raw bytes, validates record CRCs, applies
an explicit allocation budget and upper record boundary, and bounds modern
handle-stream offsets before decoding type IDs. Common identity reads use a
separately decoded handle-map value as the expected identity. No entity-specific
GPL implementation or locally patched managed codec was used as a reference.

## AC1015 physical directory

The physical directory parser references pristine MIT ACadSharp at the pinned
commit below, not the locally patched writer:

| File relative to `src/ACadSharp/` | SHA-256 |
| --- | --- |
| `IO/DwgReader.cs` | `be1ffc64e9f0a84dc951d2ad4c8c341b02163b67e73e4a763c2cb03dfa74aa49` |
| `IO/DWG/DwgStreamWriters/DwgFileHeaderWriterAC15.cs` | `b201f827b37cb084fa4ec1f1a0e087883e1470f4518aa8a3c60db5056f896b45` |

The parser adds explicit locator budgets, CRC validation, bounds/overlap checks
and duplicate section rejection. Initial whole-file integration uses the existing
synthetic `visibility.dwg` fixture, whose adjacent README records that it was
generated from synthetic DXF. Using that data is not source-code translation.

## Logical handle map and CRC

`src/handle_map.cpp` references these pristine MIT ACadSharp files at the same
commit below (paths relative to `src/ACadSharp/IO/DWG/`):

| File | SHA-256 |
| --- | --- |
| `DwgStreamReaders/DwgHandleReader.cs` | `c89619ef8db60e286bd3d6d9a21b0e64774935dd0a1cb985d813ae1b48f12817` |
| `DwgStreamWriters/DwgHandleWriter.cs` | `a3dddfeeb370370bb846b7ae4b9820b5651b2dbd6dc38e7145857515af71e7e8` |
| `CRC8StreamHandler.cs` | `92e477cd97bc7af728d93201434d55c717fb21ffc299c6c653225727a7302b6f` |
| `CRC.cs` | `17f61354b17b0acf10e37417b1259bac62f78105ff7ed4f79df6a593e89488ac` |

The MIT notice below applies. The implementation uses a bitwise reflected
CRC-16 polynomial rather than copying the table, verifies page CRCs including
the terminator, rejects duplicate/zero handles, checks signed arithmetic and
enforces caller-provided count/byte limits. Unlike the reference's int-cast writer,
location deltas retain full supported signed 64-bit precision. It does not silently
skip malformed entries or overwrite duplicate mappings. These stricter corruption
policies still require real-format compatibility qualification before integration.
The synthetic whole-file fixture revealed two zero-delta records already skipped
with warnings by the legacy reader. An explicit `diagnose_and_skip` policy now
retains their byte positions as diagnostics; strict rejection remains the default.
Both paths count those records against the parsing budget. This is not permission
to publish an edited drawing after silently omitting unsupported records.

## DWG scalar/handle bit encodings

The behavior implemented by `src/bit_reader.cpp` was referenced from the pristine,
MIT-licensed ACadSharp `DwgStreamReaderBase.cs` at commit
`2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`, fetched from upstream rather than the
locally patched vendor tree:

https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamReaders/DwgStreamReaderBase.cs

Reference SHA-256:
`88a9bb18d9860ce94991f2a5384016018a4fa093050a5c9a88f22f1204129fd1`.
Copyright (c) 2021 Albert Domenech. The full MIT notice is retained in
[licenses/ACadSharp-MIT.txt](licenses/ACadSharp-MIT.txt) and must accompany any
distributed implementation using this material.

The C++ implementation uses its own bounded section view and error reporting,
adds explicit overflow checks and rejects nonzero payload lengths for implicit
adjacent-handle references. No LibreDWG source or GPL-marked local C# codec was
used as an implementation reference for this component. It is not a claim of
unexposed clean-room development or legal certification of the whole application.

Scalar fixtures specify literal encoded bytes/bits and expected values, including
all bit offsets, truncated fields and arithmetic limits. They do not require
LibreDWG, .NET, customer drawings or the existing native engine at runtime.
# Polyline record rewriting

`src/ac15_polyline_writer.cpp` uses the existing independent polyline decoder's
coordinate ranges and the raw/DD scalar encoders, with the same pinned MIT
ACadSharp layout references and retained notice documented above. Protected
non-coordinate fields are bit-copied from input data, not translated from a
managed writer. The test fixture builder is reused from this project's synthetic
entity tests. No new external implementation source was consulted for this slice.

# Transform specification reference

The standalone affine/OCS implementation was authored from mathematical
operations and Autodesk's published [Arbitrary Axis Algorithm](https://help.autodesk.com/cloudhelp/2024/ENU/AutoCAD-DXF/files/GUID-E19E5B42-0CC7-4EBA-B29F-5E1D595149EE.htm),
consulted 2026-11-14. No Autodesk implementation source was copied. This
specification reference does not assign a license to this project or certify
the provenance of other components.


## SOLID boundary triangulation

The independent planar-quad triangulation uses this project's own normalized
orientation/intersection predicates. Native corner boundary order 0,1,3,2 was
checked against Autodesk's [SOLID command description](https://help.autodesk.com/cloudhelp/2026/ENU/AutoCAD-LT/files/GUID-0998E0EE-7829-4AA4-9282-4FC703F9B1F4.htm)
and repeated-corner triangle convention against [AcDbSolid::getPointAt](https://help.autodesk.com/cloudhelp/2018/ENU/OARX-RefGuide/files/OREF-AcDbSolid__getPointAt_Adesk__UInt16_AcGePoint3d__const.html),
consulted 2026-11-15. No external triangulator implementation was used.

## NURBS evaluator

`src/nurbs.cpp` implements homogeneous de Boor recurrence using this project's
own C++ code. It does not translate an ACadSharp or LibreDWG evaluator. The
already attributed AC1018 decoder supplies source knot/control/weight records;
AutoCAD parameter values are used only as fixture verification outputs.

## Natural cubic fit interpolation

`src/cubic_fit.cpp` implements this project's own chord-length parameterization,
natural cubic tridiagonal solve and conversion to cubic Bezier segments. No
external interpolation implementation was translated. AutoCAD's authored fit
record and sampled values qualify only the documented open zero-tangent subset;
they are not implementation source or a general fit-behavior specification.

AC18 encoding addition: the new greedy hash-match compressor and system-page envelope builder are independently implemented against the already documented AC18 stream/envelope grammar used by this engine's reader. No GPL compressor implementation was consulted or translated for this addition; this statement does not certify repository-wide provenance or assign a license.


AC18 header placement field offsets/interpretation reference pristine MIT ACadSharp
at commit `2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`:
- [DwgFileHeaderAC18.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/FileHeaders/DwgFileHeaderAC18.cs), SHA-256 `6df2a18a0f6d7383d3898c3d950c26e6005d0338a88f7083be47ad84bde93e66`.
- [DwgFileHeaderWriterAC18.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamWriters/DwgFileHeaderWriterAC18.cs), SHA-256 `53e1786cf99606977d45e0e45a13553130f53d622580e9d777a4c8f4d016b5df`.
MIT notice remains in licenses/ACadSharp-MIT.txt. Original-preserving field patching
and validation are implemented locally; this is not repository-wide clearance.

AC18 block-list rewriting uses the previously pinned pristine MIT DwgObjectReader/DwgObjectWriter layout references for the owned-count location and hard-owner entity-list semantics. Bit-span retention, encoding and validation are implemented locally in ac18_block_writer.cpp; existing MIT notice retained. No GPL block writer was translated.

Standalone AC1018 LINE creation uses the same pinned pristine MIT DwgObjectWriter common entity layout: explicit soft-pointer owner for mode 0, hard-pointer layer, BYLAYER flags and default properties. Implementation emits fresh records; it does not translate LibreDWG source. Standalone readback tests do not establish native whole-file addition compatibility.

## AC1018 header variable prefix and HANDSEED

`src/ac18_seed.cpp` follows the AC1018 prefix field ordering in pristine MIT
[DwgHeaderReader.cs](https://github.com/DomCR/ACadSharp/blob/2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797/src/ACadSharp/IO/DWG/DwgStreamReaders/DwgHeaderReader.cs),
SHA-256 `9d4cfa101b3c78f7984fcd585a0fbb040bc029cbc560066c1c2d2d5021e07c80`.
CMC ordering uses the already pinned `DwgStreamReaderAC18.cs`. Copyright (c)
2021 Albert Domenech; retain [MIT notice](licenses/ACadSharp-MIT.txt).
The independent implementation retains opaque variable bits and implements its
own bounded boundary validation and fixed-width patching. No LibreDWG source
was translated. Existing C# fixed-width preservation requirements were retained.

The standalone AC1018 LWPOLYLINE record creator in src/ac18_line_writer.cpp implements the inverse of our documented ac18_entity reader layout: flags, optional scalars, bounded counts, RD/DD vertices and BD bulge/width arrays. Its provenance remains the pinned pristine MIT entity layout above; no LibreDWG encoder or donor record is translated.

AC1018 LINEAR/ALIGNED dimension decoding follows the already pinned pristine MIT DwgObjectReader.cs common dimension, aligned point and trailing style/block handle layouts. Stored values (including raw flags, scale, insertion rotation and actual measurement) are retained without regeneration or display interpretation.

Standalone MTEXT creation follows the inverse of the documented independent AC1018 MTEXT reader layout (pinned pristine MIT DwgObjectReader.cs): raw codepage text, geometry/layout fields and hard-pointer STYLE. No LibreDWG writer or donor object is translated.

SFNT directory reader (2026-11-16): independently authored from Microsoft's OpenType file specification, https://learn.microsoft.com/en-us/typography/opentype/spec/otff (accessed 2026-11-16), data types and table directory sections. No sample checksum implementation or LibreDWG code was copied. Synthetic records are authored locally; real-byte tests use the existing bundled NotoSans-Regular.ttf without redistribution changes. This reader does not validate table payloads or render glyphs.

SFNT table checksums (2026-11-16): implemented independently from the Calculating Checksums section of the same Microsoft OpenType file specification. Uses bounded byte reads and big-endian word assembly; the published pointer-based example was not copied. The head adjustment exclusion and virtual zero padding follow the documented format rules.

The whole-file SFNT checksumAdjustment validation follows the same Microsoft OpenType Calculating Checksums specification and constant 0xB1B0AFBA; implementation is independently authored with bounded byte reads. No font writer or third-party checksum source was copied.

Unicode cmap formats 12/13 (2026-11-16): independently authored from Microsoft's OpenType cmap specification, https://learn.microsoft.com/en-us/typography/opentype/spec/cmap (accessed 2026-11-16). Synthetic sequential/constant group fixtures are authored locally. No LibreDWG or third-party decoder source was translated or copied. Unicode scalar validation and bounded glyph-count checks are local validation policy.

Unicode cmap format 4 (2026-11-16): independently authored from the Format 4 section of https://learn.microsoft.com/en-us/typography/opentype/spec/cmap. Uses bounded byte offsets rather than the specification's pointer expression. Synthetic mixed direct/indirect fixture is locally authored. No LibreDWG or third-party decoder implementation was copied.

SFNT Unicode integration (2026-11-16): encoding records and selection rules follow the Microsoft OpenType cmap specification already cited. maxp header/version and numGlyphs layout follow https://learn.microsoft.com/en-us/typography/opentype/spec/maxp (accessed 2026-11-16). Bounded parsing and selection implementation are locally authored; no third-party decoder implementation copied.

Horizontal metrics decoder (2026-11-16): independently authored from https://learn.microsoft.com/en-us/typography/opentype/spec/hmtx and https://learn.microsoft.com/en-us/typography/opentype/spec/hhea (accessed 2026-11-16). Synthetic metric fixtures are locally authored; no third-party decoder implementation copied.

Horizontal header integration (2026-11-16): head fields follow https://learn.microsoft.com/en-us/typography/opentype/spec/head, with hhea/maxp formats from previously cited Microsoft specifications. Independently authored bounded readers; no external implementation copied.

TrueType glyph locations (2026-11-16): independently authored from https://learn.microsoft.com/en-us/typography/opentype/spec/loca and previously cited head/maxp specifications. Synthetic loca fixtures are local; no third-party decoder source copied.

Simple TrueType glyph decoder (2026-11-16): independently authored from https://learn.microsoft.com/en-us/typography/opentype/spec/glyf, simple glyph headers/flags/coordinate sections. No third-party decoder source copied; hint instructions are retained opaque bytes and never executed.

Quadratic glyph paths (2026-11-16): independently authored from Apple's TrueType Reference Manual, Digitizing Letterform Designs, https://developer.apple.com/fonts/TrueType-Reference-Manual/RM01/Chap1.html (points, contours, implied midpoint and non-zero winding rules). No external path conversion implementation copied.

Composite glyph record decoder (2026-11-16): independently authored from the Composite glyph description/flags section of https://learn.microsoft.com/en-us/typography/opentype/spec/glyf. Records retain signed fixed-point values and instruction bytes; no third-party decoder or hint interpreter copied.

Recursive glyph assembly (2026-11-16): independently authored from the same Microsoft glyf composite transformation/point attachment/offset rules. Uses local bounded traversal and double design coordinates; no third-party assembly or hinting code copied.

MTEXT Unicode decimal digits (2026-11-16): the 37 BMP decimal-zero ranges in mtext_runs.cpp are derived from the decimal field of Unicode 13.0 UnicodeData.txt, https://www.unicode.org/Public/13.0.0/ucd/UnicodeData.txt. The UTF-16 integer contract is compared against the existing Kotlin/JDK parser. Unicode's copyright/permission notice retrieved from https://www.unicode.org/license.txt is retained in UNICODE-LICENSE.txt. No third-party parsing implementation was copied. Kelvin-sign matching is verified against the existing Kotlin case-insensitive font-name behavior. This notice does not assign a project license.

MTEXT placement whitespace (2026-11-16): Android Pattern documentation states Unicode character classes are always used, https://developer.android.com/reference/java/util/regex/Pattern. The White_Space ranges in mtext_layout.cpp follow Unicode 13.0 PropList.txt, https://www.unicode.org/Public/13.0.0/ucd/PropList.txt; see UNICODE-LICENSE.txt. Android-generated layout fixtures exposed the previous desktop-JDK ASCII assumption; the host oracle now explicitly selects Unicode whitespace when needed. No external regex implementation was copied.
