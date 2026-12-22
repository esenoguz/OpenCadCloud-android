#version 450
layout(location=0) in vec2 point;
layout(location=1) in vec2 uv;
layout(location=0) out vec2 tex;
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; } view;
void main(){vec2 p=point*view.camera.xy+view.camera.zw;gl_Position=vec4(p.x,-p.y,0.,1.);tex=uv;}
