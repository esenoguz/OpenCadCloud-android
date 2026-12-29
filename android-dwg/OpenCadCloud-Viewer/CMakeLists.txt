cmake_minimum_required(VERSION 3.22.1)
project(opencadcloud LANGUAGES C CXX)
option(OCC_PRODUCTION "Exclude lab capture and profiling code" OFF)
if(OCC_PRODUCTION)
  add_compile_definitions(OCC_PRODUCTION=1)
endif()
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
add_library(opencadcloud SHARED
 engine.cpp
 scene/curves.cpp
 scene/curve_snaps.cpp
 scene/lines.cpp
 scene/hatches.cpp
 images/cad_ole_scene.cpp
 scene/blocks.cpp
 scene/surfaces.cpp
 text/labels.cpp
 scene/block_instances.cpp
 android_engine.cpp
 ../platform/android/io/decoder_io.cpp
 scene/gpu_pack.cpp
 scene/render_tiles.cpp
)
target_include_directories(opencadcloud PRIVATE ${CMAKE_CURRENT_LIST_DIR})
target_compile_options(opencadcloud PRIVATE -O2 -ffunction-sections -fdata-sections -fvisibility=hidden -Wno-deprecated-declarations)
target_link_libraries(opencadcloud log m)

option(CG_RENDER_LAB "Optimized fill rendering" ON)
target_compile_definitions(opencadcloud PRIVATE CG_RENDER_LAB=$<BOOL:${CG_RENDER_LAB}>)

target_compile_definitions(opencadcloud PRIVATE OCC_TRACK_STORAGE=1)
foreach(symbol fwrite fflush fclose ftruncate fallocate)
 target_link_options(opencadcloud PRIVATE "-Wl,--wrap=${symbol}")
endforeach()
foreach(symbol open open64 __open_2 __open64_2 fopen fopen64 mkstemp unlink remove rename stat stat64)
 target_link_options(opencadcloud PRIVATE "-Wl,--wrap=${symbol}")
endforeach()

# Vulkan 1.1 drawing renderer.
add_subdirectory(vulkan)
