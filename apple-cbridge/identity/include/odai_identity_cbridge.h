//
// Copyright (c) 2026 AmatsuZero. All rights reserved.
// SPDX-License-Identifier: LicenseRef-OnDeviceAI-Internal
//

#ifndef ODAI_IDENTITY_CBRIDGE_H
#define ODAI_IDENTITY_CBRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** Returns ABI version of the embedded Apple Identity static bridge (verifies ODAIKitIdentity link). */
int32_t odai_identity_cbridge_abi_version(void);

/**
 * Returns default production calibration state for unconfigured hosts:
 * 0 = UNVERIFIED (no calibrated production biometric model registered by default).
 */
int32_t odai_identity_default_calibration_state(void);

#ifdef __cplusplus
}
#endif

#endif /* ODAI_IDENTITY_CBRIDGE_H */
