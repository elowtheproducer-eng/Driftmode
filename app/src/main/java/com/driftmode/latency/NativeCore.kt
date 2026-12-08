package com.driftmode.latency

/**
 * JNI bridge to native C++20 `libdriftcore.so` for socket DSCP/ADPF tuning & ClockSync,
 * with silent Kotlin fallback when running in JVM unit tests.
 */
object NativeCore {
    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    @Volatile
    var isNativeReady: Boolean = false
        private set

    private val fbClockSync = ClockSync()

    init {
        isNativeLoaded = try {
            System.loadLibrary("driftcore")
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun initCore(): Boolean {
        fbClockSync.reset()
        isNativeReady = if (isNativeLoaded) {
            try {
                nativeInit() == 0 && nativeIsReady()
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        return isNativeReady
    }

    fun shutdownCore() {
        if (isNativeLoaded && isNativeReady) {
            runCatching { nativeShutdown() }
        }
        isNativeReady = false
    }

    fun clockSyncUpdate(monoANs: Long, bootENs: Long, monoBNs: Long) {
        if (isNativeReady) {
            nativeClockSyncUpdate(monoANs, bootENs, monoBNs)
        } else {
            fbClockSync.update(monoANs, bootENs, monoBNs)
        }
    }

    fun bootToMono(bootNs: Long): Long {
        return if (isNativeReady) nativeBootToMono(bootNs) else fbClockSync.bootToMono(bootNs)
    }

    fun clockOffsetNs(): Long {
        return if (isNativeReady) nativeClockOffsetNs() else fbClockSync.offsetNs
    }

    /**
     * Returns [fdFound, rcvbufActual, threadCensusCount, tosSet, tclassSet, prioSet, rcvbufSet, adpfActive]
     * or null when native core is unavailable.
     */
    fun tuneIceNetwork(localPort: Int, enableDscp: Boolean, enableAdpf: Boolean): IntArray? {
        if (!isNativeLoaded) return null
        if (!isNativeReady) initCore()
        if (!isNativeReady) return null
        return try {
            nativeTuneIceNetwork(localPort, enableDscp, enableAdpf)
        } catch (_: Throwable) {
            null
        }
    }

    private external fun nativeInit(): Int
    private external fun nativeShutdown()
    private external fun nativeIsReady(): Boolean
    private external fun nativeClockSyncUpdate(monoA: Long, bootE: Long, monoB: Long)
    private external fun nativeBootToMono(bootNs: Long): Long
    private external fun nativeClockOffsetNs(): Long
    private external fun nativeTuneIceNetwork(localPort: Int, enableDscp: Boolean, enableAdpf: Boolean): IntArray?
}
