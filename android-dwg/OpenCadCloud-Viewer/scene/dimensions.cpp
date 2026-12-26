#include "scene/scene.h"
#include "platform_log.h"
extern "C" {
#include "reader/lazy_records.h"
}
#include "geometry/cad_fit.h"
#include "geometry/leader_geometry.h"
#include "text/cad_tch_layout.h"

void Scene::arrow(Mat m, CadVector at, CadVector toward, double size, BITCODE_H handle,
                  Dwg_Object_LAYER *layer) {
  double length = hypot(toward.x - at.x, toward.y - at.y);
  if (!std::isfinite(size) || size <= 0 || length < 1e-12)
    return;
  double dx = (toward.x - at.x) / length, dy = (toward.y - at.y) / length;
  auto b = handle ? dwg_ref_object(dwg, handle) : nullptr;
  if (b && b->fixedtype == DWG_TYPE_BLOCK_HEADER) {
    auto base = b->tio.object->tio.BLOCK_HEADER->base_pt;
    Mat t{-dx * size, -dy * size, dy * size, -dx * size, at.x, at.y};
    t.x -= t.a * base.x + t.c * base.y;
    t.y -= t.b * base.x + t.d * base.y;
    auto savedInk = ink;
    block(b, mul(m, t), ink, layer);
    ink = savedInk;
  } else {
    double bx = at.x + dx * size, by = at.y + dy * size, w = size / 6;
    triangle(m, at.x, at.y, bx - dy * w, by + dx * w, bx + dy * w, by - dx * w);
  }
}
void Scene::leader(Dwg_Entity_LEADER *p, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor) {
  if (!p->points || p->num_points < 2 || p->num_points > 100000) {
    skipped["LEADER_invalid"]++;
    return;
  }
  auto styleObject = p->dimstyle ? dwg_ref_object(dwg, p->dimstyle) : nullptr;
  auto style = styleObject && styleObject->fixedtype == DWG_TYPE_DIMSTYLE
                   ? styleObject->tio.object->tio.DIMSTYLE
                   : nullptr;
  double scale = style && style->DIMSCALE != 0 ? style->DIMSCALE : 1;
  double size = style ? style->DIMASZ * scale : p->dimasz;
  if (style)
    ink = resolve(style->DIMCLRD, ink, blockColor);
  std::vector<CadVector> vertices;
  for (unsigned i = 0; i < p->num_points; i++)
    vertices.push_back({p->points[i].x, p->points[i].y, p->points[i].z});
  if (p->annot_type == 0 && p->hookline_on && p->box_width > 0 && (!style || style->DIMTAD != 0)) {
    auto q = vertices.back();
    double gap = style ? style->DIMGAP : p->dimgap;
    double length = gap * scale + p->box_width, sign = p->hookline_dir ? -1 : 1;
    vertices.push_back({q.x + p->x_direction.x * length * sign, q.y + p->x_direction.y * length * sign,
                        q.z + p->x_direction.z * length * sign});
  }
  if (p->path_type == 1) {
    leaderSpline(m, vertices);
  } else
    for (size_t i = 1; i < vertices.size(); i++)
      straight(m, vertices[i - 1].x, vertices[i - 1].y, vertices[i].x, vertices[i].y);
  if (p->arrowhead_on)
    arrow(m, vertices[0], vertices[1], size, style ? style->DIMLDRBLK : nullptr, layer);
}
void Scene::leaderSpline(Mat m, const std::vector<CadVector> &vertices) {
  std::vector<SplinePoint> fit;
  for (auto v : vertices) {
    auto q = transform(m, v);
    if (fit.empty() || hypot(q.x - fit.back().x, q.y - fit.back().y) > 1e-10)
      fit.push_back({q.x, q.y, 1});
  }
  if (fit.size() < 2)
    return;
  SplinePoint start{fit[1].x - fit[0].x, fit[1].y - fit[0].y},
      end{fit.back().x - fit[fit.size() - 2].x, fit.back().y - fit[fit.size() - 2].y};
  if (!cadFit(fit, [&](auto a, auto b) { line({}, a.x, a.y, b.x, b.y); }, &start, &end))
    skipped["LEADER_invalid_spline"]++;
}
void Scene::multiLeader(Dwg_Entity_MULTILEADER *p, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor) {
  auto &ctx = p->ctx;
  auto saved = ink;
  if (ctx.has_content_txt && ctx.content.txt.default_text) {
    auto &txt = ctx.content.txt;
    auto raw = dwg->header.version >= R_2007 ? bit_convert_TU((BITCODE_TU)txt.default_text)
                                             : strdup(txt.default_text);
    if (raw) {
      double height = ctx.text_height;
      int at = std::clamp(int(txt.alignment), 1, 9) - 1;
      ink = resolve(txt.color, saved, blockColor);
      if (validExtrusion(txt.normal) && height > 0) {
        auto normal = normalized({txt.normal.x, txt.normal.y, txt.normal.z});
        auto x = CadVector{txt.direction.x, txt.direction.y, txt.direction.z};
        double length = hypot(hypot(x.x, x.y), x.z);
        if (length < 1e-12)
          x = cadAxes(normal).x;
        else
          x = normalized(x);
        auto y = cross(normal, x);
        Mat frame = basis(x, y, normal, {txt.location.x, txt.location.y, txt.location.z});
        text(p, "MTEXT", "", mul(m, frame), 0, 0, height, 0, 1, at % 3, 3 - at / 3,
             txt.width * (ctx.scale_factor > 0 ? ctx.scale_factor : 1) / height, 0, raw,
             txt.style ? txt.style : p->text_style, p->has_text_frame,
             txt.is_bg_mask_fill ? 1
             : txt.is_bg_fill    ? 2
                                 : 0,
             resolve(txt.bg_color, saved, blockColor), std::max(0.0, (txt.bg_scale - 1) / 2));
      } else
        skipped["MLEADER_invalid_text"]++;
      cg_free(raw);
    }
  }
  if (ctx.has_content_blk) {
    auto &q = ctx.content.blk;
    auto b = dwg_ref_object(dwg, q.block_table);
    if (b && b->fixedtype == DWG_TYPE_BLOCK_HEADER && validExtrusion(q.normal)) {
      auto axes = cadAxes({q.normal.x, q.normal.y, q.normal.z});
      double c = cos(q.rotation), s = sin(q.rotation);
      Mat rotate{c * q.scale.x, s * q.scale.x, -s * q.scale.y, c * q.scale.y, 0, 0};
      rotate.i = q.scale.z;
      auto frame = basis(axes.x, axes.y, axes.z, {q.location.x, q.location.y, q.location.z});
      auto t = mul(frame, rotate);
      auto base = b->tio.object->tio.BLOCK_HEADER->base_pt;
      auto shift = transform(t, {base.x, base.y, base.z});
      t.x -= shift.x - q.location.x;
      t.y -= shift.y - q.location.y;
      t.z -= shift.z - q.location.z;
      auto model = mul(m, t);
      ink = resolve(q.color, saved, blockColor);
      block(b, model, ink, layer);
      if (p->blocklabels && p->num_blocklabels < 100000)
        for (unsigned k = 0; k < p->num_blocklabels; k++) {
          auto &label = p->blocklabels[k];
          auto object = dwg_ref_object(dwg, label.attdef);
          if (!object || object->fixedtype != DWG_TYPE_ATTDEF || !label.label_text)
            continue;
          auto def = object->tio.entity->tio.ATTDEF;
          if (def->flags & 1)
            continue;
          auto raw = dwg->header.version >= R_2007 ? bit_convert_TU((BITCODE_TU)label.label_text)
                                                   : strdup(label.label_text);
          if (raw) {
            ink = resolve(object->tio.entity->color, saved, blockColor);
            singleText(def, "ATTDEF", "default_value", model, raw);
            cg_free(raw);
          }
        }
    } else
      skipped["MLEADER_missing_block"]++;
  }
  if (ctx.num_leaders > 100000 || (!ctx.leaders && ctx.num_leaders)) {
    skipped["MLEADER_invalid"]++;
    ink = saved;
    return;
  }
  // Like the web renderer, use stored entity/context values even with dangling styles.
  auto style = p->mleaderstyle ? dwg_ref_object(dwg, p->mleaderstyle) : nullptr;
  if (!style || style->fixedtype != DWG_TYPE_MLEADERSTYLE)
    skipped["MLEADER_default_style"]++;
  for (unsigned i = 0; i < ctx.num_leaders; i++) {
    auto &node = ctx.leaders[i];
    if (!node.lines || node.num_lines > 100000)
      continue;
    for (unsigned j = 0; j < node.num_lines; j++) {
      auto &q = node.lines[j];
      int type = (q.flags & 1) ? q.type : p->type;
      if (type == 0)
        continue;
      if (!q.points || q.num_points < 1 || q.num_points > 100000) {
        skipped["MLEADER_invalid_line"]++;
        continue;
      }
      ink = resolve((q.flags & 2) ? q.color : p->line_color, saved, blockColor);
      std::vector<CadVector> v;
      for (unsigned k = 0; k < q.num_points; k++)
        v.push_back({q.points[k].x, q.points[k].y, q.points[k].z});
      CadVector end{node.lastleaderlinepoint.x, node.lastleaderlinepoint.y, node.lastleaderlinepoint.z};
      if (node.has_lastleaderlinepoint) {
        if (node.attach_dir == 0) {
          if (p->has_dogleg && type != 2)
            v.push_back(end);
          v.push_back(leaderLanding(end, {node.dogleg_vector.x, node.dogleg_vector.y, node.dogleg_vector.z},
                                    node.dogleg_length));
        } else
          v.push_back(end);
      }
      if (v.size() < 2)
        continue;
      double size = (q.flags & 16) ? q.arrow_size : ctx.arrow_size;
      if (size > 0 && hypot(v[1].x - v[0].x, v[1].y - v[0].y) > 2 * size) {
        arrow(m, v[0], v[1], size, (q.flags & 32) ? q.arrow_handle : p->arrow_handle, layer);
        v[0] = leaderLanding(v[0], {v[1].x - v[0].x, v[1].y - v[0].y, v[1].z - v[0].z}, size);
      }
      if (type == 2) {
        leaderSpline(m, v);
        continue;
      }
      if (type != 1) {
        skipped["MLEADER_unknown_line_type"]++;
        continue;
      }
      std::vector<Edge2> breaks;
      auto append = [&](Dwg_LEADER_Break *list, unsigned n) {
        if (list && n < 100000)
          for (unsigned k = 0; k < n; k++)
            breaks.push_back({list[k].start.x, list[k].start.y, list[k].end.x, list[k].end.y});
      };
      append(q.breaks, q.num_breaks);
      append(node.breaks, node.num_breaks);
      for (size_t k = 1; k < v.size(); k++)
        for (auto edge : leaderBreaks({v[k - 1].x, v[k - 1].y, v[k].x, v[k].y}, breaks))
          line(m, edge.x, edge.y, edge.u, edge.v);
    }
  }
  ink = saved;
}

void Scene::drawDimension(Dwg_DIMENSION_common *p, Mat m, Dwg_Object_LAYER *layer) {
  auto b = dwg_ref_object(dwg, p->block);

  if (b)
    block(b, m, ink, layer);
  else
    skipped["dimension_without_display_block"]++;
}

bool Scene::tchDimension(Dwg_Object *o, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor) {
  if (o->fixedtype != DWG_TYPE_UNKNOWN_ENT)
    return false;
  bool match = false;
  for (unsigned k = 0; k < dwg->num_classes; k++)
    if (dwg->dwg_class[k].number == o->type && dwg->dwg_class[k].dxfname &&
        !strcmp(dwg->dwg_class[k].dxfname, "TCH_DIMENSION2"))
      match = true;
  if (!match)
    return false;
  cad_tch::Run run;
  cad_tch::Style style;
  std::vector<cad_tch::Primitive> plan;
  Dwg_Object_DIMSTYLE *d = nullptr;
  Dwg_Object *arrow = nullptr;
  try {
    if (cg_lazy_materialize_unknown(o))
      throw std::runtime_error("cannot restore dimension data");
    run = cad_tch::decode((unsigned char *)o->unknown_bits, (o->num_unknown_bits + 7) / 8,
                          o->num_unknown_bits, o->bitsize - (o->size * 8 - o->num_unknown_bits));
    auto so = dwg_resolve_handle(dwg, run.style);
    if (!so || so->fixedtype != DWG_TYPE_DIMSTYLE)
      throw std::runtime_error("missing style");
    d = so->tio.object->tio.DIMSTYLE;
    if (d->DIMALT || d->DIMTOL || d->DIMLIM || d->DIMSAH || d->DIMLUNIT != 2)
      throw std::runtime_error("unsupported style options");
    style.height = d->DIMTXT;
    style.arrow = d->DIMASZ;
    style.gap = d->DIMGAP;
    style.extensionOffset = d->DIMEXO;
    style.extensionBeyond = d->DIMEXE;
    style.factor = d->DIMLFAC;
    style.rounding = d->DIMRND;
    style.tick = d->DIMTSZ;
    style.scale = d->DIMSCALE;
    style.decimals = d->DIMDEC;
    style.zeroSuppression = d->DIMZIN;
    style.above = d->DIMTAD;
    style.suppressFirst = d->DIMSE1;
    style.suppressSecond = d->DIMSE2;
    char *post = nullptr;
    int allocated = 0;
    if (dwg_dynapi_entity_utf8text(d, "DIMSTYLE", "DIMPOST", &post, &allocated, nullptr) && post)
      style.post = post;
    if (allocated)
      cg_free(post);
    if (d->DIMBLK && d->DIMBLK->absolute_ref) {
      arrow = dwg_ref_object(dwg, d->DIMBLK);
      if (!arrow || arrow->fixedtype != DWG_TYPE_BLOCK_HEADER)
        throw std::runtime_error("missing arrow block");
    }
    auto font = dwg_ref_object(dwg, d->DIMTXSTY);
    if (!font || font->fixedtype != DWG_TYPE_STYLE)
      throw std::runtime_error("missing text style");
    plan = cad_tch::layout(run, style);
  } catch (const std::exception &ex) {
    __android_log_print(ANDROID_LOG_INFO, "OpenCadCloudTCH", "%llX: %s",
                        (unsigned long long)o->handle.value, ex.what());
    return false;
  }
  const uint32_t base = ink;
  const bool oldSnap = snapExcluded, oldCrossing = leaderCrossing;
  snapExcluded = true;
  leaderCrossing = true;
  for (const auto &p : plan) {
    ink = resolve(p.role == 0 ? d->DIMCLRD : p.role == 1 ? d->DIMCLRE : d->DIMCLRT, base, blockColor);
    if (p.kind == 0)
      line(m, p.a.x, p.a.y, p.b.x, p.b.y);
    else if (p.kind == 1)
      text(o->tio.entity->tio.POINT, "UNKNOWN_ENT", "", m, p.a.x, p.a.y, p.size, p.angle, 1, 1, 2, 0, 0,
           p.text.c_str(), d->DIMTXSTY);
    else {
      double c = cos(p.angle) * p.size, s = sin(p.angle) * p.size;
      Mat t{c, s, -s, c, p.a.x, p.a.y};
      if (arrow) {
        auto b = arrow->tio.object->tio.BLOCK_HEADER->base_pt;
        t.x -= t.a * b.x + t.c * b.y;
        t.y -= t.b * b.x + t.d * b.y;
        block(arrow, mul(m, t), ink, layer);
      } else
        triangle(mul(m, t), 0, 0, 1, .15, 1, -.15);
    }
  }
  ink = base;
  snapExcluded = oldSnap;
  leaderCrossing = oldCrossing;
  return true;
}
