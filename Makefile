# 薄编排层：统一测试入口，本地与两端 CI 共用同一条命令。
# - test-offline：Python 离线测试子集，CI 镜像只需 make + python3（build-performance-python 自带）。
# - test-kotlin ：Android JVM 单测（需 JDK 17+ / Android SDK 36，GitHub ubuntu-latest 预装）。
# 真机/听感/通知关联/复审/签名不在此编排，保持人工验收。

PYTHON ?= python3
GRADLE ?= ./gradlew
SWIFTLINT ?= swiftlint
RUFF_PACKAGE := $(shell cat config/lint/python-requirements.txt)
RUFF ?= uvx --from $(RUFF_PACKAGE) ruff
# sherpa-onnx AAR 不在公网 Maven 仓库；CI 预置到 m2 后通过 SHERPA_REPO 传入。本地未传则不追加该参数。
SHERPA_REPO ?=
SHERPA_GRADLE_ARG = $(if $(SHERPA_REPO),-PsherpaMavenRepo=$(SHERPA_REPO),)
MODULES = $(shell tr '\n' ' ' < tools/ci-pure-tests.txt)
CENTRAL_STAGING_DIR ?= build/public-maven-staging
IOS_APP_ARTIFACT ?=
IOS_MLX_MODE ?= without-mlx
IOS_MINIMUM_OS ?= 15.1
IOS_MLX_RUNTIME_PACKAGE ?=
# Kotlin：清单每行是 ":模块名"，拼成 :android:模块:testDebugUnitTest 参数列表。
KOTLIN_TASKS = $(shell sed 's|^|:android|; s|$$|:testDebugUnitTest|' tools/ci-kotlin-modules.txt | tr '\n' ' ')
export PYTHONPATH := .:tools:tools/tests

.PHONY: help test-offline test-kotlin lint-python lint-swift lint-kotlin check-copyright check-public-mirror check-central-artifacts check-ios-mlx-app docs

help:
	@echo "目标："
	@echo "  test-offline     跑离线纯 Python 测试子集（tools/ci-pure-tests.txt）"
	@echo "  test-kotlin      跑 Android JVM 单测（tools/ci-kotlin-modules.txt，需 JDK+Android SDK 36；sherpa 需 SHERPA_REPO）"
	@echo "  lint-python      检查 tools/ 与 scripts/ 的 Python 源码"
	@echo "  lint-swift       检查 Apple SDK 与 iOS Demo 的 Swift 源码"
	@echo "  lint-kotlin      检查 SDK、Demo 与构建脚本的 Kotlin 源码"
	@echo "  check-copyright  校验全部 SDK 源码版权头（Kotlin / Swift / C / H）"
	@echo "  check-public-mirror 检查公开镜像中的内部域名与私网 IPv4"
	@echo "  check-central-artifacts 校验 staged Maven Central 产物完整性与 .asc 签名（CENTRAL_STAGING_DIR 可覆盖）"
	@echo "  check-ios-mlx-app 核对签名 iOS 成品；需要 IOS_APP_ARTIFACT，默认不含 MLX"
	@echo "  docs             校验 Kotlin 版权头并生成 KMP SDK Dokka HTML API 文档"

# 离线测试子集由 tools/ci-pure-tests.txt 维护，CI 不再重复长串。
test-offline:
	$(PYTHON) -m unittest $(MODULES)

# Android JVM 单测：15 个已验证可纯 JVM 跑的模块。
# backend-sherpa-asr 需要 sherpa-onnx AAR（不在公共仓库），CI 通过 SHERPA_REPO 指向预置的 m2。
test-kotlin:
	$(GRADLE) $(KOTLIN_TASKS) $(SHERPA_GRADLE_ARG) --no-daemon --console=plain

lint-python:
	@test "$$($(RUFF) --version)" = "ruff $(patsubst ruff==%,%,$(RUFF_PACKAGE))" || { echo "Expected $(RUFF_PACKAGE)" >&2; exit 1; }
	$(RUFF) check tools scripts

lint-swift:
	sh tools/lint-swift.sh "$(SWIFTLINT)"

lint-kotlin:
	$(GRADLE) -p gradle/lint spotlessCheck --no-daemon --console=plain

check-copyright:
	$(PYTHON) scripts/copyright_headers.py

check-public-mirror:
	$(PYTHON) tools/public_mirror_check.py

check-central-artifacts:
	$(PYTHON) tools/central_artifact_check.py "$(CENTRAL_STAGING_DIR)" --require-signature

# 供消费方的 macOS Archive / Export CI 调用；本 SDK CI 无发行签名。
check-ios-mlx-app:
	@test -n "$(IOS_APP_ARTIFACT)" || { echo "Set IOS_APP_ARTIFACT to a signed .app, .xcarchive or .ipa" >&2; exit 2; }
	$(PYTHON) tools/verify_kmp_mlx_app.py "$(IOS_APP_ARTIFACT)" --mode "$(IOS_MLX_MODE)" --minimum-os "$(IOS_MINIMUM_OS)" $(if $(IOS_MLX_RUNTIME_PACKAGE),--runtime-package "$(IOS_MLX_RUNTIME_PACKAGE)")

docs:
	$(GRADLE) spotlessCheck :dokkaGenerate --no-daemon --console=plain
