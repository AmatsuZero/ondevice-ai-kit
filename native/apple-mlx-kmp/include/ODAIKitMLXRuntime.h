/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef ODAI_KIT_MLX_RUNTIME_H
#define ODAI_KIT_MLX_RUNTIME_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * ODAIKitMLXRuntime v1 C ABI
 * --------------------------
 * Version status:
 *   The "_v1" suffix is the ABI version. v1 is the current, frozen ABI of the
 *   optional Apple MLX runtime framework
 *   (ODAIKitMLXRuntime.framework/ODAIKitMLXRuntime). Incompatible changes must
 *   introduce new "_v2" symbols rather than changing "_v1" signatures or
 *   semantics. Swift exports these entry points with @_cdecl("..._v1"); no @c
 *   attribute migration is performed for v1.
 *
 * Additive symbol:
 *   odai_mlx_video_start_v1 is an optional additive v1 entry point introduced
 *   alongside the five original symbols. Older runtime binaries that lack it
 *   remain usable for image operations; callers must resolve it separately and
 *   treat a missing symbol as "video unsupported".
 *
 * Process lifetime image:
 *   The framework image is resolved with dlopen(RTLD_NOW | RTLD_LOCAL) and,
 *   retained for the rest of the process once dlopen succeeds, including if
 *   symbol resolution fails. The SDK caches the first load result.
 *
 * No structure today:
 *   v1 exposes no C struct layout and no structured configuration object.
 *   Runtime and operation handles are opaque void * tokens, and all inputs are
 *   positional scalars or borrowed UTF-8 strings.
 *
 * Null transfers no context:
 *   Passing NULL model_source to odai_mlx_runtime_create_v1 returns NULL;
 *   passing NULL runtime or NULL done to odai_mlx_operation_start_v1 or
 *   odai_mlx_video_start_v1 returns NULL. In these cases no callback is
 *   scheduled, no ctx is borrowed, and no ownership is transferred. ctx itself
 *   may be NULL (no caller context) and update may be NULL (no streaming
 *   updates), but done is required whenever a non-NULL operation handle is
 *   returned.
 *
 * Arguments are copied before start returns:
 *   model_source is copied by runtime_create before it returns; image (or
 *   video_path) and prompt are copied by operation_start (or video_start)
 *   before it returns. Callers only need to keep those buffers valid until the
 *   corresponding call returns. Strings
 *   passed into callbacks are borrowed UTF-8, valid only for the duration of
 *   that callback; a callback that needs to retain them must copy them.
 *
 * Callback contract:
 *   For every non-NULL operation handle, update is called zero or more times
 *   with monotonically increasing sequence numbers, followed by exactly one
 *   done call after all updates have drained. No update occurs after done, and
 *   no callback occurs after done. done may be delivered synchronously inside
 *   odai_mlx_operation_start_v1 before it returns, or asynchronously.
 *   Callbacks must not block or throw; exceptions cannot cross the C ABI.
 *
 * Context borrow, ownership, and when to release:
 *   - runtime: owned by the caller from runtime_create; borrowed (not retained)
 *     by operation_start, so it must outlive all operations created from it.
 *     Release exactly once with runtime_release after those operations.
 *   - operation: owned by the caller from operation_start. operation_cancel is
 *     only a cancellation request; it neither delivers done nor releases the
 *     handle. Release exactly once with operation_release after done.
 *   - ctx: an opaque caller-owned token. The runtime only borrows it (passes it
 *     back to callbacks; never dereferences, retains, or frees it). The caller
 *     must keep ctx alive until done has returned and operation_release has
 *     returned; afterwards the runtime will not touch ctx again.
 */

/* Callback function pointer types. */
typedef void (*ODAIMLXUpdateFn)(void *ctx, int32_t sequence, const char *text);
typedef void (*ODAIMLXDoneFn)(void *ctx, int32_t status, const char *text,
                              const char *model_id, const char *model_revision,
                              const char *runtime_revision);

/* Status codes delivered to ODAIMLXDoneFn. */
#define ODAIMLX_STATUS_OK                  0
#define ODAIMLX_STATUS_MISSING_ASSETS      1
#define ODAIMLX_STATUS_UNSUPPORTED_DEVICE  2
#define ODAIMLX_STATUS_FAILURE             3
#define ODAIMLX_STATUS_CANCELLED           4
#define ODAIMLX_STATUS_INVALID_INPUT       5
#define ODAIMLX_STATUS_CLOSED              6

/* Creates an owned runtime handle from a copied absolute model source path.
 * Returns NULL if model_source is NULL or the runtime cannot be created. */
void *odai_mlx_runtime_create_v1(const char *model_source);

/* Releases an owned runtime handle; NULL is a no-op. */
void odai_mlx_runtime_release_v1(void *runtime);

/* Starts an operation on a borrowed runtime handle. Copies image and prompt
 * before returning. Returns an owned operation handle, or NULL on invalid
 * arguments (runtime == NULL or done == NULL) with no ctx borrowed and no
 * callbacks. operation codes: 0 = availability, 1 = image generation,
 * 2 = close; unsupported codes are rejected with ODAIMLX_STATUS_INVALID_INPUT. */
void *odai_mlx_operation_start_v1(void *runtime,
                                  int32_t operation,
                                  const char *image,
                                  const char *prompt,
                                  int32_t maxTokens,
                                  void *ctx,
                                  ODAIMLXUpdateFn update,
                                  ODAIMLXDoneFn done);

/* Starts video generation on a borrowed runtime handle. Copies video_path and
 * prompt before returning. video_path must be an absolute local file path and
 * maxTokens must be in 1...512; invalid inputs are rejected with
 * ODAIMLX_STATUS_INVALID_INPUT. Returns an owned operation handle, or NULL when
 * runtime, video_path, prompt, or done is NULL, with no ctx borrowed and no
 * callbacks. Uses the same update/done, cancellation, and release contracts as
 * odai_mlx_operation_start_v1. */
void *odai_mlx_video_start_v1(void *runtime,
                              const char *video_path,
                              const char *prompt,
                              int32_t maxTokens,
                              void *ctx,
                              ODAIMLXUpdateFn update,
                              ODAIMLXDoneFn done);

/* Requests cancellation of an active operation; never replaces done or
 * operation_release. NULL is a no-op. */
void odai_mlx_operation_cancel_v1(void *operation);

/* Releases an owned operation handle after its single done callback.
 * NULL is a no-op. */
void odai_mlx_operation_release_v1(void *operation);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_KIT_MLX_RUNTIME_H */
