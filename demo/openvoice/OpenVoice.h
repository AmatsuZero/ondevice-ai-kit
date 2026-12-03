#pragma once
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
// input is a canonical mono PCM16 WAV owned by the demo. Returns 0 on success.
int openvoice_render(const char *assets, const char *input, const char *voice, const char *output);
// reference is a canonical mono PCM16 WAV supplying the 256-dim target voice embedding.
int openvoice_render_reference(const char *assets, const char *reference, const char *input, const char *output);
#ifdef __APPLE__
// The caller owns an empty profile directory for this render and removes it after use.
int openvoice_render_coreml(const char *assets, const char *input, const char *voice, const char *output,
                            const char *profile_directory);
#endif

typedef struct OVStream OVStream;
typedef void (*OVEmit)(void *ctx, const int16_t *pcm, size_t frames);
int openvoice_stream_create(const char *assets, OVStream **out);
int openvoice_stream_begin(OVStream *stream, const char *voice, int input_rate_hz);
int openvoice_stream_push(OVStream *stream, const int16_t *pcm, size_t frames, OVEmit emit, void *ctx);
int openvoice_stream_finish(OVStream *stream, OVEmit emit, void *ctx);
void openvoice_stream_abort(OVStream *stream);
void openvoice_stream_destroy(OVStream *stream);
#ifdef __cplusplus
}
#endif
