cmake_minimum_required(VERSION 3.22)
project(driftcore LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(DM_HOST_BUILD "Build host test library and executables" OFF)
option(DM_MALLOC_TRAP "Enable post-init malloc/new abort trap" OFF)

set(CMAKE_CXX_FLAGS_RELEASE "-O3 -fno-exceptions -fno-rtti -fvisibility=hidden -fno-math-errno")
if(ANDROID AND ANDROID_ABI STREQUAL "arm64-v8a")
  set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -march=armv8.2-a+fp16+dotprod -mtune=cortex-a715")
  set(CMAKE_INTERPROCEDURAL_OPTIMIZATION_RELEASE ON)
endif()

set(DRIFTCORE_SOURCES
  src/malloc_trap.cpp
  src/clock_sync.cpp
  src/net_tune.cpp
  src/jni_bridge.cpp
)

if(ANDROID)
  add_library(driftcore SHARED ${DRIFTCORE_SOURCES})
  target_link_libraries(driftcore android log)
else()
  add_library(driftcore STATIC ${DRIFTCORE_SOURCES})
  target_link_libraries(driftcore PUBLIC pthread dl)
  if(DM_MALLOC_TRAP)
    target_compile_definitions(driftcore PUBLIC DM_MALLOC_TRAP=1)
  endif()

  enable_testing()
  add_executable(test_net_tune tests/test_net_tune.cpp)
  target_link_libraries(test_net_tune PRIVATE driftcore)
  target_include_directories(test_net_tune PRIVATE src)
  add_test(NAME test_net_tune COMMAND test_net_tune)
endif()
