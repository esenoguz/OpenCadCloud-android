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
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; } view;
struct Transform { vec4 ab; vec4 t; };
layout(std430,set=0,binding=1) readonly buffer Models { Transform models[]; };
struct Record { vec4 bounds; uvec4 command; uvec4 model; };
layout(std430,set=0,binding=2) readonly buffer Scene { Record items[]; };
layout(push_constant) uniform Batch { uint first; uint unused; } batch;
void main(){
 uint base=uint(gl_BaseInstanceARB);
 uvec4 draw=items[base>0u?base-1u:batch.first+gl_DrawIDARB].model;
 uint index=draw.x;
 if(draw.y==1)index+=uint(modelIndex);
 if(draw.y==2)index+=uint(gl_InstanceIndex)-base;
 Transform m=models[index];
#ifdef PREVIEW_GRID
 vec2 point=vec2(gridPoint)*(1.0/4096.0);
#endif
 vec2 world=m.ab.xy*point.x+m.ab.zw*point.y+m.t.xy;
 vec2 p=world*view.camera.xy+view.camera.zw;
 gl_Position=vec4(p.x,-p.y,0.,1.);
 tint=vec4(mod(floor(color.a*255.+.5),2.)<.5 ? mix(vec3(1.),vec3(.12),view.style.x) : color.rgb,1.);
}
