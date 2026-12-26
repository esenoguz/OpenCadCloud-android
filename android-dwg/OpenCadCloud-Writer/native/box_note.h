#pragma once
#include <stdio.h>

// The native UCS-2 input converter drops four-byte UTF-8. Escape supplementary
// characters as UTF-16 pairs for every version, and all non-ASCII for legacy DWG.
// Do this after wrapping so a pair still counts as one character.
static int cg_encode_box_text(const char *note, char *out, size_t capacity, int legacy) {
  const unsigned char *p = (const unsigned char *)note;
  size_t used = 0;
  while (*p) {
    unsigned lead = *p++;
    if (lead < 128) {
      if (used + 1 >= capacity) return 0;
      out[used++] = (char)lead;
      continue;
    }
    if (lead < 0xc2 || lead > 0xf4) return 0;
    unsigned extra = lead < 0xe0 ? 1 : lead < 0xf0 ? 2 : 3;
    unsigned code = lead & (0x3f >> extra);
    for (unsigned i = 0; i < extra; i++) {
      if ((*p & 0xc0) != 0x80) return 0;
      code = (code << 6) | (*p++ & 0x3f);
    }
    if ((extra == 2 && code < 0x800) || (extra == 3 && code < 0x10000) ||
        (code >= 0xd800 && code <= 0xdfff) || code > 0x10ffff) return 0;
    if (!legacy && code < 0x10000) {
      size_t bytes = extra + 1;
      if (used + bytes >= capacity) return 0;
      memcpy(out + used, p - bytes, bytes);
      used += bytes;
    } else if (code < 0x10000) {
      if (used + 7 >= capacity) return 0;
      snprintf(out + used, 8, "\\U+%04X", code);
      used += 7;
    } else {
      if (used + 14 >= capacity) return 0;
      code -= 0x10000;
      snprintf(out + used, 15, "\\U+%04X\\U+%04X", 0xd800 + (code >> 10), 0xdc00 + (code & 1023));
      used += 14;
    }
  }
  if (used >= capacity) return 0;
  out[used] = 0;
  return 1;
}

// At most 2048 UTF-8 bytes, doubled escapes and explicit line breaks.
static int cg_box_note(const char *source,char note[8192],unsigned *columns,unsigned *rows) {
  if(!source || strlen(source)>2048)return 0;
  // At worst two output bytes per input byte plus two empty-group braces
  // per 24 code points, comfortably below the caller's 8192-byte buffer.
  strcpy(note,"{\\fArial|b0|i0;\\W1;\\Q0;\\pxqc;");
  size_t pos=strlen(note); unsigned col=0, maxcol=0, lines=1;
  for(const unsigned char *s=(const unsigned char *)source;*s;s++) {
    if ((*s & 0xc0) != 0x80) {
      const int explicit_break = *s == '\n';
      if (explicit_break || col == 24) {
        note[pos++]='\\'; note[pos++]='P';
        // Match AnnotationGeometry: only a display wrap has an empty MTEXT
        // group. Braces in the user's text are escaped further below.
        if (!explicit_break) {
          note[pos++]='{';
          note[pos++]='}';
        }
        if (col > maxcol) maxcol = col;
        col = 0;
        lines++;
        if (explicit_break) continue;
      }
      col++;
    }
    if(*s=='\\'||*s=='{'||*s=='}')note[pos++]='\\';
    note[pos++]=*s;
  }
  note[pos++]='}';note[pos]=0; if(col>maxcol)maxcol=col;
  *columns=maxcol;
  *rows=lines;
  return maxcol>0;
}

static void cg_box_layout(Dwg_Entity_MTEXT *text,double w,double h,unsigned maxcol,unsigned lines) {
  text->text_height=fmin(w*0.8/(maxcol*1.2),h*0.8/(lines*1.8));
  text->attachment=5;
  text->rect_height=h*0.8;
  text->extents_height=lines*text->text_height*1.8;
  text->extents_width=maxcol*text->text_height*1.2;
}
