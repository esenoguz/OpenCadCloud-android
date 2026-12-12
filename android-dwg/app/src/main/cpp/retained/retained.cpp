#include <algorithm>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/trace.h>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>
#include <fstream>
#include <jni.h>
#include <stdexcept>
#include <string>
#include <vector>
#include <vulkan/vulkan.h>
#include "opencadcloud/scene_draw_order.hpp"
#include "opencadcloud/rgba_upload.hpp"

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
const uint32_t indirectSpv[] = {
#include "indirect.vert.inc"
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
  uint32_t family{};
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
  VkDescriptorSetLayout descriptorLayout{};
  VkPipelineLayout pipelineLayout{};
  VkDescriptorPool descriptors{};
  VkPipeline compute{}, imagePipeline{};
  std::array<VkPipeline, 6> pipelines{};
  VkSampler sampler{};
  std::vector<Buffer> ownedBuffers;
  Buffer geometry{}, matrices{}, metadata{};
  std::vector<Buffer> cameras, indirect;
  std::vector<VkDescriptorSet> sets;
  std::vector<std::vector<VkDescriptorSet>> imageSets;
  std::vector<std::array<VkCommandBuffer, 3>> commands;
  std::vector<Texture> textures;
  std::vector<VkDeviceSize> offsets;
  std::vector<uint32_t> lengths;
  std::vector<Draw> draws;
  std::array<std::vector<opencadcloud::independent::SceneDrawStep>,3> drawOrder;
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
  bool orderedImages{};
  std::array<uint32_t, 3> submissions{};
  std::string capturePath;
  Buffer readback{};
  std::array<float,4> clearColor{16.f/255,23.f/255,32.f/255,1};
  float lightStyle{};

  ~Renderer() {
    if (device)
      vkDeviceWaitIdle(device);
    if (device) {
      if (pool)
        vkDestroyCommandPool(device, pool, nullptr);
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
  void init(JNIEnv *env, jobject surf, uint64_t maxBytes) {
    budget = maxBytes;
    window = ANativeWindow_fromSurface(env, surf);
    require(window, "Invalid Android surface");
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "OpenCadCloud retained lab";
    app.apiVersion = VK_API_VERSION_1_1;
    const char *extensions[] = {"VK_KHR_surface", "VK_KHR_android_surface"};
    VkInstanceCreateInfo ic{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ic.pApplicationInfo = &app;
    ic.enabledExtensionCount = 2;
    ic.ppEnabledExtensionNames = extensions;
    VKC(vkCreateInstance(&ic, nullptr, &instance));
    VkAndroidSurfaceCreateInfoKHR sc{
        VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR};
    sc.window = window;
    VKC(vkCreateAndroidSurfaceKHR(instance, &sc, nullptr, &surface));
    uint32_t n = 0;
    VKC(vkEnumeratePhysicalDevices(instance, &n, nullptr));
    std::vector<VkPhysicalDevice> devices(n);
    VKC(vkEnumeratePhysicalDevices(instance, &n, devices.data()));
    for (auto candidate : devices) {
      uint32_t qn = 0;
      vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qn, nullptr);
      std::vector<VkQueueFamilyProperties> props(qn);
      vkGetPhysicalDeviceQueueFamilyProperties(candidate, &qn, props.data());
      for (uint32_t q = 0; q < qn; q++) {
        VkBool32 present = 0;
        VKC(vkGetPhysicalDeviceSurfaceSupportKHR(candidate, q, surface,
                                                 &present));
        if (present && (props[q].queueFlags &
                        (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) ==
                           (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) {
          physical = candidate;
          family = q;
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
    bresenham = lineExtension && lineFeatures.bresenhamLines;
    features.features = {};
    features.features.multiDrawIndirect = multiDraw;
    drawFeatures.shaderDrawParameters = multiDraw;
    drawFeatures.pNext = bresenham ? &lineFeatures : nullptr;
    lineFeatures.rectangularLines = VK_FALSE;
    lineFeatures.smoothLines = VK_FALSE;
    lineFeatures.stippledRectangularLines =
        lineFeatures.stippledBresenhamLines = lineFeatures.stippledSmoothLines =
            VK_FALSE;
    std::vector<const char *> deviceExtensions = {"VK_KHR_swapchain"};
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
    vkGetDeviceQueue(device, family, 0, &queue);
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
    uint32_t imageCount = std::max(3u, caps.minImageCount);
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
            "Surface requires pre-rotation; use the GL adapter");
    ci.preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    ci.compositeAlpha =
        (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
            ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
            : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    ci.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    ci.clipped = VK_TRUE;
    VKC(vkCreateSwapchainKHR(device, &ci, nullptr, &swapchain));
    VKC(vkGetSwapchainImagesKHR(device, swapchain, &imageCount, nullptr));
    images.resize(imageCount);
    VKC(vkGetSwapchainImagesKHR(device, swapchain, &imageCount, images.data()));
    for (auto im : images)
      views.push_back(imageView(im, format));
  }
  bool resize() {
    if (readback.buffer) return false; // Captures own an extent-sized staging buffer.
    hasFrame = false;
    VKC(vkDeviceWaitIdle(device));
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
  VkShaderModule shader(const uint32_t *code, size_t bytes) {
    VkShaderModuleCreateInfo info{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    info.codeSize = bytes;
    info.pCode = code;
    VkShaderModule m{};
    VKC(vkCreateShaderModule(device, &info, nullptr, &m));
    return m;
  }
  void pipelinesCreate() {
    std::array<VkDescriptorSetLayoutBinding, 5> bindings{};
    for (uint32_t i = 0; i < 5; i++) {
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
    li.bindingCount = 5;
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
    VkResult result = vkCreateComputePipelines(device, VK_NULL_HANDLE, 1, &cp,
                                               nullptr, &compute);
    vkDestroyShaderModule(device, cs, nullptr);
    VKC(result);
    VkShaderModule ivs = shader(imageVertexSpv, sizeof(imageVertexSpv)),
                   ifs = shader(imageFragmentSpv, sizeof(imageFragmentSpv));
    for (int kind = 0; kind < (winding ? 7 : 5); kind++) {
      bool image = kind == 4;
      uint32_t stride = ((kind < 4 && kind % 2 == 1) || image) ? 16 : 12;
      VkVertexInputBindingDescription bind{0, stride,
                                           VK_VERTEX_INPUT_RATE_VERTEX};
      std::array<VkVertexInputAttributeDescription, 3> attributes{
          {{0, 0, VK_FORMAT_R32G32_SFLOAT, 0},
           {1, 0, image ? VK_FORMAT_R32G32_SFLOAT : VK_FORMAT_R8G8B8A8_UNORM,
            8},
           {2, 0, VK_FORMAT_R32_SFLOAT, stride == 16 ? 12u : 0u}}};
      VkPipelineVertexInputStateCreateInfo vi{
          VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
      vi.vertexBindingDescriptionCount = 1;
      vi.pVertexBindingDescriptions = &bind;
      vi.vertexAttributeDescriptionCount = image ? 2 : 3;
      vi.pVertexAttributeDescriptions = attributes.data();
      VkPipelineInputAssemblyStateCreateInfo assembly{
          VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
      assembly.topology = (kind >= 2) ? VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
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
      if (bresenham && kind < 2)
        raster.pNext = &lineState;
      VkPipelineMultisampleStateCreateInfo ms{
          VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
      ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
      VkPipelineColorBlendAttachmentState ba{};
      ba.colorWriteMask = kind == 5 ? 0 : 15;
      if(image && orderedImages) {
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
            VK_SHADER_STAGE_VERTEX_BIT, image ? ivs : vs, "main", nullptr},
           {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, nullptr, 0,
            VK_SHADER_STAGE_FRAGMENT_BIT, image ? ifs : fs, "main", nullptr}}};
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
      ds.stencilTestEnable = kind >= 5;
      ds.front.compareOp = ds.back.compareOp = kind == 5 ? VK_COMPARE_OP_ALWAYS : VK_COMPARE_OP_NOT_EQUAL;
      ds.front.compareMask = ds.back.compareMask = 255;
      ds.front.writeMask = ds.back.writeMask = kind == 5 ? 255 : 0;
      ds.front.passOp = kind == 5 ? VK_STENCIL_OP_INCREMENT_AND_WRAP : VK_STENCIL_OP_KEEP;
      ds.back.passOp = kind == 5 ? VK_STENCIL_OP_DECREMENT_AND_WRAP : VK_STENCIL_OP_KEEP;
      gp.pDepthStencilState = &ds;
      gp.layout = pipelineLayout;
      gp.renderPass = renderPass;
      result =
          vkCreateGraphicsPipelines(device, VK_NULL_HANDLE, 1, &gp, nullptr,
                                    image ? &imagePipeline : &pipelines[kind >= 5 ? kind - 1 : kind]);
      VKC(result);
    }
    for (auto s : {vs, fs, ivs, ifs})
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
  void oneTime(VkCommandBuffer c) {
    VKC(vkEndCommandBuffer(c));
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &c;
    VKC(vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE));
    VKC(vkQueueWaitIdle(queue));
    vkFreeCommandBuffers(device, pool, 1, &c);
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
      opencadcloud::independent::premultiply_rgba_upload(static_cast<uint8_t*>(staging.mapped),std::size_t(size));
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
  void load(JNIEnv *env, jobjectArray data, jintArray sizes,
            jobject models, jobjectArray pixels, jintArray imageInfo) {
    auto n = env->GetArrayLength(data);
    require(env->GetArrayLength(sizes) == n, "Buffer length mismatch");
    lengths.resize(n);
    env->GetIntArrayRegion(sizes, 0, n,
                           reinterpret_cast<jint *>(lengths.data()));
    VkDeviceSize total = 0;
    for (auto size : lengths) {
      total = ((total + 47) / 48) * 48;
      offsets.push_back(total);
      total += size;
    }
    geometry = buffer(total, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
    for (int i = 0; i < n; i++) {
      jobject b = env->GetObjectArrayElement(data, i);
      require(env->GetDirectBufferCapacity(b) >= lengths[i],
              "Invalid geometry buffer");
      if (lengths[i])
        std::memcpy(static_cast<char *>(geometry.mapped) + offsets[i],
                    env->GetDirectBufferAddress(b), lengths[i]);
      env->DeleteLocalRef(b);
    }
    auto matrixBytes = env->GetDirectBufferCapacity(models);
    require(matrixBytes > 0 && matrixBytes % 32 == 0, "Invalid matrix buffer");
    require(matrixBytes <= properties.limits.maxStorageBufferRange,
            "Matrix range exceeds GPU limit");
    matrices = buffer(matrixBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    std::memcpy(matrices.mapped, env->GetDirectBufferAddress(models),
                matrixBytes);
    metadata =
        buffer(draws.size() * sizeof(Meta), VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    require(metadata.size <= properties.limits.maxStorageBufferRange,
            "Metadata range exceeds GPU limit");
    auto *meta = static_cast<Meta *>(metadata.mapped);
    uint32_t lastLevel = 0;
    for (size_t i = 0; i < draws.size(); i++) {
      const auto &d = draws[i];
      require(d.buffer < lengths.size() && (d.stride == 12 || d.stride == 16) &&
                  d.level < 3 && d.level >= lastLevel,
              "Invalid draw source/level");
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
      meta[i].model[0] = d.model;
      meta[i].model[1] = d.mode;
      meta[i].model[2] = meta[i].model[3] = 0;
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
      drawOrder[level]=opencadcloud::independent::order_scene_draws(count[level],boundaries[level]);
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
    pipelinesCreate();
    VkSamplerCreateInfo si{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    si.magFilter = si.minFilter = orderedImages ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
    si.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
    si.addressModeU = si.addressModeV = si.addressModeW =
        VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    VKC(vkCreateSampler(device, &si, nullptr, &sampler));
    uint32_t setCount = images.size() * (1 + textures.size());
    VkDescriptorPoolSize poolSizes[] = {
        {VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, setCount},
        {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, setCount * 3},
        {VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, setCount}};
    VkDescriptorPoolCreateInfo dp{
        VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    dp.maxSets = setCount;
    dp.poolSizeCount = 3;
    dp.pPoolSizes = poolSizes;
    VKC(vkCreateDescriptorPool(device, &dp, nullptr, &descriptors));
    for (size_t i = 0; i < images.size(); i++) {
      cameras.push_back(buffer(32, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT));
      indirect.push_back(
          buffer(draws.size() * 16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT |
                                        VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT));
      sets.push_back(descriptor(i, nullptr));
      imageSets.emplace_back();
      for (auto &t : textures)
        imageSets.back().push_back(descriptor(i, &t));
    }
    commands.resize(images.size());
    for (size_t i = 0; i < images.size(); i++)
      for (int level = 0; level < 3; level++)
        record(i, level);
    __android_log_print(
        ANDROID_LOG_INFO, "RetainedVulkan",
        "ready GPU=%s bytes=%llu draws=%u/%u/%u buffers=%zu size=%ux%u",
        properties.deviceName, (unsigned long long)allocationBytes, count[0],
        count[1], count[2], offsets.size(), extent.width, extent.height);
  }
  VkDescriptorSet descriptor(size_t i, Texture *texture) {
    VkDescriptorSetAllocateInfo ai{
        VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    ai.descriptorPool = descriptors;
    ai.descriptorSetCount = 1;
    ai.pSetLayouts = &descriptorLayout;
    VkDescriptorSet set{};
    VKC(vkAllocateDescriptorSets(device, &ai, &set));
    VkDescriptorBufferInfo infos[] = {
        {cameras[i].buffer, 0, 32},
        {matrices.buffer, 0, matrices.size},
        {metadata.buffer, 0, metadata.size},
        {indirect[i].buffer, 0, indirect[i].size}};
    std::array<VkWriteDescriptorSet, 5> writes{};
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
    VkDescriptorImageInfo image{};
    if (texture) {
      image = {sampler, texture->view,
               VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
      auto &w = writes[4];
      w.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
      w.dstSet = set;
      w.dstBinding = 4;
      w.descriptorCount = 1;
      w.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
      w.pImageInfo = &image;
    }
    vkUpdateDescriptorSets(device, texture ? 5 : 4, writes.data(), 0, nullptr);
    return set;
  }
  void record(size_t image, int level) {
    auto c = command();
    commands[image][level] = c;
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    VKC(vkBeginCommandBuffer(c, &bi));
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
    if(const auto* raster=std::get_if<opencadcloud::independent::SceneImageDraw>(&step)) {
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
    const auto& span=std::get<opencadcloud::independent::SceneVectorRange>(step);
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
      int kind = d.triangles >= 2 ? int(d.triangles + 2)
                   : (d.triangles ? 2 : 0) + (d.stride == 16 ? 1 : 0);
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
               draws[i + n].triangles == d.triangles)
          n++;
      uint32_t model[] = {multiDraw ? i : d.model, multiDraw ? 0 : d.mode};
      vkCmdPushConstants(c, pipelineLayout, VK_SHADER_STAGE_ALL, 0, 8, model);
      vkCmdDrawIndirect(c, indirect[image].buffer, i * 16, n, 16);
      if (image == 0)
        submissions[level]++;
      i += n;
    }
    }
    vkCmdEndRenderPass(c);
    VKC(vkEndCommandBuffer(c));
  }
  void style(uint32_t color, bool light) {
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
  bool draw(float sx, float sy, float px, float py, int level) {
    require(std::isfinite(sx) && std::isfinite(sy) && std::isfinite(px) &&
                std::isfinite(py) && sx > 0 && sy > 0 && level >= 0 &&
                level < 3,
            "Invalid camera");
    ATrace_beginSection("VK wait/acquire");
    VkResult ready = vkGetFenceStatus(device, fences[slot]);
    if (ready == VK_NOT_READY) {
      ATrace_endSection();
      return false;
    }
    VKC(ready);
    uint32_t i = 0;
    VkResult got = vkAcquireNextImageKHR(device, swapchain, 0, acquired[slot],
                                         VK_NULL_HANDLE, &i);
    if (got == VK_NOT_READY || got == VK_TIMEOUT) {
      ATrace_endSection();
      return false;
    }
    if (got == VK_ERROR_OUT_OF_DATE_KHR) {
      ATrace_endSection();
      require(resize(), "Surface format changed; rebuild renderer");
      return false;
    }
    if (got != VK_SUBOPTIMAL_KHR)
      VKC(got);
    if (imageFences[i])
      VKC(vkWaitForFences(device, 1, &imageFences[i], VK_TRUE, UINT64_MAX));
    ATrace_endSection();
    ATrace_beginSection("VK retained submit");
    auto start = std::chrono::steady_clock::now();
    float values[] = {
        sx, sy, px, py, lightStyle, 4.f / extent.width, 4.f / extent.height, 0};
    std::memcpy(cameras[i].mapped, values, 32);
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
    if (!capturePath.empty()) {
      lastImage = i;
      hasFrame = true;
      capture(capturePath.c_str());
      capturePath.clear();
    }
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
    return true;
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
Java_com_opencadcloud_bench_VulkanNative_create(
    JNIEnv *e, jobject, jobject surface, jobjectArray buffers, jintArray sizes,
    jobject records, jobject models, jobjectArray pixels, jintArray images,
    jlong budget) {
  Renderer *r = new Renderer();
  try {
    r->readDraws(e, records);
    r->init(e, surface, budget);
    r->load(e, buffers, sizes, models, pixels, images);
    return reinterpret_cast<jlong>(r);
  } catch (const std::exception &x) {
    delete r;
    error(e, x);
    return 0;
  }
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_draw(JNIEnv *e, jobject, jlong h,
                                            jfloat sx, jfloat sy, jfloat px,
                                            jfloat py, jint level) {
  try {
    return reinterpret_cast<Renderer *>(h)->draw(sx, sy, px, py, level);
  } catch (const std::exception &x) {
    error(e, x);
    return false;
  }
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_VulkanNative_resize(JNIEnv *e, jobject, jlong h) {
  try { return reinterpret_cast<Renderer *>(h)->resize(); }
  catch (const std::exception &x) { error(e, x); return false; }
}
extern "C" JNIEXPORT void JNICALL
Java_com_opencadcloud_bench_VulkanNative_destroy(JNIEnv *, jobject, jlong h) {
  delete reinterpret_cast<Renderer *>(h);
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
Java_com_opencadcloud_bench_VulkanNative_style(JNIEnv *e,jobject,jlong h,jint color,jboolean light) {
  try { reinterpret_cast<Renderer*>(h)->style(uint32_t(color),light); }
  catch(const std::exception& x){error(e,x);}
}
