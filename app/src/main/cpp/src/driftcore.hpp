#pragma once

#include <cstddef>
#include <cstdint>

namespace dm {

int dm_init();
void dm_shutdown();
bool dm_is_initialized();

// ClockSync (CLOCK_BOOTTIME <-> CLOCK_MONOTONIC)
void clock_sync_update(int64_t mono_a, int64_t boot_e, int64_t mono_b);
int64_t clock_sync_boot_to_mono(int64_t boot_ns);
int64_t clock_sync_offset_ns();
float clock_sync_drift_ppm();
void clock_sync_reset();

// Network Tier A fd harvest + EDCA DSCP + Thread Census + ADPF
struct NetTuneReport {
    int32_t fdFound;
    int32_t rcvbufRequested;
    int32_t rcvbufActual;
    int32_t threadCensusCount;
    bool tosSet;
    bool tclassSet;
    bool prioSet;
    bool rcvbufSet;
    bool busyPollSet;
    bool adpfActive;
};

int find_ice_udp_fd(uint16_t localPort);
bool tune_fd_direct(int fd, bool enableDscp, NetTuneReport& out);
NetTuneReport tune_ice_socket(uint16_t localPort, bool enableDscp, bool enableAdpf);
int collect_webrtc_and_drift_tids(int32_t* outTids, int32_t maxTids);

} // namespace dm
