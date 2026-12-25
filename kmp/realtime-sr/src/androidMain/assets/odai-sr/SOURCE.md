# CuNNy 1×8 BOX — Android shader provenance

The three `cunny*.comp` compute shaders derive from funnyplanter's CuNNy 1×8 BOX (LGPL-3.0-or-later). The original copyright and license notice are at the top of each shader; the corresponding LGPL-3.0 license text is in `LICENSE` and its referenced GNU GPL-3.0 text is in `GPL-3.0.txt`.

The fixed iOS comparison is UHPlayerSDK commit `7d40dfe`, `Examples/SuperResolution/CuNNy.metal` (upstream CuNNy revision `906031bb00c15dd6a6bbbaa21c0eb0b724ca8437`). The exact reference file is kept outside APK assets at `native/apple-cbridge/realtime-sr/notices/CuNNy.metal.txt`, SHA-256 `d1ec82236af13bf2dbd23f9488ad69d3bdc3a3a1a8c471c4ca3d84ba710d9fda`.

Android changes: GLES 3.1 compute, BT.709 luma extraction from RGB, packed RGBA16F intermediate textures, explicit out-of-bounds guards and a 2× output. Layer 0 uses integer texel reads. The residual base uses four clamped integer reads and explicit pixel-centre bilinear weights; normalized hardware filtering exceeded the one-level error budget in a full-size emulator run. Coefficient order, spatial offsets, edge clamping and subpixel channel layout follow the fixed reference. Regenerate from the repository root with:

```sh
rtk proxy python3 tools/probes/generate_cunny_gles.py --source native/apple-cbridge/realtime-sr/notices/CuNNy.metal.txt --out kmp/realtime-sr/src/androidMain/assets/odai-sr
```

Scope & compliance: packaged in `io.ondeviceai:kmp-realtime-sr-android` for internal UGreen organization distribution. Project code is licensed under the repository root `LICENSE` (Apache-2.0); the CuNNy shader assets remain LGPL-3.0-or-later. Internal copies must retain the root `LICENSE`, `THIRD_PARTY_NOTICES.md`, the CuNNy license text in this asset directory (`LICENSE`, LGPL-3.0), `GPL-3.0.txt`, and this provenance file. External commercial distribution outside the authorized organization requires legal review under GNU LGPL-3.0-or-later.

`spatial.comp` is a separate, single-pass 2× bilinear luma upscaler with a four-neighbor sharpen filter (gain 0.5, limited to the local range). It uses no CuNNy coefficients. Both backends return a luma texture; the player retains source chroma in its window pass.
