// Binding 5 aliases this image's camera buffer. The first six vec4s
// contain camera parameters and the indirect grid command.
layout(std430,set=0,binding=5) readonly buffer LayerPalette {
    uvec4 header[6];
    uint materials[];
};

bool resolveLayer(inout uvec3 rgb, uint count) {
    if (count == 0u) return true;
    uint index = (rgb.x << 16) | (rgb.y << 8) | rgb.z;
    if (index >= count) return false;
    uint ink = materials[index];
    if ((ink & 0x1000000u) != 0u) return false;
    rgb = uvec3(ink >> 16, (ink >> 8) & 255u, ink & 255u);
    return true;
}

// Geometry stores RGBA bytes in little-endian vertex buffers.
uvec3 unpackInk(uint c) {
    return uvec3(c & 255u, (c >> 8) & 255u, (c >> 16) & 255u);
}
