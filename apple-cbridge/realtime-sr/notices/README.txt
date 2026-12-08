Realtime SR Apple CBridge Notices (`libODAIKitRealtimeSRCBridge.a`)

CuNNy: Copyright (c) 2024 funnyplanter, GNU LGPL-3.0-or-later.
The original shader and its copyright header are included as CuNNy.metal.txt.
LGPL-3.0.txt and its referenced GPL-3.0.txt are included here.

The embedded Metal shaders (`PlaybackEnhancementCuNNy.metal` and
`PlaybackEnhancementSpatial.metal` under `apple-cbridge/realtime-sr/shaders/`)
were extracted from the fixed internal `comp-uhplayersdk` revision recorded in
`PROVENANCE.json` and are compiled as C byte arrays into
`libODAIKitRealtimeSRCBridge.a` (shipped in `io.ondeviceai:kmp-realtime-sr-ios*`
and consumed by `io.ondeviceai:kmp-video-cunny-ios*`).
This SDK does not link UHPlayerSDK.

Internal distribution within the authorized organization must retain `LICENSE`,
`THIRD_PARTY_NOTICES.md`, `LGPL-3.0.txt`, `GPL-3.0.txt`, and `CuNNy.metal.txt`.
External distribution outside the authorized organization requires legal review
for GNU LGPL-3.0-or-later static-linking compliance.
