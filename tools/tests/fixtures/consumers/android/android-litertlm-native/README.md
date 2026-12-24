# LiteRT-LM availability consumer fixture

From the repository root, build the isolated Maven consumer and both APKs:

```sh
bash scripts/verify-android-consumers.sh -PenableLiteRtLm=true
```

Pass the existing `-PlitertlmMavenRepo` option if using a local mirror of the runtime. The host test checks availability text and the device test checks the public availability API with an empty ModelStore. No model is bundled. Installed assets still report `UNAVAILABLE/UNSUPPORTED_DEVICE` until the native drain contract is proven.
