#include "scene/scene.h"
#include "images/cad_emf.h"

void Scene::oleBitmap(const cad_ole::Bytes &bytes, ClipPolygon corners, bool maskFrame) {
  const auto input = cad_ole::view(bytes);
  const auto available = oleImageBudget - std::min(oleImageBytes, oleImageBudget);
  if (input.i32(18) <= 0 || uint64_t(input.i32(18)) * std::abs(int64_t(input.i32(22))) > available / 4)
    throw std::runtime_error("OLE images exceed adaptive memory budget");
  auto bitmap = cad_ole::bitmap(input);
  if (bitmap.rgba.size() > oleImageBudget - std::min(oleImageBytes, oleImageBudget))
    throw std::runtime_error("OLE images exceed adaptive memory budget");
  std::vector<ClipPolygon> polygons{corners};
  for (const auto &clip : activeClips) {
    std::vector<ClipPolygon> next;
    for (const auto &polygon : polygons) {
      auto parts = clip.fill(polygon);
      next.insert(next.end(), parts.begin(), parts.end());
    }
    polygons = std::move(next);
  }
  if (polygons.empty())
    return;
  if (maskFrame)
    addMask(corners);
  oleImageBytes += bitmap.rgba.size();
  // Raster image draws have no indexed ink, so their layers require a rebuild.
  materials.requireDecode();
  oleImages.push_back({std::move(bitmap), std::move(corners), std::move(polygons), order});
}
void Scene::olePresentation(cad_ole::View payload, Mat parent) {
  auto savedInk = ink;
  size_t clipCount = activeClips.size();
  try {
    if (payload.size < 128)
      throw std::runtime_error("Missing OLE presentation bytes");
    auto presentation = cad_ole::extract(payload);
    // These two header discrepancies are reported only after validation of
    // the complete record stream. Drawing errors below remain incomplete.
    for (const auto &warning : presentation.warnings)
      notices["OLE_notice_" + warning]++;
    auto &c = presentation.corners;
    auto origin = transform(parent, {c[0][0], c[0][1], c[0][2]});
    auto right = transform(parent, {c[1][0], c[1][1], c[1][2]}),
         bottom = transform(parent, {c[3][0], c[3][1], c[3][2]});
    Mat frame{right.x - origin.x,  right.y - origin.y, bottom.x - origin.x,
              bottom.y - origin.y, origin.x,           origin.y};
    const auto area = frame.a * frame.d - frame.b * frame.c;
    if (!std::isfinite(area) || area == 0)
      throw std::runtime_error("Degenerate OLE image frame");
    if (presentation.format == cad_ole::Format::Bmp) {
      ClipPolygon corners;
      for (auto p : c) {
        auto q = transform(parent, {p[0], p[1], p[2]});
        corners.push_back({q.x, q.y});
      }
      oleBitmap(presentation.bytes, std::move(corners), true);
    } else {
      auto drawing = cad_ole::EmfReader(cad_ole::view(presentation.bytes)).read();
      for (const auto &warning : drawing.warnings) {
        if (warning.find("EMF record ") == 0)
          skipped["OLE_notice_" + warning]++;
        else
          notices["OLE_notice_" + warning]++;
      }
      // Excel leaves unstyled cells unpainted in its cached metafile.
      // Composite on sheet paper inside the original clipped frame, before
      // colored cells, text and rules. Other OLE objects retain transparency.
      if (presentation.worksheet && !drawing.primitives.empty()) {
        ink = 0xffffffu;
        triangle(frame, 0, 0, 1, 0, 1, 1);
        triangle(frame, 0, 0, 1, 1, 0, 1);
      }
      for (auto &p : drawing.primitives) {
        // EMF COLORREF values are explicit RGB. The CAD foreground bit
        // would replace all brush and pen colors with the theme contrast.
        ink = p.color;
        auto render = [&]() {
          if (p.kind == cad_ole::EmfPrimitive::Image) {
            if (p.paths.size() != 1 || p.paths.front().size() != 4 || p.bitmap.empty())
              throw std::runtime_error("Incomplete embedded bitmap");
            ClipPolygon corners;
            for (auto point : p.paths.front()) {
              const auto q = transform(frame, {point.x, point.y, 0});
              corners.push_back({q.x, q.y});
            }
            oleBitmap(p.bitmap, std::move(corners), false);
            return;
          }
          if (p.kind == cad_ole::EmfPrimitive::Lines) {
            // Map the logical pen normal through the same affine transform as
            // the centreline. A device-wide hairline per spreadsheet rule
            // obscures whole cells at overview scale. OLE is snap-excluded.
            const auto& m = p.penTransform;
            for (const auto& path : p.paths) {
              for (size_t i = 1; i < path.size(); ++i) {
                const auto a = path[i - 1], b = path[i];
                const double dx = b.x - a.x, dy = b.y - a.y;
                const double u = m.d * dx - m.c * dy;
                const double v = m.a * dy - m.b * dx;
                const double length = std::hypot(u, v);
                if (!presentation.worksheet || !(length > 0) || !std::isfinite(length) || !p.width) {
                  line(frame, a.x, a.y, b.x, b.y);
                  continue;
                }
                const double radius = p.width * .5 / length;
                const double x = (m.c * u - m.a * v) * radius;
                const double y = (m.d * u - m.b * v) * radius;
                triangle(frame, a.x-x, a.y-y, b.x-x, b.y-y, b.x+x, b.y+y);
                triangle(frame, a.x-x, a.y-y, b.x+x, b.y+y, a.x+x, a.y+y);
              }
            }
          } else if (p.kind == cad_ole::EmfPrimitive::Polygon) {
            std::vector<Edge2> edges;
            for (auto &path : p.paths)
              for (size_t i = 0; i < path.size(); i++) {
                auto a = path[i], b = path[(i + 1) % path.size()];
                edges.push_back({a.x, a.y, b.x, b.y});
              }
            auto emit = [&](double a, double b, double c, double d, double e, double f) {
              triangle(frame, a, b, c, d, e, f);
            };
            if (p.fillMode == 2)
              fillText(edges, emit);
            else
              fillPolygon(edges, emit);
          } else {
            double height = std::abs(p.font.height),
                   unit = height * (p.font.height < 0 ? 1 : 1000. / 1362.), x = 0,
                   y = (p.align & 24) == 24 ? 0
                       : (p.align & 8)      ? -293. * unit / 1000
                                            : 1069. * unit / 1000;
            double width = 0;
            for (auto step : p.advances)
              width += step.x;
            if ((p.align & 6) == 2)
              x = -width;
            else if ((p.align & 6) == 6)
              x = -width / 2;
            auto m = p.textMatrix;
            Mat textFrame = mul(frame, Mat{m.a, m.b, m.c, m.d, m.x, m.y});
            for (size_t i = 0; i < p.text.size(); i++) {
              uint32_t cp = p.text[i];
              size_t used = 1;
              if (cp >= 0xd800 && cp <= 0xdbff && i + 1 < p.text.size() && p.text[i + 1] >= 0xdc00 &&
                  p.text[i + 1] <= 0xdfff) {
                cp = 0x10000 + ((cp - 0xd800) << 10) + (p.text[i + 1] - 0xdc00);
                used = 2;
              }
              std::string utf8;
              if (cp < 128)
                utf8 += char(cp);
              else if (cp < 2048) {
                utf8 += char(0xc0 | (cp >> 6));
                utf8 += char(0x80 | (cp & 63));
              } else if (cp < 65536) {
                utf8 += char(0xe0 | (cp >> 12));
                utf8 += char(0x80 | ((cp >> 6) & 63));
                utf8 += char(0x80 | (cp & 63));
              } else {
                utf8 += char(0xf0 | (cp >> 18));
                utf8 += char(0x80 | ((cp >> 12) & 63));
                utf8 += char(0x80 | ((cp >> 6) & 63));
                utf8 += char(0x80 | (cp & 63));
              }
              auto key = "\\fNoto Sans|b" + std::to_string(p.font.weight >= 600 ? 1 : 0) + "|i" +
                         std::to_string(p.font.italic ? 1 : 0) + ";" + utf8;
              auto found = oleGlyphs.find(key);
              if (found == oleGlyphs.end()) {
                if (oleGlyphs.size() >= 512)
                  oleGlyphs.clear();
                found = oleGlyphs.emplace(key, host->outline(key, "__OLE_FONT__", "UTF-8", true, "", 0, 1))
                            .first;
              }
              const auto &outline = found->second;
              std::vector<Edge2> edges;
              for (size_t j = 4; j + 5 < outline.size(); j += 6)
                edges.push_back({x + outline[j] * unit * .72, y - outline[j + 1] * unit * .72,
                                 x + outline[j + 2] * unit * .72, y - outline[j + 3] * unit * .72});
              fillText(edges, [&](double a, double b, double c, double d, double e, double f) {
                triangle(textFrame, a, b, c, d, e, f);
              });
              if (p.advances.size() == p.text.size()) {
                for (size_t j = 0; j < used; j++) {
                  x += p.advances[i + j].x;
                  y += p.advances[i + j].y;
                }
              } else if (outline.size() >= 4)
                x += (outline[2] - outline[0]) * unit * .72;
              i += used - 1;
            }
          }
        };
        if (!p.clipped)
          render();
        else
          for (auto rect : p.clip) {
            CadClip clip;
            for (auto q : std::vector<cad_ole::XY>{
                     {rect.l, rect.t}, {rect.r, rect.t}, {rect.r, rect.b}, {rect.l, rect.b}}) {
              auto v = transform(frame, {q.x, q.y, 0});
              clip.polygon.push_back({v.x, v.y});
            }
            clip.prepare();
            activeClips.push_back(std::move(clip));
            render();
            activeClips.resize(clipCount);
          }
      }
    }
  } catch (const std::bad_alloc &) {
    throw;
  } catch (const std::exception &error) {
    skipped["OLE_" + std::string(error.what())]++;
  }
  activeClips.resize(clipCount);
  ink = savedInk;
}

void Scene::writeOleImages(const std::string &path, double cx, double cy, double scale,
                           const CadMaskIndex &masks) {
  std::ofstream out(path, std::ios::binary);
  auto integer = [&](uint32_t n) { out.write((const char *)&n, 4); };
  integer(0x43474931);
  integer(oleImages.size());
  for (auto &image : oleImages) {
    std::vector<float> vertices;
    auto a = image.corners[0], b = image.corners[1], d = image.corners[3];
    double ux = b.x - a.x, uy = b.y - a.y, vx = d.x - a.x, vy = d.y - a.y, det = ux * vy - uy * vx;
    if (!det)
      throw std::runtime_error("Degenerate OLE image frame");
    for (auto &polygon : image.polygons)
      for (auto &part : masks.fill(polygon, image.order))
        for (size_t i = 2; i < part.size(); i++)
          for (auto p : {part[0], part[i - 1], part[i]}) {
            vertices.push_back((p.x - cx) / scale);
            vertices.push_back((p.y - cy) / scale);
            vertices.push_back(((p.x - a.x) * vy - (p.y - a.y) * vx) / det);
            vertices.push_back((ux * (p.y - a.y) - uy * (p.x - a.x)) / det);
          }
    integer(image.bitmap.width);
    integer(image.bitmap.height);
    integer(vertices.size() / 4);
    out.write((const char *)vertices.data(), vertices.size() * 4);
    out.write((const char *)image.bitmap.rgba.data(), image.bitmap.rgba.size());
  }
  if (!out)
    throw std::runtime_error("Cannot write embedded image cache");
}
