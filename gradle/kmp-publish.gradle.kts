apply(plugin = "maven-publish")

// project.group 固定为 io.ondeviceai，保证 KGP commonizer 输出路径稳定；
// 公开坐标通过 ODAI_GROUP_ID（或 -PodaiGroupId）只设在 publication.groupId 上。
group = "io.ondeviceai"
version = providers.gradleProperty("odaiSdkVersion")
    .orElse(providers.environmentVariable("ODAI_SDK_VERSION"))
    .orElse(providers.gradleProperty("odaiKmpVersion"))
    .orElse("0.5.0-SNAPSHOT")
    .get()
