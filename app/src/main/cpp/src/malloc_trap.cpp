#include "malloc_trap.hpp"

#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <new>

namespace dm {

static std::atomic<bool> g_trap_armed{false};
static std::atomic<size_t> g_violations{0};

void malloc_trap_arm() {
    g_trap_armed.store(true, std::memory_order_release);
}

void malloc_trap_disarm() {
    g_trap_armed.store(false, std::memory_order_release);
}

bool malloc_trap_is_armed() {
    return g_trap_armed.load(std::memory_order_acquire);
}

size_t malloc_trap_violations() {
    return g_violations.load(std::memory_order_acquire);
}

} // namespace dm

#if defined(DM_MALLOC_TRAP) && defined(__linux__) && !defined(__ANDROID__)
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <dlfcn.h>

namespace {
using malloc_fn = void* (*)(size_t);
using calloc_fn = void* (*)(size_t, size_t);
using realloc_fn = void* (*)(void*, size_t);
using free_fn = void (*)(void*);

static unsigned char g_boot_buf[4096];
static size_t g_boot_off = 0;
static thread_local bool t_in_hook = false;

static malloc_fn real_malloc() {
    static malloc_fn fn = reinterpret_cast<malloc_fn>(dlsym(RTLD_NEXT, "malloc"));
    return fn;
}
static calloc_fn real_calloc() {
    static calloc_fn fn = reinterpret_cast<calloc_fn>(dlsym(RTLD_NEXT, "calloc"));
    return fn;
}
static realloc_fn real_realloc() {
    static realloc_fn fn = reinterpret_cast<realloc_fn>(dlsym(RTLD_NEXT, "realloc"));
    return fn;
}
static free_fn real_free() {
    static free_fn fn = reinterpret_cast<free_fn>(dlsym(RTLD_NEXT, "free"));
    return fn;
}

static void record_violation(const char* op, size_t sz) {
    if (dm::malloc_trap_is_armed()) {
        dm::g_violations.fetch_add(1, std::memory_order_relaxed);
        std::fprintf(stderr, "FATAL [DM_MALLOC_TRAP]: %s(%zu) after dm_init()\n", op, sz);
        std::abort();
    }
}
} // namespace

extern "C" void* malloc(size_t size) {
    if (t_in_hook) {
        size_t aligned = (size + 15u) & ~size_t(15u);
        if (g_boot_off + aligned <= sizeof(g_boot_buf)) {
            void* p = g_boot_buf + g_boot_off;
            g_boot_off += aligned;
            return p;
        }
        return nullptr;
    }
    t_in_hook = true;
    auto fn = real_malloc();
    t_in_hook = false;
    record_violation("malloc", size);
    return fn ? fn(size) : nullptr;
}

extern "C" void* calloc(size_t nmemb, size_t size) {
    if (t_in_hook) {
        size_t total = nmemb * size;
        size_t aligned = (total + 15u) & ~size_t(15u);
        if (g_boot_off + aligned <= sizeof(g_boot_buf)) {
            void* p = g_boot_buf + g_boot_off;
            g_boot_off += aligned;
            for (size_t i = 0; i < aligned; ++i) static_cast<unsigned char*>(p)[i] = 0;
            return p;
        }
        return nullptr;
    }
    t_in_hook = true;
    auto fn = real_calloc();
    t_in_hook = false;
    record_violation("calloc", nmemb * size);
    return fn ? fn(nmemb, size) : nullptr;
}

extern "C" void* realloc(void* ptr, size_t size) {
    if (ptr >= g_boot_buf && ptr < g_boot_buf + sizeof(g_boot_buf)) {
        return malloc(size);
    }
    t_in_hook = true;
    auto fn = real_realloc();
    t_in_hook = false;
    record_violation("realloc", size);
    return fn ? fn(ptr, size) : nullptr;
}

extern "C" void free(void* ptr) {
    if (!ptr) return;
    if (ptr >= g_boot_buf && ptr < g_boot_buf + sizeof(g_boot_buf)) return;
    t_in_hook = true;
    auto fn = real_free();
    t_in_hook = false;
    if (fn) fn(ptr);
}

void* operator new(size_t size) {
    record_violation("operator new", size);
    void* p = std::malloc(size);
    if (!p) std::abort();
    return p;
}

void* operator new[](size_t size) {
    record_violation("operator new[]", size);
    void* p = std::malloc(size);
    if (!p) std::abort();
    return p;
}

void operator delete(void* ptr) noexcept { std::free(ptr); }
void operator delete[](void* ptr) noexcept { std::free(ptr); }
void operator delete(void* ptr, size_t) noexcept { std::free(ptr); }
void operator delete[](void* ptr, size_t) noexcept { std::free(ptr); }
#endif
