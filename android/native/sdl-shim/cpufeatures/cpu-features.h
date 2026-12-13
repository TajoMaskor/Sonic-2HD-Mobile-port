#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef enum {
    ANDROID_CPU_FAMILY_UNKNOWN = 0,
    ANDROID_CPU_FAMILY_ARM,
    ANDROID_CPU_FAMILY_ARM64,
    ANDROID_CPU_FAMILY_X86,
    ANDROID_CPU_FAMILY_X86_64,
    ANDROID_CPU_FAMILY_MIPS,
    ANDROID_CPU_FAMILY_ARM64_EXTRAS = 16
} AndroidCpuFamily;
typedef enum {
    ANDROID_CPU_ARM_FEATURE_NEON = (1 << 0),
    ANDROID_CPU_ARM_FEATURE_AES = (1 << 1),
    ANDROID_CPU_ARM_FEATURE_PMULL = (1 << 2),
    ANDROID_CPU_ARM_FEATURE_SHA1 = (1 << 3),
    ANDROID_CPU_ARM_FEATURE_SHA2 = (1 << 4),
    ANDROID_CPU_ARM_FEATURE_CRC32 = (1 << 5)
} AndroidCpuArmFeature;
AndroidCpuFamily android_getCpuFamily(void);
uint64_t android_getCpuFeatures(void);
uint32_t android_getCpuCount(void);
#ifdef __cplusplus
}
#endif
