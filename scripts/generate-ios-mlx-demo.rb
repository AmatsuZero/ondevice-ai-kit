#!/usr/bin/env ruby
# frozen_string_literal: true
# Copyright (c) 2026 AmatsuZero. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

# Generates a separate MLX CMP project; --kmp-runtime-package enables the SDK runtime.

require 'fileutils'
require 'open3'
require 'tmpdir'
require 'optparse'

begin
  require 'xcodeproj'
rescue LoadError
  abort 'xcodeproj gem is required; install the xcodeproj gem used by the repository tooling'
end

ROOT = File.expand_path('..', __dir__)
IOS_APP_DIR = File.join(ROOT, 'demo', 'iosApp')
BASELINE_NAME = 'OnDeviceAIDemo'
GENERATED_NAME = 'OnDeviceAIDemoMLX'
BASELINE_PROJECT = File.join(IOS_APP_DIR, "#{BASELINE_NAME}.xcodeproj")
GENERATED_PROJECT = File.join(IOS_APP_DIR, "#{GENERATED_NAME}.xcodeproj")
SHARED_SCHEME = "#{BASELINE_NAME}.xcscheme"
LOCAL_PACKAGE_PATH = '../../native/apple-mlx'
PACKAGE_PRODUCT = 'ODAIKitAppleMLXVLM'
RUNTIME_SOURCE = 'SmolVLMImageRuntime.swift'
HOST_SOURCE = 'MultimodalHost.swift'
COMPILATION_CONDITION = 'ODAI_MLX_IMAGE_DEMO'
DEPLOYMENT_TARGET = '18.0'
DEVELOPER_TEST_BUNDLE_ID = 'io.ondeviceai.ondeviceaidemo.mlx'
KMP_BINARY = 'ODAIKitDemo'
KMP_FRAMEWORK = "#{KMP_BINARY}.framework"
KMP_BUILD_ROOT = File.join(ROOT, 'demo', 'shared', 'build', 'bin')
KMP_SLICES = %w[iosArm64 iosSimulatorArm64].freeze
KMP_STAGE_DIR = 'KmpFrameworks'
SWIFTPM_OBJECTS = %w[ODAIKitCore.o ODAIKitModelStore.o].freeze
RUNTIME_XCFRAMEWORK = 'ODAIKitMLXRuntime.xcframework'
RESOURCE_BUNDLES = %w[
  OnDeviceAIKitAppleMLX_ODAIKitAppleMLXVLM.bundle
  mlx-swift_Cmlx.bundle
  swift-crypto_Crypto.bundle
  swift-transformers_Hub.bundle
].freeze

def copy_without_user_data(src, dst)
  if File.directory?(src)
    FileUtils.mkdir_p(dst)
    Dir.children(src).each do |name|
      next if name == 'xcuserdata'
      copy_without_user_data(File.join(src, name), File.join(dst, name))
    end
  else
    FileUtils.cp(src, dst)
  end
end

def strip_archive_members!(archive, members)
  run = lambda do |*argv|
    output, status = Open3.capture2e('xcrun', *argv)
    raise "xcrun #{argv.join(' ')} failed (#{status.exitstatus}): #{output}" unless status.success?

    output
  end
  list_members = lambda do
    run.call('ar', '-t', archive).lines.map(&:chomp).reject { |name| name.start_with?('__.SYMDEF') }
  end

  before = list_members.call
  members.each do |name|
    count = before.count(name)
    raise "Expected one #{name} in #{archive}, found #{count}" unless count == 1
  end
  run.call('ar', '-d', archive, *members)
  run.call('ranlib', archive)
  raise "Unexpected archive members after staging #{archive}" unless list_members.call == before - members
end

def stage_kmp_frameworks!(project_stage, sdk_runtime:)
  staged = KMP_SLICES.select do |slice|
    source = File.join(KMP_BUILD_ROOT, slice, 'debugFramework', KMP_FRAMEWORK)
    next false unless File.directory?(source)

    destination = File.join(project_stage, KMP_STAGE_DIR, slice)
    FileUtils.mkdir_p(destination)
    FileUtils.cp_r(source, destination)
    if sdk_runtime
      header = File.join(source, 'Headers', "#{KMP_BINARY}.h")
      unless File.file?(header) && File.read(header).include?('MlxMultimodalBackend')
        raise "Rebuild #{slice} with -PenableMlxPlugin=true before generating the SDK runtime Demo"
      end
    else
      # The CBridge wrappers remain in KMP; SwiftPM supplies their two shared Swift modules.
      strip_archive_members!(File.join(destination, KMP_FRAMEWORK, KMP_BINARY), SWIFTPM_OBJECTS)
    end
    true
  end
  raise "Build the KMP debug framework for #{KMP_SLICES.join(' or ')} first" if staged.empty?
end

def embed_sdk_runtime!(project, target, runtime_package)
  framework = File.join(runtime_package, RUNTIME_XCFRAMEWORK)
  reference = project.main_group.new_file(framework, :absolute)
  embed = target.new_copy_files_build_phase('Embed MLX runtime')
  embed.dst_subfolder_spec = '10'
  embed.add_file_reference(reference).settings = { 'ATTRIBUTES' => ['CodeSignOnCopy', 'RemoveHeadersOnCopy'] }

  resources = target.new_shell_script_build_phase('Verify and embed MLX resources')
  resources.show_env_vars_in_log = '0'
  resources.input_paths = [
    '$(ODAI_MLX_RESOURCE_TOOL)',
    '$(ODAI_MLX_RUNTIME_PACKAGE)/receipt.json',
    *RESOURCE_BUNDLES.map { |name| "$(ODAI_MLX_RUNTIME_PACKAGE)/Resources/$(PLATFORM_NAME)/#{name}" }
  ]
  resources.output_paths = RESOURCE_BUNDLES.map { |name| "$(TARGET_BUILD_DIR)/$(UNLOCALIZED_RESOURCES_FOLDER_PATH)/#{name}" }
  resources.shell_script = <<~'SH'
    set -eu
    exec /usr/bin/python3 "${ODAI_MLX_RESOURCE_TOOL:?}" copy-resources \
      --package "${ODAI_MLX_RUNTIME_PACKAGE:?}" --platform "$PLATFORM_NAME" \
      --destination "$TARGET_BUILD_DIR/$UNLOCALIZED_RESOURCES_FOLDER_PATH"
  SH
end

runtime_package = nil
begin
  OptionParser.new do |parser|
    parser.on('--kmp-runtime-package PATH', 'Use packaged KMP MLX image and video runtime') do |path|
      runtime_package = File.realpath(path)
    end
  end.parse!
rescue OptionParser::ParseError, SystemCallError => error
  abort error.message
end
abort "Unexpected arguments: #{ARGV.join(' ')}" unless ARGV.empty?

if runtime_package
  framework = File.join(runtime_package, RUNTIME_XCFRAMEWORK)
  device_and_simulator = %w[ios-arm64 ios-arm64-simulator]
  abort "Missing receipt in #{runtime_package}" unless File.file?(File.join(runtime_package, 'receipt.json'))
  device_and_simulator.each do |slice|
    binary = File.join(framework, slice, 'ODAIKitMLXRuntime.framework', 'ODAIKitMLXRuntime')
    abort "Missing runtime binary for #{slice}: #{binary}" unless File.file?(binary)
    output, status = Open3.capture2e('xcrun', 'nm', '-gU', binary)
    unless status.success? && output.lines.any? { |line| line.split.last == '_odai_mlx_video_start_v1' }
      abort "Runtime package #{slice} does not export odai_mlx_video_start_v1"
    end
  end
end
bundle_id = runtime_package ? "#{DEVELOPER_TEST_BUNDLE_ID}video" : DEVELOPER_TEST_BUNDLE_ID
condition = runtime_package ? 'ODAI_KMP_MLX_DEMO' : COMPILATION_CONDITION

abort "Baseline project not found: #{BASELINE_PROJECT}" unless File.directory?(BASELINE_PROJECT)
abort "Generated project already exists: #{GENERATED_PROJECT}" if File.exist?(GENERATED_PROJECT)

stage = nil
begin
  # Same parent as the final project so relative package paths resolve identically.
  stage = Dir.mktmpdir(".#{GENERATED_NAME}.xcodeproj-", IOS_APP_DIR)
  copy_without_user_data(BASELINE_PROJECT, stage)
  stage_kmp_frameworks!(stage, sdk_runtime: !runtime_package.nil?)

  schemes_dir = File.join(stage, 'xcshareddata', 'xcschemes')
  scheme_path = File.join(schemes_dir, SHARED_SCHEME)
  abort "Missing shared scheme: #{scheme_path}" unless File.file?(scheme_path)
  Dir.children(schemes_dir).each do |name|
    FileUtils.rm_rf(File.join(schemes_dir, name)) unless name == SHARED_SCHEME
  end
  scheme = File.read(scheme_path)
  updated_scheme = scheme.gsub("container:#{BASELINE_NAME}.xcodeproj", "container:#{GENERATED_NAME}.xcodeproj")
  File.write(scheme_path, updated_scheme) if updated_scheme != scheme

  project = Xcodeproj::Project.open(stage)
  app_target = project.targets.find { |t| t.product_type == 'com.apple.product-type.application' }
  abort 'Application target not found in baseline project' unless app_target
  kmp_ref = project.files.find { |f| File.basename(f.path.to_s) == KMP_FRAMEWORK }
  abort "Missing #{KMP_FRAMEWORK} reference in baseline project" unless kmp_ref
  kmp_dir = "#{GENERATED_NAME}.xcodeproj/#{KMP_STAGE_DIR}/$(ODAI_KONAN_TARGET)"
  kmp_ref.path = "#{kmp_dir}/#{KMP_FRAMEWORK}"

  if runtime_package
    embed_sdk_runtime!(project, app_target, runtime_package)
  else
    package_ref = project.new(Xcodeproj::Project::Object::XCLocalSwiftPackageReference)
    package_ref.relative_path = LOCAL_PACKAGE_PATH
    project.root_object.package_references << package_ref

    product_dep = project.new(Xcodeproj::Project::Object::XCSwiftPackageProductDependency)
    product_dep.product_name = PACKAGE_PRODUCT
    product_dep.package = package_ref
    app_target.package_product_dependencies << product_dep

    frameworks_phase = app_target.frameworks_build_phase
    unless frameworks_phase.files.any? { |bf| bf.product_ref == product_dep }
      build_file = project.new(Xcodeproj::Project::Object::PBXBuildFile)
      build_file.product_ref = product_dep
      frameworks_phase.files << build_file
    end

    host_ref = project.files.find { |f| f.path == HOST_SOURCE }
    app_group = host_ref&.parent || project.main_group
    runtime_ref = project.files.find { |f| f.path == RUNTIME_SOURCE } ||
                  app_group.new_reference(RUNTIME_SOURCE)
    runtime_ref.last_known_file_type = 'sourcecode.swift'

    sources_phase = app_target.source_build_phase
    unless sources_phase.files.any? { |bf| bf.file_ref == runtime_ref }
      build_file = project.new(Xcodeproj::Project::Object::PBXBuildFile)
      build_file.file_ref = runtime_ref
      sources_phase.files << build_file
    end
  end

  app_target.build_configurations.each do |config|
    settings = config.build_settings
    settings['FRAMEWORK_SEARCH_PATHS'] = ['$(inherited)', "$(SRCROOT)/#{kmp_dir}"]
    settings['IPHONEOS_DEPLOYMENT_TARGET'] = DEPLOYMENT_TARGET
    settings['ODAI_APP_BUNDLE_ID'] = bundle_id
    if runtime_package
      settings['ODAI_MLX_RUNTIME_PACKAGE'] = runtime_package
      settings['ODAI_MLX_RESOURCE_TOOL'] = '$(SRCROOT)/../../tools/package_kmp_mlx_runtime.py'
      settings['ENABLE_DEBUG_DYLIB'] = 'NO'
    end
    flags = settings['SWIFT_ACTIVE_COMPILATION_CONDITIONS'].to_s.strip
    settings['SWIFT_ACTIVE_COMPILATION_CONDITIONS'] = (flags.split | [condition]).join(' ')
  end

  test_targets = project.targets.select do |t|
    %w[com.apple.product-type.bundle.ui-testing com.apple.product-type.bundle.unit-testing].include?(t.product_type)
  end
  test_targets.each do |target|
    target.build_configurations.each do |config|
      settings = config.build_settings
      settings['IPHONEOS_DEPLOYMENT_TARGET'] = DEPLOYMENT_TARGET
      settings['ODAI_APP_BUNDLE_ID'] = bundle_id
    end
  end

  project.save

  workspace_data_path = File.join(stage, 'project.xcworkspace', 'contents.xcworkspacedata')
  if File.file?(workspace_data_path)
    workspace_data = File.read(workspace_data_path)
    updated_workspace = workspace_data.gsub(/location = "self:[^"]*"/, %(location = "self:#{GENERATED_NAME}.xcodeproj"))
    File.write(workspace_data_path, updated_workspace) if updated_workspace != workspace_data
  end

  unless runtime_package
    resolved_path = File.join(ROOT, 'native', 'apple-mlx', 'Package.resolved')
    abort "Missing pinned package resolution: #{resolved_path}" unless File.file?(resolved_path)
    swiftpm_dir = File.join(stage, 'project.xcworkspace', 'xcshareddata', 'swiftpm')
    FileUtils.mkdir_p(swiftpm_dir)
    FileUtils.cp(resolved_path, File.join(swiftpm_dir, 'Package.resolved'))
  end

  File.chmod(0o755, stage)
  begin
    File.rename(stage, GENERATED_PROJECT)
  rescue Errno::EEXIST, Errno::ENOTEMPTY
    abort "Generated project already exists: #{GENERATED_PROJECT}"
  end
  stage = nil
rescue StandardError => e
  warn "generate-ios-mlx-demo: #{e.message}"
  exit 1
ensure
  FileUtils.remove_entry(stage) if stage && File.exist?(stage)
end

puts GENERATED_PROJECT
