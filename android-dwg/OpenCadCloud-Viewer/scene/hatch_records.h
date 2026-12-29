#pragma once

#include <cstdint>

// ImportedHatch owns the arrays. The scene borrows them only while tessellating
// one hatch. Coordinates use the same point types as the other scene geometry.
struct HatchPolylinePath {
  ScenePoint2 point{};
  double bulge = 0;
};

struct HatchPathSeg {
  std::uint8_t curve_type = 0;
  ScenePoint2 first_endpoint{}, second_endpoint{};
  ScenePoint2 center{}, endpoint{};
  double radius = 0, minor_major_ratio = 0;
  double start_angle = 0, end_angle = 0;
  bool is_ccw = false;

  struct ControlPoint {
    ScenePoint2 point{};
    double weight = 1;
  };
  int degree = 0;
  bool is_rational = false, is_periodic = false;
  unsigned num_control_points = 0, num_knots = 0, num_fitpts = 0;
  const ControlPoint* control_points = nullptr;
  const double* knots = nullptr;
  const ScenePoint2* fitpts = nullptr;
};

struct HatchPath {
  unsigned flag = 0, num_segs_or_paths = 0;
  bool closed = false, bulges_present = false;
  const HatchPolylinePath* polyline_paths = nullptr;
  const HatchPathSeg* segs = nullptr;
};

struct HatchDefLine {
  double angle = 0;
  ScenePoint2 pt0{}, offset{};
  unsigned num_dashes = 0;
  const double* dashes = nullptr;
};

struct HatchColor {
  double shift_value = 0;
  struct { std::uint32_t rgb = 0; } color;
};

struct SceneHatch {
  ScenePoint3 extrusion{};
  double elevation = 0;
  unsigned style = 0;
  bool is_solid_fill = false;
  std::uint8_t transparency = 0;
  std::uint32_t backgroundRgb = 0xffffffffu;
  bool preflightPattern = false;
  unsigned num_paths = 0;
  const HatchPath* paths = nullptr;

  unsigned pattern_type = 0, num_seeds = 0, num_deflines = 0;
  const ScenePoint2* seeds = nullptr;
  const HatchDefLine* deflines = nullptr;

  bool is_gradient_fill = false;
  double gradient_angle = 0;
  unsigned num_colors = 0;
  const HatchColor* colors = nullptr;
};
