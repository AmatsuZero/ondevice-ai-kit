//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_VOICE_EFFECTS_CBRIDGE_H
#define ODAI_VOICE_EFFECTS_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void *odai_voice_effects_handle_t;

enum {
    ODAI_VOICE_PRESET_ORIGINAL = 0,
    ODAI_VOICE_PRESET_HIGH = 1,
    ODAI_VOICE_PRESET_LOW = 2
};

typedef void (*odai_voice_effects_process_cb)(
    void *ctx,
    const char *output_id,
    const char *output_path,
    const char *backend_id,
    int32_t sample_rate,
    int64_t frame_count,
    double duration_seconds,
    int32_t error_code,
    const char *error_detail
);

typedef void (*odai_voice_effects_void_cb)(
    void *ctx,
    int32_t error_code,
    const char *error_detail
);

odai_voice_effects_handle_t odai_voice_effects_create_default(const char *output_dir);
void odai_voice_effects_destroy(odai_voice_effects_handle_t handle);
void odai_voice_effects_process(
    odai_voice_effects_handle_t handle,
    const char *input_path,
    int32_t preset,
    void *ctx,
    odai_voice_effects_process_cb cb
);
void odai_voice_effects_release_output(
    odai_voice_effects_handle_t handle,
    const char *output_id,
    void *ctx,
    odai_voice_effects_void_cb cb
);
void odai_voice_effects_close(
    odai_voice_effects_handle_t handle,
    void *ctx,
    odai_voice_effects_void_cb cb
);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_VOICE_EFFECTS_CBRIDGE_H */
