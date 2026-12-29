cmake_minimum_required(VERSION 3.22.1)
set(GLSLC "${ANDROID_NDK}/shader-tools/windows-x86_64/glslc.exe")
if(NOT EXISTS "${GLSLC}")
 find_program(GLSLC glslc REQUIRED)
endif()
foreach(SHADER scene.vert indirect.vert scene.frag cull.comp image.vert image.frag grid.vert grid.frag markup.vert markup.frag)
 add_custom_command(OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/${SHADER}.inc"
  COMMAND "${GLSLC}" --target-env=vulkan1.1 -mfmt=num "${CMAKE_CURRENT_SOURCE_DIR}/${SHADER}" -o "${CMAKE_CURRENT_BINARY_DIR}/${SHADER}.inc"
  DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/${SHADER}" "${CMAKE_CURRENT_SOURCE_DIR}/table_ink.glsl"
          "${CMAKE_CURRENT_SOURCE_DIR}/layer_palette.glsl"
          "${CMAKE_CURRENT_SOURCE_DIR}/camera.glsl" "${CMAKE_CURRENT_SOURCE_DIR}/point_marker.glsl" "${CMAKE_CURRENT_SOURCE_DIR}/lineweight.glsl" VERBATIM)
 list(APPEND SPIRV "${CMAKE_CURRENT_BINARY_DIR}/${SHADER}.inc")
endforeach()
add_custom_command(OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/preview.vert.inc"
 COMMAND "${GLSLC}" --target-env=vulkan1.1 -DPREVIEW_GRID=1 -mfmt=num "${CMAKE_CURRENT_SOURCE_DIR}/indirect.vert" -o "${CMAKE_CURRENT_BINARY_DIR}/preview.vert.inc"
 DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/indirect.vert" "${CMAKE_CURRENT_SOURCE_DIR}/table_ink.glsl"
         "${CMAKE_CURRENT_SOURCE_DIR}/layer_palette.glsl"
         "${CMAKE_CURRENT_SOURCE_DIR}/camera.glsl" "${CMAKE_CURRENT_SOURCE_DIR}/point_marker.glsl" "${CMAKE_CURRENT_SOURCE_DIR}/lineweight.glsl" VERBATIM)
list(APPEND SPIRV "${CMAKE_CURRENT_BINARY_DIR}/preview.vert.inc")
add_library(cgretained SHARED retained.cpp scene_draw_order.cpp ${SPIRV})
target_compile_features(cgretained PRIVATE cxx_std_17)
target_include_directories(cgretained PRIVATE "${CMAKE_CURRENT_BINARY_DIR}")
target_compile_definitions(cgretained PRIVATE VK_USE_PLATFORM_ANDROID_KHR)
target_compile_options(cgretained PRIVATE "-ffile-prefix-map=${CMAKE_SOURCE_DIR}=viewer" -O2 -Wall -Wextra -Wno-missing-field-initializers)
target_link_libraries(cgretained vulkan android log)
