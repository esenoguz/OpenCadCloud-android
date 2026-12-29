#version 450
layout(set=0,binding=0) uniform Camera {
    vec4 camera; vec4 style; vec4 grid; vec4 ink;
} view;
layout(location=0) out vec2 delta;
layout(location=1) flat out vec4 color;
layout(location=2) flat out float radius;
const vec2 corners[6] = vec2[6](vec2(-1,-1),vec2(1,-1),vec2(1,1),
                                vec2(-1,-1),vec2(1,1),vec2(-1,1));
void main() {
    int columns = int(view.style.w);
    vec2 index = vec2(gl_InstanceIndex % columns, gl_InstanceIndex / columns);
    vec2 center = view.grid.xy + index * view.grid.z;
    radius = view.grid.w;
    delta = corners[gl_VertexIndex] * (radius + 0.5);
    gl_Position = vec4((center + delta) * view.style.yz * 0.5 - 1.0, 0, 1);
    color = view.ink;
}
