// DWG lineweight indices 0..23. Keep this in sync with penLinePixels.
#define LINE_PIXELS 1u,1u,1u,1u,1u,1u,1u,1u,2u,2u,2u,3u,3u,4u,5u,5u,6u,7u,7u,8u,9u,10u,12u,13u
#ifdef __cplusplus
static constexpr uint32_t linePixels[] = {LINE_PIXELS};
static uint32_t lineCopies(const uint8_t *src, size_t stride, uint32_t count,
                           const std::vector<int32_t> &palette) {
    uint32_t widest = 1;
    for (size_t j = 0; j < count; j += 2) {
        const auto *rgba = src + j * stride + 8;
        auto weight = (255u - rgba[3]) >> 3;
        if (weight == 31u) {
            const uint32_t id = (rgba[0] << 16) | (rgba[1] << 8) | rgba[2];
            weight = (id < palette.size() ? palette[id] : rgba[2]) & 31u;
        }
        if (weight < 24u) widest = std::max(widest, linePixels[weight]);
        if (widest == 13u) break;
    }
    // Four axial copies per ring, plus diagonal coverage on wider strokes.
    return 1u + 4u * (widest / 2u + widest / 6u);
}
#else
const uint linePixels[24] = uint[24](LINE_PIXELS);
// Vulkan 1.1 cannot assume wideLines. Start at the outer edge and step
// inward by exactly one pixel so even and odd widths stay contiguous.
vec4 weightedPosition(vec4 position, uint weight, uint copyIndex, vec2 pixel) {
    if (copyIndex == 0u) return position;
    uint width = linePixels[min(weight, 23u)];
    uint ring = (copyIndex - 1u) / 4u;
    if (ring >= width / 2u + width / 6u) return vec4(2.,2.,0.,1.);
    const vec2 axes[4] = vec2[4](vec2(1,0),vec2(-1,0),vec2(0,1),vec2(0,-1));
    vec2 axis = axes[(copyIndex - 1u) % 4u];
    if (ring >= width / 2u) {
        ring -= width / 2u;
        axis = (axis + vec2(-axis.y, axis.x)) * .70710678;
    }
    position.xy += axis * (.5 * float(width - 1u) - float(ring)) * pixel;
    return position;
}
#endif
