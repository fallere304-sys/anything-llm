# Linux から MinGW-w64 でクロスビルドする。
# cmake -S . -B build -DCMAKE_TOOLCHAIN_FILE=toolchain.cmake -DCMAKE_BUILD_TYPE=Release
#       -DSPM_DIR=<sentencepiece のソース> -DORT_DIR=<Microsoft.ML.OnnxRuntime の nupkg 展開先>
#       -DPDFIUM_DIR=<bblanchon.PDFium.Win32 の nupkg 展開先> -DHDR_DIR=<httplib.h と nlohmann/ がある場所>
cmake_minimum_required(VERSION 3.20)
project(manualfinder CXX C)
set(CMAKE_CXX_STANDARD 17)
set(SPM_ENABLE_SHARED OFF CACHE BOOL "")
set(SPM_ENABLE_TCMALLOC OFF CACHE BOOL "")
add_subdirectory(${SPM_DIR} spm EXCLUDE_FROM_ALL)
add_executable(manualfinder main.cpp)
target_compile_definitions(manualfinder PRIVATE _WIN32_WINNT=0x0A00 WINVER=0x0A00 NOMINMAX UNICODE _UNICODE)
target_include_directories(manualfinder PRIVATE ${SPM_DIR}/src ${HDR_DIR}
  ${ORT_DIR}/build/native/include ${PDFIUM_DIR}/build/native/include/pdfium)
target_link_libraries(manualfinder PRIVATE sentencepiece-static
  ${ORT_DIR}/runtimes/win-x64/native/onnxruntime.lib
  ${PDFIUM_DIR}/build/native/lib/win-x64/pdfium.dll.lib
  ws2_32 normaliz shell32)
target_link_options(manualfinder PRIVATE -municode -static)
