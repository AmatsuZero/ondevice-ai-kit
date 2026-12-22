//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_VIDEO_CUNNY_CBRIDGE_H
#define ODAI_VIDEO_CUNNY_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void *odai_cunny_handle_t;
typedef void *odai_cunny_task_t;
typedef void *odai_cunny_lease_t;

typedef void (*odai_cunny_availability_cb)(
    void *ctx,
    int32_t status,
    int32_t unavailable_reason,
    const char *min_os
);

typedef void (*odai_cunny_progress_cb)(
    void *ctx,
    int32_t completed_frames,
    int32_t total_frames
);

typedef void (*odai_cunny_result_cb)(
    void *ctx,
    odai_cunny_lease_t lease,
    const char *output_path,
    int32_t width,
    int32_t height,
    int32_t frame_count,
    double duration_seconds,
    int32_t audio_track_count,
    int32_t error_code,
    int32_t unavailable_reason,
    const char *error_detail
);

typedef void (*odai_cunny_void_cb)(
    void *ctx,
    int32_t error_code,
    const char *error_detail
);

odai_cunny_handle_t odai_video_cunny_create(const char *output_dir);
void odai_video_cunny_destroy(odai_cunny_handle_t handle);
void odai_video_cunny_availability(
    odai_cunny_handle_t handle,
    void *ctx,
    odai_cunny_availability_cb cb
);
odai_cunny_task_t odai_video_cunny_process(
    odai_cunny_handle_t handle,
    const char *input_path,
    int32_t scale_factor,
    int32_t audio_policy,
    void *ctx,
    odai_cunny_progress_cb progress_cb,
    odai_cunny_result_cb result_cb
);
void odai_video_cunny_task_cancel(odai_cunny_task_t task);
void odai_video_cunny_task_destroy(odai_cunny_task_t task);
void odai_video_cunny_lease_release(
    odai_cunny_lease_t lease,
    void *ctx,
    odai_cunny_void_cb cb
);
void odai_video_cunny_lease_destroy(odai_cunny_lease_t lease);
void odai_video_cunny_close(
    odai_cunny_handle_t handle,
    void *ctx,
    odai_cunny_void_cb cb
);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_VIDEO_CUNNY_CBRIDGE_H */
