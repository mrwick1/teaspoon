cmake_minimum_required(VERSION 3.22.1)
project(teaspoon C)

set(PDFIUM ${CMAKE_SOURCE_DIR}/../../../prebuilt/${ANDROID_ABI})
if(NOT EXISTS ${PDFIUM})
    message(FATAL_ERROR "PDFium is missing. Run shared/pdfium/fetch-pdfium.sh first.")
endif()

add_library(pdfium SHARED IMPORTED)
set_target_properties(pdfium PROPERTIES
    IMPORTED_LOCATION ${PDFIUM}/lib/libpdfium.so
    INTERFACE_INCLUDE_DIRECTORIES ${PDFIUM}/include)

add_library(teaspoon SHARED teaspoon.c)
target_compile_options(teaspoon PRIVATE -Wall -Wextra -Werror)
target_link_libraries(teaspoon pdfium jnigraphics m z)

# Phones with memory pages of 16 KB need this, and Google Play refuses an app without it. From NDK 28 it is the default.
target_link_options(teaspoon PRIVATE -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
