cmake_minimum_required(VERSION 3.22.1)
project(kana_mobi LANGUAGES C)

# Build only the read path from the pinned upstream tree. In libmobi
# USE_ENCRYPTION tests definedness, so even defining it to zero is unsafe.
set(USE_ENCRYPTION OFF CACHE BOOL "No Kindle encryption support" FORCE)
add_library(kana_mobi SHARED
    mobi_jni.c
    libmobi/buffer.c libmobi/compression.c libmobi/debug.c
    libmobi/index.c libmobi/memory.c libmobi/meta.c
    libmobi/opf.c libmobi/parse_rawml.c libmobi/read.c
    libmobi/structure.c libmobi/util.c libmobi/xmlwriter.c)
target_include_directories(kana_mobi PRIVATE libmobi)
target_compile_features(kana_mobi PRIVATE c_std_11)
target_compile_definitions(kana_mobi PRIVATE
    PACKAGE_VERSION="0.12" HAVE_UNISTD_H HAVE_STRDUP HAVE_SYS_RESOURCE_H
    MOBI_INLINE=inline USE_XMLWRITER)
target_compile_options(kana_mobi PRIVATE -UUSE_ENCRYPTION -fstack-protector-strong
    -ffunction-sections -fdata-sections -fvisibility=hidden)
target_link_libraries(kana_mobi PRIVATE z)
target_link_options(kana_mobi PRIVATE
    -Wl,-z,max-page-size=16384 -Wl,-z,relro,-z,now -Wl,--gc-sections
    -Wl,--wrap=malloc,--wrap=calloc,--wrap=realloc,--wrap=strdup
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
set_property(TARGET kana_mobi APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
