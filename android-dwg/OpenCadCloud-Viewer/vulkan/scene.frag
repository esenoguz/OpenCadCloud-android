#version 450
#extension GL_GOOGLE_include_directive : require
#include "table_ink.glsl"
#include "layer_palette.glsl"
layout(location=0) flat in uint rawInk;
layout(location=0) out vec4 tint;
layout(set=0,binding=0) uniform Camera { vec4 camera; vec4 style; vec4 grid; vec4 ink; vec4 lod; } view;
// All vertices of a CAD primitive share one ink. Resolve it only for
// covered samples, keeping layer toggles independent of the vertex buffers.
void main() {
    uint kind = (255u - (rawInk >> 24)) >> 3;
    if (kind == 24u) discard; // wide polyline centerline used for snapping
    uvec3 rgb = unpackInk(rawInk);
    if (!resolveLayer(rgb, uint(view.lod.w))) discard;
    if (kind == 30u) {
        if (((rgb.x << 8) | rgb.y) == uint(view.lod.z)) discard;
        uint c = tableColors[rgb.z];
        rgb = uvec3(c >> 16, (c >> 8) & 255u, c & 255u);
    } else if (kind == 31u) {
        uint packedInk = (rgb.x << 16) | (rgb.y << 8) | rgb.z;
        if ((packedInk >> 9) == uint(view.lod.z)) discard;
        const uint palette[15]=uint[15](0xFF0000u,0xFFFF00u,0x00FF00u,0x00FFFFu,0x0000FFu,0xFF00FFu,0xFFFFFFu,0x414141u,0x808080u,0xFF7F00u,0xFFBF00u,0x00FF7Fu,0x007FFFu,0xBF00FFu,0xFF007Fu);
        uint c = palette[(packedInk >> 5) & 15u];
        rgb = uvec3(c >> 16, (c >> 8) & 255u, c & 255u);
    }
    vec3 contrast = mix(vec3(1.), vec3(.12), view.style.x);
    tint = vec4((rawInk & 0x1000000u) == 0u ? contrast : vec3(rgb) / 255., 1.);
}
