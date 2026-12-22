void straight3(Mat m,BITCODE_3BD a,BITCODE_3BD b){auto u=transform(m,{a.x,a.y,a.z}),v=transform(m,{b.x,b.y,b.z});line({},u.x,u.y,v.x,v.y);snap({},u.x,u.y,0,u.z);snap({},v.x,v.y,0,v.z);snap({},(u.x+v.x)/2,(u.y+v.y)/2,1,(u.z+v.z)/2);}
// Native equivalents of the web/ezdxf decomposition paths. Included inside Scene.
void face(Mat m,const std::vector<BITCODE_3BD>& points){
 if(points.size()<3)return;
 for(size_t i=2;i<points.size();i++){auto a=transform(m,{points[0].x,points[0].y,points[0].z}),b=transform(m,{points[i-1].x,points[i-1].y,points[i-1].z}),c=transform(m,{points[i].x,points[i].y,points[i].z});triangle({},a.x,a.y,b.x,b.y,c.x,c.y);}
}
void mesh(Dwg_Object* o,Mat m){
 std::vector<BITCODE_3BD> points;std::vector<Dwg_Entity_VERTEX_PFACE_FACE*> faces;
 auto v=get_first_owned_subentity(o);unsigned guard=0;
 while(v&&guard++<=dwg->num_objects){
  if(v->fixedtype==DWG_TYPE_VERTEX_MESH||v->fixedtype==DWG_TYPE_VERTEX_PFACE||v->fixedtype==DWG_TYPE_VERTEX_3D)points.push_back(v->tio.entity->tio.VERTEX_3D->point);
  else if(v->fixedtype==DWG_TYPE_VERTEX_PFACE_FACE)faces.push_back(v->tio.entity->tio.VERTEX_PFACE_FACE);
  v=get_next_owned_subentity(o,v);
 }
 if(o->fixedtype==DWG_TYPE_POLYLINE_PFACE){
  for(auto f:faces){std::vector<BITCODE_3BD> q;bool valid=true;for(auto index:f->vertind){if(index==0)break;int n=std::abs(int(index));if(n<1||n>int(points.size())){valid=false;break;}q.push_back(points[n-1]);}if(valid)face(m,q);else skipped["PFACE_invalid_index"]++;}
 }else{
  auto p=o->tio.entity->tio.POLYLINE_MESH;size_t rows=p->num_m_verts,cols=p->num_n_verts;
  if(rows<2||cols<2||rows>points.size()/cols){skipped["MESH_invalid_grid"]++;return;}

  size_t nr=rows-((p->flag&1)?0:1),nc=cols-((p->flag&32)?0:1);
  for(size_t r=0;r<nr;r++)for(size_t c=0;c<nc;c++)face(m,{points[r*cols+c],points[((r+1)%rows)*cols+c],points[((r+1)%rows)*cols+(c+1)%cols],points[r*cols+(c+1)%cols]});
 }
}
void arrow(Mat m,CadVector at,CadVector toward,double size,BITCODE_H handle,Dwg_Object_LAYER* layer){
 double length=hypot(toward.x-at.x,toward.y-at.y);if(!std::isfinite(size)||size<=0||length<1e-12)return;
 double dx=(toward.x-at.x)/length,dy=(toward.y-at.y)/length;
 auto b=handle?dwg_ref_object(dwg,handle):nullptr;
 if(b&&b->fixedtype==DWG_TYPE_BLOCK_HEADER){auto base=b->tio.object->tio.BLOCK_HEADER->base_pt;Mat t{-dx*size,-dy*size,dy*size,-dx*size,at.x,at.y};t.x-=t.a*base.x+t.c*base.y;t.y-=t.b*base.x+t.d*base.y;auto savedInk=ink;block(b,mul(m,t),ink,layer);ink=savedInk;}
 else {double bx=at.x+dx*size,by=at.y+dy*size,w=size/6;triangle(m,at.x,at.y,bx-dy*w,by+dx*w,bx+dy*w,by-dx*w);}
}
void leader(Dwg_Entity_LEADER* p,Mat m,Dwg_Object_LAYER* layer,uint32_t blockColor){
 if(!p->points||p->num_points<2||p->num_points>100000){skipped["LEADER_invalid"]++;return;}
 auto styleObject=p->dimstyle?dwg_ref_object(dwg,p->dimstyle):nullptr;
 auto style=styleObject&&styleObject->fixedtype==DWG_TYPE_DIMSTYLE?styleObject->tio.object->tio.DIMSTYLE:nullptr;
 double scale=style&&style->DIMSCALE!=0?style->DIMSCALE:1;
 double size=style?style->DIMASZ*scale:p->dimasz;
 if(style)ink=resolve(style->DIMCLRD,ink,blockColor);
 std::vector<CadVector> vertices;for(unsigned i=0;i<p->num_points;i++)vertices.push_back({p->points[i].x,p->points[i].y,p->points[i].z});
 if(p->annot_type==0&&p->hookline_on&&p->box_width>0&&(!style||style->DIMTAD!=0)){
  auto q=vertices.back();double gap=style?style->DIMGAP:p->dimgap;double length=gap*scale+p->box_width,sign=p->hookline_dir?-1:1;
  vertices.push_back({q.x+p->x_direction.x*length*sign,q.y+p->x_direction.y*length*sign,q.z+p->x_direction.z*length*sign});
 }
 if(p->path_type==1){leaderSpline(m,vertices);}else for(size_t i=1;i<vertices.size();i++)straight(m,vertices[i-1].x,vertices[i-1].y,vertices[i].x,vertices[i].y);
 if(p->arrowhead_on)arrow(m,vertices[0],vertices[1],size,style?style->DIMLDRBLK:nullptr,layer);
}
void leaderSpline(Mat m,const std::vector<CadVector>& vertices){
 std::vector<SplinePoint> fit;for(auto v:vertices){auto q=transform(m,v);if(fit.empty()||hypot(q.x-fit.back().x,q.y-fit.back().y)>1e-10)fit.push_back({q.x,q.y,1});}
 if(fit.size()<2)return;SplinePoint start{fit[1].x-fit[0].x,fit[1].y-fit[0].y},end{fit.back().x-fit[fit.size()-2].x,fit.back().y-fit[fit.size()-2].y};
 if(!cadFit(fit,[&](auto a,auto b){line({},a.x,a.y,b.x,b.y);},&start,&end))skipped["LEADER_invalid_spline"]++;
}
void multiLeader(Dwg_Entity_MULTILEADER* p,Mat m,Dwg_Object_LAYER* layer,uint32_t blockColor){
 auto& ctx=p->ctx;auto saved=ink;
 if(ctx.has_content_txt&&ctx.content.txt.default_text){
  auto& txt=ctx.content.txt;auto raw=dwg->header.version>=R_2007?bit_convert_TU((BITCODE_TU)txt.default_text):strdup(txt.default_text);
  if(raw){double height=ctx.text_height;int at=std::clamp(int(txt.alignment),1,9)-1;ink=resolve(txt.color,saved,blockColor);
   if(validExtrusion(txt.normal)&&height>0){auto normal=normalized({txt.normal.x,txt.normal.y,txt.normal.z});auto x=CadVector{txt.direction.x,txt.direction.y,txt.direction.z};double length=hypot(hypot(x.x,x.y),x.z);if(length<1e-12)x=cadAxes(normal).x;else x=normalized(x);auto y=cross(normal,x);Mat frame=basis(x,y,normal,{txt.location.x,txt.location.y,txt.location.z});text(p,"MTEXT","",mul(m,frame),0,0,height,0,1,at%3,3-at/3,txt.width*(ctx.scale_factor>0?ctx.scale_factor:1)/height,0,raw,txt.style?txt.style:p->text_style,p->has_text_frame,txt.is_bg_mask_fill?1:txt.is_bg_fill?2:0,resolve(txt.bg_color,saved,blockColor),std::max(0.0,(txt.bg_scale-1)/2));}
   else skipped["MLEADER_invalid_text"]++;cg_free(raw);
  }

 }
 if(ctx.has_content_blk){auto& q=ctx.content.blk;auto b=dwg_ref_object(dwg,q.block_table);if(b&&b->fixedtype==DWG_TYPE_BLOCK_HEADER&&validExtrusion(q.normal)){
  auto axes=cadAxes({q.normal.x,q.normal.y,q.normal.z});double c=cos(q.rotation),s=sin(q.rotation);Mat rotate{c*q.scale.x,s*q.scale.x,-s*q.scale.y,c*q.scale.y,0,0};rotate.i=q.scale.z;auto frame=basis(axes.x,axes.y,axes.z,{q.location.x,q.location.y,q.location.z});auto t=mul(frame,rotate);auto base=b->tio.object->tio.BLOCK_HEADER->base_pt;auto shift=transform(t,{base.x,base.y,base.z});t.x-=shift.x-q.location.x;t.y-=shift.y-q.location.y;t.z-=shift.z-q.location.z;auto model=mul(m,t);ink=resolve(q.color,saved,blockColor);block(b,model,ink,layer);
  if(p->blocklabels&&p->num_blocklabels<100000)for(unsigned k=0;k<p->num_blocklabels;k++){auto& label=p->blocklabels[k];auto object=dwg_ref_object(dwg,label.attdef);if(!object||object->fixedtype!=DWG_TYPE_ATTDEF||!label.label_text)continue;auto def=object->tio.entity->tio.ATTDEF;if(def->flags&1)continue;auto raw=dwg->header.version>=R_2007?bit_convert_TU((BITCODE_TU)label.label_text):strdup(label.label_text);if(raw){ink=resolve(object->tio.entity->color,saved,blockColor);singleText(def,"ATTDEF","default_value",model,raw);cg_free(raw);}}
 }else skipped["MLEADER_missing_block"]++;}
 if(ctx.num_leaders>100000||(!ctx.leaders&&ctx.num_leaders)){skipped["MLEADER_invalid"]++;ink=saved;return;}
 // Like the web renderer, use stored entity/context values even with dangling styles.
 auto style=p->mleaderstyle?dwg_ref_object(dwg,p->mleaderstyle):nullptr;if(!style||style->fixedtype!=DWG_TYPE_MLEADERSTYLE)skipped["MLEADER_default_style"]++;
 for(unsigned i=0;i<ctx.num_leaders;i++){auto& node=ctx.leaders[i];if(!node.lines||node.num_lines>100000)continue;
  for(unsigned j=0;j<node.num_lines;j++){auto& q=node.lines[j];int type=(q.flags&1)?q.type:p->type;if(type==0)continue;
   if(!q.points||q.num_points<1||q.num_points>100000){skipped["MLEADER_invalid_line"]++;continue;}
   ink=resolve((q.flags&2)?q.color:p->line_color,saved,blockColor);std::vector<CadVector> v;for(unsigned k=0;k<q.num_points;k++)v.push_back({q.points[k].x,q.points[k].y,q.points[k].z});
   CadVector end{node.lastleaderlinepoint.x,node.lastleaderlinepoint.y,node.lastleaderlinepoint.z};
   if(node.has_lastleaderlinepoint){if(node.attach_dir==0){if(p->has_dogleg&&type!=2)v.push_back(end);v.push_back(leaderLanding(end,{node.dogleg_vector.x,node.dogleg_vector.y,node.dogleg_vector.z},node.dogleg_length));}else v.push_back(end);}
   if(v.size()<2)continue;double size=(q.flags&16)?q.arrow_size:ctx.arrow_size;
   if(size>0&&hypot(v[1].x-v[0].x,v[1].y-v[0].y)>2*size){arrow(m,v[0],v[1],size,(q.flags&32)?q.arrow_handle:p->arrow_handle,layer);v[0]=leaderLanding(v[0],{v[1].x-v[0].x,v[1].y-v[0].y,v[1].z-v[0].z},size);}
   if(type==2){leaderSpline(m,v);continue;}if(type!=1){skipped["MLEADER_unknown_line_type"]++;continue;}
   std::vector<Edge2> breaks;auto append=[&](Dwg_LEADER_Break* list,unsigned n){if(list&&n<100000)for(unsigned k=0;k<n;k++)breaks.push_back({list[k].start.x,list[k].start.y,list[k].end.x,list[k].end.y});};append(q.breaks,q.num_breaks);append(node.breaks,node.num_breaks);
   for(size_t k=1;k<v.size();k++)for(auto edge:leaderBreaks({v[k-1].x,v[k-1].y,v[k].x,v[k].y},breaks))line(m,edge.x,edge.y,edge.u,edge.v);
  }
 }
 ink=saved;
}
void multiInsert(Dwg_Object* o,Mat m,Dwg_Object_LAYER* layer,uint32_t blockColor,Dwg_Object_LAYER* inherited){
 auto p=o->tio.entity->tio.MINSERT;if(!validExtrusion(p->extrusion)){skipped["MINSERT_invalid_extrusion"]++;return;}
 auto b=dwg_ref_object(dwg,p->block_header);if(!b||b->fixedtype!=DWG_TYPE_BLOCK_HEADER){skipped["missing_block"]++;return;}
 auto base=b->tio.object->tio.BLOCK_HEADER->base_pt;double c=cos(p->rotation),s=sin(p->rotation);Mat plane=projectedOcs(m,p->extrusion,p->ins_pt.z-base.z*p->scale.z);
 unsigned rows=std::max(1,int(p->num_rows)),cols=std::max(1,int(p->num_cols));auto saved=ink;
 // Zero spacing repeats identical geometry; the web multi-insert path deduplicates it.
 if(p->row_spacing==0)rows=1;if(p->col_spacing==0)cols=1;
 for(unsigned r=0;r<rows;r++)for(unsigned col=0;col<cols;col++){
  double x=col*p->col_spacing,y=r*p->row_spacing;Mat t{c*p->scale.x,s*p->scale.x,-s*p->scale.y,c*p->scale.y,p->ins_pt.x+c*x-s*y,p->ins_pt.y+s*x+c*y};t.i=p->scale.z;t.x-=t.a*base.x+t.c*base.y;t.y-=t.b*base.x+t.d*base.y;
  bool clipped=pushClip(o->handle.value,mul(plane,t));block(b,mul(plane,t),saved,layer);
  if(p->has_attribs){auto a=get_first_owned_subentity(o);unsigned guard=0;auto shift=mul(m,Mat{1,0,0,1,c*x-s*y,s*x+c*y});while(a&&guard++<=dwg->num_objects){entity(a,shift,blockColor,inherited);a=get_next_owned_subentity(o,a);}}
  if(clipped)activeClips.pop_back();
 }
 ink=saved;
}

void wipeout(Dwg_Entity_WIPEOUT* p,Mat m){
 if(!p->clip_verts||p->num_clip_verts<2||p->num_clip_verts>100000){skipped["WIPEOUT_invalid_boundary"]++;return;}
 ClipPolygon uv;for(unsigned i=0;i<p->num_clip_verts;i++)uv.push_back({p->clip_verts[i].x,p->clip_verts[i].y});
 if(p->clip_boundary_type==1&&uv.size()==2){auto a=uv[0],b=uv[1];uv={{a.x,a.y},{b.x,a.y},{b.x,b.y},{a.x,b.y}};}
 if(uv.size()<3)return;ClipPolygon world;
 for(auto v:uv){double x=p->pt0.x+p->uvec.x*(v.x+.5)+p->vvec.x*(p->image_size.y-v.y-.5),y=p->pt0.y+p->uvec.y*(v.x+.5)+p->vvec.y*(p->image_size.y-v.y-.5);double z=p->pt0.z+p->uvec.z*(v.x+.5)+p->vvec.z*(p->image_size.y-v.y-.5);auto pt=transform(m,{x,y,z});auto q=ClipPoint{pt.x,pt.y};if(!std::isfinite(q.x)||!std::isfinite(q.y)){skipped["WIPEOUT_invalid_boundary"]++;return;}world.push_back(q);}
 addMask(std::move(world));
}
void addMask(ClipPolygon world){
 std::vector<ClipPolygon> parts{std::move(world)};for(auto& clip:activeClips){std::vector<ClipPolygon> next;for(auto& part:parts){auto q=clip.fill(part);next.insert(next.end(),q.begin(),q.end());}parts=std::move(next);}
 for(auto& part:parts){if(part.size()<3)continue;CadClip clip;clip.polygon=std::move(part);clip.inverted=true;clip.prepare();if(clip.polygon.empty())continue;masks.push_back({std::move(clip),++order});}
}

void solidWires(Dwg_Entity__3DSOLID* p,Mat m){
 if(!p->wires||!p->num_wires){
  if(p->version==2&&p->acis_data&&p->sab_size>=15){
   try{cad_sab::Reader reader(p->acis_data,p->sab_size);bool emitted=false;
    reader.boundaries([&](cad_sab::V a,cad_sab::V b){straight3(m,BITCODE_3BD{a[0],a[1],a[2]},BITCODE_3BD{b[0],b[1],b[2]});emitted=true;},
     [&](const std::vector<cad_sab::V>& points) {
      // An intersection curve is a single topological edge. Tessellation
      // vertices are for display only, never authored CAD snap endpoints.
      const auto& start = points.front();
      const auto& end = points.back();
      snap(m,start[0],start[1],0,start[2],true);
      snap(m,end[0],end[1],0,end[2],true);
      auto previous = transform(m,{start[0],start[1],start[2]});
      for (size_t i=1; i<points.size(); ++i) {
       const auto& point = points[i];
       const auto next = transform(m,{point[0],point[1],point[2]});
       line({},previous.x,previous.y,next.x,next.y);
       previous = next;
      }
      emitted = true;
     },
     [&](const std::string& reason){skipped["ACIS_"+reason]++;});
    if(!emitted)skipped["ACIS_without_supported_boundary"]++;
   }catch(const cad_sab::Error& e){skipped["ACIS_"+std::string(e.what())]++;}
  }else skipped["ACIS_without_display_wires"]++;
  return;
 }
 if(p->num_wires>100000){skipped["ACIS_invalid_display_wires"]++;return;}
 auto saved=ink;
 for(unsigned i=0;i<p->num_wires;i++){auto& w=p->wires[i];if(!w.points||w.num_points>4000000)continue;Mat frame=m;
  if(w.transform_present){auto t=basis({w.axis_x.x*w.scale.x,w.axis_x.y*w.scale.x,w.axis_x.z*w.scale.x},{w.axis_y.x*w.scale.y,w.axis_y.y*w.scale.y,w.axis_y.z*w.scale.y},{w.axis_z.x*w.scale.z,w.axis_z.y*w.scale.z,w.axis_z.z*w.scale.z},{w.translation.x,w.translation.y,w.translation.z});frame=mul(m,t);}
  for(unsigned j=1;j<w.num_points;j++)straight3(frame,w.points[j-1],w.points[j]);
 }ink=saved;
}
bool proxy(const unsigned char* data,size_t size,Mat m,Dwg_Object_LAYER* layer,uint32_t blockColor,void* owner){
 if(size>128*1024*1024){skipped["PROXY_invalid_size"]++;return false;}auto saved=ink;bool filled=false,visible=true;std::vector<Mat> matrices;Mat current=m;bool rendered=false;
 try{proxyRecords(data,size,[&](uint32_t type,ProxyReader& r){
  auto points=[&](uint32_t n){if(n>1000000||n>(r.size-r.pos)/24)throw ProxyError("Invalid proxy vertices");std::vector<CadVector> v;v.reserve(n);for(unsigned k=0;k<n;k++)v.push_back(transform(current,r.vertex()));return v;};
  auto polygon=[&](const std::vector<CadVector>& v,bool close,bool fill){if(v.size()<2||!visible)return;std::vector<Edge2> edges;for(size_t k=1;k<v.size();k++)edges.push_back({v[k-1].x,v[k-1].y,v[k].x,v[k].y});if(close)edges.push_back({v.back().x,v.back().y,v[0].x,v[0].y});if(fill)fillPolygon(edges,[&](double x,double y,double u,double v,double a,double b){triangle({},x,y,u,v,a,b);});else for(auto e:edges)straight({},e.x,e.y,e.u,e.v);rendered=true;};
  auto string=[&](bool unicode){std::string result;if(unicode){std::vector<uint16_t> chars;uint16_t c;do{c=r.read<uint16_t>();chars.push_back(c);}while(c);auto utf=bit_convert_TU((BITCODE_TU)chars.data());if(utf){result=utf;cg_free(utf);}}else{char c;while((c=r.read<char>())!=0)result+=c;}r.pos=(r.pos+3)&~size_t(3);if(r.pos>r.size)throw ProxyError("Invalid string padding");return result;};
  switch(type){
   case 1:case 15:case 17:case 18:case 19:case 21:case 23:case 24:case 25:case 26:case 34:case 35:break;
   case 16:{auto index=r.read<uint32_t>();visible=true;for(unsigned n=0;n<dwg->num_objects;n++){auto& o=dwg->object[n];if(o.fixedtype!=DWG_TYPE_LAYER_CONTROL)continue;auto table=o.tio.object->tio.LAYER_CONTROL;if(table->entries&&index<table->num_entries){auto obj=dwg_ref_object(dwg,table->entries[index]);if(obj&&obj->fixedtype==DWG_TYPE_LAYER){auto l=obj->tio.object->tio.LAYER;visible=!(l->off||l->frozen||l->color.index<0);}}break;}break;}
   case 14:{Dwg_Color c{};c.index=r.read<uint32_t>();ink=resolve(c,saved,blockColor);break;}
   case 22:{auto c=r.read<uint32_t>();auto method=c>>24;if(method==0xc2)ink=c&0xffffff;else if(method==0xc0)ink=saved;else if(method==0xc1)ink=blockColor;else{Dwg_Color q{};q.index=c&0xffff;ink=resolve(q,saved,blockColor);}break;}
   case 20:filled=r.read<uint32_t>()!=0;break;
   case 29:case 30:{double a[16];for(auto& v:a)v=r.read<double>();matrices.push_back(current);current=mul(m,basis({a[0],a[4],a[8]},{a[1],a[5],a[9]},{a[2],a[6],a[10]},{a[3],a[7],a[11]}));break;}
   case 31:if(!matrices.empty()){current=matrices.back();matrices.pop_back();}break;
   case 6:case 7:case 32:{auto v=points(r.read<uint32_t>());polygon(v,type==7,type==7&&filled);filled=false;break;}
   case 2:{auto center=r.vertex();double radius=r.read<double>();auto normal=r.vertex();auto axes=cadAxes(normal);auto frame=mul(current,basis(axes.x,axes.y,axes.z,center));if(visible)arc(frame,0,0,radius,0,2*M_PI);rendered=true;filled=false;break;}
   case 4:{auto center=r.vertex();double radius=r.read<double>();auto normal=normalized(r.vertex()),x=normalized(r.vertex());double sweep=r.read<double>();if(visible)arc(mul(current,basis(x,cross(normal,x),normal,center)),0,0,radius,0,sweep);rendered=true;filled=false;break;}
   case 44:{auto center=r.vertex(),normal=r.vertex();double major=r.read<double>(),minor=r.read<double>(),start=r.read<double>(),end=r.read<double>(),angle=r.read<double>();auto axes=cadAxes(normal);auto frame=mul(current,basis(axes.x,axes.y,axes.z,center));frame=mul(frame,Mat{cos(angle)*major,sin(angle)*major,-sin(angle)*minor,cos(angle)*minor,0,0});double sweep=end-start;if(sweep<=0)sweep+=2*M_PI;if(visible)arc(frame,0,0,1,start,sweep);rendered=true;filled=false;break;}
   case 10:case 11:case 36:case 38:{auto at=r.vertex(),normal=normalized(r.vertex()),x=normalized(r.vertex());double height=0,width=1,oblique=0;std::string value;uint32_t backwards=0,upside=0;
    if(type==10||type==36){height=r.read<double>();width=r.read<double>();oblique=r.read<double>();value=string(type==36);}else{value=string(type==38);r.read<uint32_t>();r.read<uint32_t>();height=r.read<double>();width=r.read<double>();oblique=r.read<double>();r.read<double>();backwards=r.read<uint32_t>();upside=r.read<uint32_t>();r.read<uint32_t>();r.read<uint32_t>();r.read<uint32_t>();}
    auto frame=mul(current,basis(x,cross(normal,x),normal,at));if(std::isfinite(oblique)&&std::abs(oblique)<1.5)frame=mul(frame,Mat{backwards?-1.:1.,0,tan(oblique),upside?-1.:1.,0,0});if(visible&&owner)text(owner,"TEXT","",frame,0,0,height,0,width,0,0,0,0,value.c_str());rendered=true;filled=false;break;}
   case 8:{auto rows=r.read<uint32_t>(),cols=r.read<uint32_t>();if(rows<2||cols<2||uint64_t(rows)*cols>1000000)throw ProxyError("Invalid proxy mesh");auto v=points(rows*cols);for(unsigned y=1;y<rows;y++)for(unsigned x=1;x<cols;x++)polygon({v[(y-1)*cols+x-1],v[(y-1)*cols+x],v[y*cols+x],v[y*cols+x-1]},true,true);filled=false;break;}
   case 9:{auto v=points(r.read<uint32_t>());auto entries=r.read<uint32_t>();if(entries>(r.size-r.pos)/4)throw ProxyError("Invalid proxy faces");for(unsigned k=0;k<entries;){int n=r.read<int32_t>();k++;if(n==INT32_MIN||unsigned(std::abs(n))>entries-k)throw ProxyError("Invalid proxy face");std::vector<CadVector> face;for(unsigned j=0;j<unsigned(std::abs(n));j++){auto index=r.read<uint32_t>();k++;if(index>=v.size())throw ProxyError("Invalid proxy index");face.push_back(v[index]);}polygon(face,true,true);}filled=false;break;}
   default:skipped["PROXY_command_"+std::to_string(type)]++;
  }
 });}catch(const ProxyError&){skipped["PROXY_malformed"]++;}
 ink=saved;return rendered;
}

void mline(Dwg_Entity_MLINE* p,Mat m,uint32_t blockColor){
 if(!p->verts||p->num_verts<2){skipped["MLINE_invalid"]++;return;}auto saved=ink;auto obj=dwg_ref_object(dwg,p->mlinestyle);auto style=obj&&obj->fixedtype==DWG_TYPE_MLINESTYLE?obj->tio.object->tio.MLINESTYLE:nullptr;
 size_t count=p->num_lines;if(!count)return;std::vector<std::vector<CadVector>> rows;
 for(unsigned k=0;k<p->num_verts;k++){auto& v=p->verts[k];if(!v.lines||v.num_lines<count){skipped["MLINE_invalid_parameters"]++;return;}std::vector<CadVector> row;for(unsigned j=0;j<count;j++){auto& l=v.lines[j];double offset=l.segparms&&l.num_segparms?l.segparms[0]:0;row.push_back({v.vertex.x+v.miter_direction.x*offset,v.vertex.y+v.miter_direction.y*offset,v.vertex.z+v.miter_direction.z*offset});}rows.push_back(std::move(row));}
 bool closed=p->flags&2;size_t bottom=0,top=count-1;if(style&&style->lines&&style->num_lines>=count){for(size_t j=0;j<count;j++){if(style->lines[j].offset<style->lines[bottom].offset)bottom=j;if(style->lines[j].offset>style->lines[top].offset)top=j;}}
 auto color=[&](size_t j){return style&&style->lines&&j<style->num_lines?resolve(style->lines[j].color,saved,blockColor):saved;};
 auto segment=[&](CadVector a,CadVector b){auto u=transform(m,a),v=transform(m,b);straight({},u.x,u.y,v.x,v.y);};
 for(size_t k=0;k<rows.size()-(closed?0:1);k++)for(size_t j=0;j<count;j++){ink=color(j);segment(rows[k][j],rows[(k+1)%rows.size()][j]);}
 auto miter=[&](size_t k){auto a=rows[k][top],b=rows[k][bottom];CadVector mid{(a.x+b.x)/2,(a.y+b.y)/2,(a.z+b.z)/2};ink=color(top);segment(a,mid);ink=color(bottom);segment(b,mid);};
 auto round=[&](size_t k,size_t first,size_t last){auto a=rows[k][first],b=rows[k][last];auto axes=cadAxes({p->extrusion.x,p->extrusion.y,p->extrusion.z});CadVector center{(a.x+b.x)/2,(a.y+b.y)/2,(a.z+b.z)/2};CadVector delta{a.x-center.x,a.y-center.y,a.z-center.z};double x=delta.x*axes.x.x+delta.y*axes.x.y+delta.z*axes.x.z,y=delta.x*axes.y.x+delta.y*axes.y.y+delta.z*axes.y.z;auto frame=mul(m,basis(axes.x,axes.y,axes.z,center));double angle=atan2(y,x),radius=hypot(x,y);ink=color(first);arc(frame,0,0,radius,angle,M_PI/2);ink=color(last);arc(frame,0,0,radius,angle+M_PI/2,M_PI/2);};
 if(style){if(style->flag&2)for(size_t k=closed?0:1;k<rows.size()-(closed?0:1);k++)miter(k);
  if(!closed){if(!(p->flags&4)){if(style->flag&16)miter(0);if(style->flag&64)round(0,top,bottom);}if(!(p->flags&8)){if(style->flag&256)miter(rows.size()-1);if(style->flag&1024)round(rows.size()-1,bottom,top);}}
  if(style->flag&1){std::vector<Edge2> edges;std::vector<CadVector> boundary;for(auto& row:rows)boundary.push_back(transform(m,row[bottom]));for(auto it=rows.rbegin();it!=rows.rend();it++)boundary.push_back(transform(m,(*it)[top]));for(size_t j=0;j<boundary.size();j++){auto a=boundary[j],b=boundary[(j+1)%boundary.size()];edges.push_back({a.x,a.y,b.x,b.y});}ink=resolve(style->fill_color,saved,blockColor);fillPolygon(edges,[&](double x,double y,double u,double v,double a,double b){triangle({},x,y,u,v,a,b);});}
 }ink=saved;
}
