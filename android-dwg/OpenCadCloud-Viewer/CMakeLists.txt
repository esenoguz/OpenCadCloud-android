cmake_minimum_required(VERSION 3.22.1)
project(opencadcloud LANGUAGES C CXX)
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(ROOT ${CMAKE_CURRENT_LIST_DIR}/..)
set(DWG ${ROOT}/third-party/libredwg-0.14)
set(FILES dwg common codepages bits logging decode decode2 decode_r11 decode_r2007 reedsolomon print free hash dynapi classes dwg_api objects geom)
foreach(f ${FILES})
 list(APPEND SOURCES ${DWG}/src/${f}.c)
endforeach()
set_source_files_properties(${SOURCES} PROPERTIES COMPILE_OPTIONS "-include;${CMAKE_CURRENT_LIST_DIR}/reader/dwg_arena.h" COMPILE_DEFINITIONS CG_DWG_ALLOCATOR)
add_library(opencadcloud SHARED
 ${SOURCES}
 engine.cpp
 scene/curves.cpp
 scene/curve_snaps.cpp
 scene/lines.cpp
 scene/hatches.cpp
 scene/blocks.cpp
 scene/dimensions.cpp
 scene/surfaces.cpp
 text/labels.cpp
 images/cad_ole_scene.cpp
 scene/block_instances.cpp
 android_engine.cpp
 ../platform/android/io/decoder_io.cpp
 scene/gpu_pack.cpp
 scene/render_tiles.cpp
 reader/reader_paging.cpp
 reader/dwg_arena.cpp
 reader/lazy_records.cpp
 reader/parallel_pages.cpp
 reader/object_reserve.cpp
 reader/source_archive.cpp
)
# Patched LibreDWG sources include the paging and lazy record headers by name.
target_include_directories(opencadcloud PRIVATE
 ${CMAKE_CURRENT_LIST_DIR}
 ${CMAKE_CURRENT_LIST_DIR}/reader
 ${DWG}/include
 ${DWG}/src
)
target_compile_definitions(opencadcloud PRIVATE HAVE_CONFIG_H)
target_compile_options(opencadcloud PRIVATE -O2 -fvisibility=hidden -Wno-deprecated-declarations)
target_link_libraries(opencadcloud log m)

option(CG_STREAM_READER "Indexed deferred CAD payloads" ON)
target_compile_definitions(opencadcloud PRIVATE CG_STREAM_READER=$<BOOL:${CG_STREAM_READER}>)

option(CG_RENDER_LAB "Optimized fill rendering" ON)
target_compile_definitions(opencadcloud PRIVATE CG_RENDER_LAB=$<BOOL:${CG_RENDER_LAB}>)

target_compile_definitions(opencadcloud PRIVATE OCC_TRACK_STORAGE=1)
foreach(symbol fwrite fflush fclose ftruncate)
 target_link_options(opencadcloud PRIVATE "-Wl,--wrap=${symbol}")
endforeach()
foreach(symbol open open64 __open_2 __open64_2 fopen fopen64 mkstemp unlink remove rename stat stat64)
 target_link_options(opencadcloud PRIVATE "-Wl,--wrap=${symbol}")
endforeach()

# Vulkan 1.1 drawing renderer.
add_subdirectory(vulkan)
