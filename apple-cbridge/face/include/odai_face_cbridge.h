//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_FACE_CBRIDGE_H
#define ODAI_FACE_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void *odai_face_handle_t;

typedef struct {
    double x;
    double y;
    double width;
    double height;
    int32_t has_yaw;
    double yaw;
    int32_t has_pitch;
    double pitch;
    int32_t has_roll;
    double roll;
    int32_t has_quality;
    double quality;
    int32_t has_confidence;
    double confidence;
    const char *topology;
    const char *tracking_id;
} odai_face_observation_t;

typedef void (*odai_face_availability_cb)(
    void *ctx,
    const char *backend_id,
    int32_t status,
    int32_t unavailable_reason,
    const char *min_os,
    int32_t offline
);

typedef void (*odai_face_detect_cb)(
    void *ctx,
    const char *frame_id,
    const char *backend_id,
    int32_t oriented_width,
    int32_t oriented_height,
    const odai_face_observation_t *faces,
    int32_t face_count,
    int32_t error_code,
    int32_t unavailable_reason,
    const char *error_detail
);

typedef void (*odai_face_void_cb)(void *ctx);

odai_face_handle_t odai_face_create_default(void);
void odai_face_destroy(odai_face_handle_t handle);
void odai_face_availability(odai_face_handle_t handle, void *ctx, odai_face_availability_cb cb);
void odai_face_detect_file(
    odai_face_handle_t handle,
    const char *image_path,
    int32_t landmarks,
    void *ctx,
    odai_face_detect_cb cb
);
void odai_face_close(odai_face_handle_t handle, void *ctx, odai_face_void_cb cb);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_FACE_CBRIDGE_H */
