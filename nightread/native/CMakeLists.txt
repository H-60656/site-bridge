# 可选：把 native/novelcrypto.c 纳入构建图。
# 默认不启用（app/build.gradle.kts 里 externalNativeBuild 那一段是注释掉的），
# 因为仓库同时带着预编译的 app/src/main/jniLibs/arm64-v8a/libnovelcrypto.so，
# 两者一起打包会撞名。要改成源码构建，删掉预编译 .so 并打开那段配置。
cmake_minimum_required(VERSION 3.22.1)

project(novelcrypto C)

add_library(novelcrypto SHARED novelcrypto.c)

# libssl/libcrypto 是运行时按路径 dlopen 的（见 load_ssl_lib），构建期不需要链接。
target_link_libraries(novelcrypto dl log)

set_target_properties(novelcrypto PROPERTIES
    C_STANDARD 11
    C_STANDARD_REQUIRED ON
    # 与 README 里的手工 clang 命令保持一致：-shared -O2 -fPIC。
    POSITION_INDEPENDENT_CODE ON)
