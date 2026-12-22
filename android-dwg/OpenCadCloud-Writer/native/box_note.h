#pragma once
// At most 2048 UTF-8 bytes, doubled escapes and explicit line breaks.
static int cg_box_note(const char *source,char note[8192],unsigned *columns,unsigned *rows) {
  if(!source || strlen(source)>2048)return 0;
  // Explicit UTF-8-safe line breaks, escaped MTEXT controls, conservative fitting.
  strcpy(note,"{\\fArial|b0|i0;\\W1;\\Q0;\\pxqc;");
  size_t pos=strlen(note); unsigned col=0, maxcol=0, lines=1;
  for(const unsigned char *s=(const unsigned char *)source;*s;s++) {
    if ((*s & 0xc0) != 0x80) {
      if (*s=='\n' || col==24) {
        note[pos++]='\\'; note[pos++]='P';
        if(col>maxcol)maxcol=col; col=0; lines++;
        if(*s=='\n')continue;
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
