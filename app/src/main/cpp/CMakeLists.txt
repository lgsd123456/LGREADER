cmake_minimum_required(VERSION 3.22.1)
project("bookfly_mobi" C)

# libmobi source files
set(LIBMOBI_DIR ${CMAKE_CURRENT_SOURCE_DIR}/libmobi/src)

add_library(mobi STATIC
    ${LIBMOBI_DIR}/buffer.c
    ${LIBMOBI_DIR}/compression.c
    ${LIBMOBI_DIR}/debug.c
    ${LIBMOBI_DIR}/encryption.c
    ${LIBMOBI_DIR}/index.c
    ${LIBMOBI_DIR}/memory.c
    ${LIBMOBI_DIR}/meta.c
    ${LIBMOBI_DIR}/opf.c
    ${LIBMOBI_DIR}/parse_rawml.c
    ${LIBMOBI_DIR}/randombytes.c
    ${LIBMOBI_DIR}/read.c
    ${LIBMOBI_DIR}/sha1.c
    ${LIBMOBI_DIR}/structure.c
    ${LIBMOBI_DIR}/util.c
    ${LIBMOBI_DIR}/write.c
    ${LIBMOBI_DIR}/xmlwriter.c
    ${LIBMOBI_DIR}/miniz.c
)

target_include_directories(mobi PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/libmobi/src
)

# We don't use libxml2, use internal xmlwriter
target_compile_definitions(mobi PRIVATE
    USE_XMLWRITER
    USE_MINIZ
)

# JNI bridge
add_library(bookfly_mobi SHARED
    mobi_jni.c
)

target_include_directories(bookfly_mobi PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/libmobi/src
)

find_library(log-lib log)

target_link_libraries(bookfly_mobi
    mobi
    ${log-lib}
)
