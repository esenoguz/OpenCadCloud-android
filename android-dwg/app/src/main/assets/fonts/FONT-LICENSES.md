# Bundled fonts

The six TrueType fonts use the SIL Open Font License 1.1. Each font retains its embedded attribution. The following paths are relative to this directory.

## Noto Sans families

These four files match the corresponding files under [hinted/ttf](https://github.com/notofonts/noto-fonts/tree/ffebf8c1ee449e544955a7e813c54f9b73848eac/hinted/ttf) at commit ffebf8c1ee449e544955a7e813c54f9b73848eac. Each upstream subdirectory has the family name before the filename's hyphen.

| File | Embedded copyright | License |
| --- | --- | --- |
| NotoSans-Regular.ttf | Copyright 2015-2021 Google LLC. All Rights Reserved. | OFL.txt |
| NotoSansHebrew-Regular.ttf | Copyright 2019 Google Inc. All Rights Reserved. | NotoSansHebrew-LICENSE.txt |
| NotoSansSymbols-Regular.ttf | Copyright 2016 Google LLC. All Rights Reserved. | OFL.txt |
| NotoSansSymbols2-Regular.ttf | Copyright 2017 Google Inc. All Rights Reserved. | NotoSansSymbols2-OFL.txt |

## Emoji and CJK

NotoEmoji-NOTICE.txt identifies the unmodified monochrome font and its source. NotoEmoji-OFL.txt contains its license. The license digest in the notice uses LF line endings.

OpenCadCloudCJKFallback-Regular.ttf retains the internal family name Bimofis CJK Fallback. See noto-cjk-notice.txt for its Noto Sans SC source and modifications and noto-cjk-OFL.txt for its license.

## Stroke fonts

See cad-strokes-ACTIVE-NOTICE.md for the Relief SingleLine derivatives under the OFL and the public-domain declarations for the two Roman sources. Relief-AUTHORS.txt and Relief-OFL.txt accompany the modified font data. The assetHashes in cad-strokes-provenance.json use LF for the two Relief texts and both LFF files. The retainedSha256 fields record the CRLF copies of the LFF files.

The earlier bundle identified by baselineSha256 is absent from these assets. The three historical notices cited in the active notice are archived under verification/legacy-font-notices in the source tree.

## SHA-256 of bundled TrueType files

```
b85c38ecea8a7cfb39c24e395a4007474fa5a4fc864f6ee33309eb4948d232d5  NotoSans-Regular.ttf
a7fa16fffb27bedb060a0866267c29e9859aeb9c21cc33f5b3aaf6eb062eca85  NotoSansHebrew-Regular.ttf
8f02f31959bbdf6061547a188248e13f84dc5fdd940326ec494675f453f072bb  NotoSansSymbols-Regular.ttf
630846d528dbe4c4981370a4d0a9475a1fd1491a129bb411f8e157cdb5de13c6  NotoSansSymbols2-Regular.ttf
de6c18832938afc99caf132b39d6a30a19bac7f2e812e28db2535b4608d27551  NotoEmoji-Variable.ttf
0ee0089fa11db3142bca8f6f2b8aa060c1567e788020aadb6423377f861d212d  OpenCadCloudCJKFallback-Regular.ttf
```
