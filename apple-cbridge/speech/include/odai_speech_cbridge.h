//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_SPEECH_CBRIDGE_H
#define ODAI_SPEECH_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef void *odai_speech_handle_t;

typedef void (*odai_speech_availability_cb)(
    void *ctx,
    const char *backend_id,
    int32_t status,
    int32_t unavailable_reason,
    const char *min_os,
    int32_t offline
);

typedef void (*odai_speech_tts_cb)(
    void *ctx,
    const char *backend_id,
    const char *voice_id,
    int32_t error_code,
    int32_t unavailable_reason,
    const char *error_detail
);

typedef void (*odai_speech_asr_cb)(
    void *ctx,
    const char *backend_id,
    const char *transcript,
    int32_t has_confidence,
    float confidence,
    int32_t error_code,
    int32_t unavailable_reason,
    const char *error_detail
);

typedef void (*odai_speech_void_cb)(void *ctx);

odai_speech_handle_t odai_speech_create_default(const char *default_asr_locale);
void odai_speech_destroy(odai_speech_handle_t handle);
void odai_speech_tts_availability(odai_speech_handle_t handle, void *ctx, odai_speech_availability_cb cb);
void odai_speech_asr_availability(odai_speech_handle_t handle, void *ctx, odai_speech_availability_cb cb);
void odai_speech_speak(
    odai_speech_handle_t handle,
    const char *text,
    const char *locale,
    const char *voice_id,
    void *ctx,
    odai_speech_tts_cb cb
);
void odai_speech_recognize_file(
    odai_speech_handle_t handle,
    const char *audio_path,
    const char *locale,
    void *ctx,
    odai_speech_asr_cb cb
);
void odai_speech_recognize_microphone(
    odai_speech_handle_t handle,
    const char *locale,
    void *ctx,
    odai_speech_asr_cb cb
);
void odai_speech_finish_microphone(odai_speech_handle_t handle);
void odai_speech_cancel_active(odai_speech_handle_t handle);
void odai_speech_close(odai_speech_handle_t handle, void *ctx, odai_speech_void_cb cb);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_SPEECH_CBRIDGE_H */
