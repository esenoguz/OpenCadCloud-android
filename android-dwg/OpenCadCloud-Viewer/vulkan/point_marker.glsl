// Marker meshes store equal vertex pairs at the true world center. The four
// model coefficients carry the stroke endpoints in fractions of viewport
// height. Each line has one even and one odd vertex, in either upload order.
vec2 pointMarkerPosition(vec2 center, vec4 stroke, vec4 camera, vec2 pixelSize) {
    if (all(equal(stroke, vec4(0.0)))) return vec2(2.0); // Hidden PDMODE 1
    vec2 offset = (gl_VertexIndex & 1) == 0 ? stroke.xy : stroke.zw;
    offset.x *= pixelSize.x / pixelSize.y;
    return center * camera.xy + camera.zw + offset;
}
