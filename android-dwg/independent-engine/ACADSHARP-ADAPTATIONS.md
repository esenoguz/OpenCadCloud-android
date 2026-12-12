# ACadSharp adaptations

The owner authorized MIT reuse on 2026-11-16. This core contains adapted material;
it is not represented as wholly original implementation.

- Upstream: https://github.com/DomCR/ACadSharp
- Revision: `2c5ca2cefffbb18ae46be71ce4ea2a81d7d9e797`
- Source: `src/ACadSharp/IO/DWG/DwgStreamReaders/DwgLZ77AC21Decompressor.cs`
- Source SHA-256: `4E3D55AB0FB70673F623638523E22788A3AA45A90A2F6C7E892DD81CD5F02D73`
- License: [MIT notice](third-party/ACadSharp-LICENSE), Copyright (c) 2021 Albert Domenech.
- Adapted files: `src/ac21_decompression.cpp`, `src/ac21_literal_permutation.inc`.

The literal copy delegates were expanded into index permutations. Instruction
decoding follows the pinned upstream implementation. C++ uses local state,
checked reads/back references, an exact expected output length, a 64 MiB maximum,
owned atomic output and cancellation. Malformed-input behavior intentionally
differs from unchecked upstream reads. No local compressor modifications or
LibreDWG-derived Reed-Solomon source were incorporated.

Retain this notice and the full MIT license in distributions containing these
adaptations. This is source-level attribution, not a legal clearance of the
entire application or a complete AC1021 container implementation.

## AC1021 interleave order

`src/ac21_codewords.cpp` adapts the indexing in `DwgReader.reedSolomonDecoding`
from the same pinned revision, `src/ACadSharp/IO/DwgReader.cs`, SHA-256
`BE1FFC64E9F0A84DC951D2AD4C8C341B02163B67E73E4A763C2CB03DFA74AA49`.
The upstream method extracts payload without checking/correcting RS errors.
The adaptation retains complete 255-symbol codewords, including parity, and
checks exact input size and allocation limits. Extraction itself is not an RS
verifier; the separate syndrome implementation below supplies error detection.

`src/ac21_metadata.cpp` adapts the 34-field metadata order and compressed envelope
layout from the same pinned DwgReader.cs. The C++ parser retains all raw fields,
requires exact decoded/envelope lengths and safely handles the signed length.
CRC and RS verification are explicitly separate; parsed metadata is not trusted.

`src/ac21_page_map.cpp` adapts size/signed-ID record order and cumulative physical
page placement from the same DwgReader method. It preserves ID sign and 64-bit
values, rejects duplicate absolute IDs, invalid sizes and out-of-file spans,
and reports absolute offsets including the 0x480 origin. Integrity remains separate.

`src/ac21_section_map.cpp` adapts section/page field order from that same
DwgReader method. Unlike upstream name normalization, exact UTF-16 code units,
unknown header fields and unnamed sections are retained. Length/count budgets
are checked before allocation. Semantic ID/range/integrity validation is separate.

The later verify_ac21_codeword routine is a separate syndrome implementation,
not adapted from ACadSharp's payload extraction. Field polynomials are format
facts from ODA Open Design Specification 5.4.1, section 5.13:
https://www.opendesign.com/files/guestdownloads/OpenDesign_Specification_for_.dwg_files.pdf
System/data polynomials are 0x169/0x11d; roots 1..16/1..4 are evaluated in GF(256)
with reversed codeword traversal. System convention was checked against all three
header codewords of the authored 2007.dwg prefix fixture. This is detection only,
not correction. Subsequent authored-fixture checks also exercise encoded data
pages with the data polynomial and reject a corrupted encoded data page.

`src/ac21_system_page.cpp` adapts getPageBuffer's alignment, correction-factor
and codeword count calculations from the pinned DwgReader.cs. It uses bounded
64-bit arithmetic, exact source reads and rejects nonzero syndromes before LZ
expansion. Compressed data is retained for separate CRC checks. Repeated-data
semantics and full recovery are not certified by this adaptation.

read_ac21_data_page in src/ac21_system_page.cpp adapts getSectionBuffer21's
encoding-4 alignment/interleave and compressed-vs-raw selection. It additionally
checks complete RS(255,251) codewords and physical allocation bounds. Unknown
encoding is rejected; compressed bytes remain available for future CRC checks.

Decoded-header CRC verification in ac21_metadata.cpp is independently implemented
from format facts in ODA specification 5.4.1 sections 5.2.1.2 and 5.12, not copied
from ODA sample implementation or local GPL-derived code. It uses bitwise
ECMA-182 polynomial evaluation, UpdateSeed2 arithmetic modulo 2^64, pair order
6,7,4,5,2,3,0,1 per eight-byte block, a zeroed final CRC field and final complement.
The RS decoding entry point requires this CRC to match before returning metadata.
This does not verify the compressed envelope, header tail, map or data-page CRCs.

System-map CRC verification in ac21_system_page.cpp is independently implemented
from ODA format facts (sections 5.2.1.1, 5.3 and 5.12): reflected polynomial
0x95ac9329ac4bc9b5, recursive byte ordering, UpdateSeed1 modulo-2^64 arithmetic,
no final complement. No ODA sample code or GPL-derived implementation is copied.
Both map CRC pairs use the decoded header CrcSeed. Checking the redundant encoded
seed fields remains separate and incomplete. The authored fixture verifies all
four stored CRCs and rejects individual byte mutations in their input buffers.

Data-page checksum verification is an independent modular-sum implementation
using the R2007 format facts in ODA section 5.4.1. The bounded, cancellable routine
reduces sums per byte instead of copying the published chunked sample code.
The checked data-page entry point requires the compressed payload mirrored CRC
and decoded payload checksum, using the explicit unencoded file seed. Existing
raw extraction remains marked uncertified for diagnostic callers. Authored-fixture
coverage includes all 15 pages, changed checksum/CRC values, three decoded-byte
mutations per page and stored-page corruption for both available encoding modes.

paged_layer.cpp adapts the field order and version gates of readLayer and common
non-entity fields in pinned upstream DwgObjectReader.cs, SHA-256
818228CBAAD86ADD8F43F743C948909E9622AC1D62A5A06C299650BBE4242AC4.
The adaptation preserves raw packed flags, color fields, UTF-8 names and all
references rather than applying upstream color/name normalization. Bounds,
shared text/reference budgets and cancellation are locally enforced. The MIT
notice accompanies the source. Current real-file coverage is AC1021 only;
2010/2013/2018 layer-specific qualification remains required.

read_paged_insert in paged_entity.cpp adapts readInsertCommonData and
readInsertCommonHandles from the same pinned DwgObjectReader.cs reviewed for
paged_layer. It preserves compact scale variants, transform values, block and
attribute references without normalizing geometry. Local checks reject nonfinite
values, invalid block identity, excess attributes and unconsumed streams.
The existing source-level MIT layout reference and bundled notice apply.

paged_block.cpp adapts readBlockHeader and common non-entity fields from the same
pinned pristine DwgObjectReader.cs. It preserves original name/path/description,
packed xref word, flags, base point, preview span, units/scaling and references,
including non-model block names upstream does not assign here. Local checks bound
text/reference work and require complete streams. Source carries the MIT notice.

read_paged_block_control adapts readBlockControlObject/readDocumentTable field
order from the same pinned MIT DwgObjectReader.cs. Raw common associations and
table entries are retained, with explicit model/paper references and complete
stream checks. No block names are used to infer these roots.

paged_linetype.cpp adapts readLType/common fields from pinned DwgObjectReader.cs.
The text-bearing flag is 2, verified against the same revision's
src/ACadSharp/Tables/LinetypeShapeFlags.cs (source comments swap the descriptions).
It retains optional 512-byte text storage and raw Ac15Dash fields/style handles;
no complex segment is silently simplified. Unicode names/description use bounded
separate streams. Current authored fixture has zero-dash built-in types only.

read_paged_round adapts readArc/readCircle field order from the same pinned MIT
DwgObjectReader.cs: center, radius, thickness, extrusion and optional arc angles.
It retains original angles and rejects invalid radii rather than applying the
upstream epsilon replacement. Shared common-entity and separate-stream gates
apply to all AC1021/24/27/32 records. Synthetic bit fixtures cover these readers;
CAD-authored round-entity and renderer qualification remains outstanding.

read_paged_polyline uses the pinned pristine DwgObjectReader.cs readLWPolyline
field order, sharing our existing independent AC1015 decoding rules. It retains
raw flags, signed bulges, vertex IDs, explicit array lengths, widths, elevation,
extrusion and thickness. Unlike upstream's caught-exception partial template,
invalid or truncated records reject atomically. Every variable array is bounded
and has cancellation checkpoints; unknown flag bits reject explicitly.

read_paged_ellipse follows readEllipse in the same pinned pristine MIT reader:
WCS center and semi-major axis, normal, ratio and eccentric-anomaly parameters.
It uses our own complete-stream and finite/range validation. Placement reuses
the existing independent AC1018 affine conic construction and plane check;
ellipse WCS fields are not incorrectly reinterpreted as OCS circle coordinates.

read_paged_text_entity adapts the R2000-plus field order of readCommonTextData
from the same pinned pristine MIT DwgObjectReader.cs, using the separate paged
Unicode stream for AC1021/24/27/32. It retains all data flags and omitted-field
defaults, generation/alignment values and STYLE reference. Stream exhaustion,
finite values, positive size, alignment ranges and style graph binding are our
explicit validation gates; no font substitution or layout is performed here.

read_paged_mtext adapts readMText from the same pinned pristine MIT
DwgObjectReader.cs for AC1021/24/27/32. It retains Unicode text, spacing,
background CMC names and raw transparency, and the AC1032 annotation flag,
redundant placement fields and column metadata that upstream may discard.
Own validation enforces complete streams, finite geometric scalars, bounded
UTF-8 names/column counts, cancellation and no partial result on failure.
This decoding does not implement column layout or annotation-context selection.
