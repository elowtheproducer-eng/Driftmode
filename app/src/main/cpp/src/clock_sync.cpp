#include "driftcore.hpp"

#include <atomic>
#include <cstdint>

namespace dm {

static std::atomic<bool> g_initialized{false};
static std::atomic<int64_t> g_boot_offset_ns{0};
static std::atomic<int64_t> g_best_bracket_ns{INT64_MAX};
static std::atomic<int64_t> g_first_mono_ns{0};
static std::atomic<int64_t> g_first_offset_ns{0};
static std::atomic<int64_t> g_last_mono_ns{0};
static std::atomic<int64_t> g_last_offset_ns{0};

int dm_init() {
    clock_sync_reset();
    g_initialized.store(true, std::memory_order_release);
    return 0;
}

void dm_shutdown() {
    g_initialized.store(false, std::memory_order_release);
}

bool dm_is_initialized() {
    return g_initialized.load(std::memory_order_acquire);
}

void clock_sync_reset() {
    g_boot_offset_ns.store(0, std::memory_order_relaxed);
    g_best_bracket_ns.store(INT64_MAX, std::memory_order_relaxed);
    g_first_mono_ns.store(0, std::memory_order_relaxed);
    g_first_offset_ns.store(0, std::memory_order_relaxed);
    g_last_mono_ns.store(0, std::memory_order_relaxed);
    g_last_offset_ns.store(0, std::memory_order_relaxed);
}

void clock_sync_update(int64_t mono_a, int64_t boot_e, int64_t mono_b) {
    int64_t bracket = mono_b - mono_a;
    if (bracket < 0) return;
    int64_t mid = mono_a + (bracket / 2);
    int64_t off = boot_e - mid;

    int64_t prev_off = g_boot_offset_ns.load(std::memory_order_relaxed);
    int64_t prev_bracket = g_best_bracket_ns.load(std::memory_order_relaxed);
    int64_t delta = off > prev_off ? (off - prev_off) : (prev_off - off);
    if (prev_bracket == INT64_MAX || bracket <= prev_bracket * 2 || delta > 100000LL) {
        g_boot_offset_ns.store(off, std::memory_order_release);
        if (bracket < prev_bracket) {
            g_best_bracket_ns.store(bracket, std::memory_order_relaxed);
        }
        if (g_first_mono_ns.load(std::memory_order_relaxed) == 0) {
            g_first_mono_ns.store(mid, std::memory_order_relaxed);
            g_first_offset_ns.store(off, std::memory_order_relaxed);
        }
        g_last_mono_ns.store(mid, std::memory_order_relaxed);
        g_last_offset_ns.store(off, std::memory_order_relaxed);
    }
}

int64_t clock_sync_boot_to_mono(int64_t boot_ns) {
    return boot_ns - g_boot_offset_ns.load(std::memory_order_acquire);
}

int64_t clock_sync_offset_ns() {
    return g_boot_offset_ns.load(std::memory_order_acquire);
}

float clock_sync_drift_ppm() {
    int64_t dt = g_last_mono_ns.load(std::memory_order_relaxed) - g_first_mono_ns.load(std::memory_order_relaxed);
    if (dt < 1000000000LL) return 0.0f;
    int64_t doff = g_last_offset_ns.load(std::memory_order_relaxed) - g_first_offset_ns.load(std::memory_order_relaxed);
    return static_cast<float>(static_cast<double>(doff) * 1e6 / static_cast<double>(dt));
}

} // namespace dm
