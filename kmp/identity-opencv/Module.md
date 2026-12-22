# Module kmp-identity-opencv

可选（opt-in）Android OpenCV YuNet/SFace 身份诊断原型插件（`backendId = "opencv.identity.android"`, `kind = MODEL`）。强制保持 `IdentityCalibrationState.UNVERIFIED` 安全边界，`verify` 始终显式拒绝。通过 `-PenableOpenCvIdentityPlugin=true` 或 `-PopencvMavenRepo=<dir>` 启用，不随默认 24 模块基线发布。
