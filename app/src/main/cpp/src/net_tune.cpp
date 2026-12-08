#include "driftcore.hpp"

#include <arpa/inet.h>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <dlfcn.h>
#include <netinet/in.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <unistd.h>

#ifdef __ANDROID__
#include <android/log.h>
#define DM_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "driftcore", __VA_ARGS__)
#else
#define DM_LOGI(...) ((void)0)
#endif

namespace dm {

namespace {

static bool contains_ci(const char* hay, const char* needle) {
    if (!hay || !needle) return false;
    size_t nlen = std::strlen(needle);
    if (nlen == 0) return true;
    for (const char* p = hay; *p; ++p) {
        size_t i = 0;
        while (i < nlen && p[i]) {
            char a = p[i];
            char b = needle[i];
            if (a >= 'A' && a <= 'Z') a = static_cast<char>(a - 'A' + 'a');
            if (b >= 'A' && b <= 'Z') b = static_cast<char>(b - 'A' + 'a');
            if (a != b) break;
            ++i;
        }
        if (i == nlen) return true;
    }
    return false;
}

static bool try_set_int(
    int fd,
    int level,
    int opt,
    int val,
    const char* name,
    int* outReadback = nullptr,
    bool acceptGte = false
) {
    (void)name;
    if (setsockopt(fd, level, opt, &val, sizeof(val)) != 0) {
        DM_LOGI("sockopt %s(%d) failed: errno=%d", name, val, errno);
        return false;
    }
    int rb = 0;
    socklen_t rl = sizeof(rb);
    if (getsockopt(fd, level, opt, &rb, &rl) != 0) {
        DM_LOGI("getsockopt %s failed: errno=%d", name, errno);
        return false;
    }
    if (outReadback) *outReadback = rb;
    return acceptGte ? (rb >= val) : (rb == val);
}

#ifdef __ANDROID__
struct APerformanceHintManager;
struct APerformanceHintSession;
using FnGetMgr = APerformanceHintManager* (*)();
using FnCreateSess = APerformanceHintSession* (*)(APerformanceHintManager*, const int32_t*, size_t, int64_t);
using FnSetThreads = int (*)(APerformanceHintSession*, const int32_t*, size_t);
using FnCloseSess = void (*)(APerformanceHintSession*);

static APerformanceHintSession* g_adpfSession = nullptr;

static bool apply_adpf_census(const int32_t* tids, int32_t count) {
    if (count <= 0) return false;
    void* lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) return false;
    auto fnGetMgr = reinterpret_cast<FnGetMgr>(dlsym(lib, "APerformanceHint_getManager"));
    auto fnCreate = reinterpret_cast<FnCreateSess>(dlsym(lib, "APerformanceHint_createSession"));
    auto fnSetThreads = reinterpret_cast<FnSetThreads>(dlsym(lib, "APerformanceHint_setThreads"));
    auto fnClose = reinterpret_cast<FnCloseSess>(dlsym(lib, "APerformanceHint_closeSession"));
    if (!fnGetMgr || !fnCreate) return false;

    APerformanceHintManager* mgr = fnGetMgr();
    if (!mgr) return false;

    if (g_adpfSession && fnSetThreads) {
        if (fnSetThreads(g_adpfSession, tids, static_cast<size_t>(count)) == 0) {
            return true;
        }
    }
    if (g_adpfSession && fnClose) {
        fnClose(g_adpfSession);
        g_adpfSession = nullptr;
    }
    g_adpfSession = fnCreate(mgr, tids, static_cast<size_t>(count), 8000000LL);
    return g_adpfSession != nullptr;
}
#endif

} // namespace

int find_ice_udp_fd(uint16_t localPort) {
    if (localPort == 0) return -1;
    DIR* d = opendir("/proc/self/fd");
    if (!d) return -1;
    int best = -1;
    while (dirent* e = readdir(d)) {
        if (e->d_name[0] == '.') continue;
        int fd = std::atoi(e->d_name);
        if (fd <= 2) continue;
        int type = 0;
        socklen_t tl = sizeof(type);
        if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &tl) != 0 || type != SOCK_DGRAM) continue;
        sockaddr_storage ss{};
        socklen_t sl = sizeof(ss);
        if (getsockname(fd, reinterpret_cast<sockaddr*>(&ss), &sl) != 0) continue;
        uint16_t port = 0;
        if (ss.ss_family == AF_INET) {
            port = ntohs(reinterpret_cast<sockaddr_in*>(&ss)->sin_port);
        } else if (ss.ss_family == AF_INET6) {
            port = ntohs(reinterpret_cast<sockaddr_in6*>(&ss)->sin6_port);
        }
        if (port == localPort) {
            best = fd;
            break;
        }
    }
    closedir(d);
    return best;
}

bool tune_fd_direct(int fd, bool enableDscp, NetTuneReport& out) {
    out.fdFound = fd;
    if (fd < 0) return false;

    sockaddr_storage ss{};
    socklen_t sl = sizeof(ss);
    if (getsockname(fd, reinterpret_cast<sockaddr*>(&ss), &sl) != 0) return false;

    const int dscpVal = enableDscp ? 0xB8 : 0x00;
    const int prioVal = enableDscp ? 6 : 0;
    const int rcvReq = 1 << 20;
    out.rcvbufRequested = rcvReq;

    if (ss.ss_family == AF_INET6) {
        out.tclassSet = try_set_int(fd, IPPROTO_IPV6, IPV6_TCLASS, dscpVal, "IPV6_TCLASS");
    }
    if (ss.ss_family == AF_INET || ss.ss_family == AF_INET6) {
        out.tosSet = try_set_int(fd, IPPROTO_IP, IP_TOS, dscpVal, "IP_TOS");
    }
    out.prioSet = try_set_int(fd, SOL_SOCKET, SO_PRIORITY, prioVal, "SO_PRIORITY");
    out.rcvbufSet = try_set_int(fd, SOL_SOCKET, SO_RCVBUF, rcvReq, "SO_RCVBUF", &out.rcvbufActual, true);
#ifdef SO_BUSY_POLL
    out.busyPollSet = try_set_int(fd, SOL_SOCKET, SO_BUSY_POLL, enableDscp ? 50 : 0, "SO_BUSY_POLL");
#else
    out.busyPollSet = false;
#endif
    return out.tosSet || out.tclassSet || out.prioSet || out.rcvbufSet;
}

int collect_webrtc_and_drift_tids(int32_t* outTids, int32_t maxTids) {
    if (!outTids || maxTids <= 0) return 0;
    DIR* d = opendir("/proc/self/task");
    if (!d) return 0;

    int count = 0;
    char path[128]{};
    char comm[64]{};
    while (dirent* e = readdir(d)) {
        if (e->d_name[0] == '.') continue;
        int tid = std::atoi(e->d_name);
        if (tid <= 0) continue;

        std::snprintf(path, sizeof(path), "/proc/self/task/%d/comm", tid);
        FILE* f = std::fopen(path, "r");
        if (!f) continue;
        std::memset(comm, 0, sizeof(comm));
        if (std::fgets(comm, sizeof(comm), f)) {
            if (contains_ci(comm, "network") ||
                contains_ci(comm, "worker") ||
                contains_ci(comm, "signal") ||
                contains_ci(comm, "drift")) {
                outTids[count++] = static_cast<int32_t>(tid);
                if (count >= maxTids) {
                    std::fclose(f);
                    break;
                }
            }
        }
        std::fclose(f);
    }
    closedir(d);
    return count;
}

NetTuneReport tune_ice_socket(uint16_t localPort, bool enableDscp, bool enableAdpf) {
    NetTuneReport rep{};
    rep.fdFound = -1;

    int fd = find_ice_udp_fd(localPort);
    if (fd >= 0) {
        tune_fd_direct(fd, enableDscp, rep);
    } else {
        DM_LOGI("fd harvest: no UDP socket matched port %u", static_cast<unsigned>(localPort));
    }

    int32_t tids[32]{};
    int nTids = collect_webrtc_and_drift_tids(tids, 32);
    rep.threadCensusCount = nTids;

    struct rlimit rl{};
    if (getrlimit(RLIMIT_NICE, &rl) == 0 && rl.rlim_cur > 20) {
        for (int i = 0; i < nTids; ++i) {
            setpriority(PRIO_PROCESS, static_cast<id_t>(tids[i]), -4);
        }
    }
    prctl(PR_SET_TIMERSLACK, 1000, 0, 0, 0);

#ifdef __ANDROID__
    if (enableAdpf && nTids > 0) {
        rep.adpfActive = apply_adpf_census(tids, nTids);
    }
#else
    (void)enableAdpf;
    rep.adpfActive = false;
#endif
    return rep;
}

} // namespace dm
