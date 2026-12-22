//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_CORE_CBRIDGE_H
#define ODAI_CORE_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** Returns ABI version of the embedded Apple core static bridge. */
int32_t odai_core_cbridge_abi_version(void);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_CORE_CBRIDGE_H */
