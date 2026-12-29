#include <algorithm>
#include <memory>
#include "motion_lod.h"
#include "section_crc.h"
#include "motion_detail.h"
#include "geometry_upload.h"
#include "upload_ranges.h"
#include "draw_visibility.h"
#include "fill_visibility.h"
#include "stroke_visibility.h"
#include "stroke_compaction.h"
#include "preview_grid.h"
#include "../geometry/polyline_width.h"
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/trace.h>
#include <array>
#include <chrono>
#include <future>
#include <cmath>
#include <cstring>
#include <fstream>
#include <map>
#include <tuple>
#include <jni.h>
#include <stdexcept>
#include <string>
#include <vector>
#include <vulkan/vulkan.h>
#include "scene_draw_order.hpp"
#include "rgba_upload.hpp"
#include "curve_bounds_jni.h"
#include "snap_grid_jni.h"

// Mirror SegmentSpatialIndex.Tree. Java compares negative zero before positive
// zero and uses stable sorts, including on equal projection centers.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_buildRoot(
    JNIEnv* env, jobject, jdoubleArray bounds, jintArray ids,
    jdoubleArray treeBounds, jintArray links) {
  const int n = env->GetArrayLength(bounds) / 4;
  const int capacity = env->GetArrayLength(links) / 4;
  if (n < 1 || n > 250000 || capacity < 1 || capacity > n * 2 ||
      env->GetArrayLength(ids) != 2*n || env->GetArrayLength(treeBounds) != 4*capacity)
    return JNI_FALSE;
  try {
    std::vector<double> boxes(n*4), nodes(capacity*4);
    std::vector<jint> ranges(n*2), children(capacity*4);
    env->GetDoubleArrayRegion(bounds,0,n*4,boxes.data());
    env->GetIntArrayRegion(ids,0,n*2,ranges.data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    for(double value: boxes) if (!std::isfinite(value)) return JNI_FALSE;
    std::vector<int> order(n);
    for (int i=0; i<n; ++i) order[i]=i;
    auto less=[](double a,double b){
      return a<b || (a==b && std::signbit(a) && !std::signbit(b));
    };
    int used=0;
    auto build=[&](auto& self,int lo,int hi,int parentAxis)->int {
      if (used>=capacity) return -1;
      int at=used++;
      auto box=nodes.data()+4*at;
      auto node=children.data()+4*at;
      std::copy_n(boxes.data()+4*order[lo],4,box);
      for(int i=lo+1;i<hi;++i) {
        const double* b=boxes.data()+4*order[i];
        for(int k=0;k<2;++k) {
          if(less(b[k],box[k])) box[k]=b[k];
          if(less(box[k+2],b[k+2])) box[k+2]=b[k+2];
        }
      }
      node[0]=lo;
      node[1]=hi;
      node[2]=node[3]=-1;
      if(hi-lo<=8) return at;
      const int axis=(box[2]-box[0]>=box[3]-box[1])?0:1;
      if(axis!=parentAxis) {
        auto center=[&](int i){return boxes[i*4+axis]+boxes[i*4+axis+2];};
        std::stable_sort(order.begin()+lo,order.begin()+hi,
                         [&](int a,int b){return less(center(a),center(b));});
      }
      const int mid=(lo+hi)/2;
      node[2]=self(self,lo,mid,axis);
      node[3]=self(self,mid,hi,axis);
      return node[2]<0 || node[3]<0 ? -1 : at;
    };
    if(build(build,0,n,-1)<0 || used!=capacity) return JNI_FALSE;
    env->SetDoubleArrayRegion(treeBounds,0,used*4,nodes.data());
    env->SetIntArrayRegion(links,0,used*4,children.data());
    nodes.resize(n*4);
    children.resize(n*2);
    for(int i=0;i<n;++i){
      std::copy_n(boxes.data()+order[i]*4,4,nodes.data()+i*4);
      children[i*2]=ranges[order[i]*2];
      children[i*2+1]=0;
    }
    env->SetDoubleArrayRegion(bounds,0,n*4,nodes.data());
    env->SetIntArrayRegion(ids,0,n*2,children.data());
    return !env->ExceptionCheck();
  } catch(const std::bad_alloc&) {
    return JNI_FALSE;
  }
}

#include "lineweight.glsl"

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_SectionCrc_supported(JNIEnv*, jobject) {
#if defined(__aarch64__)
  return hasSectionCrc();
#else
  return JNI_FALSE;
#endif
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_SnapGridValidation_checkMapped(JNIEnv *env, jobject, jobject ids, jint count) {
  // Both fresh and cached grids must admit the same bounded point inventory.
  if (!ids || count < 0 || count > kMaxSnapGridPoints || env->GetDirectBufferCapacity(ids) < count)
    return JNI_FALSE;
  const auto *data = static_cast<const uint8_t *>(env->GetDirectBufferAddress(ids));
  if (!data && count) return JNI_FALSE;
  try {
    std::vector<uint64_t> seen((count + 63) / 64);
    for (int i = 0; i < count; ++i) {
      uint32_t word;
      std::memcpy(&word, data + i * 4, sizeof(word));
      const uint32_t id = __builtin_bswap32(word);  // big-endian disk, little-endian Android
      if (id >= static_cast<uint32_t>(count)) return JNI_FALSE;
      const uint64_t bit = uint64_t{1} << (id % 64);
      if (seen[id / 64] & bit) return JNI_FALSE;
      seen[id / 64] |= bit;
    }
    return JNI_TRUE;
  } catch (const std::bad_alloc &) {
    return JNI_FALSE;
  }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_opencadcloud_bench_SectionCrc_update(JNIEnv* env, jobject, jint seed, jobject buffer, jint length) {
#if defined(__aarch64__)
  if (!buffer || length < 0 || env->GetDirectBufferCapacity(buffer) < length || !hasSectionCrc()) return -1;
  auto bytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if (bytes) return sectionCrc(seed, bytes, length);
#endif
  return -1;
}

namespace {
void checked(VkResult r, const char *what) {
  if (r != VK_SUCCESS)
    throw std::runtime_error(std::string(what) + ": " + std::to_string(r));
}
#define VKC(x) checked((x), #x)
void require(bool ok, const char *message) {
  if (!ok)
    throw std::runtime_error(message);
}
struct Buffer {
  VkBuffer buffer{};
  VkDeviceMemory memory{};
  void *mapped{};
  VkDeviceSize size{}, allocation{};
};
struct Draw {
  uint32_t buffer, first, count, stride, triangles, model, mode, instances;
  float bounds[4];
  uint32_t level, pad[3];
};
static_assert(sizeof(Draw) == 64);
struct Meta {
  float bounds[4];
  VkDrawIndirectCommand command;
  uint32_t model[4];
};
const uint32_t markupVertex[] = {
#include "markup.vert.inc"
};
const uint32_t markupFragment[] = {
#include "markup.frag.inc"
};
const uint32_t gridVertex[] = {
#include "grid.vert.inc"
};
const uint32_t gridFragment[] = {
#include "grid.frag.inc"
};
const uint32_t indirectSpv[] = {
#include "indirect.vert.inc"
};
const uint32_t previewSpv[] = {
#include "preview.vert.inc"
};
struct Texture {
  VkImage image{};
  VkDeviceMemory memory{};
  VkImageView view{};
  uint32_t buffer{}, count{};
};
struct StencilAttachment {
  VkImage image{};
  VkDeviceMemory memory{};
  VkImageView view{};
  VkDeviceSize allocation{};
};
const uint32_t vertexSpv[] = {
#include "scene.vert.inc"
};
const uint32_t fragmentSpv[] = {
#include "scene.frag.inc"
};
const uint32_t computeSpv[] = {
#include "cull.comp.inc"
};
const uint32_t imageVertexSpv[] = {
#include "image.vert.inc"
};
const uint32_t imageFragmentSpv[] = {
#include "image.frag.inc"
};

class Renderer {
public:
  ANativeWindow *window{};
  VkInstance instance{};
  VkSurfaceKHR surface{};
  VkPhysicalDevice physical{};
  VkDevice device{};
  VkQueue queue{};
  uint32_t family{}, timestampBits{};
  VkQueryPool timings{};
  std::vector<int> timedLevel;
  MotionDetail motionDetail;
  bool reduceMotion = false;
  double gpuMs = 0;
  unsigned gpuSamples = 0;
  VkPhysicalDeviceProperties properties{};
  VkPhysicalDeviceMemoryProperties memories{};
  VkSwapchainKHR swapchain{};
  VkFormat format{};
  VkExtent2D extent{};
  std::vector<VkImage> images;
  std::vector<VkImageView> views;
  std::vector<VkFramebuffer> framebuffers;
  std::vector<StencilAttachment> stencils;
  VkFormat stencilFormat{};
  bool winding{};
  VkRenderPass renderPass{};
  VkCommandPool pool{};
  struct Transfer {
    VkCommandBuffer command{};
    VkFence fence{};
  };
  // Two 16 MiB command payloads share the previous 32 MiB transfer limit.
  std::array<Transfer, 2> transfers{};
  size_t nextTransfer = 0;
  VkDescriptorSetLayout descriptorLayout{};
  VkPipelineLayout pipelineLayout{};
  VkDescriptorPool descriptors{};
  VkPipeline compute{}, imagePipeline{};
  bool packedPreview=false;
  std::array<VkPipeline, 10> pipelines{};
  VkSampler sampler{};
  std::vector<Buffer> ownedBuffers;
  Buffer geometry{}, matrices{}, metadata{};
  std::vector<Buffer> cameras, indirect;
  // Each swapchain image has its own snapshot behind the camera/grid header.
  // Keep binding 0 in sync with camera.glsl and binding 5 with layer_palette.glsl.
  static constexpr size_t cameraBytes = 7 * 16;
  static constexpr size_t paletteOffset = cameraBytes + sizeof(VkDrawIndirectCommand);
  std::vector<jint> layerPalette;
  uint64_t paletteRevision = 1;
  std::vector<uint64_t> uploadedPalette;
  std::vector<VkDescriptorSet> sets;
  std::vector<std::vector<VkDescriptorSet>> imageSets;
  std::vector<std::array<VkCommandBuffer, 3>> commands;
  std::vector<Texture> textures;
  std::vector<VkDeviceSize> offsets;
  int mainLines = -1;
  std::vector<upload_ranges::Range> pendingLines;
  int compactFillId = -1;
  bool sharedEdges=false;
  std::vector<shared_fill::Reader> bands;
  bool indexedFill(size_t i) const {
    return lineStart[i]==UINT32_MAX || (sharedEdges && int(i)==compactFillId);
  }
  std::vector<uint8_t> paired;
  compact_line::Reader chains;
  std::vector<uint32_t> lineStart;
  uint32_t sourceBytes(size_t i) const {
    return paired[i] ? uint32_t(chains.bytes) : lengths[i];
  }
  uint32_t chainCopies(const Draw& d) const {
    uint32_t copies=1;
    chains.inks(lineStart[d.buffer]+d.first/2,d.count/2,[&](const uint8_t* src){
      copies=std::max(copies,lineCopies(src,12,2,layerPalette));
      return copies<33;
    });
    return copies;
  }
  std::vector<uint32_t> lengths;
  std::vector<Draw> draws;
  std::vector<draw_visibility::Bounds> drawGroups;
  std::array<std::vector<opencadcloud::vulkan::SceneDrawStep>,3> drawOrder;
  std::array<uint32_t, 3> first{}, count{};
  std::array<VkSemaphore, 2> acquired{};
  std::vector<VkSemaphore> finished;
  std::array<VkFence, 2> fences{};
  std::vector<VkFence> imageFences;
  uint32_t slot{}, lastImage{};
  uint64_t allocationBytes{}, budget{}, frames{};
  double lastCpuMs{};
  bool captureSupported{}, hasFrame{};
  bool multiDraw{}, bresenham{};
  bool runLogged[3]{};
  // Immutable per-draw routing shared by pipeline selection and CPU compaction.
  struct DrawPath {
    bool singleLine = false;
    bool sampleTest = false;
    uint8_t copies = 1;
    bool needed = false; // Streaming planner only, never read by a shader.
    // Fills and strokes never share a primitive. Each indexes its own box pool.
    uint32_t boundsBase = fill_visibility::noIndex;
  };
  std::vector<DrawPath> paths;
  std::vector<draw_visibility::Bounds> strokeBounds;
  std::vector<stroke_compaction::Model> previewModels;
  static constexpr uint32_t modelsPerImage = 32768;
  uint32_t modelSlices = 0;
  float previousScaleX = 0, previousScaleY = 0;

  // Append a private 1 MiB slice per image only for dense verified previews.
  // Never read transforms back from potentially uncached mapped GPU memory.
  void uploadModels(const float *source, VkDeviceSize bytes) {
    const auto &limits = properties.limits;
    const auto extra = images.size() * modelsPerImage * sizeof(stroke_compaction::Model);
    if (compactDraws() && images.size() <= 4 && bytes <= (8u << 20) &&
        bytes + extra <= limits.maxStorageBufferRange &&
        budget >= allocationBytes + bytes * 2 + extra + (128ull << 20) &&
        bresenham && limits.standardSampleLocations &&
        stroke_visibility::verifiedRasterizer(properties.vendorID, properties.deviceID,
                                              properties.driverVersion, limits.subPixelPrecisionBits)) {
      uint64_t placements = 0;
      for (uint32_t k = first[1]; k < first[1] + count[1]; ++k) {
        const auto &d = draws[k];
        if (paths[k].singleLine && d.mode == 2 && d.stride == 12 && d.instances >= 6)
          placements += d.instances;
      }
      if (placements >= 8192) {
        try {
          previewModels.resize(bytes / sizeof(stroke_compaction::Model));
          std::memcpy(previewModels.data(), source, bytes);
          modelSlices = uint32_t(images.size());
        } catch (const std::bad_alloc &) {
          // Keep ordinary endpoint trimming under CPU memory pressure.
        }
      }
    }
    matrices = buffer(bytes + (modelSlices ? extra : 0), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    std::memcpy(matrices.mapped, source, bytes);
  }
  bool directPalette = true;

  // Only unweighted repeated lines with direct model addressing. The
  // reduced line endpoints are a subset of the same original vertex range.
  void indexPreviewStrokes(const std::vector<const uint8_t *> &sources, const float *models) {
    const auto &limits = properties.limits;
    if (!models || !bresenham || !limits.standardSampleLocations ||
        !stroke_visibility::verifiedRasterizer(properties.vendorID, properties.deviceID,
                                              properties.driverVersion, limits.subPixelPrecisionBits))
      return;
    constexpr uint32_t limit = 65536; // At most 1 MiB of placement boxes.
    const uint32_t end = first[1] + count[1];
    const auto eligible = [&](uint32_t k) {
      const auto &d = draws[k];
      return paths[k].singleLine && d.mode == 2 && d.stride == 12 && d.count &&
             d.count <= 32766 && sources[d.buffer] != nullptr;
    };
    uint32_t total = 0;
    for (uint32_t k = first[1]; k < end; ++k) {
      if (eligible(k)) total += std::min(draws[k].instances, limit - total);
    }
    if (total < 1024) return;
    try {
      strokeBounds.reserve(total);
    } catch (const std::bad_alloc &) {
      return;
    }
    for (uint32_t k = first[1]; k < end; ++k) {
      const auto &d = draws[k];
      if (!eligible(k) || d.instances > total - strokeBounds.size()) continue;
      const auto *vertices = sources[d.buffer] + size_t(d.first) * 12;
      const auto box = fill_visibility::localBounds(vertices, d.count);
      if (!(box[0] >= -2 && box[1] >= -2 && box[2] <= 2 && box[3] <= 2)) continue;
      const auto start = strokeBounds.size();
      for (uint32_t i = 0; i < d.instances; ++i) {
        const auto *m = models + 8 * (d.model + i);
        if (m[6] != 0 || !std::all_of(m, m + 6, [](float v) { return std::abs(v) <= 2.f; }))
          break;
        const auto world = fill_visibility::transformed(box, m);
        if (!(world[0] >= -2 && world[1] >= -2 && world[2] <= 2 && world[3] <= 2)) break;
        strokeBounds.push_back(world);
      }
      if (strokeBounds.size() - start == d.instances)
        paths[k].boundsBase = uint32_t(start);
      else
        strokeBounds.resize(start);
    }
  }

  fill_visibility::Index fillIndex;

  // Level 1 is the interactive preview. Full detail, stencil, palette,
  // line and non-compact paths retain the original draw records.
  void indexPreviewFills(const std::vector<const uint8_t *> &sources, const float *models) {
    if (!models) return;
    const auto eligible = [&](uint32_t k) {
      const auto &d = draws[k];
      return paths[k].sampleTest && d.stride == 12 &&
             ((d.mode == 0 && d.instances == 1 && d.count >= 2 * fill_visibility::blockVertices) ||
              (d.mode == 2 && d.count >= 24));
    };
    const uint32_t end = first[1] + count[1];
    uint64_t blocks = 0;
    for (uint32_t k = first[1]; k < end && blocks < fill_visibility::maxBlocks; ++k) {
      if (!eligible(k)) continue;
      const auto &d = draws[k];
      blocks += uint64_t(fill_visibility::blocksFor(d.count)) * d.instances;
    }
    if (!fillIndex.reserve(uint32_t(std::min<uint64_t>(blocks, fill_visibility::maxBlocks)))) return;
    for (uint32_t k = first[1]; k < end; ++k) {
      if (!eligible(k)) continue;
      const auto &d = draws[k];
      const auto *src = sources[d.buffer];
      if (!src) continue;
      const bool compact = int(d.buffer) == compactFillId || indexedFill(d.buffer);
      const auto offset = indexedFill(d.buffer) ? 0 :
          compact ? size_t(d.first)/3*compact_fill::disk : size_t(d.first)*d.stride;
      paths[k].boundsBase = fillIndex.add(src + offset, d.count, models + 8 * d.model,
                                        d.instances, compact, indexedFill(d.buffer) ? &bands[d.buffer] : nullptr, d.first);
    }
  }

  bool directTransform(uint32_t stride) const {
    return compactDraws() && (stride != 16 || directPalette);
  }
  PFN_vkCmdDrawIndirectCountKHR drawCount{};
  struct Run {uint32_t base, size;};
  std::array<std::vector<Run>,3> drawRuns;
  bool compactDraws() const {
    return drawCount && count[2] >= 1024 &&
           draws.size() <= properties.limits.maxStorageBufferRange / 20;
  }
  bool orderedImages{};
  std::array<uint32_t, 3> submissions{};
  std::string capturePath;
  Buffer readback{};
  std::array<float,4> clearColor{16.f/255,23.f/255,32.f/255,1};
  float lightStyle{};
  bool weightsEnabled=true;
  bool hasWeightedPreview=false;

  VkPipeline gridPipeline{}, markupPipeline{};
  struct Overlay { Buffer storage{}; VkDescriptorSet set{}; uint64_t version{}; };
  std::vector<Overlay> overlays;
  VkPipelineCache pipelineCache{};
  void openCache(JNIEnv *env, jbyteArray data) {
    VkPipelineCacheCreateInfo info{VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
    const int n = data ? env->GetArrayLength(data) : 0;
    std::vector<jbyte> bytes;
    if (n >= 32 && n <= 4 * 1024 * 1024) {
      bytes.resize(n);
      env->GetByteArrayRegion(data, 0, n, bytes.data());
      uint32_t header[4];
      std::memcpy(header, bytes.data(), sizeof(header));
      if (header[0] == 32 && header[1] == VK_PIPELINE_CACHE_HEADER_VERSION_ONE &&
          header[2] == properties.vendorID && header[3] == properties.deviceID &&
          !std::memcmp(bytes.data()+16, properties.pipelineCacheUUID, VK_UUID_SIZE)) {
        info.initialDataSize = n;
        info.pInitialData = bytes.data();
      }
    }
    if (vkCreatePipelineCache(device, &info, nullptr, &pipelineCache) != VK_SUCCESS) {
      pipelineCache = VK_NULL_HANDLE;
      info.initialDataSize = 0;
      info.pInitialData = nullptr;
      if (vkCreatePipelineCache(device, &info, nullptr, &pipelineCache) != VK_SUCCESS)
        pipelineCache = VK_NULL_HANDLE;
    }
    __android_log_print(ANDROID_LOG_INFO, "OccPipeline", "seedBytes=%zu", info.initialDataSize);
  }
  ~Renderer() {
    try { drainAcquired(); } catch (const std::exception &) {}
    if (device)
      vkDeviceWaitIdle(device);
    if (device) {
      if (markupPipeline) vkDestroyPipeline(device, markupPipeline, nullptr);
      if (gridPipeline) vkDestroyPipeline(device, gridPipeline, nullptr);
      if (pipelineCache) vkDestroyPipelineCache(device, pipelineCache, nullptr);
      if (pool)
        vkDestroyCommandPool(device, pool, nullptr);
      for (const auto &transfer : transfers)
        if (transfer.fence)
          vkDestroyFence(device, transfer.fence, nullptr);
      for (auto f : fences)
        if (f)
          vkDestroyFence(device, f, nullptr);
      for (auto s : acquired)
        if (s)
          vkDestroySemaphore(device, s, nullptr);
      for (auto s : finished)
        if (s)
          vkDestroySemaphore(device, s, nullptr);
      for (auto f : framebuffers)
        if (f)
          vkDestroyFramebuffer(device, f, nullptr);
      destroyStencils();
      for (auto p : pipelines)
        if (p)
          vkDestroyPipeline(device, p, nullptr);
      if (compute)
        vkDestroyPipeline(device, compute, nullptr);
      if (imagePipeline)
        vkDestroyPipeline(device, imagePipeline, nullptr);
      if (descriptors)
        vkDestroyDescriptorPool(device, descriptors, nullptr);
      if (pipelineLayout)
        vkDestroyPipelineLayout(device, pipelineLayout, nullptr);
      if (descriptorLayout)
        vkDestroyDescriptorSetLayout(device, descriptorLayout, nullptr);
      if (sampler)
        vkDestroySampler(device, sampler, nullptr);
      for (auto t : textures) {
        if (t.view)
          vkDestroyImageView(device, t.view, nullptr);
        if (t.image)
          vkDestroyImage(device, t.image, nullptr);
        if (t.memory)
          vkFreeMemory(device, t.memory, nullptr);
      }
      for (auto b : ownedBuffers) {
        if (b.mapped)
          vkUnmapMemory(device, b.memory);
        if (b.buffer)
          vkDestroyBuffer(device, b.buffer, nullptr);
        if (b.memory)
          vkFreeMemory(device, b.memory, nullptr);
      }
      if (renderPass)
        vkDestroyRenderPass(device, renderPass, nullptr);
      for (auto v : views)
        if (v)
          vkDestroyImageView(device, v, nullptr);
      if (swapchain)
        vkDestroySwapchainKHR(device, swapchain, nullptr);
      if (timings) vkDestroyQueryPool(device, timings, nullptr);
      vkDestroyDevice(device, nullptr);
    }
    if (surface)
      vkDestroySurfaceKHR(instance, surface, nullptr);
    if (instance)
      vkDestroyInstance(instance, nullptr);
    if (window)
      ANativeWindow_release(window);
  }
  uint32_t memoryType(uint32_t bits, VkMemoryPropertyFlags flags) {
    for (uint32_t i = 0; i < memories.memoryTypeCount; i++)
      if ((bits & (1u << i)) &&
          (memories.memoryTypes[i].propertyFlags & flags) == flags)
        return i;
    throw std::runtime_error("Required Vulkan memory type unavailable");
  }
  void destroyStencils() {
    for (auto &s : stencils) {
      if (s.view) vkDestroyImageView(device, s.view, nullptr);
      if (s.image) vkDestroyImage(device, s.image, nullptr);
      if (s.memory) {
        vkFreeMemory(device, s.memory, nullptr);
        allocationBytes -= s.allocation;
      }
    }
    stencils.clear();
  }
  void createFramebuffers() {
    if (winding) {
      stencils.resize(views.size());
      for (auto &s : stencils) {
        VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = stencilFormat;
        ci.extent = {extent.width, extent.height, 1};
        ci.mipLevels = ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_OPTIMAL;
        ci.usage = VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT;
        ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        VKC(vkCreateImage(device, &ci, nullptr, &s.image));
        VkMemoryRequirements req{};
        vkGetImageMemoryRequirements(device, s.image, &req);
        s.memory = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        s.allocation = req.size;
        VKC(vkBindImageMemory(device, s.image, s.memory, 0));
        VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        vi.image = s.image;
        vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
        vi.format = stencilFormat;
        vi.subresourceRange = {VkImageAspectFlags(VK_IMAGE_ASPECT_STENCIL_BIT |
            (stencilFormat == VK_FORMAT_S8_UINT ? 0 : VK_IMAGE_ASPECT_DEPTH_BIT)), 0, 1, 0, 1};
        VKC(vkCreateImageView(device, &vi, nullptr, &s.view));
      }
    }
    for (size_t i = 0; i < views.size(); ++i) {
      VkImageView attachments[] = {views[i], winding ? stencils[i].view : VK_NULL_HANDLE};
      VkFramebufferCreateInfo fi{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
      fi.renderPass = renderPass;
      fi.attachmentCount = winding ? 2 : 1;
      fi.pAttachments = attachments;
      fi.width = extent.width;
      fi.height = extent.height;
      fi.layers = 1;
      VkFramebuffer f{};
      VKC(vkCreateFramebuffer(device, &fi, nullptr, &f));
      framebuffers.push_back(f);
    }
  }
  // Snapshot the wire records before allocating surface resources. Kinds 2/3
  // are an inseparable signed fan/cover pair; the ordinary exporter uses 0/1.
  void readDraws(JNIEnv *env, jobject records) {
    const auto bytes = env->GetDirectBufferCapacity(records);
    require(bytes >= 0 && bytes % sizeof(Draw) == 0 && bytes <= 64ll * 1024 * 1024,
            "Invalid draw records");
    draws.resize(bytes / sizeof(Draw));
    if (bytes) std::memcpy(draws.data(), env->GetDirectBufferAddress(records), bytes);
    for (size_t i = 0; i < draws.size(); ++i) {
      const auto &d = draws[i];
      require(d.triangles <= 3, "Unsupported retained primitive kind");
      if (d.triangles < 2) continue;
      require(d.triangles == 2 && i + 1 < draws.size(), "Unpaired winding fan");
      const auto &cover = draws[++i];
      require(cover.triangles == 3 && d.stride == 12 && cover.stride == 12 &&
                  d.instances == 1 && cover.instances == 1 && d.mode == 0 && cover.mode == 0 &&
                  d.model == cover.model && d.level == cover.level &&
                  d.count > 0 && d.count % 3 == 0 && d.count / 3 < 256 && cover.count == 6 &&
                  std::memcmp(d.bounds, cover.bounds, sizeof(d.bounds)) == 0,
              "Invalid winding fan/cover pair or stencil capacity");
      for (float v : d.bounds) require(std::isfinite(v), "Invalid winding bounds");
      require(d.bounds[0] <= d.bounds[2] && d.bounds[1] <= d.bounds[3], "Inverted winding bounds");
      winding = true;
    }
  }
  VkDeviceMemory allocate(VkMemoryRequirements requirements,
                          VkMemoryPropertyFlags flags) {
    require(
        requirements.size <= budget - allocationBytes,
        "Retained renderer memory budget exceeded; use the original viewer");
    VkMemoryAllocateInfo info{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    info.allocationSize = requirements.size;
    info.memoryTypeIndex = memoryType(requirements.memoryTypeBits, flags);
    VkDeviceMemory result{};
    VKC(vkAllocateMemory(device, &info, nullptr, &result));
    allocationBytes += requirements.size;
    return result;
  }
  Buffer buffer(VkDeviceSize size, VkBufferUsageFlags usage) {
    ownedBuffers.push_back({});
    auto &b = ownedBuffers.back();
    b.size = std::max<VkDeviceSize>(size, 16);
    VkBufferCreateInfo info{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    info.size = b.size;
    info.usage = usage;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    VKC(vkCreateBuffer(device, &info, nullptr, &b.buffer));
    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(device, b.buffer, &req);
    b.allocation = req.size;
    b.memory = allocate(req, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                                 VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VKC(vkBindBufferMemory(device, b.buffer, b.memory, 0));
    VKC(vkMapMemory(device, b.memory, 0, b.size, 0, &b.mapped));
    return b;
  }
  VkImageView imageView(VkImage image, VkFormat fmt) {
    VkImageViewCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    info.image = image;
    info.viewType = VK_IMAGE_VIEW_TYPE_2D;
    info.format = fmt;
    info.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkImageView result{};
    VKC(vkCreateImageView(device, &info, nullptr, &result));
    return result;
  }
  void attachWindow(JNIEnv *env, jobject surf) {
    window = ANativeWindow_fromSurface(env, surf);
    require(window, "Invalid Android surface");
    VkAndroidSurfaceCreateInfoKHR sc{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    sc.window = window;
    VKC(vkCreateAndroidSurfaceKHR(instance, &sc, nullptr, &surface));
  }

  bool supportsWindow() const {
    VkBool32 present = VK_FALSE;
    VKC(vkGetPhysicalDeviceSurfaceSupportKHR(physical, family, surface, &present));
    return present == VK_TRUE;
  }

  void initDevice(JNIEnv *env, jobject surf) {
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "OpenCadCloud retained lab";
    app.apiVersion = VK_API_VERSION_1_1;
    const char *extensions[] = {"VK_KHR_surface", "VK_KHR_android_surface"};
    VkInstanceCreateInfo ic{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ic.pApplicationInfo = &app;
    ic.enabledExtensionCount = 2;
    ic.ppEnabledExtensionNames = extensions;
    VKC(vkCreateInstance(&ic, nullptr, &instance));
    if (surf) attachWindow(env, surf);
    uint32_t n = 0;
    VKC(vkEnumeratePhysicalDevices(instance, &n, nullptr));
    std::vector<VkPhysicalDevice> devices(n);
    VKC(vkEnumeratePhysicalDevices(instance, &n, devices.data()));
    for (auto candidate : devices) {
      VkPhysicalDeviceProperties info{};
      vkGetPhysicalDeviceProperties(candidate, &info);
      if (info.apiVersion < VK_API_VERSION_1_1) continue;
      uint32_t qn = 0;
      vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qn, nullptr);
      std::vector<VkQueueFamilyProperties> props(qn);
      vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qn, props.data());
      for (uint32_t q = 0; q < qn; q++) {
        VkBool32 present = VK_TRUE;
        if (surface)
          VKC(vkGetPhysicalDeviceSurfaceSupportKHR(candidate, q, surface, &present));
        if (present && (props[q].queueFlags &
                        (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) ==
                           (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) {
          physical = candidate;
          family = q;
          timestampBits = props[q].timestampValidBits;
          break;
        }
      }
      if (physical)
        break;
    }
    require(physical, "No graphics/compute/present Vulkan queue available");
    vkGetPhysicalDeviceProperties(physical, &properties);
    vkGetPhysicalDeviceMemoryProperties(physical, &memories);
    float priority = 1;
    VkDeviceQueueCreateInfo qi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    qi.queueFamilyIndex = family;
    qi.queueCount = 1;
    qi.pQueuePriorities = &priority;
    uint32_t extensionCount = 0;
    VKC(vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionCount,
                                             nullptr));
    std::vector<VkExtensionProperties> availableExtensions(extensionCount);
    VKC(vkEnumerateDeviceExtensionProperties(physical, nullptr, &extensionCount,
                                             availableExtensions.data()));
    bool lineExtension = std::any_of(
        availableExtensions.begin(), availableExtensions.end(),
        [](const auto &e) {
          return std::strcmp(e.extensionName,
                             VK_EXT_LINE_RASTERIZATION_EXTENSION_NAME) == 0;
        });
    VkPhysicalDeviceShaderDrawParametersFeatures drawFeatures{
        VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES};
    VkPhysicalDeviceLineRasterizationFeaturesEXT lineFeatures{
        VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_LINE_RASTERIZATION_FEATURES_EXT};
    if (lineExtension)
      drawFeatures.pNext = &lineFeatures;
    VkPhysicalDeviceFeatures2 features{
        VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    features.pNext = &drawFeatures;
    auto getFeatures = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures2>(
        vkGetInstanceProcAddr(instance, "vkGetPhysicalDeviceFeatures2"));
    require(getFeatures, "Vulkan 1.1 feature queries unavailable");
    getFeatures(physical, &features);
    multiDraw = features.features.multiDrawIndirect &&
                drawFeatures.shaderDrawParameters;
    const bool canCompact=multiDraw && features.features.drawIndirectFirstInstance &&
        std::any_of(availableExtensions.begin(),availableExtensions.end(),[](const auto &e){
          return std::strcmp(e.extensionName,VK_KHR_DRAW_INDIRECT_COUNT_EXTENSION_NAME)==0;
        });
    bresenham = lineExtension && lineFeatures.bresenhamLines;
    features.features = {};
    features.features.multiDrawIndirect = multiDraw;
    features.features.drawIndirectFirstInstance = canCompact;
    drawFeatures.shaderDrawParameters = multiDraw;
    drawFeatures.pNext = bresenham ? &lineFeatures : nullptr;
    lineFeatures.rectangularLines = VK_FALSE;
    lineFeatures.smoothLines = VK_FALSE;
    lineFeatures.stippledRectangularLines =
        lineFeatures.stippledBresenhamLines = lineFeatures.stippledSmoothLines =
            VK_FALSE;
    std::vector<const char *> deviceExtensions = {"VK_KHR_swapchain"};
    if(canCompact)deviceExtensions.push_back(VK_KHR_DRAW_INDIRECT_COUNT_EXTENSION_NAME);
    if (bresenham)
      deviceExtensions.push_back(VK_EXT_LINE_RASTERIZATION_EXTENSION_NAME);
    VkDeviceCreateInfo dc{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dc.queueCreateInfoCount = 1;
    dc.pQueueCreateInfos = &qi;
    dc.enabledExtensionCount = deviceExtensions.size();
    dc.ppEnabledExtensionNames = deviceExtensions.data();
    dc.pEnabledFeatures = &features.features;
    dc.pNext = &drawFeatures;
    VKC(vkCreateDevice(physical, &dc, nullptr, &device));
    if(canCompact)drawCount=reinterpret_cast<PFN_vkCmdDrawIndirectCountKHR>(vkGetDeviceProcAddr(device,"vkCmdDrawIndirectCountKHR"));
    vkGetDeviceQueue(device, family, 0, &queue);
  }

  void initFrames(uint64_t maxBytes) {
    budget = maxBytes;
    createSwapchain();
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.queueFamilyIndex = family;
    pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    VKC(vkCreateCommandPool(device, &pi, nullptr, &pool));
    if (winding) {
      for (auto candidate : {VK_FORMAT_S8_UINT, VK_FORMAT_D24_UNORM_S8_UINT,
                             VK_FORMAT_D32_SFLOAT_S8_UINT}) {
        VkFormatProperties fp{};
        vkGetPhysicalDeviceFormatProperties(physical, candidate, &fp);
        if (fp.optimalTilingFeatures & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) {
          stencilFormat = candidate;
          break;
        }
      }
      require(stencilFormat != VK_FORMAT_UNDEFINED, "No stencil attachment format");
    }
    std::array<VkAttachmentDescription, 2> attachments{};
    auto &attachment = attachments[0];
    attachment.format = format;
    attachment.samples = VK_SAMPLE_COUNT_1_BIT;
    attachment.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    attachment.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    attachment.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    attachment.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    attachment.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    attachment.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    if (winding) {
      auto &stencil = attachments[1];
      stencil.format = stencilFormat;
      stencil.samples = VK_SAMPLE_COUNT_1_BIT;
      stencil.loadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
      stencil.storeOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
      stencil.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
      stencil.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
      stencil.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
      stencil.finalLayout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL;
    }
    VkAttachmentReference stencilRef{1, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL};
    VkAttachmentReference ref{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription sub{};
    sub.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    sub.colorAttachmentCount = 1;
    sub.pColorAttachments = &ref;
    sub.pDepthStencilAttachment = winding ? &stencilRef : nullptr;
    VkSubpassDependency dep{};
    dep.srcSubpass = VK_SUBPASS_EXTERNAL;
    dep.dstSubpass = 0;
    dep.srcStageMask = dep.dstStageMask =
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    dep.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    if (winding) {
      dep.srcStageMask |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
      dep.dstStageMask |= VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
      dep.dstAccessMask |= VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
    }
    VkRenderPassCreateInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    rp.attachmentCount = winding ? 2 : 1;
    rp.pAttachments = attachments.data();
    rp.subpassCount = 1;
    rp.pSubpasses = &sub;
    rp.dependencyCount = 1;
    rp.pDependencies = &dep;
    VKC(vkCreateRenderPass(device, &rp, nullptr, &renderPass));
    createFramebuffers();
    for (int i = 0; i < 2; i++) {
      VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
      VKC(vkCreateSemaphore(device, &si, nullptr, &acquired[i]));
      VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
      fi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
      VKC(vkCreateFence(device, &fi, nullptr, &fences[i]));
    }
    finished.resize(images.size());
    imageFences.resize(images.size());
    for (auto &s : finished) {
      VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
      VKC(vkCreateSemaphore(device, &si, nullptr, &s));
    }
  }
  // Surface-dependent resources can change without uploading drawing buffers again.
  void createSwapchain() {
    VkSurfaceCapabilitiesKHR caps{};
    VKC(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physical, surface, &caps));
    uint32_t fn = 0;
    VKC(vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, &fn, nullptr));
    require(fn > 0, "Surface has no Vulkan formats");
    std::vector<VkSurfaceFormatKHR> formats(fn);
    VKC(vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, &fn,
                                             formats.data()));
    auto selected = formats.front();
    bool found = false;
    for (auto f : formats)
      if (f.format == VK_FORMAT_R8G8B8A8_UNORM ||
          f.format == VK_FORMAT_B8G8R8A8_UNORM) {
        selected = f;
        found = true;
        break;
      }
    require(
        found,
        "No linear UNORM surface format; refusing implicit color conversion");
    format = selected.format;
    extent = caps.currentExtent;
    if (extent.width == UINT32_MAX)
      extent = {uint32_t(ANativeWindow_getWidth(window)),
                uint32_t(ANativeWindow_getHeight(window))};
    uint32_t modeCount = 0;
    VKC(vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, &modeCount, nullptr));
    std::vector<VkPresentModeKHR> modes(modeCount);
    VKC(vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, &modeCount, modes.data()));
    // Keep the latest position for light scenes. On dense previews FIFO
    // reduced multi-refresh gaps without changing the submitted geometry.
    const bool orderedPresentation = drawCount && fill_visibility::densePreview(draws);
    const bool mailbox = !orderedPresentation && (!caps.maxImageCount || caps.maxImageCount >= 4) &&
        std::find(modes.begin(), modes.end(), VK_PRESENT_MODE_MAILBOX_KHR) != modes.end();
    uint32_t imageCount = std::max(mailbox ? 4u : 3u, caps.minImageCount);
    if (caps.maxImageCount)
      imageCount = std::min(imageCount, caps.maxImageCount);
    captureSupported =
        (caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_SRC_BIT) != 0;
    VkSwapchainCreateInfoKHR ci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    ci.surface = surface;
    ci.minImageCount = imageCount;
    ci.imageFormat = format;
    ci.imageColorSpace = selected.colorSpace;
    ci.imageExtent = extent;
    ci.imageArrayLayers = 1;
    ci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                    (captureSupported ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0);
    ci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    // Camera and overlay coordinates are in Android window orientation. Let the
    // compositor apply display rotation rather than pre-rotating CAD vertices.
    require((caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR) != 0,
            "Vulkan surface does not support compositor rotation");
    ci.preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    ci.compositeAlpha =
        (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
            ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
            : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    ci.presentMode = mailbox ? VK_PRESENT_MODE_MAILBOX_KHR : VK_PRESENT_MODE_FIFO_KHR;
    __android_log_print(ANDROID_LOG_INFO, "OccPresent", "mailbox=%d images=%u", int(mailbox), imageCount);
    ci.clipped = VK_TRUE;
    VKC(vkCreateSwapchainKHR(device, &ci, nullptr, &swapchain));
    VKC(vkGetSwapchainImagesKHR(device, swapchain, &imageCount, nullptr));
    images.resize(imageCount);
    VKC(vkGetSwapchainImagesKHR(device, swapchain, &imageCount, images.data()));
    // Resize runs after device idle. Each image owns its timestamp pair.
    if (timings) vkDestroyQueryPool(device, timings, nullptr);
    timings = VK_NULL_HANDLE;
    motionDetail = {};
    timedLevel.assign(imageCount, -1);
    if (timestampBits && timestampBits <= 64) {
      VkQueryPoolCreateInfo qi{VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
      qi.queryType = VK_QUERY_TYPE_TIMESTAMP;
      qi.queryCount = 2 * imageCount;
      if (vkCreateQueryPool(device, &qi, nullptr, &timings) != VK_SUCCESS)
        timings = VK_NULL_HANDLE;
    }
    for (auto im : images)
      views.push_back(imageView(im, format));
  }
  bool releaseSwapchain() {
    drainAcquired();
    planValid=false;
    if (readback.buffer) return false; // Captures own an extent-sized staging buffer.
    hasFrame = false;
    VKC(vkDeviceWaitIdle(device));
    for (auto &transfer : transfers)
      retireTransfer(transfer, true);
    for (auto &row : commands)
      for (auto c : row) vkFreeCommandBuffers(device, pool, 1, &c);
    commands.clear();
    for (auto f : framebuffers) vkDestroyFramebuffer(device, f, nullptr);
    framebuffers.clear();
    destroyStencils();
    for (auto v : views) vkDestroyImageView(device, v, nullptr);
    views.clear();
    for (auto s : finished) vkDestroySemaphore(device, s, nullptr);
    finished.clear();
    vkDestroySwapchainKHR(device, swapchain, nullptr);
    swapchain = VK_NULL_HANDLE;
    images.clear();
    return true;
  }
  bool rebuildSwapchain() {
    const auto previousFormat = format;
    createSwapchain();
    // A driver may change image count or format. Let the existing full rebuild handle it.
    if (format != previousFormat || images.size() != sets.size()) return false;
    createFramebuffers();
    finished.resize(images.size());
    imageFences.assign(images.size(), VK_NULL_HANDLE);
    for (auto &s : finished) {
      VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
      VKC(vkCreateSemaphore(device, &si, nullptr, &s));
    }
    commands.resize(images.size());
    submissions = {};
    for (size_t i = 0; i < images.size(); i++)
      for (int level = 0; level < 3; level++) record(i, level);
    __android_log_print(ANDROID_LOG_INFO, "RetainedVulkan", "resized retained GPU geometry %ux%u", extent.width, extent.height);
    return true;
  }
  bool resize(JNIEnv *env = nullptr, jobject current = nullptr) {
    if (!releaseSwapchain()) return false;
    if (current) {
      // SurfaceHolder reuses the Java Surface when the underlying native
      // window changes. Release its old connection before querying the new one.
      vkDestroySurfaceKHR(instance, surface, nullptr);
      surface = VK_NULL_HANDLE;
      ANativeWindow_release(window);
      window = nullptr;
      attachWindow(env, current);
      if (!supportsWindow()) return false;
    }
    return rebuildSwapchain();
  }

  // A detached tab owns GPU buffers but no presentation resources, Android
  // window or Java buffers. Only complete, immutable uploads are eligible.
  bool detachTab() {
    if (streamId >= 0 || !capturePath.empty() || !releaseSwapchain()) return false;
    vkDestroySurfaceKHR(instance, surface, nullptr);
    surface = VK_NULL_HANDLE;
    ANativeWindow_release(window);
    window = nullptr;
    return true;
  }
  bool attachTab(JNIEnv *env, jobject surf, uint64_t limit) {
    if (surface || window || swapchain || limit < allocationBytes) return false;
    budget = limit;
    window = ANativeWindow_fromSurface(env, surf);
    if (!window) return false;
    VkAndroidSurfaceCreateInfoKHR sc{VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    sc.window = window;
    VKC(vkCreateAndroidSurfaceKHR(instance, &sc, nullptr, &surface));
    VkBool32 present = VK_FALSE;
    VKC(vkGetPhysicalDeviceSurfaceSupportKHR(physical, family, surface, &present));
    return present && rebuildSwapchain();
  }
  VkShaderModule shader(const uint32_t *code, size_t bytes) {
    VkShaderModuleCreateInfo info{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    info.codeSize = bytes;
    info.pCode = code;
    VkShaderModule m{};
    VKC(vkCreateShaderModule(device, &info, nullptr, &m));
    return m;
  }
  void pipelinesCreate() {
    std::array<VkDescriptorSetLayoutBinding, 6> bindings{};
    for (uint32_t i = 0; i < bindings.size(); i++) {
      bindings[i].binding = i;
      bindings[i].descriptorCount = 1;
      bindings[i].stageFlags = VK_SHADER_STAGE_ALL;
      bindings[i].descriptorType =
          i == 0 ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                 : (i == 4 ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                           : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
    }
    VkDescriptorSetLayoutCreateInfo li{
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    li.bindingCount = bindings.size();
    li.pBindings = bindings.data();
    VKC(vkCreateDescriptorSetLayout(device, &li, nullptr, &descriptorLayout));
    VkPushConstantRange push{VK_SHADER_STAGE_ALL, 0, 8};
    VkPipelineLayoutCreateInfo pl{
        VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    pl.setLayoutCount = 1;
    pl.pSetLayouts = &descriptorLayout;
    pl.pushConstantRangeCount = 1;
    pl.pPushConstantRanges = &push;
    VKC(vkCreatePipelineLayout(device, &pl, nullptr, &pipelineLayout));
    VkShaderModule vs = multiDraw ? shader(indirectSpv, sizeof(indirectSpv))
                                  : shader(vertexSpv, sizeof(vertexSpv)),
                   fs = shader(fragmentSpv, sizeof(fragmentSpv)),
                   cs = shader(computeSpv, sizeof(computeSpv));
    VkComputePipelineCreateInfo cp{
        VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
    cp.layout = pipelineLayout;
    cp.stage = {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                nullptr,
                0,
                VK_SHADER_STAGE_COMPUTE_BIT,
                cs,
                "main",
                nullptr};
    VkResult result = vkCreateComputePipelines(device, pipelineCache, 1, &cp,
                                               nullptr, &compute);
    vkDestroyShaderModule(device, cs, nullptr);
    VKC(result);
    VkShaderModule ivs = shader(imageVertexSpv, sizeof(imageVertexSpv)),
                   ifs = shader(imageFragmentSpv, sizeof(imageFragmentSpv));
    VkShaderModule gvs = shader(gridVertex, sizeof(gridVertex)),
                   gfs = shader(gridFragment, sizeof(gridFragment));
    VkShaderModule preview = packedPreview ? shader(previewSpv,sizeof(previewSpv)) : VK_NULL_HANDLE;
    auto mvs=shader(markupVertex,sizeof(markupVertex));
    auto mfs=shader(markupFragment,sizeof(markupFragment));
    // The last three pipelines reuse line layouts (plain, palette, packed)
    // with stroke expansion specialized out.
    constexpr int lineLayouts[] = {0, 1, 8};
    for (int variant = 0; variant < 13; ++variant) {
      const bool thin = variant >= 10;
      const int kind = thin ? lineLayouts[variant - 10] : variant;
      if (kind==8 && !packedPreview) continue;
      const bool markup=kind==9;
      const bool packed = kind == 8;
      if (!winding && (kind == 5 || kind == 6)) continue;
      bool grid = kind == 7 || markup;
      bool image = kind == 4;
      uint32_t stride = packed ? 8 : ((kind < 4 && kind % 2 == 1) || image) ? 16 : 12;
      VkVertexInputBindingDescription bind{0, stride,
                                           VK_VERTEX_INPUT_RATE_VERTEX};
      std::array<VkVertexInputAttributeDescription, 3> attributes{
          {{0, 0, packed ? VK_FORMAT_R16G16_SINT : VK_FORMAT_R32G32_SFLOAT, 0},
           {1, 0, image ? VK_FORMAT_R32G32_SFLOAT : VK_FORMAT_R32_UINT,
            packed ? 4u : 8u},
           {2, 0, VK_FORMAT_R32_SFLOAT, stride == 16 ? 12u : 0u}}};
      VkPipelineVertexInputStateCreateInfo vi{
          VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
      vi.vertexBindingDescriptionCount = grid ? 0 : 1;
      vi.pVertexBindingDescriptions = &bind;
      vi.vertexAttributeDescriptionCount = grid ? 0 : image ? 2 : 3;
      vi.pVertexAttributeDescriptions = attributes.data();
      VkPipelineInputAssemblyStateCreateInfo assembly{
          VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
      assembly.topology = (kind >= 2 && !packed) ? VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
                                      : VK_PRIMITIVE_TOPOLOGY_LINE_LIST;
      VkViewport viewport{0, 0, float(extent.width), float(extent.height),
                          0, 1};
      VkRect2D scissor{{0, 0}, extent};
      VkPipelineViewportStateCreateInfo vp{
          VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
      vp.viewportCount = 1;
      vp.pViewports = &viewport;
      vp.scissorCount = 1;
      vp.pScissors = &scissor;
      VkPipelineRasterizationStateCreateInfo raster{
          VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
      raster.polygonMode = VK_POLYGON_MODE_FILL;
      raster.cullMode = VK_CULL_MODE_NONE;
      raster.frontFace = VK_FRONT_FACE_COUNTER_CLOCKWISE;
      raster.lineWidth = 1;
      VkPipelineRasterizationLineStateCreateInfoEXT lineState{
          VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_LINE_STATE_CREATE_INFO_EXT};
      lineState.lineRasterizationMode =
          VK_LINE_RASTERIZATION_MODE_BRESENHAM_EXT;
      if (bresenham && (kind < 2 || packed))
        raster.pNext = &lineState;
      VkPipelineMultisampleStateCreateInfo ms{
          VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
      ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
      VkPipelineColorBlendAttachmentState ba{};
      ba.colorWriteMask = kind == 5 ? 0 : 15;
      if(!image || orderedImages) {
        // Straight input is premultiplied in owned staging before filtering. Legacy image
        // records retain their existing opaque replacement behavior.
        ba.blendEnable = VK_TRUE;
        ba.srcColorBlendFactor = VK_BLEND_FACTOR_ONE;
        ba.dstColorBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        ba.colorBlendOp = VK_BLEND_OP_ADD;
        ba.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;
        ba.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
        ba.alphaBlendOp = VK_BLEND_OP_ADD;
      }
      VkPipelineColorBlendStateCreateInfo blend{
          VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
      blend.attachmentCount = 1;
      blend.pAttachments = &ba;
      std::array<VkPipelineShaderStageCreateInfo, 2> stages{
          {{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0,
            VK_SHADER_STAGE_VERTEX_BIT, markup ? mvs : grid ? gvs : image ? ivs : packed ? preview : vs, "main", nullptr},
           {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0,
            VK_SHADER_STAGE_FRAGMENT_BIT, markup ? mfs : grid ? gfs : image ? ifs : fs, "main", nullptr}}};
      // Compact draws can use firstInstance as a transform index when every
      // instance represents exactly one placement. The fallback uses a draw ID.
      const bool direct = directTransform(stride);
      const VkBool32 options[] = {VK_TRUE, direct, direct && stride == 16};
      const VkSpecializationMapEntry entries[] = {{0, 0, 4}, {1, 4, 4}, {2, 8, 4}};
      const VkSpecializationInfo singleCopy{multiDraw ? 3u : 1u, entries, sizeof(options), options};
      if (thin || kind == 2 || kind == 3)
        stages[0].pSpecializationInfo = &singleCopy;
      VkGraphicsPipelineCreateInfo gp{
          VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
      gp.stageCount = 2;
      gp.pStages = stages.data();
      gp.pVertexInputState = &vi;
      gp.pInputAssemblyState = &assembly;
      gp.pViewportState = &vp;
      VkDynamicState states[] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
      VkPipelineDynamicStateCreateInfo dynamic{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
      dynamic.dynamicStateCount = 2;
      dynamic.pDynamicStates = states;
      gp.pDynamicState = &dynamic;
      gp.pRasterizationState = &raster;
      gp.pMultisampleState = &ms;
      gp.pColorBlendState = &blend;
      VkPipelineDepthStencilStateCreateInfo ds{VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO};
      ds.stencilTestEnable = kind == 5 || kind == 6;
      ds.front.compareOp = ds.back.compareOp = kind == 5 ? VK_COMPARE_OP_ALWAYS : VK_COMPARE_OP_NOT_EQUAL;
      ds.front.compareMask = ds.back.compareMask = 255;
      ds.front.writeMask = ds.back.writeMask = kind == 5 ? 255 : 0;
      ds.front.passOp = kind == 5 ? VK_STENCIL_OP_INCREMENT_AND_WRAP : VK_STENCIL_OP_KEEP;
      ds.back.passOp = kind == 5 ? VK_STENCIL_OP_DECREMENT_AND_WRAP : VK_STENCIL_OP_KEEP;
      gp.pDepthStencilState = &ds;
      gp.layout = pipelineLayout;
      gp.renderPass = renderPass;
      const int slot = thin ? variant - 3 : packed ? 6 : kind >= 5 ? kind - 1 : kind;
      result =
          vkCreateGraphicsPipelines(device, pipelineCache, 1, &gp, nullptr,
                                    markup ? &markupPipeline : grid ? &gridPipeline : image ? &imagePipeline : &pipelines[slot]);
      VKC(result);
    }
    if(preview) vkDestroyShaderModule(device,preview,nullptr);
    for (auto s : {vs, fs, ivs, ifs, gvs, gfs, mvs, mfs})
      vkDestroyShaderModule(device, s, nullptr);
  }
  VkCommandBuffer command() {
    VkCommandBufferAllocateInfo ai{
        VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    ai.commandPool = pool;
    ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = 1;
    VkCommandBuffer c{};
    VKC(vkAllocateCommandBuffers(device, &ai, &c));
    return c;
  }
  // A command owns its vkCmdUpdateBuffer bytes until its submission finishes.
  // Reclaim only completed commands during drawing. Wait only before reusing
  // an occupied slot or releasing a staging buffer needed by a one-off copy.
  void retireTransfer(Transfer &transfer, bool wait) {
    if (!transfer.command) return;
    const auto status = vkGetFenceStatus(device, transfer.fence);
    if (status == VK_NOT_READY) {
      if (!wait) return;
      VKC(vkWaitForFences(device, 1, &transfer.fence, VK_TRUE, UINT64_MAX));
    } else {
      VKC(status);
    }
    vkFreeCommandBuffers(device, pool, 1, &transfer.command);
    transfer.command = VK_NULL_HANDLE;
  }

  void submitTransfer(VkCommandBuffer c, Transfer &transfer) {
    require(!transfer.command, "Transfer slot still in use");
    if (transfer.fence) {
      VKC(vkResetFences(device, 1, &transfer.fence));
    } else {
      VkFenceCreateInfo info{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
      VKC(vkCreateFence(device, &info, nullptr, &transfer.fence));
    }
    VKC(vkEndCommandBuffer(c));
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &c;
    VKC(vkQueueSubmit(queue, 1, &si, transfer.fence));
    transfer.command = c;
    nextTransfer = (nextTransfer + 1) % transfers.size();
  }

  void oneTime(VkCommandBuffer c) {
    auto &transfer = transfers[nextTransfer];
    retireTransfer(transfer, true);
    submitTransfer(c, transfer);
    retireTransfer(transfer, true);
  }
  // A discrete GPU can otherwise read every triangle from system memory on
  // every pan. Promote only immutable geometry within the existing budget.
  bool allocateDeviceGeometry(VkDeviceSize size) {
    if (size + (96ull << 20) > budget - allocationBytes || size % 4) return false;
    auto &target = ownedBuffers.emplace_back();
    target.size = size;
    VkBufferCreateInfo info{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    info.size = target.size;
    info.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer(device, &info, nullptr, &target.buffer) != VK_SUCCESS) {
      ownedBuffers.pop_back();
      return false;
    }
    VkMemoryRequirements req{};
    vkGetBufferMemoryRequirements(device, target.buffer, &req);
    try {
      target.memory = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    } catch (const std::runtime_error &) {
      vkDestroyBuffer(device, target.buffer, nullptr);
      ownedBuffers.pop_back();
      return false;
    }
    target.allocation = req.size;
    VKC(vkBindBufferMemory(device, target.buffer, target.memory, 0));
    geometry = target;
    return true;
  }

  // Bound the amount of pending transfer data retained by the command pool.
  template<class Emit> void transferRanges(Emit emit) {
    VkCommandBuffer c{};
    VkDeviceSize pending = 0;
    // Commands copy source bytes while recording. All graphics submissions
    // follow on the same queue, so the barrier also covers the first draw.
    constexpr VkDeviceSize maxUpdateBytes = 65536;
    constexpr VkDeviceSize batchBytes = 16ull << 20;
    static_assert(batchBytes * std::tuple_size_v<decltype(transfers)> <= (32ull << 20));
    auto flush = [&] {
      if (!c) return;
      VkMemoryBarrier barrier{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
      barrier.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
      barrier.dstAccessMask = VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT;
      vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
                           0, 1, &barrier, 0, nullptr, 0, nullptr);
      submitTransfer(c, transfers[nextTransfer]);
      c = VK_NULL_HANDLE;
      pending = 0;
    };
    auto append = [&](VkDeviceSize offset, const void *data, VkDeviceSize size) {
      require(offset <= geometry.size && size <= geometry.size - offset && !(offset % 4) && !(size % 4),
              "Invalid geometry upload range");
      auto src = static_cast<const uint8_t *>(data);
      while (size) {
        if (!c) {
          // Do this before recording any bytes for the next batch, including
          // across the overview/detail boundary.
          retireTransfer(transfers[nextTransfer], true);
          c = command();
          VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
          begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
          VKC(vkBeginCommandBuffer(c, &begin));
        }
        const auto bytes = std::min({size, maxUpdateBytes, batchBytes - pending});
        vkCmdUpdateBuffer(c, geometry.buffer, offset, bytes, src);
        offset += bytes;
        pending += bytes;
        src += bytes;
        size -= bytes;
        if (pending == batchBytes) flush();
      }
    };
    emit(append);
    flush();
  }

  // Every draw for the first level remains resident, including off-screen
  // packets. Only skip bytes that no command in that level can reference.
  void uploadDeviceGeometry(const std::vector<const uint8_t*> &sources,
                            VkDeviceSize lodStart, const std::vector<motion::Vertex> &lod) {
    if (mainLines >= 0 && size_t(mainLines) < lengths.size() && !paired[mainLines] && lengths[mainLines] >= (32u << 20)) {
      std::vector<upload_ranges::Range> overview;
      for (const auto &d : draws) {
        if (d.level == 0 && d.buffer == uint32_t(mainLines))
          overview.push_back({d.first * d.stride, (d.first + d.count) * d.stride});
      }
      pendingLines = upload_ranges::gaps(lengths[mainLines], std::move(overview));
    }
    VkDeviceSize deferred = 0;
    transferRanges([&](auto append) {
      for (size_t i = 0; i < sources.size(); ++i) {
        if (!lengths[i]) continue;
        if (paired[i]) {
          alignas(16) uint8_t scratch[1024*24];
          for(size_t t=0;t<lengths[i]/24;t+=1024) {
            const auto n=std::min<size_t>(1024,lengths[i]/24-t);
            chains.decode(scratch,lineStart[i]+t,n);
            append(offsets[i]+t*24,scratch,n*24);
          }
          continue;
        }
        if (int(i) == compactFillId || indexedFill(i)) {
          alignas(16) uint8_t scratch[1024*compact_fill::gpu];
          for (size_t t=0; t<lengths[i]/compact_fill::gpu; t+=1024) {
            const auto n = std::min<size_t>(1024,lengths[i]/compact_fill::gpu-t);
            if(indexedFill(i)) bands[i].expand(scratch,t,n);
            else compact_fill::expand(scratch,sources[i]+t*compact_fill::disk,n);
            append(offsets[i]+t*compact_fill::gpu,scratch,n*compact_fill::gpu);
          }
          continue;
        }
        uint32_t start = 0;
        if (int(i) == mainLines) {
          for (const auto &gap : pendingLines) {
            if (gap.start > start) append(offsets[i] + start, sources[i] + start, gap.start - start);
            deferred += gap.end - gap.start;
            start = gap.end;
          }
        }
        if (lengths[i] > start) append(offsets[i] + start, sources[i] + start, lengths[i] - start);
      }
      if (!lod.empty()) append(lodStart, lod.data(), lod.size() * sizeof(motion::Vertex));
    });
    __android_log_print(ANDROID_LOG_INFO, "OccUpload", "deviceLocalBytes=%llu deferred=%llu",
                        (unsigned long long)geometry.size, (unsigned long long)deferred);
  }

  void completeLines(JNIEnv *env, jobject buffer) {
    if (pendingLines.empty()) return;
    const auto *data = static_cast<const uint8_t *>(env->GetDirectBufferAddress(buffer));
    require(data && env->GetDirectBufferCapacity(buffer) >= lengths[mainLines],
            "Invalid detail line buffer");
    transferRanges([&](auto append) {
      for (const auto &gap : pendingLines)
        append(offsets[mainLines] + gap.start, data + gap.start, gap.end - gap.start);
    });
    pendingLines.clear();
  }
  void texture(JNIEnv *env, jobject pixels, uint32_t w, uint32_t h,
               uint32_t bufferId, uint32_t vertexCount) {
    require(w > 0 && h > 0 && w <= properties.limits.maxImageDimension2D &&
                h <= properties.limits.maxImageDimension2D,
            "Image exceeds Vulkan texture dimensions");
    uint64_t size = uint64_t(w) * h * 4;
    require(size <= 32ull * 1024 * 1024,
            "Image exceeds prototype residency cap");
    require(env->GetDirectBufferCapacity(pixels) >= jlong(size),
            "Truncated image");
    Buffer staging = buffer(size, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
    std::memcpy(staging.mapped, env->GetDirectBufferAddress(pixels), size);
    if(orderedImages)
      opencadcloud::vulkan::premultiply_rgba_upload(static_cast<uint8_t*>(staging.mapped),std::size_t(size));
    textures.push_back({});
    auto &t = textures.back();
    t.buffer = bufferId;
    t.count = vertexCount;
    VkImageCreateInfo im{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    im.imageType = VK_IMAGE_TYPE_2D;
    im.format = VK_FORMAT_R8G8B8A8_UNORM;
    im.extent = {w, h, 1};
    im.mipLevels = 1;
    im.arrayLayers = 1;
    im.samples = VK_SAMPLE_COUNT_1_BIT;
    im.tiling = VK_IMAGE_TILING_OPTIMAL;
    im.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    im.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    VKC(vkCreateImage(device, &im, nullptr, &t.image));
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(device, t.image, &req);
    t.memory = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    VKC(vkBindImageMemory(device, t.image, t.memory, 0));
    t.view = imageView(t.image, im.format);
    auto c = command();
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    VKC(vkBeginCommandBuffer(c, &bi));
    VkImageMemoryBarrier bar{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    bar.image = t.image;
    bar.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    bar.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
    bar.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    bar.srcQueueFamilyIndex = bar.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    bar.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0,
                         nullptr, 1, &bar);
    VkBufferImageCopy copy{};
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageExtent = {w, h, 1};
    vkCmdCopyBufferToImage(c, staging.buffer, t.image,
                           VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
    bar.oldLayout = bar.newLayout;
    bar.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    bar.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    bar.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
    vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0, nullptr,
                         0, nullptr, 1, &bar);
    oneTime(c);
    // Image staging is temporary; release it before recording persistent
    // commands.
    auto &saved = ownedBuffers.back();
    vkUnmapMemory(device, saved.memory);
    vkDestroyBuffer(device, saved.buffer, nullptr);
    vkFreeMemory(device, saved.memory, nullptr);
    allocationBytes -= saved.allocation;
    ownedBuffers.pop_back();
  }
  // Preview levels are immutable. Only level 2 reads the mutable tail of geometry.
  int streamId = -1;
  VkDeviceSize tail{}, capacity{};
  struct Page { uint32_t index; VkDeviceSize offset, size; uint64_t stamp; };
  std::vector<Page> pages;
  std::array<bool,2> detailFence{};
  std::array<float,4> lastView{};
  uint64_t epoch{}, copied{}, evictions{};
  size_t cursor{};
  bool planValid{};
  float margin{};
  // Tile residency outlives lineweight toggles. Always cover the widest
  // shader footprint (13 pixels plus raster tolerance), in clip coordinates.
  static constexpr float detailGuard = 14.f;
  bool containsView(float sx,float sy,float x,float y) const {
    // The new viewport, including the raster guard, must fit inside the last upload.
    const float rx=lastView[0]/sx, ry=lastView[1]/sy;
    const float gx=1.f+detailGuard/extent.width, gy=1.f+detailGuard/extent.height;
    return std::abs(lastView[2]-x*rx)+gx*rx < gx+margin &&
           std::abs(lastView[3]-y*ry)+gy*ry < gy+margin;
  }
  bool streamed(const Draw &d) const { return int(d.buffer) == streamId; }
  static VkDeviceSize bytesFor(const Draw &d) {
    return (VkDeviceSize(d.count)*d.stride+47)/48*48;
  }
  // Sorted by address. Reclaim only cold tiles, oldest first. On fragmentation
  // repack from the immutable mapping, never omit an intersecting primitive.
  bool plan(float sx, float sy, float x, float y, bool trim) {
    ++epoch;
    VkDeviceSize required = 0;
    const float gx = detailGuard/extent.width+margin, gy = detailGuard/extent.height+margin;
    for (const uint32_t i : streamTiles) {
      const auto &d=draws[i];
      const auto *b=d.bounds;
      paths[i].needed = !trim && b[2]*sx+x >= -1.f-gx && b[0]*sx+x <= 1.f+gx &&
                                b[3]*sy+y >= -1.f-gy && b[1]*sy+y <= 1.f+gy;
      if (paths[i].needed) required += bytesFor(d);
    }
    // Speculative border tiles must leave space for the next camera position.
    // The exact viewport can still consume the entire pool.
    if (required > capacity || (margin > 0 && required > capacity * 3 / 4)) return false;
    // Rejected margin attempts never touch residency or GPU metadata.
    auto *meta=static_cast<Meta *>(metadata.mapped);
    const auto retire = [&](const Page& p) {
      meta[p.index].command.instanceCount=0;
      ++evictions;
    };
    std::sort(pages.begin(),pages.end(),[](auto &a,auto &b){return a.offset<b.offset;});
    VkDeviceSize cold = 0;
    for (auto &p:pages) {
      if (paths[p.index].needed) { p.stamp=epoch; paths[p.index].needed=0; }
      else cold+=p.size;
    }
    if (trim || cold+required>capacity) {
      std::sort(pages.begin(),pages.end(),[](auto &a,auto &b){return a.stamp>b.stamp;});
      while (!pages.empty() && (trim || cold+required>capacity)) {
        cold-=pages.back().size;
        retire(pages.back());
        pages.pop_back();
      }
      std::sort(pages.begin(),pages.end(),[](auto &a,auto &b){return a.offset<b.offset;});
    }

    cursor=0;
    staged.clear();
    auto &additions = staged;
    // When a moving view leaves scattered gaps, a single forward scan
    // skips small holes that later draws could reuse. Keep the usual linear
    // fast path and retry with best fit only after it runs out of room.
    auto place = [&](bool bestFit) {
      additions.clear();
      VkDeviceSize at=tail;
      size_t j=0;
      std::multimap<VkDeviceSize,VkDeviceSize> holes;
      if(bestFit) {
        for(const auto &p:pages) {
          if(p.offset>at) holes.emplace(p.offset-at,at);
          at=p.offset+p.size;
        }
        if(at<tail+capacity) holes.emplace(tail+capacity-at,at);
      }
      for (const uint32_t i : streamTiles) if (paths[i].needed) {
        const auto size=bytesFor(draws[i]);
        if(bestFit) {
          const auto hole=holes.lower_bound(size);
          if(hole==holes.end()) return false;
          at=hole->second;
          const auto rest=hole->first-size;
          holes.erase(hole);
          if(rest) holes.emplace(rest,at+size);
        } else {
          while(j<pages.size() && at+size>pages[j].offset) {
            at=pages[j].offset+pages[j].size;
            ++j;
          }
          if(at+size>tail+capacity) return false;
        }
        additions.push_back({i,at,size,epoch});
        at+=size;
      }
      return true;
    };
    bool placed=place(false) || place(true);
    // A few unusable gaps need not discard the whole return path. Try one
    // bounded LRU pass before dropping all cold pages or repacking.
    if(!placed && cold > capacity/64) {
      std::sort(pages.begin(),pages.end(),[](const Page& a,const Page& b){
        return a.stamp!=b.stamp ? a.stamp>b.stamp : a.offset>b.offset;
      });
      VkDeviceSize released=0;
      while(!pages.empty() && pages.back().stamp!=epoch && released<capacity/64) {
        released+=pages.back().size;
        retire(pages.back());
        pages.pop_back();
      }
      cold-=released;
      std::sort(pages.begin(),pages.end(),[](const Page& a,const Page& b){return a.offset<b.offset;});
      placed=place(true);
    }
    if(!placed && cold) {
      pages.erase(std::remove_if(pages.begin(),pages.end(),[&](const Page& p){
        if (p.stamp==epoch) return false;
        retire(p);
        return true;
      }),pages.end());
      placed=place(true);
    }
    if(!placed) {
      VkDeviceSize at=tail;
      __android_log_print(ANDROID_LOG_INFO,"OccTiles","repack pages=%zu required=%llu pool=%llu",
          pages.size(),(unsigned long long)required,(unsigned long long)capacity);
      for (const auto &p:pages) {
        if (p.stamp==epoch) paths[p.index].needed=true;
        retire(p);
      }
      pages.clear();
      additions.clear();
      for (const uint32_t i : streamTiles) if (paths[i].needed) {
        auto size=bytesFor(draws[i]);
        additions.push_back({i,at,size,epoch});
        at+=size;
      }
    }
    // Upload enables a tile, eviction disables it. Resident commands keep
    // their offsets and counts across pans without a full metadata rewrite.
    // Pending entries are not resident until their copy completes.
    // The staging vector retains capacity across camera changes.
    return true;
  }
  std::vector<uint32_t> streamTiles;
  std::vector<Page> staged;
  int stream(JNIEnv *env, jobject src, float sx,float sy,float x,float y,bool trim,bool residentOnly) {
    if (streamId<0) return 1;
    std::array<float,4> view{sx,sy,x,y};
    // During gestures reuse completed tiles only. Planning and mapped-file
    // faults are deferred until the camera settles on its final viewport.
    const bool covered=planValid && (view==lastView || containsView(sx,sy,x,y));
    if(residentOnly)return covered && cursor==staged.size() ? 1 : 0;
    if (!covered || trim) {
      for (size_t i=0;i<fences.size();++i) if (detailFence[i]) {
        auto status=vkGetFenceStatus(device,fences[i]);
        if (status==VK_NOT_READY) return 0;
        VKC(status);
        detailFence[i]=false;
      }
      planValid=false;
      margin=0.375f;
      if (!plan(sx,sy,x,y,trim)) {
        margin=0.125f;
        if (!plan(sx,sy,x,y,trim)) {
          margin=0;
          if (!plan(sx,sy,x,y,trim)) return -1;
        }
      }
      if (trim) {
        __android_log_print(ANDROID_LOG_INFO,"OccTiles","trim evicted=%llu",(unsigned long long)evictions);
        return 1;
      }

      lastView=view;
      planValid=true;
    }
    if (cursor==staged.size()) return 1;
    auto *base=static_cast<const char *>(env->GetDirectBufferAddress(src));
    require(base && env->GetDirectBufferCapacity(src)>=sourceBytes(streamId),"Missing detail mapping");
    auto *meta=static_cast<Meta *>(metadata.mapped);
    auto start=std::chrono::steady_clock::now();
    size_t batch=0;
    while (cursor<staged.size()) {
      auto p=staged[cursor++];
      const auto &d=draws[p.index];
      const auto n=size_t(d.count)*d.stride;
      const auto *source = paired[streamId] ? base : base + size_t(d.first)*d.stride;
      if(paired[streamId]) {
        require(static_cast<const void*>(base)==chains.data,"Changed detail mapping");
        chains.decode(static_cast<char *>(geometry.mapped)+p.offset,lineStart[streamId]+d.first/2,d.count/2);
      } else std::memcpy(static_cast<char *>(geometry.mapped)+p.offset,source,n);
      if (multiDraw) {
        const auto copies = paired[streamId] ? chainCopies(d) :
            lineCopies(reinterpret_cast<const uint8_t *>(source), d.stride, d.count, layerPalette);
        meta[p.index].model[1] = d.mode | (copies << 2);
      }
      meta[p.index].command.firstVertex=uint32_t(p.offset/d.stride);
      meta[p.index].command.instanceCount=d.instances;
      pages.push_back(p);
      copied+=n;
      batch+=n;
      if (batch>=2*1024*1024 || std::chrono::steady_clock::now()-start>std::chrono::milliseconds(2)) break;
    }
    if (cursor==staged.size()) {
      __android_log_print(ANDROID_LOG_INFO,"OccTiles","resident=%zu added=%zu copied=%llu evictions=%llu",
          pages.size(),cursor,(unsigned long long)copied,(unsigned long long)evictions);
      return 2;
    }
    return 0;
  }
  void load(JNIEnv *env, jobjectArray data, jintArray sizes,
            jobject models, jobjectArray pixels, jintArray imageInfo) {
    using Clock = std::chrono::steady_clock;
    const auto begin = Clock::now();
    auto n = env->GetArrayLength(data);
    require(env->GetArrayLength(sizes) == 2LL*n, "Buffer length mismatch");
    require(compactFillId == -1 || (compactFillId >= 0 && compactFillId < n &&
            compactFillId != streamId && compactFillId != mainLines), "Invalid fill source");
    lengths.resize(n);
    env->GetIntArrayRegion(sizes, 0, n,
                           reinterpret_cast<jint *>(lengths.data()));
    // Negative logical lengths denote paired line sources, including slices.
    paired.assign(n,0);
    lineStart.resize(n);
    env->GetIntArrayRegion(sizes,n,n,reinterpret_cast<jint*>(lineStart.data()));
    chains={};
    bands.resize(n);
    for(int i=0;i<n;++i) if(lengths[i]>INT32_MAX) {
      lengths[i]=0u-lengths[i];
      require(i!=compactFillId && lengths[i]%24==0,"Invalid paired length");
      auto b=env->GetObjectArrayElement(data,i);
      require(b!=nullptr,"Missing chain mapping");
      auto* base=env->GetDirectBufferAddress(b);
      const auto capacity=env->GetDirectBufferCapacity(b);
      if(!chains.data) require(chains.open(base,capacity),"Invalid chain index");
      require(base==chains.data && capacity==jlong(chains.bytes) &&
              uint64_t(lineStart[i])+lengths[i]/24<=chains.count,"Invalid chain slice");
      env->DeleteLocalRef(b);
      paired[i]=1;
    }
    for(const auto& d:draws) {
      require(d.buffer<lengths.size(),"Invalid draw buffer");
      if(indexedFill(d.buffer))
        require(d.triangles==1 && d.stride==12 && d.first%3==0 && !paired[d.buffer] &&
                int(d.buffer)!=streamId,"Invalid indexed fill");
      if(paired[d.buffer])
        require(!d.triangles && !d.mode && d.stride==12 && !(d.first%2) && !(d.count%2),
                "Invalid paired draw");
    }
    // Only dedicated preview slices are eligible. Exclude shared buffers,
    // image geometry, full-detail tiles, instance streams and palette data.
    std::vector<uint8_t> packed(n,0);
    VkFormatProperties formatInfo{};
    vkGetPhysicalDeviceFormatProperties(physical,VK_FORMAT_R16G16_SINT,&formatInfo);
    size_t savedBytes=0;
    if (multiDraw && streamId>=0 && !env->GetArrayLength(pixels) &&
        (formatInfo.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT)) {
      std::vector<preview_grid::Range> ranges;
      std::vector<uint32_t> uses(n,0);
      for(const auto &d:draws) {
        require(d.buffer<lengths.size(),"Invalid vertex buffer index");
        ++uses[d.buffer];
      }
      for(auto &d:draws) {
        if (d.level>=2 || d.mode || d.triangles || d.stride!=12 || d.first ||
            streamed(d) || uses[d.buffer]!=1 || uint64_t(d.count)*12!=lengths[d.buffer]) continue;
        auto b=env->GetObjectArrayElement(data,d.buffer);
        if(b && env->GetDirectBufferCapacity(b)>=sourceBytes(d.buffer))
          ranges.push_back({env->GetDirectBufferAddress(b),lengths[d.buffer],d.buffer,paired[d.buffer]?&chains:nullptr,lineStart[d.buffer]});
        env->DeleteLocalRef(b);
      }
      preview_grid::check(ranges,packed);
      for(auto &d:draws) if(packed[d.buffer]) {
        d.stride=8;
        savedBytes+=size_t(d.count)*4;
      }
    }
    packedPreview=savedBytes!=0;
    __android_log_print(ANDROID_LOG_INFO,"OccUpload","previewSavings=%zu supported=%d",savedBytes,
        int(bool(formatInfo.bufferFeatures & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT)));
    VkDeviceSize total = 0;
    for (auto size : lengths) {
      if(packed[offsets.size()]) size=size/12*8;
      total = ((total + 47) / 48) * 48;
      offsets.push_back(total);
      if (int(offsets.size()-1) != streamId) total += size;
    }
    require(streamId == -1 || (streamId >= 0 && streamId < n), "Invalid stream source");
    if (streamId >= 0) {
      tail=(total+47)/48*48;
      offsets[streamId]=0;
      const auto reserve=VkDeviceSize(32)*1024*1024 + draws.size()*(sizeof(Meta)+images.size()*(drawCount?20:16));
      require(budget>allocationBytes+tail+reserve, "No tile cache headroom");
      // Keep space for the largest single tile. If the actual visible set
      // exceeds the pool, the caller retries without margin, then windows it.
      VkDeviceSize largest = 0;
      for (size_t i = 0; i < draws.size(); ++i) {
        if (!streamed(draws[i])) continue;
        streamTiles.push_back(uint32_t(i));
        largest = std::max(largest, bytesFor(draws[i]));
      }
      constexpr VkDeviceSize mib = 1024 * 1024;
      const auto target = std::clamp<VkDeviceSize>(budget / 24, 24 * mib, 32 * mib);
      capacity = std::min<VkDeviceSize>(budget - allocationBytes - tail - reserve,
                                        std::min<VkDeviceSize>(budget / 5, std::max(target, largest)));
      total=tail+capacity;
    }
    // Reserve optional overview geometry only from surplus budget. Never use
    // the streaming tail or reduce the guaranteed space for detail tiles.
    const VkDeviceSize lodStart=(total+47)/48*48;
    std::vector<motion::Vertex> reduced;
    auto matrixBytes = env->GetDirectBufferCapacity(models);
    const auto *transforms=static_cast<const float*>(env->GetDirectBufferAddress(models));
    constexpr size_t limit = 1024*1024;
    uint64_t saved=0;
    for(auto &d:draws)d.pad[1]=d.pad[2]=0;
    if (multiDraw && timings && transforms && matrixBytes>0 &&
        budget>allocationBytes+lodStart+96*1024*1024) {
      // Input ranges include color. A shared result is safe only for the
      // same transform bound. Never merge calls or reorder instances.
      using Key=std::tuple<uint32_t,uint32_t,uint32_t,double>;
      std::map<Key,std::pair<uint32_t,uint32_t>> variants;
      size_t reused=0;
      for(auto &d:draws){
        if(d.level>1 || d.triangles || d.mode!=2 || d.stride!=12 || d.count<32 ||
           d.count%2 || d.buffer>=lengths.size() || streamed(d) ||
           (uint64_t(d.first)+d.count)*12>lengths[d.buffer] ||
           (uint64_t(d.model)+d.instances)*32>uint64_t(matrixBytes) ||
           d.count>limit) continue;
        // Screen markers encode stroke offsets, not model-space line transforms.
        if (transforms[8 * d.model + 6] != 0.f) continue;
        double scale2=0;
        for(uint32_t k=0;k<d.instances;++k){
          const auto *m=transforms+8*(d.model+k);
          const double stretch=motion::stretch2(m);
          if(!std::isfinite(stretch)){scale2=0;break;}
          scale2=std::max(scale2,stretch);
        }
        if(!(scale2>0 && std::isfinite(scale2)))continue;
        Key key{d.buffer,d.first,d.count,scale2};
        auto known=variants.find(key);
        if(known!=variants.end()){
          d.pad[1]=known->second.first;
          d.pad[2]=known->second.second;
          if(d.pad[2]){
            ++reused;
            if(!d.level)saved+=uint64_t(d.count-(d.pad[2]&motion::mask))*d.instances;
          }
          continue;
        }
        if(d.level || d.count>limit-reduced.size())continue;
        auto b=env->GetObjectArrayElement(data,d.buffer);
        if(env->GetDirectBufferCapacity(b)>=lengths[d.buffer]){
          const auto *src=static_cast<const motion::Vertex*>(env->GetDirectBufferAddress(b));
          if(src && reinterpret_cast<uintptr_t>(src) % alignof(motion::Vertex) == 0){
            if (!reduced.capacity()) reduced.reserve(limit);
            const auto start=reduced.size();
            const double error2=motion::simplify(src+d.first,d.count,.45/(2048*std::sqrt(scale2)),reduced);
            const auto n=reduced.size()-start;
            if(n*4<=d.count*3){
              d.pad[1]=uint32_t(lodStart/12+start);
              d.pad[2]=motion::encode(uint32_t(n),error2*scale2);
              if(d.pad[2])saved+=uint64_t(d.count-n)*d.instances;
            }else reduced.resize(start);
            if(variants.size()<4096)variants.emplace(key,std::make_pair(d.pad[1],d.pad[2]));
          }
        }
        env->DeleteLocalRef(b);
      }
      __android_log_print(ANDROID_LOG_INFO,"OccTiming","motionReuse=%zu",reused);
    }
    if(!reduced.empty())total=lodStart+reduced.size()*sizeof(motion::Vertex);
    reduceMotion = motion::initialReduction(saved);
    const auto simplified = Clock::now();
    const bool promote = streamId < 0 && !packedPreview && total >= (64ull << 20) &&
        properties.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU &&
        allocateDeviceGeometry(total);
    if (!promote) geometry = buffer(total, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
    const auto allocated = Clock::now();
    if(!promote && !reduced.empty()){
      std::memcpy(static_cast<char*>(geometry.mapped)+lodStart,reduced.data(),reduced.size()*12);
      __android_log_print(ANDROID_LOG_INFO,"OccTiming","motionBytes=%zu savedVertices=%llu",reduced.size()*12,(unsigned long long)saved);
      std::vector<motion::Vertex>().swap(reduced);
    }
    std::vector<const uint8_t*> sources(n);
    GeometryUpload upload;
    for (int i = 0; i < n; i++) {
      jobject b = env->GetObjectArrayElement(data, i);
      const bool compact = i == compactFillId || indexedFill(i);
      require(!compact || (lengths[i] % compact_fill::gpu == 0 && !packed[i]), "Invalid fill length");
      const auto bytes = compact ? (indexedFill(i) ? 1 : lengths[i]/compact_fill::gpu*compact_fill::disk) : sourceBytes(i);
      require(b && env->GetDirectBufferCapacity(b) >= jlong(bytes), "Invalid geometry buffer");
      if (i != streamId && lengths[i]) {
        const auto *src = env->GetDirectBufferAddress(b);
        require(src != nullptr, "Missing geometry data");
        sources[i]=static_cast<const uint8_t*>(src);
        if (indexedFill(i))
          require(bands[i].open(sources[i],env->GetDirectBufferCapacity(b),lengths[i]/36),"Invalid shared fill index");
        if (!promote) {
          auto *dest = static_cast<char *>(geometry.mapped) + offsets[i];
          if (compact) upload.addFills(dest, src, lengths[i], indexedFill(i) ? &bands[i] : nullptr);
          else if (paired[i]) upload.addLines(dest,chains,lineStart[i],lengths[i],packed[i]!=0);
          else upload.add(dest, src, lengths[i], packed[i] != 0);
        }
      }
      env->DeleteLocalRef(b);
    }
    const bool parallel = upload.start();
    const auto copied = Clock::now();
    require(matrixBytes > 0 && matrixBytes % 32 == 0, "Invalid matrix buffer");
    require(matrixBytes <= properties.limits.maxStorageBufferRange,
            "Matrix range exceeds GPU limit");
    metadata =
        buffer(draws.size() * sizeof(Meta), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    require(metadata.size <= properties.limits.maxStorageBufferRange,
            "Metadata range exceeds GPU limit");
    auto *meta = static_cast<Meta *>(metadata.mapped);
    paths.resize(draws.size());
    uint32_t lastLevel = 0;
    for (size_t i = 0; i < draws.size(); i++) {
      const auto &d = draws[i];
      require(d.buffer < lengths.size() && (packed[d.buffer] ? d.stride == 8 : (d.stride == 12 || d.stride == 16)) &&
                  d.level < 3 && d.level >= lastLevel,
              "Invalid draw source/level");
      if (int(d.buffer) == compactFillId)
        require(d.triangles == 1 && d.stride == 12 && d.first % 3 == 0, "Invalid compact draw");
      if (streamed(d)) require(d.level==2 && !d.triangles && d.count, "Invalid detail tile");
      lastLevel = d.level;
      require((uint64_t(d.first) + d.count) * d.stride <= lengths[d.buffer] &&
                  d.count % (d.triangles ? 3 : 2) == 0,
              "Invalid primitive range");
      require(d.instances > 0 && d.mode <= 2 && d.pad[0] > 0 &&
                  d.pad[0] >= (d.mode == 2 ? d.instances : 1) &&
                  (uint64_t(d.model) + d.pad[0]) * 32 <= uint64_t(matrixBytes),
              "Invalid transform range");
      if (count[d.level] == 0)
        first[d.level] = uint32_t(i);
      count[d.level]++;
      std::memcpy(meta[i].bounds, d.bounds, 16);
      meta[i].command = {
          d.count, d.instances,
          d.first + (multiDraw ? uint32_t(offsets[d.buffer] / d.stride) : 0),
          0};
      if (streamed(d)) {
        meta[i].command.firstVertex=0;
        meta[i].command.instanceCount=0;
      }
      if (d.stride == 16 && d.mode != 1) directPalette = false;
      require(d.mode != 1 || d.stride == 16, "Invalid palette vertex layout");
      meta[i].model[0] = d.model;
      // Low two bits select the model mode. Higher bits hold the number of
      // instances per model, including the original line. Single-draw devices
      // bake this into push constants before streamed vertices are resident.
      uint32_t copies = 1;
      if (streamed(d)) {
        if (!multiDraw) copies = 33;
      } else if (paired[d.buffer] && d.count) {
        copies=chainCopies(d);
      } else if (!d.triangles && d.count) {
        const size_t stride=packed[d.buffer]?12:d.stride;
        const auto *src=sources[d.buffer]+size_t(d.first)*stride;
        copies = lineCopies(src, stride, d.count, layerPalette);
      }

      require(d.instances <= UINT32_MAX / 33u, "Line instance count overflow");
      if(copies>1 && d.level==1 && !d.mode && !d.triangles)hasWeightedPreview=true;
      // Streamed line weights can change when the page arrives. Each
      // placement group has a common screen-marker flag.
      paths[i].singleLine = !d.triangles && !streamed(d) && copies == 1 &&
                            transforms[8 * d.model + 6] == 0.f;
      if (d.triangles == 1 && properties.limits.standardSampleLocations) {
        // Limit the sample-center guard to normal scene and glyph transforms.
        const auto *begin = transforms + 8 * d.model;
        const auto *end = begin + 8 * d.pad[0];
        paths[i].sampleTest = std::all_of(begin, end, [](float x) { return std::abs(x) <= 2.f; });
      }
      paths[i].copies = uint8_t(copies);
      meta[i].model[1] = d.mode | (copies << 2);
      meta[i].model[2]=d.pad[1];
      meta[i].model[3]=d.pad[2];
    }
    uploadModels(transforms, matrixBytes);
    // The task reads immutable vertex and model data and writes only
    // boundsBase and the two private box pools. Recording reads other
    // fields. The future joins on error before the JNI sources expire.
    std::future<void> indexWork;
    if (compactDraws()) {
      drawGroups = draw_visibility::groupBounds(draws);
      if (budget >= allocationBytes + (32ull << 20)) {
        const auto build = [this, &sources, transforms] {
          indexPreviewFills(sources, transforms);
          indexPreviewStrokes(sources, transforms);
        };
        if (parallel && std::thread::hardware_concurrency() >= 4) {
          try {
            indexWork = std::async(std::launch::async, build);
          } catch (const std::system_error &) {
            // No available worker. Fall back to synchronous preparation.
          } catch (const std::bad_alloc &) {
            // Future allocation failed. Each optional pool has its own cap.
          }
        }
        if (!indexWork.valid()) build();
      }
    }
    uint32_t imageN = env->GetArrayLength(pixels);
    require((draws.empty() && imageN > 0) ||
                *std::min_element(count.begin(), count.end()) > 0,
            "Missing detail level");
    require(imageN <= 100000, "Image command budget exceeded");
    const auto infoCount=env->GetArrayLength(imageInfo);
    // Four fields retain legacy background order. Seven additionally carry
    // one insertion boundary per resolved vector detail level.
    const uint32_t imageStride=infoCount==jint(imageN*4)?4:7;
    orderedImages=imageStride==7;
    require(infoCount == jint(imageN * imageStride),
            "Invalid embedded image metadata");
    std::vector<jint> ii(imageN * imageStride);
    env->GetIntArrayRegion(imageInfo, 0, ii.size(), ii.data());
    std::array<std::vector<std::size_t>,3> boundaries;
    for(uint32_t level=0;level<3;++level){
      boundaries[level].reserve(imageN);
      for(uint32_t i=0;i<imageN;++i){
        const auto boundary=imageStride==4?0:ii[i*imageStride+4+level];
        require(boundary>=0&&uint32_t(boundary)<=count[level],"Invalid image draw boundary");
        require(uint32_t(boundary) == count[level] ||
                    draws[first[level] + uint32_t(boundary)].triangles != 3,
                "Image boundary splits winding pair");
        boundaries[level].push_back(std::size_t(boundary));
      }
      drawOrder[level]=opencadcloud::vulkan::order_scene_draws(count[level],boundaries[level]);
    }
    uint64_t imageBytes = 0;
    for (uint32_t i = 0; i < imageN; i++) {
      imageBytes += uint64_t(ii[i * imageStride]) * ii[i * imageStride + 1] * 4;
      require(imageBytes <= 32ull * 1024 * 1024,
              "Images exceed prototype 32 MiB cap; original viewer required");
      require(uint32_t(ii[i * imageStride + 2]) < lengths.size() &&
                  uint64_t(ii[i * imageStride + 3]) * 16 <= lengths[ii[i * imageStride + 2]],
              "Invalid image geometry");
      auto p = env->GetObjectArrayElement(pixels, i);
      texture(env, p, ii[i * imageStride], ii[i * imageStride + 1], ii[i * imageStride + 2], ii[i * imageStride + 3]);
      env->DeleteLocalRef(p);
    }
    const auto beforePipelines = Clock::now();
    pipelinesCreate();
    const auto afterPipelines = Clock::now();
    VkSamplerCreateInfo si{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    si.magFilter = si.minFilter = orderedImages ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    si.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    si.addressModeU = si.addressModeV = si.addressModeW =
        VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    VKC(vkCreateSampler(device, &si, nullptr, &sampler));
    overlays.resize(images.size());
    uint32_t setCount = images.size() * (2 + textures.size());
    VkDescriptorPoolSize poolSizes[] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, setCount},
        {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, setCount * 4},
        {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, setCount}};
    VkDescriptorPoolCreateInfo dp{
        VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dp.maxSets = setCount;
    dp.poolSizeCount = 3;
    dp.pPoolSizes = poolSizes;
    VKC(vkCreateDescriptorPool(device, &dp, nullptr, &descriptors));
    for (size_t i = 0; i < images.size(); i++) {
      cameras.push_back(buffer(paletteOffset + layerPalette.size() * sizeof(jint),
          VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT |
          VK_BUFFER_USAGE_STORAGE_BUFFER_BIT));
      uploadedPalette.push_back(0);
      indirect.push_back(
          buffer(draws.size() * (compactDraws()?20:16), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                                        VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT));
      sets.push_back(descriptor(i, nullptr));
      imageSets.emplace_back();
      for (auto &t : textures)
        imageSets.back().push_back(descriptor(i, &t));
    }
    if (promote) uploadDeviceGeometry(sources, lodStart, reduced);
    commands.resize(images.size());
    for (size_t i = 0; i < images.size(); i++)
      for (int level = 0; level < 3; level++)
        record(i, level);
    const auto recorded = Clock::now();
    // Recording only binds the buffer. Join before the first draw can submit it.
    if (indexWork.valid()) indexWork.get();
    if (!promote) upload.finish();
    const auto ready = Clock::now();
    auto ms=[](auto a,auto b){return std::chrono::duration<double,std::milli>(b-a).count();};
    __android_log_print(ANDROID_LOG_INFO,"OccUpload",
        "lod=%.1f alloc=%.1f plan=%.1f setup=%.1f pipelines=%.1f record=%.1f join=%.1f total=%.1f parallel=%d",
        ms(begin,simplified),ms(simplified,allocated),ms(allocated,copied),
        ms(copied,beforePipelines),ms(beforePipelines,afterPipelines),
        ms(afterPipelines,recorded),ms(recorded,ready),ms(begin,ready),int(parallel));
    __android_log_print(
        ANDROID_LOG_INFO, "RetainedVulkan",
        "ready GPU=%s multi=%d bytes=%llu draws=%u/%u/%u buffers=%zu size=%ux%u",
        properties.deviceName, int(multiDraw), (unsigned long long)allocationBytes, count[0],
        count[1], count[2], offsets.size(), extent.width, extent.height);
  }
  VkDescriptorSet descriptor(size_t i, Texture *texture, const Buffer *overlay=nullptr) {
    VkDescriptorSetAllocateInfo ai{
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    ai.descriptorPool = descriptors;
    ai.descriptorSetCount = 1;
    ai.pSetLayouts = &descriptorLayout;
    VkDescriptorSet set{};
    VKC(vkAllocateDescriptorSets(device, &ai, &set));
    VkDescriptorBufferInfo infos[] = {
        {cameras[i].buffer, 0, cameraBytes},
        {matrices.buffer, 0, matrices.size},
        {metadata.buffer, 0, metadata.size},
        {indirect[i].buffer, 0, indirect[i].size}};
    if(overlay)infos[1]={overlay->buffer,0,overlay->size};
    std::array<VkWriteDescriptorSet, 6> writes{};
    for (uint32_t b = 0; b < 4; b++) {
      auto &w = writes[b];
      w.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
      w.dstSet = set;
      w.dstBinding = b;
      w.descriptorCount = 1;
      w.descriptorType = b == 0 ? VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
      w.pBufferInfo = &infos[b];
    }
    VkDescriptorBufferInfo paletteInfo{cameras[i].buffer, 0, cameras[i].size};
    writes[4] = writes[3];
    writes[4].dstBinding = 5;
    writes[4].pBufferInfo = &paletteInfo;
    VkDescriptorImageInfo image{};
    if (texture) {
      image = {sampler, texture->view,
               VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
      auto &w = writes[5];
      w.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
      w.dstSet = set;
      w.dstBinding = 4;
      w.descriptorCount = 1;
      w.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
      w.pImageInfo = &image;
    }
    vkUpdateDescriptorSets(device, texture ? 6 : 5, writes.data(), 0, nullptr);
    return set;
  }
  // Called exclusively on the render worker after the acquired image fence.
  // Never mutate a descriptor or a buffer still being consumed by another frame.
  void markup(JNIEnv *env, jbyteArray data, uint64_t version) {
    const uint32_t i=pendingImage;
    require(i<overlays.size(),"No acquired markup image");
    auto &o=overlays[i];
    if(o.version==version)return;
    stagedLevel = -1;
    if(!data){
      if(o.storage.mapped)std::memset(o.storage.mapped,0,16);
      o.version=version;
      return;
    }
    constexpr uint32_t limit=2*1024*1024;
    const uint32_t length=env->GetArrayLength(data);
    require(length>=16 && length<=limit,"Markup size");
    if(!o.storage.buffer){
      // Only drawings being annotated need an overlay. Reuse this slot on edits.
      o.storage=buffer(limit,VK_BUFFER_USAGE_STORAGE_BUFFER_BIT|VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT);
      o.set=descriptor(i,nullptr,&o.storage);
      for(int level=0;level<3;++level){
        vkFreeCommandBuffers(device,pool,1,&commands[i][level]);
        record(i,level);
      }
    }
    auto *words=static_cast<uint32_t*>(o.storage.mapped);
    env->GetByteArrayRegion(data,0,length,reinterpret_cast<jbyte*>(words));
    const uint32_t count=words[0];
    require(count<=(length-16)/48,"Invalid markup records");
    for(uint32_t j=0;j<count;++j){
      const auto *r=words+4+12*j;
      require(r[7]<=length && uint64_t(r[5])*r[6]<=length-r[7],"Invalid markup mask");
    }
    const VkDrawIndirectCommand cmd{6,count*33,0,0};
    std::memcpy(words,&cmd,sizeof(cmd));
    o.version=version;
  }
  void record(size_t image, int level) {
    auto c = command();
    commands[image][level] = c;
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VKC(vkBeginCommandBuffer(c, &bi));
    if (timings) {
      vkCmdResetQueryPool(c, timings, 2 * image, 2);
      vkCmdWriteTimestamp(c, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timings, 2 * image);
    }
    const bool compact=compactDraws();
    if (image==0) submissions[level]=0;
    if (compact && image==0) drawRuns[level].clear();
    if (!compact) {
      vkCmdBindPipeline(c, VK_PIPELINE_BIND_POINT_COMPUTE, compute);
      vkCmdBindDescriptorSets(c, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout,
                              0, 1, &sets[image], 0, nullptr);
      uint32_t range[] = {first[level], count[level]};
      vkCmdPushConstants(c, pipelineLayout, VK_SHADER_STAGE_ALL, 0, 8, range);
      vkCmdDispatch(c, (count[level] + 63) / 64, 1, 1);
      VkMemoryBarrier barrier{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
      barrier.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
      barrier.dstAccessMask = VK_ACCESS_INDIRECT_COMMAND_READ_BIT;
      vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                           VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, 0, 1, &barrier, 0,
                           nullptr, 0, nullptr);
    }
    std::array<VkClearValue, 2> clear{};
    std::copy(clearColor.begin(),clearColor.end(),clear[0].color.float32);
    VkRenderPassBeginInfo rp{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    rp.renderPass = renderPass;
    rp.framebuffer = framebuffers[image];
    rp.renderArea = {{0, 0}, extent};
    rp.clearValueCount = winding ? 2 : 1;
    rp.pClearValues = clear.data();
    vkCmdBeginRenderPass(c, &rp, VK_SUBPASS_CONTENTS_INLINE);
    VkViewport viewport{0, 0, float(extent.width), float(extent.height), 0, 1};
    VkRect2D scissor{{0, 0}, extent};
    vkCmdSetViewport(c, 0, 1, &viewport);
    vkCmdSetScissor(c, 0, 1, &scissor);
    for(const auto& step:drawOrder[level]) {
    if(const auto* raster=std::get_if<opencadcloud::vulkan::SceneImageDraw>(&step)) {
      const auto t=raster->image;
      vkCmdBindPipeline(c, VK_PIPELINE_BIND_POINT_GRAPHICS, imagePipeline);
      vkCmdBindDescriptorSets(c, VK_PIPELINE_BIND_POINT_GRAPHICS,
                              pipelineLayout, 0, 1, &imageSets[image][t], 0,
                              nullptr);
      auto offset = offsets[textures[t].buffer];
      vkCmdBindVertexBuffers(c, 0, 1, &geometry.buffer, &offset);
      vkCmdDraw(c, textures[t].count, 1, 0, 0);
      continue;
    }
    const auto& span=std::get<opencadcloud::vulkan::SceneVectorRange>(step);
    const auto begin=first[level]+uint32_t(span.first);
    const auto end=begin+uint32_t(span.count);
    vkCmdBindDescriptorSets(c, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout,
                            0, 1, &sets[image], 0, nullptr);
    int previous = -1;
    uint32_t previousBuffer = UINT32_MAX;
    if (multiDraw) {
      VkDeviceSize zero = 0;
      vkCmdBindVertexBuffers(c, 0, 1, &geometry.buffer, &zero);
    }
    for (uint32_t i = begin; i < end;) {
      const auto &d = draws[i];
      int kind = d.stride == 8 ? 6 : d.triangles >= 2 ? int(d.triangles + 2)
                   : (d.triangles ? 2 : 0) + (d.stride == 16 ? 1 : 0);
      const bool thin = paths[i].singleLine;
      if (thin) kind = kind == 6 ? 9 : 7 + kind;
      if (d.triangles == 2) {
        VkClearAttachment attachment{};
        attachment.aspectMask = VK_IMAGE_ASPECT_STENCIL_BIT;
        VkClearRect rect{{{0, 0}, extent}, 0, 1};
        vkCmdClearAttachments(c, 1, &attachment, 1, &rect);
      }
      if (kind != previous) {
        vkCmdBindPipeline(c, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelines[kind]);
        previous = kind;
      }
      if (!multiDraw && d.buffer != previousBuffer) {
        auto offset = offsets[d.buffer];
        vkCmdBindVertexBuffers(c, 0, 1, &geometry.buffer, &offset);
        previousBuffer = d.buffer;
      }
      uint32_t n = 1;
      if (multiDraw && d.triangles < 2)
        while (i + n < end &&
               n < properties.limits.maxDrawIndirectCount &&
               draws[i + n].stride == d.stride &&
               draws[i + n].triangles == d.triangles && paths[i + n].singleLine == thin)
          n++;
      uint32_t model[] = {multiDraw ? i : d.model, multiDraw ? 0 : static_cast<const Meta*>(metadata.mapped)[i].model[1]};
      vkCmdPushConstants(c, pipelineLayout, VK_SHADER_STAGE_ALL, 0, 8, model);
      if(compact){
        if(image==0)drawRuns[level].push_back({i,n});
        drawCount(c,indirect[image].buffer,i*16,indirect[image].buffer,
                  draws.size()*16+i*4,n,16);
      } else vkCmdDrawIndirect(c, indirect[image].buffer, i * 16, n, 16);
      if (image == 0)
        submissions[level]++;
      i += n;
    }
    }
    // The screen grid overlays vectors and images, below editing tools.
    vkCmdBindPipeline(c, VK_PIPELINE_BIND_POINT_GRAPHICS, gridPipeline);
    vkCmdBindDescriptorSets(c, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout,
                            0, 1, &sets[image], 0, nullptr);
    vkCmdDrawIndirect(c, cameras[image].buffer, cameraBytes, 1, 16);
    const auto &overlay=overlays[image];
    if(overlay.set){
      vkCmdBindPipeline(c,VK_PIPELINE_BIND_POINT_GRAPHICS,markupPipeline);
      vkCmdBindDescriptorSets(c,VK_PIPELINE_BIND_POINT_GRAPHICS,pipelineLayout,0,1,&overlay.set,0,nullptr);
      vkCmdDrawIndirect(c,overlay.storage.buffer,0,1,16);
    }
    vkCmdEndRenderPass(c);
    if (timings) vkCmdWriteTimestamp(c, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, timings, 2 * image + 1);
    VKC(vkEndCommandBuffer(c));
  }
  void style(uint32_t color, bool light, bool weights) {
    stagedLevel = -1;
    weightsEnabled=weights;
    std::array<float,4> next{float((color>>16)&255)/255,float((color>>8)&255)/255,float(color&255)/255,1};
    lightStyle=light?1.f:0.f;
    if(next==clearColor)return;
    VKC(vkDeviceWaitIdle(device));
    clearColor=next;
    submissions={};
    for(size_t image=0;image<commands.size();image++)for(int level=0;level<3;level++) {
      vkFreeCommandBuffers(device,pool,1,&commands[image][level]);
      record(image,level);
    }
  }
  uint32_t pendingImage = UINT32_MAX;
  // A dialog selection may render into the one acquired image without
  // presenting it. Only an identical committed view can consume that frame.
  int stagedLevel = -1;

  // The display driver may block even on a zero-timeout acquire. Only the
  // acquisition thread touches this state until it hands the image to draw().
  int acquire() {
    struct Trace {
      Trace() { ATrace_beginSection("VK acquire"); }
      ~Trace() { ATrace_endSection(); }
    } trace;
    if (pendingImage == UINT32_MAX) {
      VkResult ready = vkGetFenceStatus(device, fences[slot]);
      if (ready == VK_NOT_READY) return 0;
      VKC(ready);
      // Old images must not wait on a later submission using the same fence.
      for (auto &f : imageFences)
        if (f == fences[slot]) f = VK_NULL_HANDLE;
      uint32_t image = 0;
      const auto start = std::chrono::steady_clock::now();
      const auto got = vkAcquireNextImageKHR(device, swapchain, 0, acquired[slot],
                                              VK_NULL_HANDLE, &image);
      const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
          std::chrono::steady_clock::now() - start).count();
      if (ms >= 50)
        __android_log_print(ANDROID_LOG_WARN, "OccPresent", "driverAcquireMs=%lld", (long long)ms);
      if (got == VK_NOT_READY || got == VK_TIMEOUT) return 0;
      if (got == VK_ERROR_OUT_OF_DATE_KHR) return -1;
      if (got != VK_SUBOPTIMAL_KHR) VKC(got);
      pendingImage = image;
    }
    if (auto fence = imageFences[pendingImage]) {
      const auto status = vkGetFenceStatus(device, fence);
      if (status == VK_NOT_READY) return 0;
      VKC(status);
    }
    return 1;
  }

  // A surface can disappear after acquisition and before submission.
  // Consume the binary semaphore before recycling it on a new swapchain.
  void drainAcquired() {
    stagedLevel = -1;
    if (pendingImage == UINT32_MAX) return;
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
    VkSubmitInfo wait{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    wait.waitSemaphoreCount = 1;
    wait.pWaitSemaphores = &acquired[slot];
    wait.pWaitDstStageMask = &stage;
    VKC(vkQueueSubmit(queue, 1, &wait, VK_NULL_HANDLE));
    pendingImage = UINT32_MAX;
  }
  int draw(float sx, float sy, float px, float py, int level, float gx, float gy, float step, float radius, uint32_t ink, bool moving, int hiddenSlot, bool stageOnly, double rotation) {
    require(std::isfinite(sx) && std::isfinite(sy) && std::isfinite(px) &&
                std::isfinite(py) && sx > 0 && sy > 0 && level >= 0 &&
                level < 3 && std::isfinite(rotation),
            "Invalid camera");
    require(level == 0 || pendingLines.empty(), "Incomplete detail upload");
    require(pendingImage < images.size(), "Missing acquired image");
    const uint32_t i = pendingImage;
    for (auto &transfer : transfers)
      retireTransfer(transfer, false);
    // Only read a previously submitted pair after the image fence has signaled.
    if (timings && timedLevel[i] >= 0) {
      uint64_t ticks[2]{};
      if (vkGetQueryPoolResults(device, timings, 2 * i, 2, sizeof(ticks), ticks,
                                sizeof(uint64_t), VK_QUERY_RESULT_64_BIT) == VK_SUCCESS) {
        const uint64_t mask = UINT64_MAX >> (64 - timestampBits);
        const double ms = ((ticks[1] - ticks[0]) & mask) * double(properties.limits.timestampPeriod) / 1e6;
        motionDetail.sample(ms);
        gpuMs = gpuSamples ? gpuMs * .875 + ms * .125 : ms;
        if (++gpuSamples % 30 == 0)
          __android_log_print(ANDROID_LOG_INFO, "OccTiming", "level=%d gpuMs=%.3f avgMs=%.3f", timedLevel[i], ms, gpuMs);
      }
    }
    ATrace_beginSection("VK retained submit");
    auto start = std::chrono::steady_clock::now();
    const bool enabled=step>=1 && radius>0 && (ink>>24)!=0;
    auto columns=enabled ? uint32_t(std::ceil(std::max(0.f,extent.width-gx)/step)) : 0u;
    auto rows=enabled ? uint32_t(std::ceil(std::max(0.f,extent.height-gy)/step)) : 0u;
    // Hysteresis avoids switching on a single slow frame.
    reduceMotion = motion::updateReduction(reduceMotion, gpuSamples, gpuMs);
    const float motionPixels=moving && reduceMotion && level<2 ?
        .5f*std::max(std::abs(sx)*extent.width,std::abs(sy)*extent.height) : 0.f;
    const bool twisted = rotation != 0.;
    const float cosine = twisted ? float(std::cos(rotation)) : 1.f;
    const float sine = twisted ? float(std::sin(rotation)) : 0.f;
    const float guard = weightsEnabled ? detailGuard : 4.f;
    draw_visibility::View view{sx, sy, px, py, 1.f + guard / extent.width, 1.f + guard / extent.height};
    if (twisted) {
      // Bound the inverse-rotated screen rectangle in scaled world axes.
      // Use the shader's rounded matrix and enlarge for float cancellation at high zoom.
      const double c = cosine, s = sine, norm = c*c + s*s;
      const double ratio = double(sx) / sy;
      const double xGuard = view.xGuard + 16. * std::numeric_limits<float>::epsilon() *
          (1. + std::abs(px) + 2. * sx);
      const double yGuard = view.yGuard + 16. * std::numeric_limits<float>::epsilon() *
          (1. + std::abs(py) + 2. * sy);
      view.px = float((c * px + s * ratio * py) / norm);
      view.py = float((c * py - s / ratio * px) / norm);
      view.xGuard = float((std::abs(c) * xGuard + std::abs(s) * ratio * yGuard) / norm);
      view.yGuard = float((std::abs(c) * yGuard + std::abs(s) / ratio * xGuard) / norm);
    }
    float values[] = {
        sx, sy, px, py, lightStyle, 4.f / extent.width, 4.f / extent.height, float(columns),
        gx, gy, step, radius, ((ink>>16)&255)/255.f, ((ink>>8)&255)/255.f, (ink&255)/255.f, (ink>>24)/255.f,
        motionPixels, weightsEnabled ? 1.f : 0.f, float(hiddenSlot), float(layerPalette.size()),
        cosine, sine, twisted ? 1.f : 0.f, 0.f, view.px, view.py, view.xGuard, view.yGuard};
    static_assert(sizeof(values) == cameraBytes);
    VkDrawIndirectCommand grid{6, columns*rows, 0, 0};
    const bool reuse = stagedLevel == level && !moving && !stageOnly &&
        uploadedPalette[i] == paletteRevision && capturePath.empty() &&
        std::memcmp(cameras[i].mapped, values, sizeof(values)) == 0;
    stagedLevel = -1;
    if (reuse) {
      // Restore the signaled completion semaphore to the presentation slot.
      std::swap(acquired[slot], finished[i]);
      pendingImage = UINT32_MAX;
      return presentFrame(i, start, false);
    }
    std::memcpy(cameras[i].mapped, values, sizeof(values));
    std::memcpy(static_cast<char *>(cameras[i].mapped) + cameraBytes, &grid, sizeof(grid));
    if (!layerPalette.empty() && uploadedPalette[i] != paletteRevision) {
      std::memcpy(static_cast<char *>(cameras[i].mapped) + paletteOffset, layerPalette.data(),
                  layerPalette.size() * sizeof(jint));
      uploadedPalette[i] = paletteRevision;
    }
    // For GPU culling the exact visible subset is unknown without a stall.
    // Conservatively refine whenever it could select a simplified block.
    bool reducedFrame=motionPixels>0 && !compactDraws();
    if(compactDraws()){
      // Compact each recorded run independently so no pipeline, stencil or
      // raster insertion boundary can be crossed. The acquired image is idle.
      auto *dst=static_cast<VkDrawIndirectCommand*>(indirect[i].mapped);
      auto *counts=reinterpret_cast<uint32_t*>(dst+draws.size());
      auto *meta=static_cast<const Meta*>(metadata.mapped);
      const auto bits = properties.limits.subPixelPrecisionBits;
      const draw_visibility::SampleAxis xSamples(sx, px, extent.width, bits);
      const draw_visibility::SampleAxis ySamples(sy, py, extent.height, bits);
      const fill_visibility::Coverage coverage{view, xSamples, ySamples};
      // Pixel-center tests assume screen-aligned world axes.
      const bool trimRanges = !twisted && xSamples.guard < .5 && ySamples.guard < .5;
      // acquire() has retired this image's fence. A resized swapchain may
      // contain more images than the original allocation, so check the slot.
      const bool translating = sx == previousScaleX && sy == previousScaleY;
      // At overview scale a large share of the repeated strokes is subpixel.
      // At higher magnifications avoid rescanning placements during zoom.
      const bool compactStrokes = moving && level == 1 && i < modelSlices &&
                                  (translating || sx <= 1.f);
      previousScaleX = sx;
      previousScaleY = sy;
      const uint32_t sliceBase = uint32_t(previewModels.size()) + i * modelsPerImage;
      uint32_t compacted = 0;
      uint32_t visible=0;
      for(const auto run:drawRuns[level]){
        uint32_t used=0, previousModel=UINT32_MAX;
        VkDrawIndirectCommand last{};
        draw_visibility::visit(draws, drawGroups, run.base, run.base + run.size, view, [&](uint32_t k) {
          const auto &d=draws[k];
          // Preview records are immutable. Reconstruct their ranges from
          // the CPU draw list without reading back mapped GPU metadata.
          // Detail tiles can move or be evicted and need the live record.
          VkDrawIndirectCommand cmd;
          if (level == 1 && (translating || d.triangles)) {
            cmd = {d.count, d.instances, d.first + uint32_t(offsets[d.buffer] / d.stride), 0};
          } else {
            cmd = meta[k].command;
          }
          if (!cmd.instanceCount || !cmd.vertexCount) return;
          if (!twisted && paths[k].sampleTest && (xSamples.misses(d.bounds[0], d.bounds[2]) ||
                                      ySamples.misses(d.bounds[1], d.bounds[3]))) return;
          if (weightsEnabled)
            cmd.instanceCount *= level == 1 ? paths[k].copies : (meta[k].model[1] >> 2);
          if(motion::eligible(d.pad[2],motionPixels)){
            reducedFrame=true;
            cmd.firstVertex=d.pad[1];
            cmd.vertexCount=d.pad[2]&motion::mask;
          }
          const bool direct = directTransform(d.stride) &&
                              (d.triangles == 1 || paths[k].singleLine);
          cmd.firstInstance = direct ? d.model : k + 1;
          auto emit = [&](VkDrawIndirectCommand piece) {
            // Join only adjacent plain ranges within this painter-ordered run.
            const bool plain = d.mode == 0 && piece.instanceCount == 1;
            if (used && plain && d.model == previousModel &&
                last.firstVertex + last.vertexCount == piece.firstVertex) {
              last.vertexCount += piece.vertexCount;
              dst[run.base + used - 1].vertexCount = last.vertexCount;
              return;
            }
            previousModel = plain ? d.model : UINT32_MAX;
            dst[run.base + used++] = last = piece;
          };
          if (!trimRanges || paths[k].boundsBase == fill_visibility::noIndex) {
            emit(cmd);
          } else if (paths[k].singleLine) {
            const auto *boxes = strokeBounds.data() + paths[k].boundsBase;
            if (!stroke_visibility::trim(cmd, boxes, view, xSamples, ySamples)) return;
            if (compactStrokes)
              stroke_compaction::compact(cmd, boxes, d.model, view, xSamples, ySamples,
                                         previewModels, matrices.mapped, sliceBase,
                                         modelsPerImage, compacted);
            // A repeated mesh may span adjacent placement pages. Join only
            // contiguous transform spans of that exact mesh in this run.
            if (used && last.firstVertex == cmd.firstVertex && last.vertexCount == cmd.vertexCount &&
                last.firstInstance + last.instanceCount == cmd.firstInstance) {
              last.instanceCount += cmd.instanceCount;
              dst[run.base + used - 1].instanceCount = last.instanceCount;
              previousModel = UINT32_MAX;
            } else {
              emit(cmd);
            }
          } else {
            // All records after k keep a reserved slot, even when fully visible.
            const uint32_t slots = k - run.base + 1 - used;
            fillIndex.emit(paths[k].boundsBase, cmd, coverage, slots, emit);
          }
        });
        counts[run.base]=used;
        visible+=used;
      }
      if(!runLogged[level]){
        __android_log_print(ANDROID_LOG_INFO,"OccTiming","visible=%u total=%u",visible,count[level]);
        runLogged[level]=true;
      }
    }
    VKC(vkResetFences(device, 1, &fences[slot]));
    imageFences[i] = fences[slot];
    VkPipelineStageFlags waitStage =
        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.waitSemaphoreCount = 1;
    submit.pWaitSemaphores = &acquired[slot];
    submit.pWaitDstStageMask = &waitStage;
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &commands[i][level];
    submit.signalSemaphoreCount = 1;
    submit.pSignalSemaphores = &finished[i];
    VKC(vkQueueSubmit(queue, 1, &submit, fences[slot]));
    timedLevel[i] = level;
    detailFence[slot]=level==2;
    if (stageOnly) {
      // acquire() checks imageFences[i] before any subsequent write. The
      // completion semaphore replaces the consumed acquire semaphore, so
      // redraw, cancellation and teardown all use the usual wait path.
      std::swap(acquired[slot], finished[i]);
      stagedLevel = level;
      ATrace_endSection();
      return 3;
    }
    pendingImage = UINT32_MAX;
    if (!capturePath.empty()) {
      lastImage = i;
      hasFrame = true;
      capture(capturePath.c_str());
      capturePath.clear();
    }
    return presentFrame(i, start, reducedFrame);
  }
  int presentFrame(uint32_t i, std::chrono::steady_clock::time_point start, bool reducedFrame) {
    VkPresentInfoKHR present{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    present.waitSemaphoreCount = 1;
    present.pWaitSemaphores = &finished[i];
    present.swapchainCount = 1;
    present.pSwapchains = &swapchain;
    present.pImageIndices = &i;
    VkResult result = vkQueuePresentKHR(queue, &present);
    if (result == VK_ERROR_OUT_OF_DATE_KHR) {
      ATrace_endSection();
      require(resize(), "Surface format changed; rebuild renderer");
      return false;
    }
    if (result != VK_SUBOPTIMAL_KHR)
      VKC(result);
    lastCpuMs = std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - start)
                    .count();
    lastImage = i;
    hasFrame = true;
    slot = (slot + 1) % 2;
    frames++;
    ATrace_endSection();
    return reducedFrame ? 2 : 1;
  }
  void capture(const char *path) {
    require(captureSupported && hasFrame, "No capturable presented image");
    VKC(vkDeviceWaitIdle(device));
    if (!readback.buffer)
      readback = buffer(uint64_t(extent.width) * extent.height * 4,
                        VK_BUFFER_USAGE_TRANSFER_DST_BIT);
    Buffer out = readback;
    auto c = command();
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    VKC(vkBeginCommandBuffer(c, &bi));
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.image = images[lastImage];
    b.oldLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    b.newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    b.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    b.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                         VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0,
                         nullptr, 1, &b);
    VkBufferImageCopy copy{};
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageExtent = {extent.width, extent.height, 1};
    vkCmdCopyImageToBuffer(c, images[lastImage],
                           VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, out.buffer, 1,
                           &copy);
    b.oldLayout = b.newLayout;
    b.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    b.srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    b.dstAccessMask = 0;
    vkCmdPipelineBarrier(c, VK_PIPELINE_STAGE_TRANSFER_BIT,
                         VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, nullptr, 0,
                         nullptr, 1, &b);
    oneTime(c);
    std::ofstream file(path, std::ios::binary);
    require(bool(file), "Capture destination unavailable");
    std::vector<uint8_t> row(extent.width * 4);
    for (int y = int(extent.height) - 1; y >= 0; y--) {
      std::memcpy(row.data(),
                  static_cast<uint8_t *>(out.mapped) + uint64_t(y) * row.size(),
                  row.size());
      if (format == VK_FORMAT_B8G8R8A8_UNORM)
        for (size_t x = 0; x < row.size(); x += 4)
          std::swap(row[x], row[x + 2]);
      file.write(reinterpret_cast<char *>(row.data()), row.size());
    }
  }
};
void error(JNIEnv *e, const std::exception &x) {
  __android_log_print(ANDROID_LOG_ERROR, "RetainedVulkan", "%s", x.what());
  e->ThrowNew(e->FindClass("java/lang/IllegalStateException"), x.what());
}
} // namespace
extern "C" JNIEXPORT jlong JNICALL
Java_com_opencadcloud_bench_VulkanNative_prepareDevice(JNIEnv *e, jobject) {
  try {
    auto renderer = std::make_unique<Renderer>();
    renderer->initDevice(e, nullptr);
    return reinterpret_cast<jlong>(renderer.release());
  } catch (const std::exception &) {
    // Optional. Let the normal surface-aware path select a compatible queue.
    return 0;
  }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_opencadcloud_bench_VulkanNative_begin(
    JNIEnv *e, jobject, jlong device, jobject surface, jobject records, jlong budget) {
  std::unique_ptr<Renderer> r(reinterpret_cast<Renderer *>(device));
  try {
    if (r) {
      r->attachWindow(e, surface);
      if (!r->supportsWindow()) r.reset();
    }
    if (!r) {
      r = std::make_unique<Renderer>();
      r->initDevice(e, surface);
    }
    r->readDraws(e, records);
    r->initFrames(budget);
    return reinterpret_cast<jlong>(r.release());
  } catch (const std::exception &x) {
    error(e, x);
    return 0;
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_upload(
    JNIEnv *e, jobject, jlong handle, jobjectArray buffers, jintArray sizes,
    jobject models, jobjectArray pixels, jintArray images, jint streamId, jint mainLines, jbyteArray cache, jint compactFillId) {
  auto *r = reinterpret_cast<Renderer *>(handle);
  try {
    r->openCache(e, cache);
    r->streamId = streamId;
    r->mainLines = mainLines;
    r->sharedEdges = compactFillId < -1;
    r->compactFillId = r->sharedEdges ? -2 - compactFillId : compactFillId;
    r->load(e, buffers, sizes, models, pixels, images);
    return !r->pendingLines.empty();
  } catch (const std::exception &x) {
    error(e, x);
    return JNI_FALSE;
  }
}
extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_completeLines(JNIEnv *e, jobject, jlong h, jobject lines) {
  try {
    reinterpret_cast<Renderer *>(h)->completeLines(e, lines);
  } catch (const std::exception &x) {
    error(e, x);
  }
}
extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_layers(JNIEnv *e, jobject, jlong h, jintArray palette) {
  try {
    auto &renderer = *reinterpret_cast<Renderer *>(h);
    const size_t count = e->GetArrayLength(palette);
    if (!renderer.cameras.empty() && count != renderer.layerPalette.size())
      throw std::runtime_error("Layer palette changed size after scene upload");
    renderer.layerPalette.resize(count);
    if (count) e->GetIntArrayRegion(palette, 0, count, renderer.layerPalette.data());
    ++renderer.paletteRevision;
  } catch (const std::exception &x) {
    error(e, x);
  }
}
extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_VulkanNative_draw(JNIEnv *e, jobject, jlong h,
                                            jfloat sx, jfloat sy, jfloat px,
                                            jfloat py, jint level, jfloat gx, jfloat gy, jfloat step, jfloat radius, jint ink, jboolean moving, jint hiddenSlot, jboolean stageOnly, jdouble rotation) {
  try {
    return reinterpret_cast<Renderer *>(h)->draw(sx, sy, px, py, level, gx, gy, step, radius, ink, moving, hiddenSlot, stageOnly, rotation);
  } catch (const std::exception &x) {
    error(e, x);
    return false;
  }
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_resize(JNIEnv *e, jobject, jlong h, jobject surface) {
  try { return reinterpret_cast<Renderer *>(h)->resize(e, surface); }
  catch (const std::exception &x) { error(e, x); return false; }
}
extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_destroy(JNIEnv *, jobject, jlong h) {
  delete reinterpret_cast<Renderer *>(h);
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_opencadcloud_bench_VulkanNative_detachTab(JNIEnv *, jobject, jlong h, jlong limit) {
  auto *r = reinterpret_cast<Renderer *>(h);
  try {
    if (limit <= 0 || r->allocationBytes > uint64_t(limit) || !r->detachTab()) return 0;
    return jlong(r->allocationBytes);
  } catch (const std::exception &) { return 0; }
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_attachTab(JNIEnv *env, jobject, jlong h, jobject surface, jlong limit) {
  try { return limit > 0 && reinterpret_cast<Renderer *>(h)->attachTab(env, surface, uint64_t(limit)); }
  catch (const std::exception &) { return false; }
}
extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_capture(JNIEnv *e, jobject, jlong h,
                                               jstring path) {
  const char *p = e->GetStringUTFChars(path, nullptr);
  reinterpret_cast<Renderer *>(h)->capturePath = p;
  e->ReleaseStringUTFChars(path, p);
}
extern "C" JNIEXPORT jstring JNICALL
Java_com_opencadcloud_bench_VulkanNative_stats(JNIEnv *e, jobject, jlong h) {
  auto *r = reinterpret_cast<Renderer *>(h);
  std::string s = "device=" + std::string(r->properties.deviceName) +
                  ";gpuBytes=" + std::to_string(r->allocationBytes) +
                  ";frames=" + std::to_string(r->frames) +
                  ";multiDraw=" + std::to_string(r->multiDraw) +
                  ";bresenham=" + std::to_string(r->bresenham) +
                  ";packets=" + std::to_string(r->draws.size()) +
                  ";commands=" + std::to_string(r->submissions[0]) + "," +
                  std::to_string(r->submissions[1]) + "," +
                  std::to_string(r->submissions[2]) +
                  ";recordings=" + std::to_string(r->commands.size() * 3) +
                  ";submitMs=" + std::to_string(r->lastCpuMs) +
                  ";width=" + std::to_string(r->extent.width) +
                  ";height=" + std::to_string(r->extent.height);
  return e->NewStringUTF(s.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_markup(JNIEnv *e,jobject,jlong h,jbyteArray data,jlong version) {
  try { reinterpret_cast<Renderer*>(h)->markup(e,data,version); }
  catch(const std::exception& x){error(e,x);}
}

extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_style(JNIEnv *e,jobject,jlong h,jint color,jboolean light,jboolean weights) {
  try { reinterpret_cast<Renderer*>(h)->style(uint32_t(color),light,weights); }
  catch(const std::exception& x){error(e,x);}
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_opencadcloud_bench_VulkanNative_pipelineCache(JNIEnv *e, jobject, jlong h) {
  auto &r = *reinterpret_cast<Renderer *>(h);
  size_t n = 0;
  if (!r.pipelineCache || vkGetPipelineCacheData(r.device,r.pipelineCache,&n,nullptr) != VK_SUCCESS ||
      n < 32 || n > 4*1024*1024) return nullptr;
  try {
    std::vector<jbyte> bytes(n);
    if (vkGetPipelineCacheData(r.device,r.pipelineCache,&n,bytes.data()) != VK_SUCCESS) return nullptr;
    auto out = e->NewByteArray(n);
    if (out) e->SetByteArrayRegion(out,0,n,bytes.data());
    return out;
  } catch (const std::bad_alloc &) { return nullptr; }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_VulkanNative_stream(JNIEnv *e,jobject,jlong h,jobject src,
    jfloat sx,jfloat sy,jfloat x,jfloat y,jboolean trim,jboolean residentOnly) {
  try { return reinterpret_cast<Renderer *>(h)->stream(e,src,sx,sy,x,y,trim,residentOnly); }
  catch (const std::exception &ex) { error(e,ex); return -1; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_hasWeightedPreview(JNIEnv *, jobject, jlong h) {
  return h && reinterpret_cast<Renderer *>(h)->hasWeightedPreview;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_motionDetail(JNIEnv *, jobject, jlong h, jfloat period) {
  auto *renderer = reinterpret_cast<Renderer *>(h);
  return renderer->timings && renderer->motionDetail.allow(period);
}

// The acquisition worker owns the current slot until its task completes.
// A resize, detach or destroy joins that task before recycling the fences.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_waitForSlot(JNIEnv *, jobject, jlong h) {
  auto &r = *reinterpret_cast<Renderer *>(h);
  if (!r.modelSlices || r.pendingImage != UINT32_MAX) return false;
  const auto fence = r.fences[r.slot];
  if (vkGetFenceStatus(r.device, fence) != VK_NOT_READY) return false;
  // Spend the existing 60 Hz retry interval waiting for a completion signal.
  // On timeout yield to the renderer. acquire() handles any device error.
  const auto result = vkWaitForFences(r.device, 1, &fence, VK_TRUE, 2000000);
  return result == VK_SUCCESS || result == VK_TIMEOUT;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_VulkanNative_acquire(JNIEnv *e, jobject, jlong h) {
  try { return reinterpret_cast<Renderer *>(h)->acquire(); }
  catch (const std::exception &ex) { error(e, ex); return -1; }
}

#include "pick_tile.h"
extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_VulkanNative_pickTile(JNIEnv* env,jobject,jobject buffer,
    jint first,jint count,jfloatArray matrix,jdoubleArray output,jboolean compact){
  if(!buffer || !matrix || !output || first<0 || count<=0 || count>4096 || count%2 ||
     (compact && (first%2 || count%2)) || (!compact && env->GetDirectBufferCapacity(buffer)<(int64_t(first)+count)*12) ||
     env->GetArrayLength(matrix)<8 || env->GetArrayLength(output)<((count+63)/64)*5)return -1;
  auto* data=static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if(!data)return -1;
  alignas(16) uint8_t scratch[4096*12];
  if(compact) {
    compact_line::Reader lines;
    if(!lines.open(data,env->GetDirectBufferCapacity(buffer),first/2,count/2))return -1;
    lines.decode(scratch,first/2,count/2);
    data=scratch;
  } else data+=size_t(first)*12;
  float m[8];
  env->GetFloatArrayRegion(matrix,0,8,m);
  if(env->ExceptionCheck())return -1;
  double rows[pick_tile::maxChunks*pick_tile::fields];
  int used=pick_tile::build(data,count,m,rows);
  if(used>0)env->SetDoubleArrayRegion(output,0,used*pick_tile::fields,rows);
  return used;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_VulkanNative_pickChunk(JNIEnv* env,jobject,jobject buffer,
    jint first,jint count,jfloatArray matrix,jdouble x,jdouble y,jdouble max2,
    jboolean modelOnly,jdoubleArray output,jobject visibility,jboolean compact){
  if(!buffer || !matrix || !output || first<0 || count<=0 || count>64 || count%2 ||
     (compact && (first%2 || count%2)) || (!compact && env->GetDirectBufferCapacity(buffer)<(int64_t(first)+count)*12) ||
     env->GetArrayLength(matrix)<8 || env->GetArrayLength(output)<count*3)return -1;
  auto* data=static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if(!data)return -1;
  alignas(16) uint8_t scratch[64*12];
  if(compact) {
    compact_line::Reader lines;
    if(!lines.open(data,env->GetDirectBufferCapacity(buffer),first/2,count/2))return -1;
    lines.decode(scratch,first/2,count/2);
    data=scratch;
  } else data+=size_t(first)*12;
  float m[8];
  env->GetFloatArrayRegion(matrix,0,8,m);
  if(env->ExceptionCheck())return -1;
  const auto slots=visibility?env->GetDirectBufferCapacity(visibility):0;
  const auto* mask=visibility?static_cast<const uint8_t*>(env->GetDirectBufferAddress(visibility)):nullptr;
  if(visibility && (!mask || slots<=0 || slots>0x1000000))return -1;
  double rows[pick_tile::chunk*3];
  int used=pick_tile::scan(data,count,m,x,y,max2,modelOnly,rows,{mask,uint32_t(slots)});
  if(used>0)env->SetDoubleArrayRegion(output,0,used*6,rows);
  return used;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_VulkanNative_pickBatch(JNIEnv* env,jobject,jobject buffer,
    jint first,jint count,jfloatArray matrix,jdoubleArray rows,jdouble x,jdouble y,
    jdouble radius,jdouble guard,jboolean modelOnly,jdoubleArray state,jint size,jobject visibility,jboolean compact){
  using namespace pick_tile;
  if(!buffer || !matrix || !rows || !state || first<0 || count<=0 || count>4096 ||
     (compact && (first%2 || count%2)) || (!compact && env->GetDirectBufferCapacity(buffer)<(int64_t(first)+count)*12) ||
     env->GetArrayLength(matrix)<8 || size<0 || size>limit ||
     env->GetArrayLength(state)<limit*width)return -1;
  int length=env->GetArrayLength(rows);
  if(length>maxChunks*fields || length%fields)return -1;
  const auto slots=visibility?env->GetDirectBufferCapacity(visibility):0;
  const auto* mask=visibility?static_cast<const uint8_t*>(env->GetDirectBufferAddress(visibility)):nullptr;
  if(visibility && (!mask || slots<=0 || slots>0x1000000))return -1;
  auto* data=static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if(!data)return -1;
  alignas(16) uint8_t scratch[4096*12];
  if(compact) {
    compact_line::Reader lines;
    if(!lines.open(data,env->GetDirectBufferCapacity(buffer),first/2,count/2))return -1;
    lines.decode(scratch,first/2,count/2);
    data=scratch;
  } else data+=size_t(first)*12;
  float m[8];
  double boxes[maxChunks*fields];
  Hit heap[limit+1];
  env->GetFloatArrayRegion(matrix,0,8,m);
  if(env->ExceptionCheck())return -1;
  if(length)env->GetDoubleArrayRegion(rows,0,length,boxes);
  if(env->ExceptionCheck())return -1;
  double values[limit*width];
  if(size)env->GetDoubleArrayRegion(state,0,size*width,values);
  if(env->ExceptionCheck())return -1;
  std::memcpy(heap,values,size*sizeof(Hit));
  int used=collect(data,count,m,boxes,length/fields,x,y,radius,guard,modelOnly,heap,size,
                   {mask,uint32_t(slots)});
  if(used>0){
   std::memcpy(values,heap,used*sizeof(Hit));
   env->SetDoubleArrayRegion(state,0,used*width,values);
  }
  return used;
}
