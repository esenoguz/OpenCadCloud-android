#version 450
layout(location=0) in vec2 tex;
layout(location=0) out vec4 color;
layout(set=0,binding=4) uniform sampler2D bitmap;
void main(){color=texture(bitmap,tex);}
