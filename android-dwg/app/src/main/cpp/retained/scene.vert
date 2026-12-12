#version 450
layout(location=0) in vec2 point;
layout(location=1) in vec4 color;
layout(location=2) in float modelIndex;
layout(location=0) out vec4 tint;
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; } view;
struct Transform { vec4 ab; vec4 t; };
layout(std430,set=0,binding=1) readonly buffer Models { Transform models[]; };
layout(push_constant) uniform Draw { uint base; uint mode; } draw;
void main() {
 uint index=draw.base;
 if(draw.mode==1) index+=uint(modelIndex);
 if(draw.mode==2) index+=gl_InstanceIndex;
 Transform m=models[index];
 vec2 world=m.ab.xy*point.x+m.ab.zw*point.y+m.t.xy;
 vec2 p=world*view.camera.xy+view.camera.zw;
 gl_Position=vec4(p.x,-p.y,0.,1.);
 tint=vec4(mod(floor(color.a*255.+.5),2.)<.5 ? mix(vec3(1.),vec3(.12),view.style.x) : color.rgb,1.);
}
