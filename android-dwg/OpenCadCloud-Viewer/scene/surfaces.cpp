#include "scene/scene.h"
#include "geometry/proxy_stream.h"
#include "geometry/cad_sab.h"

void Scene::face(Mat m, const std::vector<BITCODE_3BD> &points) {
  if (points.size() < 3)
    return;
  for (size_t i = 2; i < points.size(); i++) {
    auto a = transform(m, {points[0].x, points[0].y, points[0].z}),
         b = transform(m, {points[i - 1].x, points[i - 1].y, points[i - 1].z}),
         c = transform(m, {points[i].x, points[i].y, points[i].z});
    worldTriangle(a, b, c);
  }
}
void Scene::mesh(Dwg_Object *o, Mat m) {
  std::vector<BITCODE_3BD> points;
  std::vector<Dwg_Entity_VERTEX_PFACE_FACE *> faces;
  auto v = get_first_owned_subentity(o);
  unsigned guard = 0;
  while (v && guard++ <= dwg->num_objects) {
    if (v->fixedtype == DWG_TYPE_VERTEX_MESH || v->fixedtype == DWG_TYPE_VERTEX_PFACE ||
        v->fixedtype == DWG_TYPE_VERTEX_3D)
      points.push_back(v->tio.entity->tio.VERTEX_3D->point);
    else if (v->fixedtype == DWG_TYPE_VERTEX_PFACE_FACE)
      faces.push_back(v->tio.entity->tio.VERTEX_PFACE_FACE);
    v = get_next_owned_subentity(o, v);
  }
  if (o->fixedtype == DWG_TYPE_POLYLINE_PFACE) {
    for (auto f : faces) {
      std::vector<BITCODE_3BD> q;
      bool valid = true;
      for (auto index : f->vertind) {
        if (index == 0)
          break;
        int n = std::abs(int(index));
        if (n < 1 || n > int(points.size())) {
          valid = false;
          break;
        }
        q.push_back(points[n - 1]);
      }
      if (valid)
        face(m, q);
      else
        skipped["PFACE_invalid_index"]++;
    }
  } else {
    auto p = o->tio.entity->tio.POLYLINE_MESH;
    size_t rows = p->num_m_verts, cols = p->num_n_verts;
    if (rows < 2 || cols < 2 || rows > points.size() / cols) {
      skipped["MESH_invalid_grid"]++;
      return;
    }

    size_t nr = rows - ((p->flag & 1) ? 0 : 1), nc = cols - ((p->flag & 32) ? 0 : 1);
    for (size_t r = 0; r < nr; r++)
      for (size_t c = 0; c < nc; c++)
        face(m, {points[r * cols + c], points[((r + 1) % rows) * cols + c],
                 points[((r + 1) % rows) * cols + (c + 1) % cols], points[r * cols + (c + 1) % cols]});
  }
}
void Scene::wipeout(Dwg_Entity_WIPEOUT *p, Mat m) {
  if (!p->clip_verts || p->num_clip_verts < 2 || p->num_clip_verts > 100000) {
    skipped["WIPEOUT_invalid_boundary"]++;
    return;
  }
  ClipPolygon uv;
  for (unsigned i = 0; i < p->num_clip_verts; i++)
    uv.push_back({p->clip_verts[i].x, p->clip_verts[i].y});
  if (p->clip_boundary_type == 1 && uv.size() == 2) {
    auto a = uv[0], b = uv[1];
    uv = {{a.x, a.y}, {b.x, a.y}, {b.x, b.y}, {a.x, b.y}};
  }
  if (uv.size() < 3)
    return;
  std::vector<CadVector> boundary;
  for (auto v : uv) {
    double x = p->pt0.x + p->uvec.x * (v.x + .5) + p->vvec.x * (p->image_size.y - v.y - .5),
           y = p->pt0.y + p->uvec.y * (v.x + .5) + p->vvec.y * (p->image_size.y - v.y - .5);
    double z = p->pt0.z + p->uvec.z * (v.x + .5) + p->vvec.z * (p->image_size.y - v.y - .5);
    auto pt = transform(m, {x, y, z});
    auto q = ClipPoint{pt.x, pt.y};
    if (!std::isfinite(q.x) || !std::isfinite(q.y)) {
      skipped["WIPEOUT_invalid_boundary"]++;
      return;
    }
    boundary.push_back(pt);
  }
  for (const auto &depth : depths)
    depth.trim(boundary);
  if (boundary.size() < 3)
    return;
  ClipPolygon world;
  for (auto p : boundary)
    world.push_back({p.x, p.y});
  addMask(std::move(world));
}
void Scene::addMask(ClipPolygon world) {
  std::vector<ClipPolygon> parts{std::move(world)};
  for (auto &clip : activeClips) {
    std::vector<ClipPolygon> next;
    for (auto &part : parts) {
      auto q = clip.fill(part);
      next.insert(next.end(), q.begin(), q.end());
    }
    parts = std::move(next);
  }
  for (auto &part : parts) {
    if (part.size() < 3)
      continue;
    CadClip clip;
    clip.polygon = std::move(part);
    clip.inverted = true;
    clip.prepare();
    if (clip.polygon.empty())
      continue;
    masks.push_back({std::move(clip), ++order, materials.dependency()});
  }
}

void Scene::solidWires(Dwg_Entity__3DSOLID *p, Mat m) {
  if (!p->wires || !p->num_wires) {
    if (p->version == 2 && p->acis_data && p->sab_size >= 15) {
      try {
        cad_sab::Reader reader(p->acis_data, p->sab_size);
        bool emitted = false;
        reader.boundaries(
            [&](cad_sab::V a, cad_sab::V b) {
              straight3(m, BITCODE_3BD{a[0], a[1], a[2]}, BITCODE_3BD{b[0], b[1], b[2]});
              emitted = true;
            },
            [&](const std::vector<cad_sab::V> &points) {
              // An intersection curve is a single topological edge. Tessellation
              // vertices are for display only, never authored CAD snap endpoints.
              const auto &start = points.front();
              const auto &end = points.back();
              snap(m, start[0], start[1], 0, start[2], true);
              snap(m, end[0], end[1], 0, end[2], true);
              auto previous = transform(m, {start[0], start[1], start[2]});
              for (size_t i = 1; i < points.size(); ++i) {
                const auto &point = points[i];
                const auto next = transform(m, {point[0], point[1], point[2]});
                worldLine(previous, next);
                previous = next;
              }
              emitted = true;
            },
            [&](const std::string &reason) { skipped["ACIS_" + reason]++; });
        if (!emitted)
          skipped["ACIS_without_supported_boundary"]++;
      } catch (const cad_sab::Error &e) {
        skipped["ACIS_" + std::string(e.what())]++;
      }
    } else
      skipped["ACIS_without_display_wires"]++;
    return;
  }
  if (p->num_wires > 100000) {
    skipped["ACIS_invalid_display_wires"]++;
    return;
  }
  auto saved = ink;
  for (unsigned i = 0; i < p->num_wires; i++) {
    auto &w = p->wires[i];
    if (!w.points || w.num_points > 4000000)
      continue;
    Mat frame = m;
    if (w.transform_present) {
      auto t = basis({w.axis_x.x * w.scale.x, w.axis_x.y * w.scale.x, w.axis_x.z * w.scale.x},
                     {w.axis_y.x * w.scale.y, w.axis_y.y * w.scale.y, w.axis_y.z * w.scale.y},
                     {w.axis_z.x * w.scale.z, w.axis_z.y * w.scale.z, w.axis_z.z * w.scale.z},
                     {w.translation.x, w.translation.y, w.translation.z});
      frame = mul(m, t);
    }
    for (unsigned j = 1; j < w.num_points; j++)
      straight3(frame, w.points[j - 1], w.points[j]);
  }
  ink = saved;
}
bool Scene::proxy(const unsigned char *data, size_t size, Mat m, Dwg_Object_LAYER *layer,
                  uint32_t blockColor, void *owner) {
  if (size > 128 * 1024 * 1024) {
    skipped["PROXY_invalid_size"]++;
    return false;
  }
  auto saved = ink;
  bool filled = false, visible = true;
  cad_layers::GpuMaterials::Scope proxyLayer(materials);
  std::vector<Mat> matrices;
  Mat current = m;
  bool rendered = false;
  try {
    proxyRecords(data, size, [&](uint32_t type, ProxyReader &r) {
      auto points = [&](uint32_t n) {
        if (n > 1000000 || n > (r.size - r.pos) / 24)
          throw ProxyError("Invalid proxy vertices");
        std::vector<CadVector> v;
        v.reserve(n);
        for (unsigned k = 0; k < n; k++)
          v.push_back(transform(current, r.vertex()));
        return v;
      };
      auto polygon = [&](const std::vector<CadVector> &v, bool close, bool fill) {
        if (v.size() < 2 || !visible)
          return;
        std::vector<Edge2> edges;
        for (size_t k = 1; k < v.size(); k++)
          edges.push_back({v[k - 1].x, v[k - 1].y, v[k].x, v[k].y});
        if (close)
          edges.push_back({v.back().x, v.back().y, v[0].x, v[0].y});
        if (fill)
          fillPolygon(edges, [&](double x, double y, double u, double v, double a, double b) {
            triangle({}, x, y, u, v, a, b);
          });
        else
          for (auto e : edges)
            straight({}, e.x, e.y, e.u, e.v);
        rendered = true;
      };
      auto string = [&](bool unicode) {
        std::string result;
        if (unicode) {
          std::vector<uint16_t> chars;
          uint16_t c;
          do {
            c = r.read<uint16_t>();
            chars.push_back(c);
          } while (c);
          auto utf = bit_convert_TU((BITCODE_TU)chars.data());
          if (utf) {
            result = utf;
            cg_free(utf);
          }
        } else {
          char c;
          while ((c = r.read<char>()) != 0)
            result += c;
        }
        r.pos = (r.pos + 3) & ~size_t(3);
        if (r.pos > r.size)
          throw ProxyError("Invalid string padding");
        return result;
      };
      switch (type) {
      case 1:
      case 15:
      case 17:
      case 18:
      case 19:
      case 21:
      case 23:
      case 24:
      case 25:
      case 26:
      case 34:
      case 35:
        break;
      case 16: {
        auto index = r.read<uint32_t>();
        visible = true;
        proxyLayer.select(nullptr);
        for (unsigned n = 0; n < dwg->num_objects; n++) {
          auto &o = dwg->object[n];
          if (o.fixedtype != DWG_TYPE_LAYER_CONTROL || !o.tio.object)
            continue;
          auto table = o.tio.object->tio.LAYER_CONTROL;
          if (table && table->entries && index < table->num_entries) {
            auto obj = dwg_ref_object(dwg, table->entries[index]);
            if (obj && obj->fixedtype == DWG_TYPE_LAYER && obj->tio.object) {
              auto own = obj->tio.object->tio.LAYER;
              const auto effective = placementLayer(own, layer, layer && zeroLayer(own));
              proxyLayer.select(effective);
              if (effective) consultedLayers.insert(effective);
              visible = !placementHidden(effective);
              if (!visible) ++skipped["hidden_layer"];
            }
          }
          break;
        }
        break;
      }
      case 14: {
        Dwg_Color c{};
        c.index = r.read<uint32_t>();
        ink = resolve(c, saved, blockColor);
        break;
      }
      case 22: {
        auto c = r.read<uint32_t>();
        auto method = c >> 24;
        if (method == 0xc2)
          ink = c & 0xffffff;
        else if (method == 0xc0)
          ink = saved;
        else if (method == 0xc1)
          ink = blockColor;
        else {
          Dwg_Color q{};
          q.index = c & 0xffff;
          ink = resolve(q, saved, blockColor);
        }
        break;
      }
      case 20:
        filled = r.read<uint32_t>() != 0;
        break;
      case 29:
      case 30: {
        double a[16];
        for (auto &v : a)
          v = r.read<double>();
        matrices.push_back(current);
        current =
            mul(m, basis({a[0], a[4], a[8]}, {a[1], a[5], a[9]}, {a[2], a[6], a[10]}, {a[3], a[7], a[11]}));
        break;
      }
      case 31:
        if (!matrices.empty()) {
          current = matrices.back();
          matrices.pop_back();
        }
        break;
      case 6:
      case 7:
      case 32: {
        auto v = points(r.read<uint32_t>());
        polygon(v, type == 7, type == 7 && filled);
        filled = false;
        break;
      }
      case 2: {
        auto center = r.vertex();
        double radius = r.read<double>();
        auto normal = r.vertex();
        auto axes = cadAxes(normal);
        auto frame = mul(current, basis(axes.x, axes.y, axes.z, center));
        if (visible)
          arc(frame, 0, 0, radius, 0, 2 * M_PI);
        rendered = true;
        filled = false;
        break;
      }
      case 4: {
        auto center = r.vertex();
        double radius = r.read<double>();
        auto normal = normalized(r.vertex()), x = normalized(r.vertex());
        double sweep = r.read<double>();
        if (visible)
          arc(mul(current, basis(x, cross(normal, x), normal, center)), 0, 0, radius, 0, sweep);
        rendered = true;
        filled = false;
        break;
      }
      case 44: {
        auto center = r.vertex(), normal = r.vertex();
        double major = r.read<double>(), minor = r.read<double>(), start = r.read<double>(),
               end = r.read<double>(), angle = r.read<double>();
        auto axes = cadAxes(normal);
        auto frame = mul(current, basis(axes.x, axes.y, axes.z, center));
        frame = mul(frame, Mat{cos(angle) * major, sin(angle) * major, -sin(angle) * minor,
                               cos(angle) * minor, 0, 0});
        double sweep = end - start;
        if (sweep <= 0)
          sweep += 2 * M_PI;
        if (visible)
          arc(frame, 0, 0, 1, start, sweep);
        rendered = true;
        filled = false;
        break;
      }
      case 10:
      case 11:
      case 36:
      case 38: {
        auto at = r.vertex(), normal = normalized(r.vertex()), x = normalized(r.vertex());
        double height = 0, width = 1, oblique = 0;
        std::string value;
        uint32_t backwards = 0, upside = 0;
        if (type == 10 || type == 36) {
          height = r.read<double>();
          width = r.read<double>();
          oblique = r.read<double>();
          value = string(type == 36);
        } else {
          value = string(type == 38);
          r.read<uint32_t>();
          r.read<uint32_t>();
          height = r.read<double>();
          width = r.read<double>();
          oblique = r.read<double>();
          r.read<double>();
          backwards = r.read<uint32_t>();
          upside = r.read<uint32_t>();
          r.read<uint32_t>();
          r.read<uint32_t>();
          r.read<uint32_t>();
        }
        auto frame = mul(current, basis(x, cross(normal, x), normal, at));
        if (std::isfinite(oblique) && std::abs(oblique) < 1.5)
          frame = mul(frame, Mat{backwards ? -1. : 1., 0, tan(oblique), upside ? -1. : 1., 0, 0});
        if (visible && owner)
          text(owner, "TEXT", "", frame, 0, 0, height, 0, width, 0, 0, 0, 0, value.c_str());
        rendered = true;
        filled = false;
        break;
      }
      case 8: {
        auto rows = r.read<uint32_t>(), cols = r.read<uint32_t>();
        if (rows < 2 || cols < 2 || uint64_t(rows) * cols > 1000000)
          throw ProxyError("Invalid proxy mesh");
        auto v = points(rows * cols);
        for (unsigned y = 1; y < rows; y++)
          for (unsigned x = 1; x < cols; x++)
            polygon(
                {v[(y - 1) * cols + x - 1], v[(y - 1) * cols + x], v[y * cols + x], v[y * cols + x - 1]},
                true, true);
        filled = false;
        break;
      }
      case 9: {
        auto v = points(r.read<uint32_t>());
        auto entries = r.read<uint32_t>();
        if (entries > (r.size - r.pos) / 4)
          throw ProxyError("Invalid proxy faces");
        for (unsigned k = 0; k < entries;) {
          int n = r.read<int32_t>();
          k++;
          if (n == INT32_MIN || unsigned(std::abs(n)) > entries - k)
            throw ProxyError("Invalid proxy face");
          std::vector<CadVector> face;
          for (unsigned j = 0; j < unsigned(std::abs(n)); j++) {
            auto index = r.read<uint32_t>();
            k++;
            if (index >= v.size())
              throw ProxyError("Invalid proxy index");
            face.push_back(v[index]);
          }
          polygon(face, true, true);
        }
        filled = false;
        break;
      }
      default:
        skipped["PROXY_command_" + std::to_string(type)]++;
      }
    });
  } catch (const ProxyError &) {
    skipped["PROXY_malformed"]++;
  }
  ink = saved;
  return rendered;
}
