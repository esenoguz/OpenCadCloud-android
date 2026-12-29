#version 450
#extension GL_GOOGLE_include_directive : require
layout(location=0) in vec2 point;
layout(location=1) in vec2 uv;
layout(location=0) out vec2 tex;
#include "camera.glsl"
void main(){vec2 p=projectWorld(point);gl_Position=vec4(p.x,-p.y,0.,1.);tex=uv;}
