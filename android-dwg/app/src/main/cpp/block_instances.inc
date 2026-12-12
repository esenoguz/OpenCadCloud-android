// Repeated block/text lines and faces share one mesh. Fill commands preserve
// placement order across shared and ordinary geometry.
struct BlockInstance {
 std::shared_ptr<BlockTemplate> mesh;Mat m;uint64_t order;
 double l=INFINITY,b=INFINITY,r=-INFINITY,t=-INFINITY;
 bool sharedLines=true,sharedFills=true;uint64_t fillOrder=0;
};
static void writeBlockInstances(const std::string& path,const std::vector<BlockInstance>& instances,double cx,double cy,double scale){
 std::ofstream out(path,std::ios::binary);auto integer=[&](uint32_t n){out.write((char*)&n,4);};auto real=[&](float f){out.write((char*)&f,4);};
 std::map<const BlockTemplate*,uint32_t> ids;std::vector<const BlockTemplate*> meshes;
 for(auto& i:instances)if(!ids.count(i.mesh.get())){ids[i.mesh.get()]=meshes.size();meshes.push_back(i.mesh.get());}
 integer(0x43474232);integer(meshes.size());integer(instances.size());
 struct Frame{double x,y,scale;};std::vector<Frame> frames;
 for(auto mesh:meshes){
  double l=INFINITY,b=INFINITY,r=-INFINITY,t=-INFINITY;
  for(auto& p:mesh->lines){l=std::min({l,p.x,p.u});b=std::min({b,p.y,p.v});r=std::max({r,p.x,p.u});t=std::max({t,p.y,p.v});}
  for(auto& p:mesh->fills)for(int k=0;k<3;k++){l=std::min(l,p.p[k*2]);b=std::min(b,p.p[k*2+1]);r=std::max(r,p.p[k*2]);t=std::max(t,p.p[k*2+1]);}
  Frame f{(l+r)/2,(b+t)/2,std::max({r-l,t-b,1e-9})/2};frames.push_back(f);integer(mesh->lines.size()*2);
  for(auto& p:mesh->lines){uint32_t rgb=p.color;unsigned char rgba[]={(unsigned char)(rgb>>16),(unsigned char)(rgb>>8),(unsigned char)rgb,(unsigned char)(((rgb&0x1000000)?254:255)-((rgb&0x2000000)?2:((rgb&0x4000000)?4:0)))};
   real((p.x-f.x)/f.scale);real((p.y-f.y)/f.scale);out.write((char*)rgba,4);
   real((p.u-f.x)/f.scale);real((p.v-f.y)/f.scale);out.write((char*)rgba,4);
  }
  integer(mesh->fills.size()*3);
  for(auto& p:mesh->fills){uint32_t rgb=p.ink;unsigned char rgba[]={(unsigned char)(rgb>>16),(unsigned char)(rgb>>8),(unsigned char)rgb,(unsigned char)((rgb&0x1000000)?254:255)};
   for(int k=0;k<3;k++){real((p.p[k*2]-f.x)/f.scale);real((p.p[k*2+1]-f.y)/f.scale);out.write((char*)rgba,4);}
  }
 }
 for(auto& i:instances){auto id=ids.at(i.mesh.get());auto f=frames[id];integer(id);integer((i.sharedLines?1:0)|(i.sharedFills?2:0));
  real(i.m.a*f.scale/scale);real(i.m.b*f.scale/scale);real(i.m.c*f.scale/scale);real(i.m.d*f.scale/scale);
  real((i.m.a*f.x+i.m.c*f.y+i.m.x-cx)/scale);real((i.m.b*f.x+i.m.d*f.y+i.m.y-cy)/scale);
  real((i.l-cx)/scale);real((i.b-cy)/scale);real((i.r-cx)/scale);real((i.t-cy)/scale);
 }
 if(!out)throw std::runtime_error("Block mesh storage full");
}
