#version 450
#extension GL_GOOGLE_include_directive : require
const uint displayColors[256] = uint[256](
#include "table_ink.glsl"
);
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
    float opacity;
    if (!resolveLayer(rgb, uint(view.lod.w), opacity)) discard;
    if (kind == 30u) {
        if (((rgb.x << 8) | rgb.y) == uint(view.lod.z)) discard;
        uint c = displayColors[rgb.z];
        rgb = uvec3(c >> 16, (c >> 8) & 255u, c & 255u);
    } else if (kind == 31u) {
        uint packedInk = (rgb.x << 16) | (rgb.y << 8) | rgb.z;
        if ((packedInk >> 9) == uint(view.lod.z)) discard;
        const uint palette[15] = uint[15](1u,2u,3u,4u,5u,6u,7u,8u,9u,30u,40u,110u,150u,200u,230u);
        uint c = displayColors[palette[(packedInk >> 5) & 15u]];
        rgb = uvec3(c >> 16, (c >> 8) & 255u, c & 255u);
    }
    vec3 contrast = mix(vec3(1.), vec3(.12), view.style.x);
    tint = opacity * vec4((rawInk & 0x1000000u) == 0u ? contrast : vec3(rgb) / 255., 1.);
}
