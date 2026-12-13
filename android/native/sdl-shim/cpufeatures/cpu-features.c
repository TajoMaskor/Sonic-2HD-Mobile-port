#include "cpu-features.h"
#include <unistd.h>
AndroidCpuFamily android_getCpuFamily(void) {
#if defined(__aarch64__)
    return ANDROID_CPU_FAMILY_ARM64;
#elif defined(__arm__)
    return ANDROID_CPU_FAMILY_ARM;
#elif defined(__x86_64__)
    return ANDROID_CPU_FAMILY_X86_64;
#else
    return ANDROID_CPU_FAMILY_X86;
#endif
}
uint64_t android_getCpuFeatures(void) {
#if defined(__aarch64__) || defined(__arm__)
    return ANDROID_CPU_ARM_FEATURE_NEON;
#else
    return 0;
#endif
}
uint32_t android_getCpuCount(void) {
    long n = sysconf(_SC_NPROCESSORS_ONLN);
    return n > 0 ? (uint32_t)n : 1;
}
