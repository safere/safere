# Copyright (c) 2025 Eddie Aftandilian. Licensed under the MIT License.
# See LICENSE file in the project root for details.

cmake_minimum_required(VERSION 3.22)
project(native_regex_benchmarks C CXX)

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/compilers.txt"
  "C compiler: ${CMAKE_C_COMPILER_ID} ${CMAKE_C_COMPILER_VERSION}\n"
  "C++ compiler: ${CMAKE_CXX_COMPILER_ID} ${CMAKE_CXX_COMPILER_VERSION}\n")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Detect optional platform-specific heap accounting support.
include(CheckCXXSymbolExists)
check_cxx_symbol_exists(mallinfo2 "malloc.h" SAFERE_HAVE_MALLINFO2)

# Fetch dependencies.
include(FetchContent)

# Disable install targets for dependencies (we only need to build them).
set(ABSL_ENABLE_INSTALL OFF CACHE BOOL "" FORCE)
set(RE2_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(PCRE2_BUILD_PCRE2_8 ON CACHE BOOL "" FORCE)
set(PCRE2_BUILD_PCRE2_16 OFF CACHE BOOL "" FORCE)
set(PCRE2_BUILD_PCRE2_32 OFF CACHE BOOL "" FORCE)
set(PCRE2_BUILD_PCRE2GREP OFF CACHE BOOL "" FORCE)
set(PCRE2_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(PCRE2_SUPPORT_JIT ON CACHE BOOL "" FORCE)

FetchContent_Declare(
  re2
  GIT_REPOSITORY https://github.com/google/re2.git
  GIT_TAG        2026-12-08
)

# RE2 requires Abseil.
FetchContent_Declare(
  abseil-cpp
  GIT_REPOSITORY https://github.com/abseil/abseil-cpp.git
  GIT_TAG        20250814.2
)

FetchContent_Declare(
  pcre2
  GIT_REPOSITORY https://github.com/PCRE2Project/pcre2.git
  GIT_TAG        pcre2-10.47
)

# JSON parser (header-only).
FetchContent_Declare(
  json
  GIT_REPOSITORY https://github.com/nlohmann/json.git
  GIT_TAG        v3.11.3
)

# Suppress install(EXPORT) errors from RE2.
set(CMAKE_SKIP_INSTALL_RULES ON)

FetchContent_MakeAvailable(abseil-cpp re2 pcre2 json)

add_executable(re2_benchmark native_regex_benchmark.cc)
target_link_libraries(re2_benchmark re2::re2 nlohmann_json::nlohmann_json)

add_executable(re2_memory_benchmark native_regex_benchmark.cc re2_memory.cc)
target_compile_definitions(re2_memory_benchmark PRIVATE SAFERE_RE2_MEMORY)
target_link_libraries(re2_memory_benchmark re2::re2 nlohmann_json::nlohmann_json)

add_executable(pcre2_jit_benchmark native_regex_benchmark.cc)
target_compile_definitions(pcre2_jit_benchmark PRIVATE SAFERE_PCRE2_JIT)
target_link_libraries(
  pcre2_jit_benchmark
  pcre2-8-static
  nlohmann_json::nlohmann_json
)

if(SAFERE_HAVE_MALLINFO2)
  target_compile_definitions(re2_benchmark PRIVATE SAFERE_HAVE_MALLINFO2)
  target_compile_definitions(pcre2_jit_benchmark PRIVATE SAFERE_HAVE_MALLINFO2)
endif()

include(CTest)
if(BUILD_TESTING)
  add_test(NAME benchmark_sha256_test
           COMMAND re2_benchmark --sha256-self-test)
  add_test(NAME re2_benchmark_self_test
           COMMAND re2_benchmark --engine-self-test)
  add_test(NAME pcre2_jit_benchmark_self_test
           COMMAND pcre2_jit_benchmark --engine-self-test)
endif()

# Intel Hyperscan's fat runtime requires Linux on x86. Keep its legacy
# CMake policies and compiler flags isolated from the other dependencies.
option(SAFERE_BUILD_HYPERSCAN "Include Hyperscan on Linux x86-64" ON)
if(NOT CMAKE_SYSTEM_NAME STREQUAL "Linux" OR
   NOT CMAKE_SYSTEM_PROCESSOR MATCHES "^(x86_64|amd64|AMD64)$")
  message(STATUS "Skipping Hyperscan: requires Linux x86-64")
elseif(SAFERE_BUILD_HYPERSCAN)
  include(ExternalProject)
  include(CheckCCompilerFlag)
  check_c_compiler_flag("-march=skylake-avx512" HS_AVX512)
  check_c_compiler_flag("-march=icelake-server" HS_VBMI)
  find_program(RAGEL_EXECUTABLE ragel)
  find_path(BOOST_HEADERS boost/version.hpp)
  find_package(OpenSSL QUIET COMPONENTS Crypto)
  if(NOT RAGEL_EXECUTABLE OR NOT BOOST_HEADERS OR NOT OpenSSL_FOUND)
    message(FATAL_ERROR "Hyperscan requires Boost and OpenSSL headers and Ragel "
      "(Ubuntu: sudo apt install libboost-dev libssl-dev ragel)")
  endif()

  set(hs_revision 809f09b611e8da52b377481c14db575bf2625fad) # v5.4.2.1
  # A disconnected build must not reuse a library from a different source revision.
  set(hs_root "${CMAKE_CURRENT_BINARY_DIR}/_deps/hyperscan-${hs_revision}")
  set(hs_library "${hs_root}/build/lib/libhs.a")
  ExternalProject_Add(hyperscan_project
    PREFIX "${hs_root}"
    GIT_REPOSITORY https://github.com/intel/hyperscan.git
    GIT_TAG ${hs_revision}
    UPDATE_DISCONNECTED ${FETCHCONTENT_UPDATES_DISCONNECTED}
    SOURCE_DIR "${hs_root}/source"
    BINARY_DIR "${hs_root}/build"
    CMAKE_ARGS
      -DCMAKE_POLICY_VERSION_MINIMUM=3.5
      -DCMAKE_BUILD_TYPE=Release
      -DCMAKE_C_COMPILER=${CMAKE_C_COMPILER}
      -DCMAKE_CXX_COMPILER=${CMAKE_CXX_COMPILER}
      -DRAGEL=${RAGEL_EXECUTABLE}
      -DBOOST_ROOT=${BOOST_HEADERS}/..
      -DBUILD_SHARED_LIBS=OFF
      -DBUILD_EXAMPLES=OFF
      -DFAT_RUNTIME=ON
      -DBUILD_AVX512:BOOL=${HS_AVX512}
      -DBUILD_AVX512VBMI:BOOL=${HS_VBMI}
    BUILD_COMMAND ${CMAKE_COMMAND} --build <BINARY_DIR> --target hs --parallel 6
    BUILD_BYPRODUCTS "${hs_library}"
    INSTALL_COMMAND ""
  )

  add_executable(hyperscan_benchmark native_regex_benchmark.cc)
  add_dependencies(hyperscan_benchmark hyperscan_project)
  target_compile_definitions(hyperscan_benchmark PRIVATE
    SAFERE_HYPERSCAN SAFERE_HS_REVISION="${hs_revision}")
  target_include_directories(hyperscan_benchmark PRIVATE
    "${hs_root}/source/src" "${hs_root}/build")
  target_link_libraries(hyperscan_benchmark
    "${hs_library}" OpenSSL::Crypto nlohmann_json::nlohmann_json)
  if(BUILD_TESTING)
    add_test(NAME hyperscan_benchmark_self_test
             COMMAND hyperscan_benchmark --engine-self-test)
    add_test(NAME hyperscan_cold_compile_self_test
             COMMAND hyperscan_benchmark --cold-self-test)
  endif()
endif()
