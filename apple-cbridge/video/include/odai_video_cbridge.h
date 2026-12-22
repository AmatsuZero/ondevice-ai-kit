//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_VIDEO_CBRIDGE_H
#define ODAI_VIDEO_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void *odai_video_handle_t;
typedef void *odai_video_task_t;
typedef void *odai_video_lease_t;

enum {
    ODAI_VIDEO_PROVIDER_SYSTEM = 0,
    ODAI_VIDEO_PROVIDER_MODEL = 1,
    ODAI_VIDEO_PROVIDER_SHADER = 2
};

enum {
    ODAI_VIDEO_STATUS_AVAILABLE = 0,
    ODAI_VIDEO_STATUS_UNAVAILABLE = 1,
    ODAI_VIDEO_STATUS_REQUIRES_ASSETS = 2
};

enum {
    ODAI_VIDEO_REASON_NONE = -1,
    ODAI_VIDEO_REASON_REQUIRES_OS_VERSION = 0,
    ODAI_VIDEO_REASON_BACKEND_NOT_LINKED = 1,
    ODAI_VIDEO_REASON_PERMISSION_DENIED = 2,
    ODAI_VIDEO_REASON_UNSUPPORTED_DEVICE = 3,
    ODAI_VIDEO_REASON_MISSING_ASSETS = 4,
    ODAI_VIDEO_REASON_CLOSED = 5
};

enum {
    ODAI_VIDEO_AUDIO_PRESERVE = 0,
    ODAI_VIDEO_AUDIO_DISCARD = 1
};

enum {
    ODAI_VIDEO_OK = 0,
    ODAI_VIDEO_ERR_CANCELLED = 1,
    ODAI_VIDEO_ERR_CLOSED = 2,
    ODAI_VIDEO_ERR_BUSY = 3,
    ODAI_VIDEO_ERR_INVALID_INPUT = 4,
    ODAI_VIDEO_ERR_BACKEND_NOT_REGISTERED = 5,
    ODAI_VIDEO_ERR_BACKEND_UNAVAILABLE = 6,
    ODAI_VIDEO_ERR_UNSUPPORTED_SCALE_FACTOR = 7,
    ODAI_VIDEO_ERR_UNSUPPORTED_AUDIO_POLICY = 8,
    ODAI_VIDEO_ERR_PLATFORM = 9
};

typedef struct {
    const char *backend_id;
    const char *engine_family;
    int32_t provider_kind;
    int32_t status;
    int32_t unavailable_reason;
    const char *min_os;
    int32_t offline;
    int32_t scale_factors[8];
    int32_t scale_factor_count;
    int32_t supports_preserve_audio;
    int32_t supports_discard_audio;
} odai_video_backend_info_t;

typedef void (*odai_video_backends_cb)(
    void *ctx,
    const odai_video_backend_info_t *backends,
    int32_t count,
    int32_t error_code,
    const char *error_detail
);

typedef void (*odai_video_progress_cb)(
    void *ctx,
    int32_t completed_frames,
    int32_t total_frames
);

typedef void (*odai_video_result_cb)(
    void *ctx,
    odai_video_lease_t lease,
    const char *output_path,
    const char *backend_id,
    int32_t width,
    int32_t height,
    int32_t frame_count,
    double duration_seconds,
    int32_t audio_track_count,
    int32_t error_code,
    int32_t unavailable_reason,
    const char *error_detail
);

typedef void (*odai_video_void_cb)(
    void *ctx,
    int32_t error_code,
    const char *error_detail
);

odai_video_handle_t odai_video_create_default(void);
void odai_video_destroy(odai_video_handle_t handle);

void odai_video_list_backends(
    odai_video_handle_t handle,
    void *ctx,
    odai_video_backends_cb cb
);

odai_video_task_t odai_video_process(
    odai_video_handle_t handle,
    const char *input_path,
    int32_t scale_factor,
    int32_t audio_policy,
    const char *explicit_backend_id,
    void *ctx,
    odai_video_progress_cb progress_cb,
    odai_video_result_cb result_cb
);

void odai_video_task_cancel(odai_video_task_t task);
void odai_video_task_destroy(odai_video_task_t task);

void odai_video_lease_release(
    odai_video_lease_t lease,
    void *ctx,
    odai_video_void_cb cb
);
void odai_video_lease_destroy(odai_video_lease_t lease);

void odai_video_close(
    odai_video_handle_t handle,
    void *ctx,
    odai_video_void_cb cb
);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_VIDEO_CBRIDGE_H */
