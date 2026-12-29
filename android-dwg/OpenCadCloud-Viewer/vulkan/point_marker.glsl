// Marker meshes store equal vertex pairs at the true world center. The four
// model coefficients carry the stroke endpoints in fractions of viewport
// height. Each line has one even and one odd vertex, in either upload order.
vec2 pointMarkerPosition(vec2 center, vec4 stroke, vec2 pixelSize, float dotPitch) {
    if (dotPitch > 0.) {
        // One device pixel per isolated hatch dot. When several dots land
        // in one pixel, scale the footprint by projected area. Keep every
        // original world center and recompute on zoom without rebuilding.
        float pitch = 2. * dotPitch * abs(view.camera.y) / pixelSize.y;
        float width = min(1., pitch * pitch * .125);
        float edge = (gl_VertexIndex & 1) == 0 ? -.25 : .25;
        return projectWorld(center) + vec2(edge * width * pixelSize.x, 0.);
    }
    if (all(equal(stroke, vec4(0.0)))) return vec2(2.0); // Hidden PDMODE 1
    vec2 offset = (gl_VertexIndex & 1) == 0 ? stroke.xy : stroke.zw;
    offset = rotateWorld(offset);
    offset.x *= pixelSize.x / pixelSize.y;
    return projectWorld(center) + offset;
}
