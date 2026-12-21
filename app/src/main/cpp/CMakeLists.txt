cmake_minimum_required(VERSION 3.22)
project(simul_engine CXX C)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ============ whisper.cpp（vendored，静态 CPU-only） ============
# deps/whisper.cpp 随仓库携带；其 ggml 是 0.26 架构（CPU 可编入主库）。
# 全部关键开关已在 app/build.gradle 以 -D 缓存形式给定（BUILD_SHARED_LIBS=OFF 等）。
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../deps/whisper.cpp
                 ${CMAKE_BINARY_DIR}/whisper_build EXCLUDE_FROM_ALL)

# 双 ggml 防串扰：本进程同时载有 llama 预编译链的 libggml.so。
# ⚠ 实证教训（2026-10-12 模拟器）：-fvisibility=hidden 压不住 ggml.h 里显式
#   visibility("default") 的 GGML_API → whisper 静态 ggml(0.26, backend API=3) 全部
#   导出并污染全局符号表 → local_engine 的 ggml_backend_load_all_from_path 绑到
#   whisper 副本 → llama 链 CPU 变体(0.19, API=2) 报 "incompatible API version
#   (backend: 2, current: 3)" → model load FAILED。
#   正解 = 链接期 --exclude-libs,ALL：静态归档符号不进导出表（配合 -Bsymbolic）。
set_target_properties(ggml whisper PROPERTIES
    C_VISIBILITY_PRESET hidden
    CXX_VISIBILITY_PRESET hidden
    VISIBILITY_INLINES_HIDDEN ON)

# ============ whisper JNI shim ============
add_library(whisper_simul SHARED whisper_engine.cpp)
target_include_directories(whisper_simul PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../deps/whisper.cpp/include
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../../deps/whisper.cpp/ggml/include)
target_link_libraries(whisper_simul whisper ggml log android)
target_link_options(whisper_simul PRIVATE -Wl,-Bsymbolic -Wl,--exclude-libs,ALL)

# ============ Hy-MT llama shim（移植 wa-translate local_engine.cpp + 流式回调） ============
set(HT_PREBUILT ${CMAKE_CURRENT_SOURCE_DIR}/prebuilt/${ANDROID_ABI})
add_library(local_engine SHARED local_engine.cpp)
target_include_directories(local_engine PRIVATE ${HT_PREBUILT}/include)
# ⚠ 实证教训（2026-10-12）：必须写 .so 全路径！裸名 ggml/ggml-base 会被 CMake
#   解析为上方 add_subdirectory(whisper.cpp) 定义的 0.26 STATIC target（target
#   优先级高于 link_directories 文件搜索）→ 新 ggml 静态链进 local_engine（导出
#   856 符号实证）→ 运行时绑到新副本 → dlopen 旧 0.19 CPU 后端报 API 2≠3。
target_link_directories(local_engine PRIVATE ${HT_PREBUILT}/lib)
# IMPORTED SHARED：链接期用预编译 .so 的符号表；AGP 不打包 IMPORTED 库
# （运行时同名 .so 由 jniLibs/ 提供，避免 mergeNativeLibs 双份冲突）。
foreach(_pl llama ggml ggml-base)
    add_library(ht_${_pl} SHARED IMPORTED)
    set_target_properties(ht_${_pl} PROPERTIES
        IMPORTED_LOCATION ${HT_PREBUILT}/lib/lib${_pl}.so)
endforeach()
target_link_libraries(local_engine ht_llama ht_ggml ht_ggml-base log)
# 后端变体 libggml-cpu-android_*.so 不进 link 列表：运行时 ggml_backend_load_all_from_path dlopen。

# ============ Paraformer ASR shim（sherpa-onnx 官方预编译，v0.4.0） ============
# libsherpa-onnx-c-api.so / libonnxruntime.so 来自 sherpa-onnx v1.13.8 官方 android 包
# （jniLibs/ 出包；链接期 IMPORTED SHARED 同 ht_* 纪律——AGP 不打包 IMPORTED 库，
#  避免 mergeNativeLibs 双份冲突）。onnxruntime 与 ggml 无符号交集，无串扰风险。
set(SH_PREBUILT ${CMAKE_CURRENT_SOURCE_DIR}/../../../../app/src/main/jniLibs/${ANDROID_ABI})
add_library(sh_sherpa SHARED IMPORTED)
set_target_properties(sh_sherpa PROPERTIES
    IMPORTED_LOCATION ${SH_PREBUILT}/libsherpa-onnx-c-api.so)
add_library(sh_onnxruntime SHARED IMPORTED)
set_target_properties(sh_onnxruntime PROPERTIES
    IMPORTED_LOCATION ${SH_PREBUILT}/libonnxruntime.so)
add_library(paraformer_simul SHARED paraformer_engine.cpp)
target_include_directories(paraformer_simul PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/sherpa-include)
target_link_libraries(paraformer_simul sh_sherpa sh_onnxruntime log android)

# ============ SenseVoice ASR shim（v0.5.1：口音/方言最稳的终稿引擎选项） ============
# 同一 sherpa-onnx C API（OfflineRecognizer + sense_voice），出包纪律同 paraformer_simul。
add_library(sensevoice_simul SHARED sensevoice_engine.cpp)
target_include_directories(sensevoice_simul PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/sherpa-include)
target_link_libraries(sensevoice_simul sh_sherpa sh_onnxruntime log android)

# ============ 流式 ASR shim（v0.5.0 方案A 两段式：partial 草稿译文） ============
# 同一个 sherpa-onnx C API（OnlineRecognizer + streaming zipformer transducer）。
# transducer 支持 hotwords（v0.4.0 Paraformer 禁掉的词典偏置在这层复活）。
add_library(stream_asr_simul SHARED stream_asr_engine.cpp)
target_include_directories(stream_asr_simul PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/sherpa-include)
target_link_libraries(stream_asr_simul sh_sherpa sh_onnxruntime log android)
