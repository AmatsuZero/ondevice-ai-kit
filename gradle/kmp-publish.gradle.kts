apply(plugin = "maven-publish")

group = "io.ondeviceai"
version = providers.gradleProperty("odaiSdkVersion")
    .orElse(providers.environmentVariable("ODAI_SDK_VERSION"))
    .orElse(providers.gradleProperty("odaiKmpVersion"))
    .orElse("0.2.0-SNAPSHOT")
    .get()
