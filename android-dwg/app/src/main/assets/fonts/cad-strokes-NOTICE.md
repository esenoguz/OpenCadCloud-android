# Stroke font substitutes

Unmodified LibreCAD LFF font sources from commit
`2af4873798fe5e2b4119720c351fc66835cad5bc`:
https://github.com/LibreCAD/LibreCAD/tree/2af4873798fe5e2b4119720c351fc66835cad5bc/librecad/support/fonts

Each LFF retains its authors and license header. `standard.lff` is GPL v2 or
later; `romans.lff` and `simplex.lff` contain public-domain Hershey Latin glyphs
and GPL v2-or-later additions. See COPYING and LICENSE-LibreCAD.txt.

`romand.lff` (Roman Duplex) and `romant.lff` (Roman Triplex) are taken from the
same commit and retain their public-domain Hershey/Adam Radlowski headers.
They replace the generic Roman Simplex substitute for those two families.

These are explicitly identified substitutes, not the missing proprietary SHX
files. Original installed SHX outlines take precedence. Unsupported characters
continue through the existing bundled Unicode font pipeline.
