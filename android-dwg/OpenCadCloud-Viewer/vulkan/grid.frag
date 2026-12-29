#version 450
layout(location=0) in vec2 delta;
layout(location=1) flat in vec4 color;
layout(location=2) flat in float radius;
layout(location=0) out vec4 pixel;
void main() {
    float a = color.a * clamp(radius + 0.5 - length(delta), 0.0, 1.0);
    pixel = vec4(color.rgb * a, a);
}
