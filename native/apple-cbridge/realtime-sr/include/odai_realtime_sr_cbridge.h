//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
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

/**
 * Returns 1 when iOS 26+ VideoToolbox low-latency 2x SR supports the given frame dimensions
 * on the current device (real iOS 26+ hardware only). Returns 0 if either dimension is below 2,
 * on simulator or OS < 26, or for unsupported sizes.
 */
int32_t odai_realtime_sr_vt_supports_size(int32_t width, int32_t height);

/**
 * Creates a reusable iOS 26+ VideoToolbox low-latency 2x SR session for the given dimensions.
 * Returns NULL when unsupported (simulator, OS < 26, or unsupported frame size).
 */
void *odai_realtime_sr_vt_create(int32_t width, int32_t height);

/**
 * Processes one IOSurface-backed NV12 CVPixelBufferRef synchronously on the caller's worker queue.
 * On success returns 1 and stores a +1 retained 32BGRA CVPixelBufferRef in *out_bgra_buffer.
 * On failure or timeout returns 0 and leaves *out_bgra_buffer as NULL.
 */
int32_t odai_realtime_sr_vt_process(
    void *handle,
    const void *input_cv_pixel_buffer,
    int64_t timestamp_ns,
    int32_t timeout_ms,
    void **out_bgra_buffer
);

/** Releases a handle created by odai_realtime_sr_vt_create. Safe to call with NULL. */
void odai_realtime_sr_vt_destroy(void *handle);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_REALTIME_SR_CBRIDGE_H */
