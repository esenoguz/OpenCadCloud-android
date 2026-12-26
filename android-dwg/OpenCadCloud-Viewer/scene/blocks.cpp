#include "scene/scene.h"
#include "geometry/inverted_boundary.h"
#include "scene/conditional_masks.h"
#include "geometry/proxy_stream.h"
#include "geometry/point_marker.h"

unsigned Scene::coordinateSlot(Dwg_Object *insert, Dwg_Object_BLOCK_HEADER *b) {
  if (!b || b->num_inserts != 1 || b->num_owned < 13 || b->num_owned > 1286 || b->blkisxref ||
      b->base_pt.x || b->base_pt.y || tableCount >= 32767)
    return 0;
  char *name = nullptr;
  int allocated = 0;
  bool named = dwg_dynapi_entity_utf8text(b, "BLOCK_HEADER", "name", &name, &allocated, nullptr) && name &&
               (!strncmp(name, "OCC_XY_", 7) || !strncmp(name, "OCC_XYZ_", 8));
  if (allocated)
    cg_free(name);
  if (!named)
    return 0;
  // Cloud slots use 15 bits. Reserve the high half for coordinate tables.
  return cloudSlots.emplace(insert->handle.value, 0x8000u + ++tableCount).first->second;
}
// A local DWG may have no display sidecar. Follow only the extension
// dictionary of this INSERT, never another instance of the same block.
static Dwg_Object* spatialFilter(Dwg_Data* dwg, Dwg_Object* insert) {
  const auto extension = insert->tio.entity->xdicobjhandle;
  if (!extension || !extension->absolute_ref)
    return {};
  const auto filters = dwg_find_dicthandle(dwg, extension, "ACAD_FILTER");
  if (!filters)
    return {};
  const auto spatial = dwg_find_dicthandle(dwg, filters, "SPATIAL");
  const auto object = spatial ? dwg_ref_object(dwg, spatial) : nullptr;
  if (!object || object->fixedtype != DWG_TYPE_SPATIAL_FILTER || !object->tio.object)
    return {};
  const auto filter = object->tio.object->tio.SPATIAL_FILTER;
  return filter && filter->display_boundary_on ? object : nullptr;
}

static std::vector<double> readInsertClip(Dwg_Data* dwg, Dwg_Object* object) {
  const auto filter = object->tio.object->tio.SPATIAL_FILTER;
  // An inverted clip uses a separate inner boundary. Never treat its outer
  // representation as a normal clip.
  const auto extra = object->tio.object->xdicobjhandle;
  if (extra && dwg_find_dicthandle(dwg, extra, "ACAD_XREC_ROUNDTRIP"))
    return invertedBoundary(dwg, object);
  return insertBoundary(filter->clip_verts, filter->num_clip_verts, filter->inverse_transform);
}

bool Scene::pushClip(Dwg_Object* insert, Mat m) {
  const unsigned long long handle = insert->handle.value;
  auto object = spatialFilter(dwg, insert);
  auto found = clipDefinitions.find(handle);
  if (found == clipDefinitions.end()) {
    char name[32];
    snprintf(name, sizeof(name), "%llX", handle);
    auto values = host->clip(name);
    if (values.empty() && object)
      values = readInsertClip(dwg, object);
    found = clipDefinitions.emplace(handle, std::move(values)).first;
  }
  auto &values = found->second;
  if (values.size() < 7)
    return false;
  CadClip clip;
  clip.inverted = values[0] != 0;
  for (size_t i = 1; i + 1 < values.size(); i += 2)
    clip.polygon.push_back(
        {m.a * values[i] + m.c * values[i + 1] + m.x, m.b * values[i] + m.d * values[i + 1] + m.y});
  clip.prepare();
  if (clip.polygon.empty())
    return false;
  const auto filter = object ? object->tio.object->tio.SPATIAL_FILTER : nullptr;
  if (filter && filter->inverse_transform && (filter->front_clip_on || filter->back_clip_on)) {
    const auto t = filter->inverse_transform;
    Mat inverse{t[0], t[4], t[1], t[5], t[3], t[7], t[2], t[6], t[8], t[9], t[10], t[11]};
    const auto n = filter->extrusion;
    const auto p = filter->origin;
    ClipDepth depth;
    if (filter->front_clip_on)
      depth.high = filter->front_clip_z;
    if (filter->back_clip_on)
      depth.low = -filter->back_clip_z;
    depth.clipLevel = activeClips.size() + 1;
    if (depth.place(mul(m, inverse), {n.x, n.y, n.z}, {p.x, p.y, p.z}))
      depths.push_back(depth);
    else
      notices["invalid_clip_depth"]++;
  }
  activeClips.push_back(std::move(clip));
  clippedInserts++;
  return true;
}
// The frame belongs to the INSERT, not the clipped contents. Remove only
// this level before drawing it so parent clips still apply. No DWG edits or snaps.
void Scene::finishClip(uint32_t color) {
  if (!depths.empty() && depths.back().clipLevel == activeClips.size())
    depths.pop_back();
  auto boundary = std::move(activeClips.back().polygon);
  activeClips.pop_back();
  auto prev = boundary.back();
  const auto frameInk = materials.pack(color | 0x2000000u);
  for (auto p : boundary) {
    emitLine({}, prev.x, prev.y, p.x, p.y, frameInk);
    prev = p;
  }
}

void Scene::marker(double x, double y, uint32_t color) {
  if (!(std::abs(x) <= 1e15 && std::abs(y) <= 1e15)) {
    ++skipped["invalid_coordinates"];
    return;
  }
  if (capture) {
    if (captureBudget.accept<MarkerNode>())
      capture->markers.push_back({x, y, 0, color});
    return;
  }
  // A relative marker is a screen symbol belonging to one node. Its center
  // controls visibility under insert clips and later wipeouts, like the snap.
  for (const auto &clip : activeClips)
    if (!clip.contains({x, y}))
      return;
  markerNodes.push_back({x, y, order++, color});
}

void Scene::prepareMarkers(const CadMaskIndex &index) {
  if (markerNodes.empty())
    return;
  const auto mode = dwg->header_vars.PDMODE;
  const auto radius = point_marker::screenRadius(dwg->header_vars.PDSIZE);
  // Store each node once, regardless of how many strokes form the symbol.
  // One instanced draw repeats the node pairs with each stroke's offsets.
  constexpr size_t batch = 8192;
  while (!markerNodes.empty()) {
    auto mesh = std::make_shared<BlockTemplate>();
    mesh->screenOffsets = true;
    mesh->lines.reserve(std::min(markerNodes.size(), batch));
    BlockInstance placement{mesh, {}, 0};
    placement.sharedFills = false;
    while (!markerNodes.empty() && mesh->lines.size() < batch) {
      const auto node = markerNodes.front();
      markerNodes.pop_front();
      auto color = node.color;
      if (!cad_layers::maskedPoint(materials, color, masks, index, {node.x, node.y}, node.order))
        continue;
      mesh->lines.push_back({node.x, node.y, node.x, node.y, color | 0x2000000u});
      placement.l = std::min(placement.l, node.x);
      placement.r = std::max(placement.r, node.x);
      placement.b = std::min(placement.b, node.y);
      placement.t = std::max(placement.t, node.y);
    }
    if (mesh->lines.empty())
      continue;
    auto stroke = [&](double x, double y, double u, double v) {
      placement.m = {x, y, u, v};
      instances.push_back(placement);
    };
    // A drawing consisting solely of hidden nodes still has a valid camera
    // and selectable nodes. The zero stroke is discarded by the shader.
    if (mode == 1)
      stroke(0, 0, 0, 0);
    else
      point_marker::draw(mode, radius, stroke);
  }
}

void Scene::replay(const std::shared_ptr<BlockTemplate> &original, Mat m) {
  const auto bytes = sizeof(BlockTemplate) + original->lines.size() * sizeof(CachedLine) +
                     original->fills.size() * sizeof(FilledTriangle) + original->snaps.size() * sizeof(Snap) +
                     original->markers.size() * sizeof(MarkerNode) + original->curves.size() * sizeof(CapturedCurve);
  auto mesh = materials.placedTemplate(original, bytes, templateBudget / 8, [&](auto remap) {
    auto copy = std::make_shared<BlockTemplate>();
    copy->screenOffsets = original->screenOffsets;
    copy->lines = original->lines;
    copy->fills = original->fills;
    copy->markers = original->markers;
    copy->snaps = original->snaps;
    copy->curves = original->curves;
    for (auto& line : copy->lines) line.color = remap(line.color);
    for (auto& face : copy->fills) face.ink = remap(face.ink);
    for (auto& node : copy->markers) node.color = remap(node.color);
    for (auto& snap : copy->snaps) {
      const auto id = uint32_t(snap.kind) >> 3;
      if (id) snap.kind = int((remap(id - 1) + 1) << 3) | (snap.kind & 7);
    }
    for (auto& curve : copy->curves)
      if (curve.material) curve.material = remap(curve.material - 1) + 1;
    return copy;
  });
  const auto &t = *mesh;
  for (const auto &node : t.markers) {
    const auto center = transform(m, {node.x, node.y, 0});
    marker(center.x, center.y, node.color);
  }
  for (const auto &curve : t.curves)
    recordCurve(m, curve.curve, curve.material);
  if (activeClips.empty() && (!t.lines.empty() || !t.fills.empty())) {
    BlockInstance instance{mesh, m, order};
    auto include = [&](double x, double y) {
      double u = m.a * x + m.c * y + m.x, v = m.b * x + m.d * y + m.y;
      instance.l = std::min(instance.l, u);
      instance.b = std::min(instance.b, v);
      instance.r = std::max(instance.r, u);
      instance.t = std::max(instance.t, v);
    };
    for (auto &l : t.lines) {
      include(l.x, l.y);
      include(l.u, l.v);
    }
    for (auto &f : t.fills)
      for (int k = 0; k < 3; k++)
        include(f.p[k * 2], f.p[k * 2 + 1]);
    if (std::isfinite(instance.l) && std::isfinite(instance.r) && std::isfinite(instance.b) &&
        std::isfinite(instance.t)) {
      order += t.lines.size();
      instance.fillOrder = order + 1;
      order += t.fills.size();
      instances.push_back(instance);
      for (auto p : t.snaps)
        snap(m, p.x, p.y, p.kind, p.z, p.supplemental);
      return;
    }
  }
  for (auto l : t.lines)
    emitLine(m, l.x, l.y, l.u, l.v, l.color);
  for (auto p : t.snaps)
    snap(m, p.x, p.y, p.kind, p.z, p.supplemental);
  for (auto f : t.fills) {
    bool previous = textFill;
    textFill = f.text;
    emitTriangle(m, f.p[0], f.p[1], f.p[2], f.p[3], f.p[4], f.p[5], f.ink);
    textFill = previous;
  }
}
void Scene::block(Dwg_Object *b, Mat m, uint32_t blockColor, Dwg_Object_LAYER *inherited) {
  if (!b || b->fixedtype != DWG_TYPE_BLOCK_HEADER) {
    skipped["missing_block"]++;
    return;
  }
  if (stack.size() >= 32) {
    skipped["block_depth_limit"]++;
    return;
  }
  if (!stack.insert(b->index).second) {
    skipped["recursive_block"]++;
    return;
  }
  if (!orderLoaded) {
    orderLoaded = true;
    for (unsigned n = 0; n < dwg->num_objects; n++) {
      auto &o = dwg->object[n];
      if (o.fixedtype != DWG_TYPE_SORTENTSTABLE)
        continue;
      auto table = o.tio.object->tio.SORTENTSTABLE;
      if (!table->block_owner || !table->ents || !table->sort_ents || table->num_ents > dwg->num_objects)
        continue;
      auto &map = drawOrder[table->block_owner->absolute_ref];
      for (unsigned k = 0; k < table->num_ents; k++)
        if (table->ents[k] && table->sort_ents[k])
          map[table->ents[k]->absolute_ref] = table->sort_ents[k]->absolute_ref;
    }
  }
  auto walk = [&](Mat transform) {
    auto foundOrder = drawOrder.find(b->handle.value);
    auto o = get_first_owned_entity(b);
    unsigned guard = 0;
    if (foundOrder == drawOrder.end()) {
      while (o && guard++ <= dwg->num_objects) {
        entity(o, transform, blockColor, inherited);
        if (captureBudget.full())
          return;
        o = get_next_owned_entity(b, o);
      }
      return;
    }
    std::vector<Dwg_Object *> entities;
    while (o && guard++ <= dwg->num_objects) {
      entities.push_back(o);
      o = get_next_owned_entity(b, o);
    }
    auto rank = [&](Dwg_Object *e) {
      auto it = foundOrder->second.find(e->handle.value);
      return it == foundOrder->second.end() ? e->handle.value : it->second;
    };
    std::stable_sort(entities.begin(), entities.end(), [&](auto a, auto b) { return rank(a) < rank(b); });
    for (auto e : entities) {
      entity(e, transform, blockColor, inherited);
      if (captureBudget.full())
        return;
    }
  };
  const auto key = std::make_tuple(
      b->index, blockColor | (snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u),
      (uintptr_t)inherited, materials.templateDependency());
  auto found = templates.find(key);
  const bool canReplayXY = depths.empty() && !xyDependsOnZ(m);
  if (found != templates.end() && canReplayXY) {
    templateHits++;
    replay(found->second, m);
    for (auto &p : found->second->skipped)
      skipped[p.first] += p.second;
  } else if (stack.size() > 1 && !capture && !uncachedTemplates.count(key) &&
             templateBudget - templateBytes >= sizeof(Snap) && canReplayXY) {
    auto leaf = leafBlocks.find(b->index);
    if (leaf == leafBlocks.end()) {
      bool value = true;
      auto o = get_first_owned_entity(b);
      unsigned guard = 0;
      while (o && guard++ <= dwg->num_objects) {
        if (o->fixedtype == DWG_TYPE_OLE2FRAME || o->fixedtype == DWG_TYPE_MTEXT ||
            o->fixedtype == DWG_TYPE_PROXY_ENTITY || o->fixedtype == DWG_TYPE_UNKNOWN_ENT ||
            o->fixedtype == DWG_TYPE_WIPEOUT || o->fixedtype == DWG_TYPE_HATCH ||
            o->fixedtype == DWG_TYPE_SOLID || o->fixedtype == DWG_TYPE_INSERT ||
            o->fixedtype == DWG_TYPE_MINSERT || o->fixedtype == DWG_TYPE_MULTILEADER ||
            o->fixedtype == DWG_TYPE_LEADER ||
            (o->fixedtype >= DWG_TYPE_DIMENSION_ORDINATE && o->fixedtype <= DWG_TYPE_DIMENSION_DIAMETER)) {
          value = false;
          break;
        }
        o = get_next_owned_entity(b, o);
      }
      leaf = leafBlocks.emplace(b->index, value).first;
    }
    if (leaf->second) {
      auto t = std::make_shared<BlockTemplate>();
      auto before = skipped;
      capture = t.get();
      captureBudget.reset(templateBudget - templateBytes);
      {
        cad_layers::GpuMaterials::Capture localLayers(materials);
        walk({});
      }
      capture = nullptr;
      if (!captureBudget.full()) {
        for (auto &p : skipped) {
          int delta = p.second - before[p.first];
          if (delta)
            t->skipped[p.first] = delta;
        }
        templateBytes += t->lines.size() * sizeof(CachedLine) + t->snaps.size() * sizeof(Snap) +
                         t->markers.size() * sizeof(MarkerNode) +
                         t->curves.size() * sizeof(CapturedCurve) + t->fills.size() * sizeof(FilledTriangle);
        templates.emplace(key, t);
        replay(t, m);
      } else {
        captureBudget.reset(0);
        t.reset();
        skipped = std::move(before);
        uncachedTemplates.insert(key);
        walk(m);
      }
    } else
      walk(m);
  } else
    walk(m);
  stack.erase(b->index);
}
void Scene::multiInsert(Dwg_Object *o, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor) {
  auto p = o->tio.entity->tio.MINSERT;
  if (!validExtrusion(p->extrusion)) {
    skipped["MINSERT_invalid_extrusion"]++;
    return;
  }
  auto b = dwg_ref_object(dwg, p->block_header);
  if (!b || b->fixedtype != DWG_TYPE_BLOCK_HEADER) {
    skipped["missing_block"]++;
    return;
  }
  auto base = b->tio.object->tio.BLOCK_HEADER->base_pt;
  double c = cos(p->rotation), s = sin(p->rotation);
  Mat plane = projectedOcs(m, p->extrusion, p->ins_pt.z - base.z * p->scale.z);
  unsigned rows = std::max(1, int(p->num_rows)), cols = std::max(1, int(p->num_cols));
  auto saved = ink;
  // Zero spacing repeats identical geometry; the web multi-insert path deduplicates it.
  if (p->row_spacing == 0)
    rows = 1;
  if (p->col_spacing == 0)
    cols = 1;
  for (unsigned r = 0; r < rows; r++)
    for (unsigned col = 0; col < cols; col++) {
      double x = col * p->col_spacing, y = r * p->row_spacing;
      Mat t{c * p->scale.x,
            s * p->scale.x,
            -s * p->scale.y,
            c * p->scale.y,
            p->ins_pt.x + c * x - s * y,
            p->ins_pt.y + s * x + c * y};
      t.i = p->scale.z;
      t.x -= t.a * base.x + t.c * base.y;
      t.y -= t.b * base.x + t.d * base.y;
      bool clipped = pushClip(o, mul(plane, t));
      block(b, mul(plane, t), saved, layer);
      if (p->has_attribs) {
        auto a = get_first_owned_subentity(o);
        unsigned guard = 0;
        auto shift = mul(m, Mat{1, 0, 0, 1, c * x - s * y, s * x + c * y});
        while (a && guard++ <= dwg->num_objects) {
          entity(a, shift, blockColor, layer);
          a = get_next_owned_subentity(o, a);
        }
      }
      if (clipped)
        finishClip(saved);
    }
  ink = saved;
}
void Scene::insert(Dwg_Object *o, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor) {
  auto e = o->tio.entity;
  auto p = e->tio.INSERT;
  if (!validExtrusion(p->extrusion)) {
    skipped["INSERT_invalid_extrusion"]++;
    return;
  }
  const auto parent = m;
  auto b = dwg_ref_object(dwg, p->block_header);
  if (!b && p->block_header)
    b = dwg_ref_object_relative(dwg, p->block_header, o);
  if (!b || b->fixedtype != DWG_TYPE_BLOCK_HEADER) {
    // A hard pointer encoded as handle zero has no block definition.
    // Accept only an explicit null placement with no independent graphics.
    if (p->block_header && p->block_header->handleref.code == 5 && !p->block_header->handleref.value &&
        !p->block_header->absolute_ref && !p->has_attribs && !p->attribs && !p->first_attrib &&
        !p->last_attrib && !e->preview_exists && !e->preview_size) {
      notices["null_block_reference"]++;
      return;
    }
    skipped["missing_block"]++;
    return;
  }

  const auto base = b->tio.object->tio.BLOCK_HEADER->base_pt;
  m = projectedOcs(m, p->extrusion, p->ins_pt.z - base.z * p->scale.z);
  const double c = cos(p->rotation), s = sin(p->rotation);
  Mat t{c * p->scale.x, s * p->scale.x, -s * p->scale.y, c * p->scale.y, p->ins_pt.x, p->ins_pt.y};
  t.i = p->scale.z;
  t.x -= t.a * base.x + t.c * base.y;
  t.y -= t.b * base.x + t.d * base.y;
  const auto placed = mul(m, t);
  const auto frameColor = ink;
  const bool clipped = pushClip(o, placed);
  const unsigned previousSlot = tableSlot;
  tableSlot = coordinateSlot(o, b->tio.object->tio.BLOCK_HEADER);
  // Only cut the back edge. Attributes belong to the insertion and
  // must still be visited in the parent coordinate system.
  if (stack.count(b->index)) {
    if (e->preview && e->preview_size &&
        hasSavedGraphics(reinterpret_cast<unsigned char *>(e->preview), e->preview_size)) {
      proxy(reinterpret_cast<unsigned char *>(e->preview), e->preview_size, parent, layer, blockColor,
            e->tio.POINT);
    } else if (e->preview_exists || e->preview_size) {
      skipped["recursive_block_preview"]++;
    } else {
      notices["cyclic_insert_back_edge"]++;
    }
  } else {
    block(b, placed, ink, layer);
  }
  tableSlot = previousSlot;
  if (p->has_attribs) {
    auto a = get_first_owned_subentity(o);
    unsigned guard = 0;
    while (a && guard++ <= dwg->num_objects) {
      entity(a, parent, blockColor, layer);
      a = get_next_owned_subentity(o, a);
    }
  }
  if (clipped)
    finishClip(frameColor);
  return;
}
