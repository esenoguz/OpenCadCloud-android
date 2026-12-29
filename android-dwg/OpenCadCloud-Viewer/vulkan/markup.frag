#version 450
layout(std430,set=0,binding=1) readonly buffer Overlay { uint words[]; };
layout(location=0) in vec2 local;
layout(location=1) flat in vec4 ink;
layout(location=2) flat in uvec3 mask;
layout(location=3) flat in vec2 arc;
layout(location=0) out vec4 color;
float sampleAt(ivec2 p){
 p=clamp(p,ivec2(0),ivec2(mask.xy)-1);
 uint index=mask.z+uint(p.y)*mask.x+uint(p.x);
 return float((words[index>>2u]>>((index&3u)*8u))&255u)/255.;
}
void main(){
 float opacity;
 if(mask.x!=0u){
   vec2 p=local*vec2(mask.xy)-.5;
   ivec2 at=ivec2(floor(p));
   vec2 f=fract(p);
   opacity=mix(mix(sampleAt(at),sampleAt(at+ivec2(1,0)),f.x),
               mix(sampleAt(at+ivec2(0,1)),sampleAt(at+ivec2(1)),f.x),f.y);
 }else{
   vec2 q=vec2(abs(local.x),local.y+arc.x);
   float d=q.x>q.y?length(q-vec2(arc.x)):abs(length(q)-1.41421356*arc.x);
   opacity=clamp(arc.y+.5-d,0.,1.);
 }
 color=vec4(ink.rgb,1.)*(ink.a*opacity);
}
