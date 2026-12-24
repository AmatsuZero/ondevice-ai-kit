# Optional Android Identity prototype

Build with `-PenableOpenCvIdentity=true`. It can be combined with
`-PenableLiteRtLm=true`; the default Demo already links the LiteRT SR runtime.
OpenCV and LiteRT-LM remain opt-in. Use `-PenableLiteRtSr=false` to omit SR.
OpenCV is pinned to `org.opencv:opencv:4.12.0`.

Open **身份与活体 → 导入身份模型** and select a flat ZIP containing exactly:

| Filename | Bytes | SHA-256 |
| --- | ---: | --- |
| `face_detection_yunet_2023mar.onnx` | 232589 | `8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4` |
| `face_recognition_sface_2021dec.onnx` | 38696353 | `0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79` |

Both files come from OpenCV Zoo revision
`47534e27c9851bb1128ccc0102f1145e27f23f98`. Sources and license evidence are
in [the validation record](../../../../docs/validation/android-opencv-identity-demo.md).
No weights or example portraits are bundled in the repository or APK.

The CMP capability page imports the model package and then registers the native
engine through `openOpenCvIdentityBackend` and `IdentityClient`. The SDK adapter
always reports `IdentityCalibrationState.UNVERIFIED` and withholds execution, so
`verify` remains rejected and the CMP page never presents a calibrated result.
The earlier prototype candidate/gallery controls are outside the unified
`IdentityClient` contract and are no longer exposed by CMP. Their historical
evidence remains in [candidate/gallery validation](../../../../docs/validation/identity-gallery-demo.md)
and [Android OpenCV identity validation](../../../../docs/validation/android-opencv-identity-demo.md).

The prototype quality rule checks only valid five-landmark geometry. Its binary
score is not detector confidence, a calibrated image-quality metric, or identity
accuracy. Multiple faces are rejected. Input is bounded to 10 MiB encoded,
16..4096 per dimension and at most 4,194,304 decoded pixels; long edge is reduced
to 640 for YuNet. Upstream alignment produces 112×112 BGR crops, SFace internally
swaps RGB, and the 128 float features are L2-normalized.

No calibrated verification policy or PAD backend is supplied, so this prototype
does not expose a real verification or identification outcome. The bounded
exact cosine index implementation and its original validation remain at
[index validation](../../../../docs/validation/android-exact-identity-index.md).
Tutorial thresholds are not adopted. Native inference is blocking; abrupt
process death, fast native abort, sustained resource use and minimum-system
acceptance remain separate work.

OpenCV Java network objects are GC-finalized. SDK close drains admitted calls
and releases the ModelStore lease, but does not promise immediate native memory
deallocation. Sanitized diagnostic callbacks contain only stage/category,
never raw exception text, paths, vectors, or images.
