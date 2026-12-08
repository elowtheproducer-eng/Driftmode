#include "driftcore.hpp"
#include "malloc_trap.hpp"

#include <arpa/inet.h>
#include <atomic>
#include <cassert>
#include <cstdio>
#include <netinet/in.h>
#include <pthread.h>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>

int main() {
    std::printf("Running test_net_tune...\n");
    assert(dm::dm_init() == 0);
    dm::malloc_trap_disarm();

    int sock = socket(AF_INET, SOCK_DGRAM, 0);
    assert(sock >= 0);

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    assert(bind(sock, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);

    socklen_t alen = sizeof(addr);
    assert(getsockname(sock, reinterpret_cast<sockaddr*>(&addr), &alen) == 0);
    uint16_t port = ntohs(addr.sin_port);
    assert(port > 0);

    int found = dm::find_ice_udp_fd(port);
    assert(found == sock);

    std::atomic<bool> stopThreads{false};
    std::thread netThread([&]() {
        pthread_setname_np(pthread_self(), "network_thread");
        while (!stopThreads.load(std::memory_order_relaxed)) usleep(1000);
    });
    std::thread driftThread([&]() {
        pthread_setname_np(pthread_self(), "drift-input");
        while (!stopThreads.load(std::memory_order_relaxed)) usleep(1000);
    });
    usleep(20000);

    int32_t tids[16]{};
    int census = dm::collect_webrtc_and_drift_tids(tids, 16);
    assert(census >= 2);

    stopThreads.store(true);
    netThread.join();
    driftThread.join();

    dm::malloc_trap_arm();
    dm::NetTuneReport repOn{};
    bool tuned = dm::tune_fd_direct(sock, true, repOn);
    assert(tuned);
    assert(repOn.tosSet);
    assert(repOn.rcvbufActual > 0);
    int tosRb = 0;
    socklen_t tl = sizeof(tosRb);
    assert(getsockopt(sock, IPPROTO_IP, IP_TOS, &tosRb, &tl) == 0);
    assert(tosRb == 0xB8);

    dm::NetTuneReport repOff{};
    assert(dm::tune_fd_direct(sock, false, repOff));
    assert(getsockopt(sock, IPPROTO_IP, IP_TOS, &tosRb, &tl) == 0);
    assert(tosRb == 0x00);
    assert(dm::malloc_trap_violations() == 0);

    dm::malloc_trap_disarm();
    close(sock);
    dm::dm_shutdown();
    std::printf("test_net_tune PASS (port=%u, fd=%d, census=%d, rcvbuf=%d)\n",
                static_cast<unsigned>(port), found, census, repOn.rcvbufActual);
    return 0;
}
