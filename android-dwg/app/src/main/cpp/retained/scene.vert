#version 450
layout(location=0) in vec2 point;
layout(location=1) in vec4 color;
layout(location=2) in float modelIndex;
layout(location=0) out vec4 tint;
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; vec4 grid; vec4 ink; vec4 lod; } view;
struct Transform { vec4 ab; vec4 t; };
layout(std430,set=0,binding=1) readonly buffer Models { Transform models[]; };
layout(push_constant) uniform Draw { uint base; uint mode; } draw;
void main() {
 uint index=draw.base;
 uint mode=draw.mode&3u;
 uint instance=uint(gl_InstanceIndex);
 bool weighted=view.lod.y>0. && (draw.mode&4u)!=0u;
 uint copyIndex=weighted?instance%5u:0u;
 if(mode==1u)index+=uint(modelIndex);
 if(mode==2u)index+=weighted?instance/5u:instance;
 Transform m=models[index];
 vec2 world=m.ab.xy*point.x+m.ab.zw*point.y+m.t.xy;
 vec2 p=world*view.camera.xy+view.camera.zw;
 gl_Position=vec4(p.x,-p.y,0.,1.);
 // Vulkan 1.1 does not guarantee wideLines. Offset copies in screen space
 // only for weighted batches. Both endpoints carry the same DWG weight.
 if(weighted && copyIndex!=0u){
  uint w=(255u-uint(color.a*255.+.5))>>3;
  if(w<=7u){gl_Position=vec4(2.,2.,0.,1.);return;}
  const vec2 offsets[4]=vec2[4](vec2(1,0),vec2(-1,0),vec2(0,1),vec2(0,-1));
  float radius=min(1.4,.45+.085*float(w-8u));
  gl_Position.xy+=offsets[copyIndex-1u]*radius*.5*view.style.yz;
 }
 tint=vec4(mod(floor(color.a*255.+.5),2.)<.5 ? mix(vec3(1.),vec3(.12),view.style.x) : color.rgb,1.);
}
