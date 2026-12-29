#pragma once

// Geometry passed from the validated model packet to the scene renderer.
// Angles are in radians. Polyline buffers belong to the caller for the draw.
struct SceneArc {
  ScenePoint3 center{};
  ScenePoint3 extrusion{0, 0, 1};
  double radius = 0, start_angle = 0, end_angle = 0;
};

struct SceneCircle {
  ScenePoint3 center{};
  ScenePoint3 extrusion{0, 0, 1};
  double radius = 0;
};

struct SceneEllipse {
  ScenePoint3 center{}, sm_axis{};
  ScenePoint3 extrusion{0, 0, 1};
  double axis_ratio = 0, start_angle = 0, end_angle = 0;
};

struct SceneWidth {
  double start = 0, end = 0;
};

struct ScenePolyline {
  ScenePoint3 extrusion{0, 0, 1};
  double elevation = 0, const_width = 0;
  uint16_t flag = 0;
  uint32_t num_points = 0, num_bulges = 0, num_widths = 0;
  const ScenePoint2* points = nullptr;
  const double* bulges = nullptr;
  const SceneWidth* widths = nullptr;
};
