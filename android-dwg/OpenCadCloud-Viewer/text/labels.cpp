#include "scene/scene.h"
#include "text/text_placement.h"

void Scene::rememberText(const decltype(textTemplates)::key_type &key, TextTemplate &&item) {
  const size_t budget = std::min<size_t>(16 * 1024 * 1024, templateBudget / 4);
  const size_t bytes = item.outline.size() * sizeof(float) + item.fills.size() * sizeof(FilledTriangle) +
                       std::get<0>(key).size() + std::get<1>(key).size() + 256;
  if (bytes > budget)
    return;
  while (bytes > budget - textTemplateBytes) {
    const auto oldest = textAge.front();
    textTemplates.erase(oldest.first);
    textTemplateBytes -= oldest.second;
    textAge.pop_front();
  }
  auto [entry, inserted] = textTemplates.emplace(key, std::move(item));
  if (inserted) {
    textAge.emplace_back(entry, bytes);
    textTemplateBytes += bytes;
  }
}
void Scene::text(void *entity, const char *type, const char *field, Mat m, double x, double y,
                 double height, double angle, double width, int ha, int va, double wrap, double fitSpan,
                 const char *supplied, BITCODE_H suppliedStyle, bool frame, int background,
                 uint32_t backgroundColor, double padding) {
  if (!std::isfinite(height) || height <= 0 || !std::isfinite(width) || width == 0) {
    skipped["invalid_text"]++;
    return;
  }
  char *value = nullptr;
  int allocated = 0;
  if (supplied)
    value = const_cast<char *>(supplied);
  else if (!dwg_dynapi_entity_utf8text(entity, type, field, &value, &allocated, nullptr) || !value)
    return;
  BITCODE_H styleRef = suppliedStyle;
  char *font = nullptr;
  int fontAllocated = 0;
  if ((suppliedStyle || dwg_dynapi_entity_value(entity, type, "style", &styleRef, nullptr)) && styleRef) {
    auto st = dwg_ref_object(dwg, styleRef);
    if (st && st->fixedtype == DWG_TYPE_STYLE)
      dwg_dynapi_entity_utf8text(st->tio.object->tio.STYLE, "STYLE", "name", &font, &fontAllocated,
                                 nullptr);
  }
  if (styleRef && registeredTextStyles.insert(styleRef->absolute_ref).second) {
    auto st = dwg_ref_object(dwg, styleRef);
    char *filename = nullptr;
    int fileAllocated = 0;
    if (st && st->fixedtype == DWG_TYPE_STYLE &&
        dwg_dynapi_entity_utf8text(st->tio.object->tio.STYLE, "STYLE", "font_file", &filename,
                                   &fileAllocated, nullptr) &&
        filename) {
      try {
        host->registerTextStyle(font ? font : "STANDARD", filename);
      } catch (...) {
        if (fileAllocated)
          cg_free(filename);
        if (allocated)
          cg_free(value);
        if (fontAllocated)
          cg_free(font);
        throw;
      }
    }
    if (fileAllocated)
      cg_free(filename);
  }
  const auto key = std::make_tuple(std::string(value), std::string(font ? font : "STANDARD"), wrap, height);
  if (allocated)
    cg_free(value);
  if (fontAllocated)
    cg_free(font);
  auto found = textTemplates.find(key);
  TextTemplate prepared;
  bool cached = found != textTemplates.end();
  if (cached)
    textTemplateHits++;
  else {
    int objectError = 0;
    auto object = dwg_obj_generic_to_object(entity, &objectError);
    char handle[32]{};
    if (object)
      snprintf(handle, sizeof(handle), "%llX", (unsigned long long)object->handle.value);
    auto encoding = dwg_codepage_dxfstr((Dwg_Codepage)dwg->header.codepage);
    try {
      prepared.outline =
          host->outline(std::get<0>(key), std::get<1>(key), encoding ? encoding : "WINDOWS-1252",
                        dwg->header.version >= R_2007, handle, wrap, height);
    } catch (const std::exception &) {
      skipped["text_outline_failed"]++;
      return;
    }
  }
  const auto &p = cached ? found->second.outline : prepared.outline;
  const auto length = p.size();
  if (length < 4)
    return;
  double oblique = 0;
  BITCODE_BS generation = 0;
  if (!supplied && std::string(type) != "MTEXT") {
    dwg_dynapi_entity_value(entity, type, "oblique_angle", &oblique, nullptr);
    dwg_dynapi_entity_value(entity, type, "generation", &generation, nullptr);
  }
  Mat t = cadTextPlacement(m, {p[0], p[1], p[2], p[3]}, x, y, height, angle, width, ha, va, fitSpan,
                           oblique, generation);
  if (frame || background) {
    double pad = std::max(0.0, padding);
    double x0 = p[0] - pad, y0 = p[1] - pad, x1 = p[2] + pad, y1 = p[3] + pad;
    if (background) {
      ClipPolygon bounds;
      for (auto v : std::vector<ClipPoint>{{x0, y0}, {x1, y0}, {x1, y1}, {x0, y1}}) {
        auto q = transform(t, {v.x, v.y, 0});
        bounds.push_back({q.x, q.y});
      }
      addMask(std::move(bounds));
      if (background == 2) {
        auto color = ink;
        ink = backgroundColor;
        triangle(t, x0, y0, x1, y0, x1, y1);
        triangle(t, x0, y0, x1, y1, x0, y1);
        ink = color;
      }
    }
    if (frame) {
      line(t, x0, y0, x1, y0);
      line(t, x1, y0, x1, y1);
      line(t, x1, y1, x0, y1);
      line(t, x0, y1, x0, y0);
    }
  }
  const auto inheritedInk = ink;
  struct FillScope {
    bool &value;
    bool previous;
    ~FillScope() { value = previous; }
  } scope{textFill, textFill};
  textFill = true;
  const bool emitOutline = capture || !activeClips.empty();
  std::vector<Edge2> outline;
  if (!cached && textFillEnabled)
    outline.reserve((length - 4) / 6);
  int runColor = 0;
  auto colorInk = [&](int color) {
    return (tableSlot || color == 0) ? inheritedInk
           : color < 0               ? uint32_t(-int64_t(color) - 1)
           : color == 7              ? 0x1ffffff
                                     : dwg_rgb_palette_index(color);
  };
  auto flush = [&]() {
    if (!cached && textFillEnabled && !outline.empty())
      fillText(outline, [&](double a, double b, double c, double d, double e, double f) {
        prepared.fills.push_back({{a, b, c, d, e, f}, uint32_t(runColor), true});
      });
    outline.clear();
  };
  if (emitOutline || (!cached && textFillEnabled))
    for (size_t i = 4; i + 5 < length; i += 6) {
      int color = (int)p[i + 4];
      if (color != runColor) {
        flush();
        runColor = color;
      }
      if (emitOutline) {
        ink = colorInk(color);
        line(t, p[i], p[i + 1], p[i + 2], p[i + 3]);
      }
      if (captureBudget.full()) {
        ink = inheritedInk;
        return;
      }
      if (!cached && textFillEnabled) {
        if (p[i + 5] != 0)
          outline.push_back({p[i], p[i + 1], p[i + 2], p[i + 3]});
        else
          flush();
      }
    }
  flush();
  const auto &triangles = cached ? found->second.fills : prepared.fills;
  if (!capture && activeClips.empty()) {
    auto meshKey = std::tuple_cat(
        key,
        std::make_tuple(inheritedInk | (snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u),
                        materials.templateDependency()));
    auto known = textMeshes.find(meshKey);
    std::shared_ptr<BlockTemplate> mesh;
    const size_t estimate =
        (length - 4) / 6 * sizeof(CachedLine) + triangles.size() * sizeof(FilledTriangle);
    if (known != textMeshes.end())
      mesh = known->second;
    // A few large outlines could exhaust the shared text pool halfway
    // through a sheet. Filtering an earlier layer then changed which later
    // labels were instanced above the line tiles. Route oversized labels
    // consistently through the ordinary full geometry path.
    else if ((!materials.ordered() || estimate <= 64 * 1024) &&
             textMeshBytes + estimate <= templateBudget / 2) {
      mesh = std::make_shared<BlockTemplate>();
      mesh->lines.reserve((length - 4) / 6);
      mesh->fills.reserve(triangles.size());
      for (size_t i = 4; i + 5 < length; i += 6)
        mesh->lines.push_back(
            {p[i], p[i + 1], p[i + 2], p[i + 3],
             materials.pack(colorInk((int)p[i + 4]) |
                            (snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u))});
      for (auto f : triangles) {
        f.ink = materials.pack(colorInk(int32_t(f.ink)));
        mesh->fills.push_back(f);
      }
      textMeshBytes += estimate;
      textMeshes.emplace(std::move(meshKey), mesh);
    }
    if (mesh)
      replay(mesh, t);
    else {
      for (size_t i = 4; i + 5 < length; i += 6) {
        ink = colorInk((int)p[i + 4]);
        line(t, p[i], p[i + 1], p[i + 2], p[i + 3]);
      }
      for (auto f : triangles) {
        ink = colorInk(int32_t(f.ink));
        triangle(t, f.p[0], f.p[1], f.p[2], f.p[3], f.p[4], f.p[5]);
      }
    }
  } else
    for (const auto &f : triangles) {
      ink = colorInk(int32_t(f.ink));
      triangle(t, f.p[0], f.p[1], f.p[2], f.p[3], f.p[4], f.p[5]);
    }
  ink = inheritedInk;
  textCount++;
  if (!cached && textFillEnabled)
    rememberText(key, std::move(prepared));
}
void Scene::drawMText(Dwg_Entity_MTEXT *p, Mat m, uint32_t blockColor) {

  if (!validExtrusion(p->extrusion)) {
    skipped["MTEXT_invalid_extrusion"]++;
    return;
  }
  auto normal = normalized({p->extrusion.x, p->extrusion.y, p->extrusion.z});
  auto x = CadVector{p->x_axis_dir.x, p->x_axis_dir.y, p->x_axis_dir.z};
  if (hypot(hypot(x.x, x.y), x.z) < 1e-12)
    x = cadAxes(normal).x;
  else
    x = normalized(x);
  auto frame = basis(x, cross(normal, x), normal, {p->ins_pt.x, p->ins_pt.y, p->ins_pt.z});
  int at = std::clamp((int)p->attachment, 1, 9) - 1;
  text(p, "MTEXT", "text", mul(m, frame), 0, 0, p->text_height, 0, 1, at % 3, 3 - at / 3,
       p->rect_width / p->text_height, 0, nullptr, nullptr, (p->bg_fill_flag & 16) != 0,
       (p->bg_fill_flag & 2)   ? 1
       : (p->bg_fill_flag & 1) ? 2
                               : 0,
       resolve(p->bg_fill_color, ink, blockColor), std::max(0.0, (double(p->bg_fill_scale) - 1) / 2));
}
