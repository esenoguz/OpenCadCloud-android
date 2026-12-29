// Standalone Android NDK probe. Compile hatch_rows.comp with glslc -mfmt=num
// -o hatch_rows.inc, include its build directory and link with -lvulkan.
#include <vulkan/vulkan.h>
#include "geometry/hatch_pattern.h"
#include <array>
#include <cassert>
#include <cstdio>
#include <chrono>
#include <cstdlib>
#define VK(call) do { VkResult r=(call); if(r!=VK_SUCCESS){fprintf(stderr,"line %d: %d\n",__LINE__,r);abort();} }while(0)
using Row=std::array<int,4>;
struct Params { int rows,edges,first,spacing,along,dash,period,capacity;float scale;int copies=1; };
struct XY {double x,y;};
struct Pattern {double angle;XY pt0,offset;unsigned num_dashes;double* dashes;};
using Clock=std::chrono::steady_clock;
int main(){
 VkInstance instance;
 VkInstanceCreateInfo ic{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
 VK(vkCreateInstance(&ic,nullptr,&instance));
 uint32_t count=1;
 VkPhysicalDevice gpu;
 VK(vkEnumeratePhysicalDevices(instance,&count,&gpu));
 vkGetPhysicalDeviceQueueFamilyProperties(gpu,&count,nullptr);
 std::vector<VkQueueFamilyProperties> families(count);
 vkGetPhysicalDeviceQueueFamilyProperties(gpu,&count,families.data());
 uint32_t family=0;
 while(family<count && !(families[family].queueFlags&VK_QUEUE_COMPUTE_BIT))++family;
 assert(family<count);
 float priority=1;
 VkDeviceQueueCreateInfo queueInfo{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,nullptr,0,family,1,&priority};
 VkDeviceCreateInfo info{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,nullptr,0,1,&queueInfo};
 VkDevice device;
 VK(vkCreateDevice(gpu,&info,nullptr,&device));
 VkQueue queue;
 vkGetDeviceQueue(device,family,0,&queue);
 VkBuffer buf;
 constexpr size_t bytes=16<<20;
 VkBufferCreateInfo bc{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,nullptr,0,bytes,VK_BUFFER_USAGE_STORAGE_BUFFER_BIT};
 VK(vkCreateBuffer(device,&bc,nullptr,&buf));
 VkMemoryRequirements req;
 vkGetBufferMemoryRequirements(device,buf,&req);
 VkPhysicalDeviceMemoryProperties mp;
 vkGetPhysicalDeviceMemoryProperties(gpu,&mp);
 uint32_t type=0;
 const auto flags=VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT|VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
 while(type<mp.memoryTypeCount && (!(req.memoryTypeBits&(1u<<type)) ||
       (mp.memoryTypes[type].propertyFlags&flags)!=flags))++type;
 assert(type<mp.memoryTypeCount);
 VkMemoryAllocateInfo alloc{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,nullptr,req.size,type};
 VkDeviceMemory memory;
 VK(vkAllocateMemory(device,&alloc,nullptr,&memory));
 VK(vkBindBufferMemory(device,buf,memory,0));
 void* mapped;
 VK(vkMapMemory(device,memory,0,bytes,0,&mapped));
 auto data=static_cast<Row*>(mapped);
 constexpr auto storage=VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
 constexpr auto stage=VK_SHADER_STAGE_COMPUTE_BIT;
 VkDescriptorSetLayoutBinding binding{0,storage,1,stage};
 VkDescriptorSetLayoutCreateInfo lc{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,nullptr,0,1,&binding};
 VkDescriptorSetLayout layout;
 VK(vkCreateDescriptorSetLayout(device,&lc,nullptr,&layout));
 VkDescriptorPoolSize size{storage,1};
 VkDescriptorPoolCreateInfo pc{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,nullptr,0,1,1,&size};
 VkDescriptorPool pool;
 VK(vkCreateDescriptorPool(device,&pc,nullptr,&pool));
 VkDescriptorSetAllocateInfo sa{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,nullptr,pool,1,&layout};
 VkDescriptorSet set;
 VK(vkAllocateDescriptorSets(device,&sa,&set));
 VkDescriptorBufferInfo range{buf,0,bytes};
 VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,nullptr,set,0,0,1,storage,nullptr,&range};
 vkUpdateDescriptorSets(device,1,&write,0,nullptr);
 VkPushConstantRange push{stage,0,sizeof(Params)};
 VkPipelineLayoutCreateInfo plc{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,nullptr,0,1,&layout,1,&push};
 VkPipelineLayout pl;
 VK(vkCreatePipelineLayout(device,&plc,nullptr,&pl));
 static const uint32_t code[]={
 #include "hatch_rows.inc"
 };
 VkShaderModuleCreateInfo sc{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,nullptr,0,sizeof(code),code};
 VkShaderModule module;
 VK(vkCreateShaderModule(device,&sc,nullptr,&module));
 VkComputePipelineCreateInfo ci{VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO};
 ci.layout=pl;
 ci.stage={VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,nullptr,0,stage,module,"main"};
 VkPipeline pipeline;
 VK(vkCreateComputePipelines(device,VK_NULL_HANDLE,1,&ci,nullptr,&pipeline));
 VkCommandPoolCreateInfo cp{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,nullptr,VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,family};
 VkCommandPool commands;
 VK(vkCreateCommandPool(device,&cp,nullptr,&commands));
 VkCommandBufferAllocateInfo ca{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,nullptr,commands,VK_COMMAND_BUFFER_LEVEL_PRIMARY,1};
 VkCommandBuffer cmd;
 VK(vkAllocateCommandBuffers(device,&ca,&cmd));
 auto dispatch=[&](const Params& p){
  assert((p.edges+p.rows*(p.capacity+1))*p.copies*sizeof(Row)<=bytes);
  VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
  VK(vkBeginCommandBuffer(cmd,&begin));
  vkCmdBindPipeline(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline);
  vkCmdBindDescriptorSets(cmd,VK_PIPELINE_BIND_POINT_COMPUTE,pl,0,1,&set,0,nullptr);
  vkCmdPushConstants(cmd,pl,stage,0,sizeof(p),&p);
  vkCmdDispatch(cmd,(p.rows*p.copies+63)/64,1,1);
  VkMemoryBarrier barrier{VK_STRUCTURE_TYPE_MEMORY_BARRIER,nullptr,VK_ACCESS_SHADER_WRITE_BIT,VK_ACCESS_HOST_READ_BIT};
  vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,1,&barrier,0,nullptr,0,nullptr);
  VK(vkEndCommandBuffer(cmd));
  VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
  submit.commandBufferCount=1;submit.pCommandBuffers=&cmd;
  VK(vkQueueSubmit(queue,1,&submit,VK_NULL_HANDLE));
  VK(vkQueueWaitIdle(queue));
 };
 for(int half:{48,512,4096,24000})
 for(int islands:{0,1,2})for(int spacing:{1,-1})for(int dash:{0,3}){
  std::vector<Edge2> edges;
  int n=0;
  auto box=[&](int x,int y,int u,int v){
   data[n++]={u,y,u,v};data[n++]={x,y,x,v};
   edges.insert(edges.end(),{{double(x),double(y),double(u),double(y)},
    {double(u),double(y),double(u),double(v)},{double(u),double(v),double(x),double(v)},
    {double(x),double(v),double(x),double(y)}});
  };
  box(-26,-half,26,half);
  if(islands)box(-15,-half/2,16,half/2);
  if(islands>1)box(-7,-half/3,7,half/3);
  double lengths[]={3,-4};
  Pattern pattern{0,{0,0},{-2,double(spacing)},dash?2u:0u,lengths};
  Params p{2*half+1,n,-half,spacing,-2,dash,dash?7:0,dash?12:3,1.f};
  std::vector<Row> expected;
  expected.reserve(p.rows*p.capacity);
  auto cpu=[&]{
   expected.clear();
   cadHatchPattern(edges,pattern,[&](double a,double y,double b,double v){
    expected.push_back({int(a),int(y),int(b),int(v)});
   },[](const char*){abort();});
  };
  cpu();dispatch(p);
  std::vector<long> cpuUs,gpuUs;
  for(int k=0;k<5;++k){
   auto t=Clock::now();
   cpu();
   auto mid=Clock::now();
   dispatch(p);
   auto end=Clock::now();
   cpuUs.push_back(std::chrono::duration_cast<std::chrono::microseconds>(mid-t).count());
   gpuUs.push_back(std::chrono::duration_cast<std::chrono::microseconds>(end-mid).count());
   size_t at=0;
   for(int i=0;i<p.rows;++i){
    auto row=data+n+i*(p.capacity+1);
    int num=row[0][0];
    assert(num>=0 && num<=p.capacity);
    for(int j=1;j<=num;j++){assert(at<expected.size() && row[j]==expected[at]);++at;}
   }
   assert(at==expected.size());
  }
  std::sort(cpuUs.begin(),cpuUs.end());std::sort(gpuUs.begin(),gpuUs.end());
  if(half==24000 || (islands==0 && spacing==1))printf("half=%d holes=%d spacing=%d dash=%d lines=%zu cpuUs=%ld gpuUs=%ld\n",half,islands,spacing,dash,expected.size(),cpuUs[2],gpuUs[2]);
  p.scale=.5f;dispatch(p);
  for(int i=0;i<p.rows;i++)assert(data[n+i*(p.capacity+1)][0]==-1);
  // Any rejected row invalidates the whole dispatch, never splice partial output.
  auto resolve=[&]{
   for(int i=0;i<p.rows;i++){
    if(data[n+i*(p.capacity+1)][0]<0){cpu();return true;}
   }
   return false;
  };
  const auto exact=expected;
  expected.clear();
  assert(resolve() && expected==exact);
  if(dash){
   p.scale=2;p.capacity=1;dispatch(p);
   expected.clear();assert(data[n+2][0]==-1 && resolve() && expected==exact);
  }
 }
 // A deliberately favorable single dispatch of identically sized groups.
 // Pre-uploaded inputs, no readback or pipeline creation in the timed region.
 {
  Params p{29,2,-14,1,0,0,0,1,1.f,270};
  int stride=p.edges+p.rows*2;
  std::vector<std::vector<Edge2>> groups;
  std::vector<Row> out;
  for(int i=0;i<p.copies;++i){
   int x=i+5;
   data[i*stride]={x,-14,x,14};
   data[i*stride+1]={i,-14,i,14};
   double a=i,b=x;
   groups.push_back({{a,-14,b,-14},{b,-14,b,14},{b,14,a,14},{a,14,a,-14}});
  }
  Pattern pattern{0,{0,0},{0,1},0,nullptr};
  std::vector<long> cpuUs,gpuUs;
  for(int run=0;run<11;++run){
   out.clear();
   auto start=Clock::now();
   for(auto& edges:groups)
    cadHatchPattern(edges,pattern,[&](double a,double y,double b,double v){
     out.push_back({int(a),int(y),int(b),int(v)});
    },[](const char*){abort();});
   auto mid=Clock::now();
   dispatch(p);
   auto end=Clock::now();
   cpuUs.push_back(std::chrono::duration_cast<std::chrono::microseconds>(mid-start).count());
   gpuUs.push_back(std::chrono::duration_cast<std::chrono::microseconds>(end-mid).count());
   size_t at=0;
   for(int i=0;i<p.copies;++i)for(int j=0;j<p.rows;++j){
    auto row=data+i*stride+p.edges+j*2;
    assert(row[0][0]==(j<28?1:0));
    if(j<28){assert(at<out.size() && row[1]==out[at]);++at;}
   }
   assert(at==out.size());
  }
  std::sort(cpuUs.begin(),cpuUs.end());std::sort(gpuUs.begin(),gpuUs.end());
  printf("batch groups=%d lines=%zu cpuUs=%ld gpuUs=%ld\n",p.copies,out.size(),cpuUs[5],gpuUs[5]);
 }
 vkDestroyCommandPool(device,commands,nullptr);
 vkDestroyPipeline(device,pipeline,nullptr);
 vkDestroyShaderModule(device,module,nullptr);
 vkDestroyPipelineLayout(device,pl,nullptr);
 vkDestroyDescriptorPool(device,pool,nullptr);
 vkDestroyDescriptorSetLayout(device,layout,nullptr);
 vkUnmapMemory(device,memory);
 vkDestroyBuffer(device,buf,nullptr);
 vkFreeMemory(device,memory,nullptr);
 vkDestroyDevice(device,nullptr);
 vkDestroyInstance(instance,nullptr);
}
