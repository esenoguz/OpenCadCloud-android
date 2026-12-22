#version 450
#extension GL_GOOGLE_include_directive : require
#include "table_ink.glsl"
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
 uint w=(255u-uint(color.a*255.+.5))>>3;
 vec3 rgb=color.rgb;
 if(w==30u){
  uvec3 bytes=uvec3(rgb*255.+.5);
  if(((bytes.x<<8)|bytes.y)==uint(view.lod.z)){gl_Position=vec4(2.,2.,0.,1.);return;}
  uint c=tableColors[bytes.z];
  rgb=vec3(c>>16,(c>>8)&255u,c&255u)/255.;
  w=7u; // 0.25 mm coordinate table
 }else if(w==31u){
  uvec3 bytes=uvec3(rgb*255.+.5);
  uint packedInk=(bytes.x<<16)|(bytes.y<<8)|bytes.z;
  if((packedInk>>9)==uint(view.lod.z)){gl_Position=vec4(2.,2.,0.,1.);return;}
  w=packedInk&31u;
  const uint palette[15]=uint[15](0xFF0000u,0xFFFF00u,0x00FF00u,0x00FFFFu,0x0000FFu,0xFF00FFu,0xFFFFFFu,0x414141u,0x808080u,0xFF7F00u,0xFFBF00u,0x00FF7Fu,0x007FFFu,0xBF00FFu,0xFF007Fu);
  uint c=palette[(packedInk>>5)&15u];
  rgb=vec3(c>>16,(c>>8)&255u,c&255u)/255.;
 }
 // Vulkan 1.1 does not guarantee wideLines. Offset copies in screen space
 // only for weighted batches. Both endpoints carry the same DWG weight.
 if(weighted && copyIndex!=0u){
  if(w<=7u){gl_Position=vec4(2.,2.,0.,1.);return;}
  const vec2 offsets[4]=vec2[4](vec2(1,0),vec2(-1,0),vec2(0,1),vec2(0,-1));
  // Half-pixel and whole-pixel steps keep adjacent copies contiguous.
  // Larger fractional offsets leave holes as the camera crosses a pixel.
  float radius=w<13u ? .5 : 1.;
  gl_Position.xy+=offsets[copyIndex-1u]*radius*.5*view.style.yz;
 }
 tint=vec4(mod(floor(color.a*255.+.5),2.)<.5 ? mix(vec3(1.),vec3(.12),view.style.x) : rgb,1.);
}
