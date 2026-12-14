#version 450
#extension GL_ARB_shader_draw_parameters : require
#ifdef PREVIEW_GRID
layout(location=0) in ivec2 gridPoint;
#else
layout(location=0) in vec2 point;
#endif
layout(location=1) in vec4 color;
layout(location=2) in float modelIndex;
layout(location=0) out vec4 tint;
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; vec4 grid; vec4 ink; vec4 lod; } view;
struct Transform { vec4 ab; vec4 t; };
layout(std430,set=0,binding=1) readonly buffer Models { Transform models[]; };
struct Record { vec4 bounds; uvec4 command; uvec4 model; };
layout(std430,set=0,binding=2) readonly buffer Scene { Record items[]; };
layout(push_constant) uniform Batch { uint first; uint unused; } batch;
void main(){
 uint base=uint(gl_BaseInstanceARB);
 uvec4 draw=items[base>0u?base-1u:batch.first+gl_DrawIDARB].model;
 uint index=draw.x;
 uint mode=draw.y&3u;
 uint instance=uint(gl_InstanceIndex)-base;
 bool weighted=view.lod.y>0. && (draw.y&4u)!=0u;
 uint copyIndex=weighted?instance%5u:0u;
 if(mode==1u)index+=uint(modelIndex);
 if(mode==2u)index+=weighted?instance/5u:instance;
 Transform m=models[index];
#ifdef PREVIEW_GRID
 vec2 point=vec2(gridPoint)*(1.0/4096.0);
#endif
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
