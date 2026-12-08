#include "driftcore.hpp"

#ifdef __ANDROID__
#include <jni.h>

namespace {

static jint jniInit(JNIEnv*, jclass) {
    return dm::dm_init();
}

static void jniShutdown(JNIEnv*, jclass) {
    dm::dm_shutdown();
}

static jboolean jniIsReady(JNIEnv*, jclass) {
    return dm::dm_is_initialized() ? JNI_TRUE : JNI_FALSE;
}

static void jniClockSyncUpdate(JNIEnv*, jclass, jlong monoA, jlong bootE, jlong monoB) {
    dm::clock_sync_update(monoA, bootE, monoB);
}

static jlong jniBootToMono(JNIEnv*, jclass, jlong bootNs) {
    return dm::clock_sync_boot_to_mono(bootNs);
}

static jlong jniClockOffsetNs(JNIEnv*, jclass) {
    return dm::clock_sync_offset_ns();
}

static jintArray jniTuneIceNetwork(JNIEnv* env, jclass, jint localPort, jboolean enableDscp, jboolean enableAdpf) {
    dm::NetTuneReport rep = dm::tune_ice_socket(
        static_cast<uint16_t>(localPort & 0xFFFF),
        enableDscp == JNI_TRUE,
        enableAdpf == JNI_TRUE
    );
    jintArray arr = env->NewIntArray(8);
    if (!arr) return nullptr;
    jint vals[8] = {
        rep.fdFound,
        rep.rcvbufActual,
        rep.threadCensusCount,
        rep.tosSet ? 1 : 0,
        rep.tclassSet ? 1 : 0,
        rep.prioSet ? 1 : 0,
        rep.rcvbufSet ? 1 : 0,
        rep.adpfActive ? 1 : 0
    };
    env->SetIntArrayRegion(arr, 0, 8, vals);
    return arr;
}

static const JNINativeMethod kMethods[] = {
    {"nativeInit", "()I", reinterpret_cast<void*>(jniInit)},
    {"nativeShutdown", "()V", reinterpret_cast<void*>(jniShutdown)},
    {"nativeIsReady", "()Z", reinterpret_cast<void*>(jniIsReady)},
    {"nativeClockSyncUpdate", "(JJJ)V", reinterpret_cast<void*>(jniClockSyncUpdate)},
    {"nativeBootToMono", "(J)J", reinterpret_cast<void*>(jniBootToMono)},
    {"nativeClockOffsetNs", "()J", reinterpret_cast<void*>(jniClockOffsetNs)},
    {"nativeTuneIceNetwork", "(IZZ)[I", reinterpret_cast<void*>(jniTuneIceNetwork)}
};

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = env->FindClass("com/driftmode/latency/NativeCore");
    if (!cls) return JNI_ERR;
    if (env->RegisterNatives(cls, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) < 0) return JNI_ERR;
    return JNI_VERSION_1_6;
}
#endif
