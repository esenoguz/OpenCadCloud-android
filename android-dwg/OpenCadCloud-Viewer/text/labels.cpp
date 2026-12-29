#include "scene/scene.h"
#include "text/text_placement.h"
#include <chrono>

namespace {
struct LabelTimer {
  using Clock = std::chrono::steady_clock;
  uint64_t& elapsed;
  Clock::time_point start = Clock::now();
  ~LabelTimer() {
    elapsed += std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start).count();
  }
};

CadClip::Decision classifyLabelFills(const CadClip &clip, Mat m, const std::vector<FilledTriangle> &faces) {
  using Decision = CadClip::Decision;
  if (faces.size() < 4 || clip.inverted || !clip.convex || clip.polygon.size() < 3)
    return Decision::Split;

  // Glyphs may overhang the layout box. Bound the actual tessellation instead.
  double left = faces.front().p[0], right = left;
  double bottom = faces.front().p[1], top = bottom;
  for (const auto &face : faces) {
    for (int i = 0; i < 6; i += 2) {
      const double x = face.p[i], y = face.p[i + 1];
      if (!std::isfinite(x) || !std::isfinite(y)) return Decision::Split;
      left = std::min(left, x);
      right = std::max(right, x);
      bottom = std::min(bottom, y);
      top = std::max(top, y);
    }
  }

  // Match emitTriangle's arithmetic. Each world coordinate reaches its
  // extrema at local corners even for mirrored or oblique placements.
  auto world = [&](double x, double y) {
    return ClipPoint{m.a * x + m.c * y + m.x, m.b * x + m.d * y + m.y};
  };
  const std::array<ClipPoint, 4> corners{
      world(left, bottom), world(right, bottom), world(right, top), world(left, top)};
  double minX = corners[0].x, maxX = minX, minY = corners[0].y, maxY = minY;
  for (auto p : corners) {
    if (!std::isfinite(p.x) || !std::isfinite(p.y)) return Decision::Split;
    minX = std::min(minX, p.x);
    maxX = std::max(maxX, p.x);
    minY = std::min(minY, p.y);
    maxY = std::max(maxY, p.y);
  }
  if (maxX < clip.l || minX > clip.r || maxY < clip.b || minY > clip.t)
    return Decision::Discard;
  if (!(minX > clip.l && maxX < clip.r && minY > clip.b && maxY < clip.t))
    return Decision::Split;
  if (clip.rectangle) return Decision::Keep;

  // Test the least interior corner against each CCW edge. Leave the
  // contains() tolerance band and ambiguous rings to per-face clipping.
  auto a = clip.polygon.back();
  for (auto b : clip.polygon) {
    const ClipPoint nearest{b.y > a.y ? maxX : minX, b.x > a.x ? minY : maxY};
    if (!(clipCross(a, b, nearest) > 1e-8)) return Decision::Split;
    a = b;
  }
  return clip.contains({minX, minY}) ? Decision::Keep : Decision::Split;
}
}

void Scene::rememberText(const decltype(textTemplates)::key_type &key, TextTemplate &&item) {
  const size_t budget = std::min<size_t>(16 * 1024 * 1024, templateBudget / 4) + extraTextBudget / 4;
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
void Scene::text(Mat m, double x, double y,
                 double height, double angle, double width, int ha, int va, double wrap, double fitSpan,
                 const char *supplied, bool frame, int background,
                 uint32_t backgroundColor, double padding, const char *importedStyle, uint64_t importedHandle,
                 double oblique, uint16_t generation) {
  if (!std::isfinite(height) || height <= 0 || !std::isfinite(width) || width == 0) {
    skipped["invalid_text"]++;
    return;
  }
  if (!supplied) return;
  LabelTimer labelTimer{labelNs};
  // Only text overrides make outline and tessellation depend on the entity.
  // Preserve the original handle for disk lookups and emit placements in traversal order.
  const bool canShare = !capture && activeClips.empty() && depths.empty();
  const auto handleKey = host->hasTextOverrides() ? importedHandle : uint64_t{0};
  const uint32_t lineFlags = snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u;
  LabelMeshKey meshKey{supplied, importedStyle ? importedStyle : "STANDARD", wrap, height,
                       handleKey, ink | lineFlags, materials.dependency(), tableSlot != 0, textFillEnabled};
  auto known = canShare ? textMeshes.find(meshKey) : textMeshes.end();
  if (known != textMeshes.end() && !frame && !background) {
    const auto &label = known->second;
    auto placement = cadTextPlacement(m, {label.left, label.bottom, label.right, label.top},
        x, y, height, angle, width, ha, va, fitSpan, oblique, generation);
    replay(label.geometry, placement);
    ++textTemplateHits;
    ++textMeshHits;
    ++textCount;
    return;
  }
  // A mesh hit needs no second copy of either string.
  LabelKey key{std::get<0>(meshKey), std::get<1>(meshKey), wrap, height, handleKey};
  auto found = textTemplates.find(key);
  TextTemplate prepared;
  bool cached = found != textTemplates.end();
  if (cached)
    textTemplateHits++;
  else {
    char handle[32]{};
    if (importedHandle)
      snprintf(handle, sizeof(handle), "%llX", static_cast<unsigned long long>(importedHandle));
    try {
      LabelTimer outlineTimer{outlineNs};
      prepared.outline =
          host->outline(std::get<0>(key), std::get<1>(key), "UTF-8", true, handle, wrap, height);
    } catch (const std::exception &) {
      skipped["text_outline_failed"]++;
      return;
    }
  }
  const auto &p = cached ? found->second.outline : prepared.outline;
  const auto length = p.size();
  if (length < 4)
    return;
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
  const bool emitOutline = !canShare;
  std::vector<Edge2> outline;
  if (!cached && textFillEnabled)
    outline.reserve((length - 4) / 6);
  int runColor = 0;
  auto colorInk = [&](int color) {
    return (tableSlot || color == 0) ? inheritedInk
           : color < 0               ? uint32_t(-int64_t(color) - 1)
           : color == 7              ? 0x1ffffff
                                     : aciRgb(color);
  };
  auto flush = [&]() {
    if (!cached && textFillEnabled && !outline.empty()) {
      LabelTimer fillTimer{textFillNs};
      fillText(outline, [&](double a, double b, double c, double d, double e, double f) {
        // Apply the same local degeneracy test before either output path.
        if (std::abs((c-a)*(f-b) - (e-a)*(d-b)) < 1e-15) return;
        prepared.fills.push_back({{a, b, c, d, e, f}, uint32_t(runColor), true});
      });
    }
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
  auto &item = cached ? found->second : prepared;
  const auto &triangles = item.retained ? *item.retained : item.fills;
  if (canShare) {
    // Layer dependencies and snap flags stay constant for this placement.
    // Reuse the material across adjacent edges and faces of the same color.
    int previousColor = 0;
    uint32_t packed = 0;
    bool haveColor = false;
    auto material = [&](int color) {
      if (!haveColor || previousColor != color) {
        packed = materials.pack(colorInk(color));
        previousColor = color;
        haveColor = true;
      }
      return packed;
    };
    std::shared_ptr<BlockTemplate> mesh;
    const size_t estimate =
        (length - 4) / 6 * sizeof(CachedLine) + triangles.size() * sizeof(FilledTriangle);
    if (known != textMeshes.end()) {
      mesh = known->second.geometry;
      ++textMeshHits;
    }
    // Repeated inserts can share geometry starting at their first placement.
    else if ((cached || repeatedTextBlock) && estimate &&
             textMeshBytes + estimate <= templateBudget / 2 + extraTextBudget * 3 / 4) {
      mesh = std::make_shared<BlockTemplate>();
      mesh->lines.reserve((length - 4) / 6);
      mesh->fills.reserve(triangles.size());
      for (size_t i = 4; i + 5 < length; i += 6)
        mesh->lines.push_back(
            {p[i], p[i + 1], p[i + 2], p[i + 3],
             material((int)p[i + 4]) | lineFlags});
      for (auto f : triangles) {
        f.ink = material(int32_t(f.ink));
        mesh->fills.push_back(f);
      }
      textMeshBytes += estimate;
      textMeshes.emplace(std::move(meshKey), LabelMesh{mesh, p[0], p[1], p[2], p[3]});
      ++textMeshCandidates;
    }
    if (mesh)
      replay(mesh, t);
    else {
      for (size_t i = 4; i + 5 < length; i += 6) {
        emitLine(t, p[i], p[i + 1], p[i + 2], p[i + 3], material((int)p[i + 4]) | lineFlags);
      }
      // Keep overflow glyphs on the direct path. Retain monochrome local
      // triangles once and expand them at their exact original paint order.
      bool deferred = false;
      if (cached && !triangles.empty() && localFillBudget && localFills.size() < 65536) {
        if (!item.checked) {
          item.checked = true;
          const size_t bytes = triangles.capacity() * sizeof(FilledTriangle);
          if (localBytes + bytes <= localFillBudget &&
              std::all_of(triangles.begin(),triangles.end(),[&](const auto& f) {
                for (double x : f.p) {
                  if (!std::isfinite(x)) return false;
                  item.extent = std::max(item.extent, std::abs(x));
                }
                return f.ink == triangles.front().ink;
              })) {
            item.retained = std::make_shared<std::vector<FilledTriangle>>(std::move(item.fills));
            localBytes += bytes;
          }
        }
        // Leave extreme placements on emitTriangle's per-face validation
        // path. The spare factor covers rounding in the affine transform.
        auto safeAxis = [&](double a, double b, double c) {
          return (std::abs(a)+std::abs(b))*item.extent + std::abs(c) < 5e14;
        };
        if (item.retained && safeAxis(t.a,t.c,t.x) && safeAxis(t.b,t.d,t.y)) {
          localFills.push_back({item.retained,t,order+1,material(int32_t(item.retained->front().ink))});
          order += item.retained->size();
          deferred = true;
          localFaces += item.retained->size();
        }
      }
      if (!deferred) {
        for (const auto &f : (item.retained ? *item.retained : item.fills))
          emitTriangle(t, f.p[0], f.p[1], f.p[2], f.p[3], f.p[4], f.p[5], material(int32_t(f.ink)));
      }
    }
  } else if (!capture && depths.empty() && activeClips.size() == 1) {
    const auto decision = classifyLabelFills(activeClips.front(), t, triangles);
    for (const auto &f : triangles) {
      const auto packed = materials.pack(colorInk(int32_t(f.ink)));
      emitTriangle(t, f.p[0], f.p[1], f.p[2], f.p[3], f.p[4], f.p[5], packed, decision);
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
