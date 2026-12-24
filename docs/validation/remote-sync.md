# 远端同步状态

2026-10-15：GitHub 私有项目已创建：<https://github.com/AmatsuZero/ondevice-ai-kit>。
极狐镜像：内部项目（地址不公开）。

原 Daubert 个人空间创建请求因项目配额返回 HTTP403。用户随后创建并授权改用 `home/common/ondevice-ai-kit`；API 已核实项目 ID 461、private、初始为空，namespace full_path 为 `home/common`。`jihu` 使用 API 返回的 HTTPS clone URL，复用本机现有凭据；HTTPS 读取空仓库成功。

同步命令：`scripts/sync-remotes.sh main` 或显式工作分支；标签用 `scripts/sync-remotes.sh VERSION --tag`。
脚本预检两端可 fast-forward，先 origin 后 jihu，最后重新读取引用验证相等。部分失败标记 pending，分叉和已发布标签变化拒绝。
本地 bare-repository 测试覆盖幂等/fast-forward、极狐分叉保持两端不变、主仓成功后镜像失败及重试。尚无自动 CI 镜像。

2026-12-22 更新：GitHub 仓库 `https://github.com/AmatsuZero/ondevice-ai-kit` 已切换为公开仓库（匿名 HTTP 200），已开启 GitHub Pages（Source: GitHub Actions，站点 `https://amatsuzero.github.io/ondevice-ai-kit/`）；项目自身代码许可同步调整为 Apache License 2.0（`SPDX-License-Identifier: Apache-2.0`），第三方依赖与嵌入式着色器仍遵循各自许可。

## 公开镜像守门

- `make check-public-mirror` 扫描已跟踪及未忽略的待提交文件，拒绝 `PUBLIC_MIRROR_FORBIDDEN` 中配置的内部域名和常见私网 IPv4。
- 内部域名只保存在 GitLab 项目变量和 GitHub Actions Secret 中，不写入源码。两端离线 CI 均执行该检查。
- 内网 Maven、Skiko 与 CI 镜像地址通过 `ODAI_*` 环境变量注入；公开构建不依赖这些变量。
- 本次只清理当前及后续公开文件，不改写既有 Git 历史。若需清除历史中的内部地址，必须另行评估协调式历史重写。
