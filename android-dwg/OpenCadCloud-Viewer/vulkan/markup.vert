#version 450
#extension GL_GOOGLE_include_directive : require
// Same transform and render pass as the drawing. Each cloud has 32 arcs and one label.
#include "camera.glsl"
layout(std430,set=0,binding=1) readonly buffer Overlay { uint words[]; };
layout(location=0) out vec2 local;
layout(location=1) flat out vec4 ink;
layout(location=2) flat out uvec3 mask;
layout(location=3) flat out vec2 arc;
const vec2 corners[6]=vec2[6](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,0),vec2(1,1),vec2(0,1));
vec2 pairAt(uint i){return uintBitsToFloat(uvec2(words[i],words[i+1]));}
// Build the complete cloud (including the mask quad) in its local axes.
// Convert back to world units before rotation so rectangular viewports keep the shape.
vec4 overlayPosition(vec2 p, vec2 scale, vec2 pan) {
    if (view.twist.z == 0.) return vec4(p, 0., 1.);
    return vec4(rotateWorld(p / scale) * scale + pan, 0., 1.);
}
void main(){
 uint k=uint(gl_InstanceIndex)%33u;
 uint i=4u+12u*(uint(gl_InstanceIndex)/33u);
 vec2 pixel=view.style.yz*.5;
 vec2 scale=view.camera.xy*vec2(1,-1);
 vec2 t=view.camera.zw*vec2(1,-1);
 vec2 translation=view.twist.z == 0. ? t : vec2(0.);
 vec2 a=pairAt(i)*scale+translation, b=pairAt(i+2u)*scale+translation;
 vec2 uv=corners[gl_VertexIndex];
 ink=unpackUnorm4x8(words[i+4u]).bgra;
 mask=uvec3(0); arc=vec2(0);
 if(k==32u){
   mask=uvec3(words[i+5u],words[i+6u],words[i+7u]);
   local=uv;
   gl_Position=overlayPosition((a+b)*.5+(uv-.5)*pairAt(i+8u)*abs(scale),scale,t);
   return;
 }
 vec2 lo=min(a,b), hi=max(a,b);
 uint edge=k/8u;
 vec2 dir=edge==0u?vec2(1,0):edge==1u?vec2(0,1):edge==2u?vec2(-1,0):vec2(0,-1);
 vec2 origin=edge==0u?lo:edge==1u?vec2(hi.x,lo.y):edge==2u?hi:vec2(lo.x,hi.y);
 vec2 normal=vec2(dir.y,-dir.x);
 float chord=dot(abs(dir),(hi-lo)/pixel)/8.;
 float halfStroke=uintBitsToFloat(words[i+10u])*.5;
 if (words[i+11u] == 1u) {
   local=vec2(0);
   vec2 edgePoint=origin+pixel*(dir*((float(k%8u)+uv.x)*chord)+normal*((uv.y*2.-1.)*halfStroke));
   gl_Position=overlayPosition(edgePoint,scale,t);
   arc=vec2(0,halfStroke);
   return;
 }
 float guard=halfStroke+1.;
 // Circle through chord endpoints with the same bulge as AnnotationGeometry.
 local=vec2((uv.x-.5)*(chord+2.*guard),mix(-guard,.207107*chord+guard,uv.y));
 arc=vec2(chord*.5,halfStroke);
 vec2 offset=dir*((float(k%8u)+.5)*chord+local.x)+normal*local.y;
 gl_Position=overlayPosition(origin+pixel*offset,scale,t);
}
