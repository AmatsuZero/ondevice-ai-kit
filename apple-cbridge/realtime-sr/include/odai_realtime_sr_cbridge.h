//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_REALTIME_SR_CBRIDGE_H
#define ODAI_REALTIME_SR_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    ODAI_REALTIME_SR_SHADER_CUNNY = 0,
    ODAI_REALTIME_SR_SHADER_SPATIAL = 1
};

typedef struct {
    int32_t system_available;
    int32_t system_unavailable_reason; /* -1 none, 0 requiresOS, 3 unsupportedDevice */
    int32_t cunny_available;
    int32_t cunny_unavailable_reason;
    int32_t spatial_available;
    int32_t spatial_unavailable_reason;
} odai_realtime_sr_probe_t;

/** Probes Metal device and iOS 26+ VideoToolbox realtime 2x SR availability. */
odai_realtime_sr_probe_t odai_realtime_sr_probe(void);

/** Returns embedded Metal shader source (null-terminated static UTF-8 string). */
const char *odai_realtime_sr_shader_source(int32_t shader_kind);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_REALTIME_SR_CBRIDGE_H */
