#include "opencadcloud/scene_draw_order.hpp"
#include <algorithm>
namespace opencadcloud::independent {
std::vector<SceneDrawStep> order_scene_draws(std::size_t vector_count,
 const std::vector<std::size_t>& boundaries,Cancellation cancel){
 cancel.checkpoint();
 if(vector_count>1000000||boundaries.size()>100000)
  throw std::invalid_argument("Scene draw order budget");
 struct Image{std::size_t boundary,index;};
 std::vector<Image> images;images.reserve(boundaries.size());
 for(std::size_t i=0;i<boundaries.size();++i){
  cancel.checkpoint();
  if(boundaries[i]>vector_count)throw std::invalid_argument("Scene image boundary");
  images.push_back({boundaries[i],i});
 }
 // Including the index makes ties deterministic without a stable-sort buffer.
 std::sort(images.begin(),images.end(),[&](const auto& a,const auto& b){
  cancel.checkpoint();return a.boundary<b.boundary||(a.boundary==b.boundary&&a.index<b.index);
 });
 std::vector<SceneDrawStep> result;result.reserve(images.size()*2+1);
 std::size_t next=0;
 for(const auto& image:images){
  cancel.checkpoint();
  if(image.boundary>next)result.emplace_back(SceneVectorRange{next,image.boundary-next});
  result.emplace_back(SceneImageDraw{image.index});next=image.boundary;
 }
 if(next<vector_count)result.emplace_back(SceneVectorRange{next,vector_count-next});
 cancel.checkpoint();return result;
}
}
