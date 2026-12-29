#pragma once
#include "cancellation.hpp"
#include <cstddef>
#include <vector>
#include <variant>
namespace opencadcloud::vulkan {
struct SceneVectorRange {std::size_t first,count;};
struct SceneImageDraw {std::size_t image;};
using SceneDrawStep=std::variant<SceneVectorRange,SceneImageDraw>;
// Each entry gives the boundary before vector command [0,vector_count] where
// that image is drawn. Equal boundaries retain image input order. Command
// indices refer to a single resolved detail level, not vertices or entities.
// Consumers may batch within a vector range, never across an image step.
// Legacy background images are represented explicitly by all-zero boundaries.
std::vector<SceneDrawStep> order_scene_draws(std::size_t vector_count,
 const std::vector<std::size_t>& image_boundaries,Cancellation cancellation={});
}
