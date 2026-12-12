# Local ACadSharp corrections — 2026-11-17

## Unicode string length and content preservation

The subsequent TEXT/MTEXT fixture exposed signed 16-bit byte-length truncation in
`DwgStreamReaderAC21`: code-unit counts were doubled and cast back to short.
The reader now treats the encoded count as unsigned 16-bit and computes byte
length as an int. Variable text retains embedded NUL; terminated text removes
only its final terminator. Strict UTF-16 decoding rejects malformed sequences.
`DwgStreamWriterAC21` validates the corresponding count limit and encoding before
writing the field, rather than wrapping the count or replacing invalid characters.
These two edits are synchronized byte-for-byte with the web native snapshot.

Direct field fixtures cover 0, 1, 16384, 32768 and 65535 code units plus the next
field boundary, internal NUL, and oversize refusal before output. A long raw MTEXT
also survives full DWG write/read and Android NativeAOT/JNI transport. This is not
independent whole-document writer certification or visual text parity. The
TableStyle AUDIT issue below remains open. No deployment or APK switch occurred.

Upstream commit/license remain as recorded in dependencies.json; these are local
changes to the existing patched vendor, not an upstream version update. Copyright
and MIT notices are unchanged. The matching web native snapshot receives the same
two source edits; no server was restarted or deployed.

## Complex line-type labels

`IO/DWG/DwgStreamReaders/DwgObjectReader.cs`:

* R2007+ line-type string areas are decoded as UTF-16LE independent of the file
  codepage. The previous byte-terminator branch truncated an ASCII-leading label
  to its first character in the strict read/write fixture.
* R2007+ label offsets are UTF-16 code-unit indices; multiply by two when indexing
  the byte area. AutoCAD independently exposed a correlated reader/writer offset
  defect when a nonzero label offset dropped the first character.

`IO/DWG/DwgStreamWriters/DwgObjectWriter.cs`:

* Reserve the initial terminator so empty labels do not alias the first label.
* Encode modern offsets in code units; legacy offsets remain bytes.
* Use a local shape/offset variable rather than mutate the caller's Segment.
* Reject encoding failures or a label exceeding the fixed string area, rather
  than silently replace characters or point the label at another string.

The exception applies to newly generated temporary output. It is not authority to
write an original, bypass preservation gates or retry by removing unsupported data.
The container/commit/protected-reference algorithms are unchanged.

## Evidence and limits

The Android reader host tests now include 112 checks. Unicode complex-pattern
roundtrips cover AC1024/27/32. Empty-label separation and nonmutation cover
AC1015/18/24/27/32; oversized labels are explicitly rejected. The existing writer
regression passed layout/dictionary checks for AC1015/24/27/32.

AutoCAD 2023 read disposable copies of the AC1024/27/32 complex-pattern fixtures.
Its entity data reported the exact label character sequence:
`71 65 90 32 304 32 26085 26412 35486` (GAZ, Turkish dotted I, Japanese label).
The native Android x86_64 pattern probe also passed those three versions.

General AutoCAD AUDIT of an exploratory fixture reported 18 errors and an
AcDbTableStyle(2E) warning. A pre-change LINE-only baseline also reported 18 errors
and the same TableStyle warning. This is **not** a clean audit, proof all errors
are identical, or whole-document writing qualification. Default table generation
remains an explicit unresolved item before generic writer adoption. AC1021
generic writing remains unsupported; the protected container route stays required.

Evidence owner: Android `docs/ACADSHARP_ANDROID_TRANSITION.md` and ignored
`verification/acadsharp-linetype-*` logs. No original/customer drawing was opened
by AutoCAD, and no APK was repackaged or installed for this correction.


## TRACE identity preservation (2026-11-17)

Changed `Entities/Solid.cs`, `IO/DWG/DwgStreamReaders/DwgObjectReader.cs` and
`IO/DXF/DxfStreamReader/DxfSectionReaderBase.cs`. Upstream shared the SOLID
geometry class for TRACE but discarded the original type. `Solid.IsTrace` now
retains the discriminator (internal setter); ObjectType/ObjectName expose TRACE
when appropriate. DWG and DXF readers set it at the original dispatch boundary.
Existing writers already emit the object's type/name and shared corner layout,
so no writer algorithm or container/publication gate was replaced. Default SOLID
behavior is unchanged. Original upstream license/notices remain intact.

Android and web vendor copies are byte-identical. 281 Android managed checks
pass, including five-version DWG TRACE roundtrip and ASCII/binary DXF type/geometry
retention. Existing WriterRegression layout/dictionary cases pass AC1015/24/27/32.
Both Android NativeAOT ABIs build. Native x86_64 five-version surface fixtures
preserve TRACE as distinct kind 9 and verify six fill triangles, eighteen ordered
fill vertices and only the two SOLID boundary segments. Report:
`android-dwg/verification/acadsharp-reader-e9e91a2e414d4ef086cf4868b1a38cd5/report.json`.
No independent AutoCAD TRACE oracle, AC1021 writing qualification, deployment or
full-document losslessness claim is made. Originals/protected gates are unchanged.


## MTEXT column count retention (2026-11-17)

DwgObjectReader read the non-annotative MTEXT column count into a local but never
assigned TextColumnData.ColumnCount. Retain the decoded count before reading
width/gutter/options/heights. This fixes lost column identity/count without
changing writer bytes or preservation authority. Android and web vendor copies
receive the same one-line semantic patch. Managed AC1032 synthetic roundtrip now
asserts count=2, width=8, gutter=1 and heights 4.5/6.5. 359 transport checks and
WriterRegression AC1015/24/27/32 pass; both Android NativeAOT ABIs build.
The older annotative fixture did not serialize its in-memory columns; the new
non-annotative fixture explicitly proves actual DWG column payload. No general
annotative-column fidelity or AutoCAD audit claim is made.


## Opt-in raw block reference sequence (2026-11-17)

DwgReaderConfiguration.CaptureBlockReferenceOrder (internal, default false) retains
the raw R2004+ BLOCK_HEADER ownership sequence in CadBlockRecordTemplate while
leaving the existing HashSet unchanged. SelectedDonor opts in to verify exact
order and duplicate counts. Ordinary readers allocate no extra reference list.
Android and web copies of the three affected vendor files are byte-identical;
licenses retained. Six-version donor checks pass; R2004+ reversed/duplicated
sequences are rejected. Existing four-version WriterRegression passes with the
default reader configuration. This does not qualify complete DWG preservation.


## BLOCK_HEADER preview byte preservation (2026-11-17)

DwgObjectWriter.writeBlockHeader previously wrote a zero preview length even when
BlockRecord.Preview held bytes. It now writes the actual length and bytes, matching
the existing reader. Applied identically to Android and web vendor copies; license
unchanged. A nonempty binary preview fixture failed the new donor read-back gate
before the fix and passes afterward in all six supported section formats.
Full synthetic DwgWriter/DwgReader roundtrip preserves preview bytes and base point
for AC1015/AC1018/AC1024/AC1027/AC1032. AC1021 is section-only because the public
writer does not support its container. Four existing WriterRegression cases pass.
No independent CAD oracle or full-document losslessness claim.


## MTEXT stored extent retention (2026-11-17)

The primary MTEXT extent height/width fields were discarded by DwgObjectReader;
DwgObjectWriter wrote constants of zero. Retain them as VerticalHeight and
HorizontalWidth and emit those values. The later redundant fields are unchanged.
A nondefault 23.25 by 7.5 fixture reproduces read-back failure before the fix and
passes in all six section versions after it. Default-valued tests alone masked
the defect because both decoded properties kept their defaults. Android/web
reader and writer files are byte-identical; upstream notices retained.
409 reader transport/source-protection checks pass. This is stored-value retention,
not font measurement/recalculation, independent CAD validation or release approval.


## Raw block name/attribute flag for donor checks (2026-11-17)

The opt-in CaptureBlockReferenceOrder path additionally retains the raw
BLOCK_HEADER name and HasAttributes bit in its template. Default readers are
unchanged. SelectedDonor compares these fields and stored anonymous/xref flags;
anonymous and layout name normalization follows the existing DWG writer rules.
Both vendor files match between Android and web. Six-format donor tests reject
altered raw name and attribute bit; no full source-preservation claim.


## Explicit sparse donor serialization (2026-11-17)

Added internal WriteSelected for the separate OpenCadCloud donor path. It emits
selected block headers, block boundaries and supported block-owned entities only,
retains full block reference context and legacy previous/next entity links, and
rejects missing objects, unsupported contexts and extra emitted records. Normal
Write is unchanged; writeBlockHeader's preserveReferences flag defaults false.
This avoids reserializing unrelated entities or referenced dictionaries/tables.
Selected table controls/layers are not yet implemented and fail explicitly.
Android/web source matches. Six-format donor checks and four-format normal writer
regressions pass. A 64KiB unrelated MTEXT does not prevent a selected line from
fitting a 4KiB serialized budget. This is not an overall heap or speed benchmark.


## Sparse layer/control records and viewport-freeze fix (2026-11-17)

WriteSelected now emits individual layers, layer control and block control without
serializing every table entry. Existing Write retains default entry emission.
writeLayer previously wrote the FrozenNewViewports bit from Frozen; corrected the
source flag. A nondefault fixture reproduced failure before the correction; all
four Frozen/FrozenNewViewports combinations pass in six section versions afterward.
Android/web source is identical. Four normal WriterRegression cases pass.
Material/plot-style pointer preservation and raw table-reference order are still
separate donor qualification obligations; this is not complete writer clearance.


## Layer plot-style/material references (2026-11-17)

writeLayer previously emitted zero for plot-style and material references. It now
writes PlotStyleName and the assigned Material handle. CadLayerTemplate.build now
retains the plot-style handle and binds an available material object instead of
ignoring both. Android/web files match. Six-version donor checks with nonzero
plot-style (and AC1021+ material) references pass; five complete DWG roundtrips
verify the restored bindings. Existing four-version writer regression passes.
Missing/unresolved material objects remain a separate source-preservation concern.


## Optional raw table reference order (2026-11-17)

The donor-only CaptureBlockReferenceOrder flag now also retains the raw generic
table-control entry sequence. Normal readers keep the existing set without an
extra list. SelectedDonor checks exact layer/block table order and duplicate count,
plus membership and model/paper handles. Android/web files match. Six-format donor
checks pass with reversed/duplicate layer sequence refusals; five existing full
DWG roundtrips in the same harness exercise default reading. No save-path switch.


## Retain unresolved layer material handles (2026-11-17)

Layer now retains a private raw material handle when a read reference cannot be
resolved. The builder records it before attempting object binding; the writer uses
the resolved object's current handle or that raw handle. Explicitly assigning
Material=null clears the retained handle. No synthetic material object is created.
Android/web source matches. AC1021+ sparse fixtures preserve a nonzero unresolved
handle; AC1024/27/32 full DWG read-back then sparse rewrite preserves it, and
explicit clearing removes it. Evidence in Android verification/acadsharp-unresolved-
material.log. This does not validate the referenced object or repair input damage.


## Sparse deletion reference projection (2026-11-17)

WriteSelected accepts an optional bounded omission set for block member/control
references. It rejects missing identities, selected/omitted overlap and model/paper
space removal. Normal Write calls supply no omission set. Block/control data is
serialized with filtered references without removing source objects from their
collections. Android SelectedDonor derives omissions from the annotation policy
and checks projected order on raw read-back for six signatures. This is not a
complete deletion transaction or AC1015 neighbor-link patch. Android/web vendor
source matches; evidence: Android verification/acadsharp-deletion-donor.log.


## Preserve original BLOCK_HEADER names in sparse writes (2026-11-17)

Raw block-header names are retained through document name normalization, bound to
the resulting semantic name and anonymous state. Sparse writes use that raw name
while the binding is unchanged; explicit rename/anonymous changes invalidate it.
Normal full Write behavior is unchanged. Reader capture retains an existing string
reference rather than allocating a second string. Android/web four-file patch matches.
Synthetic five-version original records still match bytes; existing Android source
capture now passes the name check, but eight raw record differences remain and are
not certified as lossless. Evidence: Android verification/acadsharp-original-block-name.log.

## Preserve common entity plotstyle and shadow fields (2026-11-17)

Entity retains internal DWG shadow flags, plotstyle mode and raw plotstyle handle.
The reader previously discarded these; the writer emitted defaults. Both sparse
and full writes now retain their read values. Unresolved plotstyle references are
kept as raw handles without creating replacement objects. New entities retain
zero defaults. Existing schema version conditions remain: plotstyle AC1015+,
shadow AC1021+. This does not add a public editing API or resolve target objects.
Android donor read-back checks the three fields. Six section versions and five
full-file fixtures preserve a nonzero unresolved plotstyle handle; supported
versions preserve nonzero shadow flags. Changed handles/modes/shadow values are
rejected in negative checks. Evidence: Android verification/acadsharp-plot-shadow.log.
Three vendor files synchronized to web; its managed build passes with 37 warnings,
zero errors (verification/acadsharp-plot-shadow-web.log). No deployment or APK build.
Visual-style references and raw material mode retention remain separate gaps.

## Preserve entity material modes and visual-style references (2026-11-17)

Entity now retains the raw two-bit material mode and unresolved material handle.
Resolved material objects remain authoritative; explicit Material assignment clears
the retained raw binding. Clone retains an unresolved binding, while explicitly
clearing the clone removes it. DWG read/write carries the mode without substituting
ByLayer for ByBlock or a reserved raw mode. The three AC1024+ visual-style handle
slots are nullable, preserving absent versus present-zero references. No target
object is synthesized and no renderer semantics are changed.

Android donor read-back checks these fields. Tests cover all raw material modes,
unresolved handles through full read/build/sparse rewrite, clone and explicit clear,
nonzero visual handles and present-zero handles. Mutation of presence/target is
rejected. Six section-version checks, five full-file roundtrips and the Android
annotation oracle pass (verification/acadsharp-material-visual.log). The matching
three vendor files were deliberately synchronized to web; managed build passed
with 37 warnings, zero errors (verification/acadsharp-material-visual-web.log).
These are bounded field-preservation tests, not general DWG or release qualification.
No APK rebuild, public save routing change or deployment occurred. Edited-delta and
container proof integration remain outstanding.

## Optional polyline encoding boundaries (2026-11-17)

Internal CaptureEntityEncoding records raw LWPOLYLINE flags/counts and payload-relative
geometry/coordinate/end bit positions on its raw template. Default readers allocate
no trace record. Android baseline qualification uses this to distinguish alternate
coordinate encodings while comparing protected bit regions. Reader semantics and
writer output are unchanged by this three-file vendor patch. Android/web files
match; web managed build passes with 37 warnings, zero errors (Android verification/
acadsharp-coordinate-trace-web.log).

## Preserve table constructors for NativeAOT (2026-11-17)

Table<T> now declares PublicConstructors metadata requirements on T because
CreateDefaultEntries uses Activator.CreateInstance with the entry name. Without
this annotation Android writer NativeAOT trimmed AppId constructors and the first
managed update failed. Matching vendor file synchronized to web; managed web build
passes (37 warnings, zero errors). Android preview build and isolated-service update
now pass. Additional unrelated reflection/trim warnings remain; this is not blanket
NativeAOT qualification. Evidence: Android verification/acadsharp-table-constructors-
{build,web,device}.log.

2026-11-17: Optional CaptureEntityEncoding now also records explicit pre-2004
previous/next handle bit spans on CadEntityTemplate. Default reads retain no
spans. Android uses these to validate source-derived AC1015 deletion link patches;
implicit links are not yet supported by that new path. Synchronized to web.
2026-11-17: Pre-2007 BLOCK_HEADER reads retain raw name bytes including terminal NUL in the existing semantic-name-bound field. Generic text normalization is unchanged. Sparse preservation no longer drops that byte. Negative name lengths reject. Android/web synchronized; scoped regression and web build passed.

### 2026-11-17 — Exact UTF-16 terminal-NUL check

DwgStreamReaderAC21.ReadTextUnicode now checks the final UTF-16 code unit directly.
Culture-sensitive EndsWith("\0") can treat NUL as ignorable and report a match
for nonterminated strings, incorrectly dropping the last character. The fix
preserves nonterminated DSTYLE, embedded NULs and Unicode/surrogate pairs while
still stripping one actual terminal NUL. Synchronized intentionally to Android
and web vendor snapshots. No upstream license or attribution change.

### 2026-11-17 — Preserve unchanged EED Unicode termination

R2007+ ExtendedDataString retains whether its source Unicode field had a terminal
NUL, bound to the decoded value. Writer preserves this form only while that value
is unchanged; new/edited values keep the existing terminated writer form. Strict
Unicode decoding and checked 16-bit output length remain. This removes the two
extra bytes previously added to nonterminated legacy DSTYLE fields. Shared vendor
reader, writer and typed string changes were intentionally synchronized to web.

### 2026-11-17 — Retain dimension DWG flags1 bits

Dimension stores the original DWG flags1 byte. Reader retains it and writer
preserves every bit except bit zero, which is derived from the editable
IsTextUserDefinedLocation property. This preserves legacy bit1 and unknown upper
bits without conflating this byte with public DXF dimension flags. Synced to web.

### 2026-11-17 — Explicit transaction collection ordering

CadObjectCollection.SetEnumerationOrder is an internal exact-permutation helper.
It rejects missing/duplicate/foreign entries, rebuilds HashSet enumeration and
checks the resulting order without collection events or document reassignment.
This prevents removed-slot reuse from repositioning a newly appended annotation
INSERT during Android legacy-pair promotion. Default collection APIs are unchanged.
Android adjacent/interleaved promotion and invalid permutation/event tests pass
across six section versions; shared web managed build passes (37 warnings).

### 2026-11-17 — Optional AC1015 implicit-link locations

CadEntityTemplate/DwgObjectReader capture no-links bit and implicit-link insertion
position only when CaptureEntityEncoding is enabled. Normal decoding unchanged.
Three-consecutive-entity regression verifies explicit endpoints and implicit middle;
Android managed suite and web scoped build pass. Does not enable link rewriting.

## Polyface child appearance preservation (2026-11-17)

CadPolyLineTemplate now suspends MatchVerticesEntityProperties only while
attaching decoded polyface children, restoring the setting in finally. Previously
OnAdd called MatchProperties and overwrote an explicit face ACI1 with parent
ByLayer256. The DWG roundtrip regression preserves signed hidden-edge index-2
and child appearance. Defaults for newly authored polylines are unchanged.
Synchronized this narrow template fix to web native/markup-writer after checking
its source matched the Android pre-change version. No deployment or binary claim.

## AC1015 polyface child-chain order (2026-11-17)

DwgObjectWriter.Entities declared vertex-then-face first/last references but passed
face-then-vertex children to writeChildEntities. AC1015 traversal therefore reached
the vertex chain end before either face. Emit vertices then faces consistently.
The regression retains four vertices and two separately styled faces, signed edge
indices and triangle zero fourth index across AC1015/18/24/27/32. PASS888 managed
checks. AutoCAD2023 independently opens corrected AC1015 and reports4 vertices,
2 faces, signed indices1,-2,3,4 and-1,3,4,0,ACI1/3 and PolyfaceDetail layer.
This is narrow synthetic writer evidence, not general protected-write clearance.
Narrow correction synced to web after verifying other file contents match.

### Preserve LEADER associated annotation handles (2026-11-17)

`DwgObjectWriter.Entities.cs::writeLeader` wrote a null hard pointer for group
340 even when AssociatedAnnotation was present. It now writes that entity
reference. Five DWG version roundtrips preserve MTEXT identity, text and stored
extents, and the reader transport retains the annotation handle. AutoCAD 2023
independently opened the AC1032 fixture and resolved the LEADER's 340 reference
to its MTEXT. Existing source protection policy is unchanged. Shared web vendor
copy synchronized after confirming its only difference was this one-line fix.

### Preserve MLINE source segments during clone (2026-11-18)

`MLine.Vertex.Clone` used MemberwiseClone then cleared clone.Segments, which was
still the source's list. This erased the original segments before iteration and
returned an empty clone. Allocate a new segment list before deep-copying both
parameter collections. Regression checks cover source preservation, retained
coordinates/parameters, nested-list identity and subsequent independent mutation.
The corresponding web vendor file was synchronized after confirming this was
its only difference. This is an in-memory clone fix, not DWG serialization or
full MLINE rendering qualification.

## Apache-2.0 Reed–Solomon encoder replacement — 2026-11-18

Ac21ReedSolomonZxing.cs now supplies the existing encoder API through the pinned,
unmodified ZXing.Net three-file subset. Historical Ac21ReedSolomon.cs remains in
place but is excluded from active production/test Compile items (except the
isolated candidate comparison oracle). Byte order, interleaving, padding and
bounds contracts are preserved. COPY/author notices, source hashes and dependency
pin are in managed/vendor/ZXing.ReedSolomon; package notices are retained separately.
183 vector/bounds comparisons, production AC21 codec tests, Android both-ABI builds
and a clean AC1021 protected update with independent AutoCAD AUDIT 0/0 pass.
This does not clear unrelated shared native/font origins or authorize deployment.

## Raw saved proxy graphics retention — 2026-11-18

The pinned upstream MIT sources and original notices are retained. Local edits
in Entity, CadEntityTemplate and ProxyGeometryReader retain the original proxy
packet as an internal ReadOnlyMemory<byte> without a second byte copy and validate
the total length, record count and every record boundary before typed parsing.
Upstream's typed reader still skips unknown command types; this list is explicitly
NOT a completeness indicator. Android's separate raw payload transport carries
all bytes and the raw record count even when the typed list is empty. A framing
marker means only complete framing, not a promise of renderability. Native command
parsing must consume each admitted record completely; unknown commands fail scene
publication with their type/ordinal. ReaderSession applies an aggregate64MiB
retained-packet limit. Existing writer/save preservation checks are unchanged.

The same change closes an edit-gate gap: HasProxyGeometries now includes raw
packets even if upstream parsed zero records. Rendering transport uses a separate
internal HasParsedProxyGeometries flag for existing typed entities, so raw-only
cached bytes do not newly turn authoritative typed lines into unsupported proxy
geometry. Unknown raw entities use explicit kind25.

The DWG writer now validates and writes retained raw packets first, preserving
unknown commands exactly. It does not regenerate a partial typed list over raw
source bytes. Freshly generated typed proxy packets also fix an upstream total
size calculation: chunks already contain their four-byte type, so the outer
length adds four bytes for each size field, not eight. Original MIT notices and
upstream pin remain unchanged. Focused writer-policy/raw-roundtrip tests accompany
these changes; protected source-container checks remain mandatory.

Raw replay is additionally bound to the captured source DWG version and header
codepage. Missing provenance or changed target version/codepage is rejected,
including generic vendor writer calls; no partial typed regeneration is used as
a fallback. Internal synthetic fixtures must declare their intended provenance.

## Saved proxy layer ordinals — 2026-11-18

Layer-control entry order is captured directly from the DWG handle sequence,
independently of dictionary/hash-set enumeration. One immutable array is retained
on LayersTable and shared by raw-proxy origin metadata. A new append-only
proxy-layer-reference ABI carries owner/block, original uint32 ordinal and resolved
layer handle. The native importer verifies the exact set of referenced ordinals,
owner identity, completeness, no duplicates, and allocation limits before attaching
on/frozen visibility. The raw graphics bytes remain untouched.

Raw-first generic DWG writing also checks each referenced original ordinal against
the layer order actually emitted by writeTable. Reordered/missing binding refuses
rather than copying byte-identical graphics with a changed meaning. Only referenced
ordinals matter; unrelated appended layers do not invalidate existing bindings.
