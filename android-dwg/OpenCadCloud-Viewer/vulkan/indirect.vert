#version 450
#extension GL_GOOGLE_include_directive : require
#extension GL_ARB_shader_draw_parameters : require
#ifdef PREVIEW_GRID
layout(location=0) in ivec2 gridPoint;
#else
layout(location=0) in vec2 point;
#endif
layout(location=1) in uint color;
layout(location=2) in float modelIndex;
layout(location=0) flat out uint rawInk;
#include "point_marker.glsl"
#include "lineweight.glsl"
#include "layer_palette.glsl"
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; vec4 grid; vec4 ink; vec4 lod; } view;
struct Transform { vec4 ab; vec4 t; };
layout(std430,set=0,binding=1) readonly buffer Models { Transform models[]; };
struct Record { vec4 bounds; uvec4 command; uvec4 model; };
layout(std430,set=0,binding=2) readonly buffer Scene { Record items[]; };
layout(push_constant) uniform Batch { uint first; uint unused; } batch;
// A single copy represents one placement, without lineweight expansion.
layout(constant_id=0) const bool singleCopy=false;
layout(constant_id=1) const bool directModel=false;
layout(constant_id=2) const bool paletteModel=false;
void main(){
 // For compact single-copy batches the CPU encoded the first model
 // directly in firstInstance. Other paths keep the original draw record.
 uint index = uint(gl_InstanceIndex);
 uint copyIndex = 0u;
 if (paletteModel) index += uint(modelIndex);
 if (!directModel) {
   uint base = uint(gl_BaseInstanceARB);
   uvec4 draw = items[base > 0u ? base - 1u : batch.first + gl_DrawIDARB].model;
   index = draw.x;
   uint mode = draw.y & 3u;
   uint instance = uint(gl_InstanceIndex) - base;
   uint copies = !singleCopy && view.lod.y > 0. ? (draw.y >> 2u) : 1u;
   copyIndex = copies > 1u ? instance % copies : 0u;
   if (mode == 1u) index += uint(modelIndex);
   if (mode == 2u) index += copies > 1u ? instance / copies : instance;
 }
 Transform m=models[index];
#ifdef PREVIEW_GRID
 vec2 point=vec2(gridPoint)*(1.0/4096.0);
#endif
 vec2 world=m.ab.xy*point.x+m.ab.zw*point.y+m.t.xy;
 vec2 p=world*view.camera.xy+view.camera.zw;
 if(!directModel && m.t.z>0.)p=pointMarkerPosition(point,m.ab,view.camera,view.style.yz);
 gl_Position=vec4(p.x,-p.y,0.,1.);
 // Only extra stroke copies need the resolved width before rasterization.
 if (copyIndex != 0u) {
   uint weight = (255u - (color >> 24)) >> 3;
   if (weight == 30u) weight = 7u;
   else if (weight == 31u) {
     uvec3 rgb = unpackInk(color);
     resolveLayer(rgb, uint(view.lod.w));
     weight = rgb.b & 31u;
   }
   gl_Position = weightedPosition(gl_Position, weight, copyIndex, .5 * view.style.yz);
 }
 rawInk = color;
}
