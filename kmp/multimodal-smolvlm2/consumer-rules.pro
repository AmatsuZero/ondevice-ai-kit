/*
 * Copyright (c) 2026 AmatsuZero. All rights reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

-keep class io.ondeviceai.kmp.multimodal.smolvlm2.SmolVlm2Jni {
    native <methods>;
}

-keep class io.ondeviceai.kmp.multimodal.smolvlm2.SmolVlm2NativeCallback {
    boolean isCancelled();
    void onPiece(byte[]);
}
