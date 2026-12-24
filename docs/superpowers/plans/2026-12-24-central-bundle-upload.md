# 实现计划：Central Portal bundle 上传链路（2026-12-24）

## 1. 目标与边界

在已通过验证的公开坐标 staging 产物基础上，实现将 bundle 上传到 Sonatype Central Portal 的完整链路，默认模式为 `USER_MANAGED`（上传并等待校验通过，由人工在 Portal 点 Publish 后才真正同步到 Maven Central）。

**已定决策**（用户 2026-12-24 确认）：
- 实现路线：自研 `scripts/publish-central-bundle.py`，不引入 `com.gradleup.nmcp` 插件（避免改动已跑通的 Gradle 发布链路与 CI 编排，且本机可离线验证打包逻辑）。
- 默认发布模式：`USER_MANAGED`；脚本仍支持 `--publishing-type AUTOMATIC` 供显式选用。
- worktree：`.worktrees/central-bundle-upload`，分支 `feature/central-bundle-upload`。

**边界**：
- 不擅自执行真实上传（Central 已发布版本不可删除/修改）；只在用户确认版本后由用户触发或明确授权执行。
- 不打印、不写入任何用户名、口令、Bearer token 或 GPG 私钥/口令；凭据只从环境变量读取并留在进程内存。
- 不改写 Git 历史；不 push 到其他分支；提交后按 `scripts/sync-remotes.sh main` 同步两端。
- 不向被 git 跟踪的文件写入内网域名/IP/仓库地址。

## 2. 官方 API 依据

依据 https://central.sonatype.org/publish/publish-portal-api 与 OpenAPI `https://central.sonatype.com/api-doc`：

- 鉴权：`Authorization: Bearer base64(<username>:<password>)`，凭据为 Central Portal User Token（本仓库已存于 GitHub Secrets `ODAI_CENTRAL_USERNAME` / `ODAI_CENTRAL_PASSWORD`）。
- 上传：`POST https://central.sonatype.com/api/v1/publisher/upload?publishingType=USER_MANAGED[&name=...]`，`Content-Type: multipart/form-data`，单 part `bundle`（`Content-Type: application/octet-stream`，带文件名）。成功返回 `201` + 纯文本 deploymentId（UUID）。
- 状态：`POST /api/v1/publisher/status?id=<deploymentId>`，返回 JSON，含 `deploymentId`、`deploymentName`、`deploymentState`、`purls`、失败时 `errors`。状态集合：`PENDING`、`VALIDATING`、`VALIDATED`、`PUBLISHING`、`PUBLISHED`、`FAILED`。
- `USER_MANAGED` 在 `VALIDATED` 即停止轮询并提示人工到 Portal 发布；`AUTOMATIC` 轮询至 `PUBLISHED`。

## 3. 实现设计

### 3.1 `scripts/publish-central-bundle.py`（新增）

仅用 Python 标准库（`argparse`、`base64`、`json`、`time`、`urllib`、`uuid`、`zipfile`、`pathlib`），无第三方依赖。

CLI：
```text
scripts/publish-central-bundle.py <staging_dir> \
  [--bundle-out <zip_path>] \
  [--publishing-type USER_MANAGED|AUTOMATIC] \
  [--name <deployment_name>] \
  [--poll-interval <seconds>] \
  [--poll-timeout <seconds>] \
  [--deployment-id <uuid>] \
  [--dry-run]
```

- `<staging_dir>`：已由 `scripts/publish-kmp-nexus.sh --dry-run` 或 Gradle 生成的 staging 版本目录（例如 `build/public-maven-staging/0.4.0`）。
- `--bundle-out`：默认 `build/central-bundle/<staging_dir.name>-bundle.zip`，**必须在 staging 目录之外**，避免把 zip 自身打进 bundle。
- `--dry-run`：只做校验与打包并打印 zip 路径与文件数，不读凭据、不联网。
- `--deployment-id`：只轮询既有 deployment，不重复上传（用于网络中断后恢复，防止创建重复 deployment）。

打包前校验（复用现有守门）：
- 调用 `tools/central_artifact_check.py` 的 `validate_staging(staging, require_signature=True)`，非空失败即中止；同时调用 `tools/central_pom_check.py` 的 `validate_staging(staging)` 确保 POM 元数据齐全。
- 守门检查：staging 下所有 POM 的 `<groupId>` 必须为 `io.github.amatsuzero`（防止误用内网坐标上传），POM 的 `<version>` 必须与 staging 目录名一致且非 `-SNAPSHOT`；不满足时报错并列出实际值，不打印任何凭据。

zip 内容规则：
- 只收集 `staging` 下的普通文件，路径保持相对 `staging` 根（如 `io/github/amatsuzero/kmp-core/0.4.0/kmp-core-0.4.0.pom`）。
- 排除：`maven-metadata.xml`、`maven-metadata.xml.*`、`maven-metadata-local.xml`、`staging-manifest.json`、`_remote.repositories`、`.locks`、`*.asc.md5`、`*.asc.sha1`、`*.asc.sha256`、`*.asc.sha512`（Central 不要求 `.asc` 的校验和，多余的元数据文件会触发 `Bundle contains unexpected files`）；保留合法的 `.sha256`/`.sha512` 与 `-kotlin-tooling-metadata.json`。
- 排除输出 zip 自身（若 `--bundle-out` 误指向 staging 内则直接报错）。
- 按相对路径排序写入，保证打包结果确定性；使用 `ZIP_DEFLATED`。

上传与轮询：
- `ODAI_CENTRAL_USERNAME` / `ODAI_CENTRAL_PASSWORD` 任一为空时报错退出（仅提示变量名，不打印值）；Bearer 为 UTF-8 的 `username:password` 经 base64 编码后去除换行。
- 手动构造 multipart body（boundary 用 `uuid.uuid4().hex`），显式带 `Content-Type: multipart/form-data; boundary=<boundary>` 与 `Content-Length`；part 头为 `Content-Disposition: form-data; name="bundle"; filename="<bundle.zip 文件名>"` + `Content-Type: application/octet-stream`。
- 解析 `201` 响应为 UUID（去除引号和空白），并把 deploymentId 落盘到 `build/central-bundle/<version>-deployment.json`（只含 deploymentId 与 publishingType，不含凭据），打印路径供 `--deployment-id` 续查；非 `201`（含 `401`）报错只含 HTTP 状态码与脱敏后的 status/errors 字段，不回显请求头或响应原文。
- 轮询：`POST /status?id=<deploymentId>`，打印状态变更；`FAILED` 时输出 `errors` 并退出 1；`VALIDATED`（`USER_MANAGED`）或 `PUBLISHED`（`AUTOMATIC`）时成功并返回 0；超时退出 1 并打印 deploymentId 与 Portal 查询提示。
- 网络异常仅对 `/status` 做有限重试（如 3 次、间隔 2/4/8s），上传请求失败不自动重试，提示人工到 Portal 核对是否已创建 deployment，避免重复上传。

### 3.2 `tools/tests/test_publish_central_bundle.py`（新增）

离线纯 Python 单测（`unittest` + `unittest.mock`），覆盖：
- zip 文件筛选与相对路径、排除规则、重复确定性；
- `--bundle-out` 落在 staging 内时报错；
- Bearer 构造与 multipart 请求头（不落日志）；
- 凭据缺失时报错且不发请求；groupId/版本守门；
- 非 201（含 401）响应脱敏、上传请求不重试；
- deploymentId 解析（含引号/空白）、非法响应与落盘；
- 状态机：`PENDING → VALIDATING → VALIDATED` 成功（`USER_MANAGED`）、`PUBLISHED` 成功（`AUTOMATIC`）、`FAILED` 报错、超时报错；
- `--deployment-id` 只轮询不上传。

加入 `tools/ci-pure-tests.txt`。

### 3.3 `.github/workflows/public-release-candidate.yml`（修改）

- `workflow_dispatch.inputs` 增加 `upload_to_central`（`boolean`，默认 `false`，描述 `Upload validated bundle to Central Portal (USER_MANAGED)`）。
- 在长构建前增加 `upload_to_central` 为真时的 Central 上传 Secrets 预检（只检查非空，不打印值），避免耗时的 macOS 构建后才发现凭据缺失。
- 在 `Upload validated release candidate` **之后**增加步骤（先确保 CI Artifact 已保存，上传失败也不会丢失已校验产物）：
  ```yaml
  - name: Upload deployment bundle to Central Portal
    if: inputs.upload_to_central
    env:
      ODAI_CENTRAL_USERNAME: ${{ secrets.ODAI_CENTRAL_USERNAME }}
      ODAI_CENTRAL_PASSWORD: ${{ secrets.ODAI_CENTRAL_PASSWORD }}
    run: python3 scripts/publish-central-bundle.py "$ODAI_STAGING_DIR/$ODAI_SDK_VERSION" --publishing-type USER_MANAGED
  ```
- 凭据仅走 env，不进命令行参数；默认运行仍只产出并校验 CI Artifact，不上传。
- 文档中建议在 GitHub 仓库 Settings → Environments 为正式发布配置审批环境（可选人工配置，避免仅凭写权限即可触发真实上传）；当前工作流不强制依赖尚未创建的 Environment。

### 3.4 文档（修改）

- 逐处消除「尚未实现」的过时表述（评审定位：`README.md:208,221`、`docs/release/public-maven-central.md:10,42`）：
  - `README.md`：「当前边界」更新为上传链路已实现但默认不自动上传，`USER_MANAGED` 需人工在 Portal 点 Publish；补充触发方式说明。
  - `docs/release/public-maven-central.md`：把开头与「实际上传（未实现）」改为「实际上传」，补充 `scripts/publish-central-bundle.py` 命令、工作流 `upload_to_central` 开关、zip 内容排除规则与 `--dry-run` 预检；保留「尚未对真实 Central 执行过上传」的诚实边界与不可撤销提醒。

## 4. 验证计划

1. `make test-offline`（含新增单测）、`make check-copyright`、`make check-public-mirror` 全绿。
2. 用现有 `build/central-preview-kmp` staging（4 坐标 250 文件、已签名）跑 `python3 scripts/publish-central-bundle.py build/central-preview-kmp --dry-run`，核对 zip 内容：文件数、排除项不存在、路径结构正确、签名与校验和齐全。
3. 用 `unittest` 覆盖的 mock 请求验证 multipart/bearer/status 逻辑，不真实联网上传。
4. 真实上传不在此次实现中执行；如需验证真实链路，由用户指定未被占用的正式版本号并显式授权后再触发。

## 5. 风险与未决项

- Central 已发布版本不可删除/修改，`USER_MANAGED` 在 `VALIDATED` 后仍需人工点 Publish；脚本只负责上传与等待校验。
- 本机无法跑全量 24 模块 / 60 坐标 Dry-Run；完整候选仍依赖 GitHub macOS runner 实测。
- 若 Central API 后续变更（鉴权/字段/端点），需同步更新脚本与单测；这是自研路线相对 nmcp 的已知维护成本。
