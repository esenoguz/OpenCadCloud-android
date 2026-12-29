// Binding 0 shares its buffer with the indirect grid command and the layer palette.
layout(set=0,binding=0) uniform Camera {
    vec4 camera; vec4 style; vec4 grid; vec4 ink; vec4 lod;
    vec4 twist; // cosine, sine, enabled, reserved
    vec4 visibility; // pan and guarded half-extents in scaled world axes
} view;

vec2 rotateWorld(vec2 p) {
    if (view.twist.z == 0.) return p;
    return view.twist.x * p + view.twist.y * vec2(-p.y, p.x);
}

vec2 projectWorld(vec2 p) {
    return rotateWorld(p) * view.camera.xy + view.camera.zw;
}
