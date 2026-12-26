#include "scene/scene.h"
#include "geometry/polyline_width.h"
#include "geometry/snap_geometry.h"

void Scene::straight3(Mat m, BITCODE_3BD a, BITCODE_3BD b) {
  auto u = transform(m, {a.x, a.y, a.z}), v = transform(m, {b.x, b.y, b.z});
  worldLine(u, v);
  snap({}, u.x, u.y, 0, u.z);
  snap({}, v.x, v.y, 0, v.z);
  snap({}, (u.x + v.x) / 2, (u.y + v.y) / 2, 1, (u.z + v.z) / 2);
}
void Scene::edge(Mat m, double x, double y, double u, double v, double bulge) {
  double chord = hypot(u - x, v - y);
  if (!std::isfinite(bulge)) {
    skipped["invalid_bulge"]++;
    return;
  }
  const double sweep = geo::bulgeSweep(bulge, [](double b) { return atan(b); });
  if (std::abs(sweep) < geo::angularStep || chord < 1e-12) {
    straight(m, x, y, u, v);
    return;
  }
  const auto [cx, cy] = geo::bulgeCenter({x, y}, {u, v}, bulge);
  arc(m, cx, cy, hypot(x - cx, y - cy), atan2(y - cy, x - cx), sweep, 16);
}
void Scene::polyCenter(Mat m, Dwg_Entity_LWPOLYLINE *p) {
  double x, y;
  if ((p->flag & 512) &&
      cadPolylineCenter(
          p->num_points, [&](size_t i) { return p->points[i]; },
          [&](size_t i) { return p->bulges && i < p->num_bulges ? p->bulges[i] : 0; }, x, y))
    snap(m, x, y, 6);
}
void Scene::drawLightPolyline(Dwg_Entity_LWPOLYLINE *p, Mat m) {

  auto normal = p->extrusion;
  if (!(p->flag & 1))
    normal = {0, 0, 1};
  if (!validExtrusion(normal)) {
    skipped["LWPOLYLINE_invalid_extrusion"]++;
    return;
  }
  m = projectedOcs(m, normal, p->elevation);
  if (!p->points || p->num_points > 4000000) {
    skipped["invalid_polyline"]++;
    return;
  }
  polyCenter(m, p);
  const bool hasWidths = (p->widths && p->num_widths) || ((p->flag & 4) && p->const_width != 0);
  const uint32_t originalInk = ink;
  const double determinant = m.a * m.d - m.b * m.c;
  polyline_width::Strip strip;
  auto faces = [&] { return capture ? capture->fills.size() : fills.size(); };
  auto fill = [&](geo::Point a, geo::Point b, geo::Point c) {
    // The final fill pass also rejects projected degenerate faces. Keep the
    // ordinary visible line when a strip is edge-on or too small to survive.
    if (std::abs(geo::signedArea2(a, b, c) * determinant) >= 1e-15)
      triangle(m, a.x, a.y, b.x, b.y, c.x, c.y);
  };
  for (unsigned i = 0; i < p->num_points && !captureBudget.full(); i++) {
    unsigned j = i + 1;
    if (j == p->num_points) {
      if (!(p->flag & 512))
        break;
      j = 0;
    }
    const auto a = p->points[i], b = p->points[j];
    const double bulge = p->bulges && i < p->num_bulges ? p->bulges[i] : 0;
    if (hasWidths) {
      const auto width = polyline_width::widthAt(*p, i);
      if (!width.valid())
        skipped["invalid_polyline_width"]++;
      const auto before = faces();
      strip.edge({a.x, a.y}, {b.x, b.y}, bulge, width, fill);
      if (faces() != before)
        ink = polyline_width::centrelineInk(originalInk);
    }
    // The original edge supplies endpoint, midpoint, curve and intersection snaps.
    edge(m, a.x, a.y, b.x, b.y, bulge);
    ink = originalInk;
  }
  if (hasWidths && (p->flag & 512) && !captureBudget.full())
    strip.close(fill);
}
void Scene::drawPolyline3D(Dwg_Object *o, Mat m) {
  auto p = o->tio.entity->tio.POLYLINE_3D;
  auto v = get_first_owned_subentity(o);
  std::vector<BITCODE_3BD> vs;
  unsigned guard = 0;
  while (v && guard++ <= dwg->num_objects) {
    if (v->fixedtype == DWG_TYPE_VERTEX_3D)
      vs.push_back(v->tio.entity->tio.VERTEX_3D->point);
    v = get_next_owned_subentity(o, v);
  }
  for (size_t i = 0; i < vs.size(); i++) {
    size_t j = i + 1;
    if (j == vs.size()) {
      if (!(p->flag & 1))
        break;
      j = 0;
    }
    straight3(m, vs[i], vs[j]);
  }
}
void Scene::drawPolyline2D(Dwg_Object *o, Mat m) {
  auto p = o->tio.entity->tio.POLYLINE_2D;
  if (!validExtrusion(p->extrusion)) {
    skipped["POLYLINE_2D_invalid_extrusion"]++;
    return;
  }
  m = projectedOcs(m, p->extrusion, p->elevation);
  auto v = get_first_owned_subentity(o);
  std::vector<Dwg_Entity_VERTEX_2D *> vs;
  unsigned guard = 0;
  while (v && guard++ <= dwg->num_objects) {
    if (v->fixedtype == DWG_TYPE_VERTEX_2D)
      vs.push_back(v->tio.entity->tio.VERTEX_2D);
    v = get_next_owned_subentity(o, v);
  }
  double gx, gy;
  if ((p->flag & 1) && cadPolylineCenter(
                           vs.size(), [&](size_t i) { return vs[i]->point; },
                           [&](size_t i) { return vs[i]->bulge; }, gx, gy))
    snap(m, gx, gy, 6);
  for (size_t i = 0; i < vs.size(); i++) {
    size_t j = i + 1;
    if (j == vs.size()) {
      if (!(p->flag & 1))
        break;
      j = 0;
    }
    edge(m, vs[i]->point.x, vs[i]->point.y, vs[j]->point.x, vs[j]->point.y, vs[i]->bulge);
  }
}

void Scene::mline(Dwg_Entity_MLINE *p, Mat m, uint32_t blockColor) {
  if (!p->verts || p->num_verts < 2) {
    skipped["MLINE_invalid"]++;
    return;
  }
  auto saved = ink;
  auto obj = dwg_ref_object(dwg, p->mlinestyle);
  auto style = obj && obj->fixedtype == DWG_TYPE_MLINESTYLE ? obj->tio.object->tio.MLINESTYLE : nullptr;
  size_t count = p->num_lines;
  if (!count)
    return;
  std::vector<std::vector<CadVector>> rows;
  for (unsigned k = 0; k < p->num_verts; k++) {
    auto &v = p->verts[k];
    if (!v.lines || v.num_lines < count) {
      skipped["MLINE_invalid_parameters"]++;
      return;
    }
    std::vector<CadVector> row;
    for (unsigned j = 0; j < count; j++) {
      auto &l = v.lines[j];
      double offset = l.segparms && l.num_segparms ? l.segparms[0] : 0;
      row.push_back({v.vertex.x + v.miter_direction.x * offset, v.vertex.y + v.miter_direction.y * offset,
                     v.vertex.z + v.miter_direction.z * offset});
    }
    rows.push_back(std::move(row));
  }
  bool closed = p->flags & 2;
  size_t bottom = 0, top = count - 1;
  if (style && style->lines && style->num_lines >= count) {
    for (size_t j = 0; j < count; j++) {
      if (style->lines[j].offset < style->lines[bottom].offset)
        bottom = j;
      if (style->lines[j].offset > style->lines[top].offset)
        top = j;
    }
  }
  auto color = [&](size_t j) {
    return style && style->lines && j < style->num_lines ? resolve(style->lines[j].color, saved, blockColor)
                                                         : saved;
  };
  auto segment = [&](CadVector a, CadVector b) {
    auto u = transform(m, a), v = transform(m, b);
    straight({}, u.x, u.y, v.x, v.y);
  };
  for (size_t k = 0; k < rows.size() - (closed ? 0 : 1); k++)
    for (size_t j = 0; j < count; j++) {
      ink = color(j);
      segment(rows[k][j], rows[(k + 1) % rows.size()][j]);
    }
  auto miter = [&](size_t k) {
    auto a = rows[k][top], b = rows[k][bottom];
    CadVector mid{(a.x + b.x) / 2, (a.y + b.y) / 2, (a.z + b.z) / 2};
    ink = color(top);
    segment(a, mid);
    ink = color(bottom);
    segment(b, mid);
  };
  auto round = [&](size_t k, size_t first, size_t last) {
    auto a = rows[k][first], b = rows[k][last];
    auto axes = cadAxes({p->extrusion.x, p->extrusion.y, p->extrusion.z});
    CadVector center{(a.x + b.x) / 2, (a.y + b.y) / 2, (a.z + b.z) / 2};
    CadVector delta{a.x - center.x, a.y - center.y, a.z - center.z};
    double x = delta.x * axes.x.x + delta.y * axes.x.y + delta.z * axes.x.z,
           y = delta.x * axes.y.x + delta.y * axes.y.y + delta.z * axes.y.z;
    auto frame = mul(m, basis(axes.x, axes.y, axes.z, center));
    double angle = atan2(y, x), radius = hypot(x, y);
    ink = color(first);
    arc(frame, 0, 0, radius, angle, M_PI / 2);
    ink = color(last);
    arc(frame, 0, 0, radius, angle + M_PI / 2, M_PI / 2);
  };
  if (style) {
    if (style->flag & 2)
      for (size_t k = closed ? 0 : 1; k < rows.size() - (closed ? 0 : 1); k++)
        miter(k);
    if (!closed) {
      if (!(p->flags & 4)) {
        if (style->flag & 16)
          miter(0);
        if (style->flag & 64)
          round(0, top, bottom);
      }
      if (!(p->flags & 8)) {
        if (style->flag & 256)
          miter(rows.size() - 1);
        if (style->flag & 1024)
          round(rows.size() - 1, bottom, top);
      }
    }
    if (style->flag & 1) {
      std::vector<Edge2> edges;
      std::vector<CadVector> boundary;
      for (auto &row : rows)
        boundary.push_back(transform(m, row[bottom]));
      for (auto it = rows.rbegin(); it != rows.rend(); it++)
        boundary.push_back(transform(m, (*it)[top]));
      for (size_t j = 0; j < boundary.size(); j++) {
        auto a = boundary[j], b = boundary[(j + 1) % boundary.size()];
        edges.push_back({a.x, a.y, b.x, b.y});
      }
      ink = resolve(style->fill_color, saved, blockColor);
      fillPolygon(edges, [&](double x, double y, double u, double v, double a, double b) {
        triangle({}, x, y, u, v, a, b);
      });
    }
  }
  ink = saved;
}
