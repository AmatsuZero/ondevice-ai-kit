#!/usr/bin/env ruby
require 'xcodeproj'
require 'fileutils'
root = File.expand_path('..', __dir__)
def create_project(root, relative, name, products, package_path, source)
  directory = File.join(root, relative)
  project_path = File.join(directory, "#{name}.xcodeproj")
  project = File.exist?(project_path) ? Xcodeproj::Project.open(project_path) : Xcodeproj::Project.new(project_path)
  target = project.targets.find { |t| t.name == name } || project.new_target(:application, name, :ios, '15.0')
  target.build_configurations.each do |config|
    config.build_settings.merge!({
      'PRODUCT_BUNDLE_IDENTIFIER' => "io.ondeviceai.#{name.downcase}",
      'SWIFT_VERSION' => '5.0', 'GENERATE_INFOPLIST_FILE' => 'YES',
      'INFOPLIST_KEY_UILaunchScreen_Generation' => 'YES',
      'INFOPLIST_KEY_UIApplicationSceneManifest_Generation' => 'YES',
      'TARGETED_DEVICE_FAMILY' => '1,2', 'CODE_SIGN_STYLE' => 'Manual'
    })
  end
  package = project.root_object.package_references.find { |ref| ref.respond_to?(:relative_path) && ref.relative_path == package_path }
  unless package
    package = project.new(Xcodeproj::Project::Object::XCLocalSwiftPackageReference)
    package.relative_path = package_path
    project.root_object.package_references << package
  end
  products.each do |name|
    next if target.package_product_dependencies.any? { |dep| dep.product_name == name }
    dependency = project.new(Xcodeproj::Project::Object::XCSwiftPackageProductDependency)
    dependency.product_name = name; dependency.package = package
    target.package_product_dependencies << dependency
    build_file = project.new(Xcodeproj::Project::Object::PBXBuildFile)
    build_file.product_ref = dependency
    target.frameworks_build_phase.files << build_file
  end
  source.each do |source_name|
    next if target.source_build_phase.files_references.any? { |ref| ref&.path == source_name }
    target.source_build_phase.add_file_reference(project.main_group.new_file(source_name))
  end
  if name == 'OnDeviceAIDemo'
    target.build_configurations.each do |config|
      config.build_settings.merge!({
        'ARCHS' => 'arm64',
        'SWIFT_OBJC_BRIDGING_HEADER' => 'RealtimeVoiceBridge.h',
        'ODAI_KONAN_TARGET[sdk=iphonesimulator*]' => 'iosSimulatorArm64',
        'ODAI_KONAN_TARGET[sdk=iphoneos*]' => 'iosArm64',
        'FRAMEWORK_SEARCH_PATHS' => ['$(inherited)', '$(SRCROOT)/../shared/build/bin/$(ODAI_KONAN_TARGET)/debugFramework'],
        'OTHER_LDFLAGS' => ['$(inherited)', '-ObjC', '-lsqlite3'],
        'INFOPLIST_FILE' => 'Info.plist',
        'INFOPLIST_KEY_NSCameraUsageDescription' => '在设备本地检测人脸，不上传图像。',
        'INFOPLIST_KEY_NSSpeechRecognitionUsageDescription' => '在设备本地识别选择的音频文件或主动开始的麦克风语音，不上传音频。',
        'INFOPLIST_KEY_NSMicrophoneUsageDescription' => '仅在你点击录音或语音识别时采集声音，在设备本地处理；变声录音可由你导出。',
        'SWIFT_ACTIVE_COMPILATION_CONDITIONS' => '$(inherited) ODAI_DEMO_BINDING ODAI_SPEECH_DEMO ODAI_VOICE_EFFECTS_DEMO ODAI_VIDEO_DEMO',
        'INFOPLIST_KEY_ODAISDKCommit' => '$(ODAI_SDK_COMMIT)',
        'ODAI_SDK_COMMIT' => 'working-tree'
      })
    end
    unless target.frameworks_build_phase.files_references.any? { |ref| ref&.path&.end_with?('ODAIKitDemo.framework') }
      framework = project.main_group.new_file('../shared/build/bin/$(ODAI_KONAN_TARGET)/debugFramework/ODAIKitDemo.framework')
      target.frameworks_build_phase.add_file_reference(framework)
    end
    unless target.resources_build_phase.files_references.any? { |ref| ref&.path == 'RealtimeSRNotices' }
      notices = project.main_group.new_file('RealtimeSRNotices')
      notices.last_known_file_type = 'folder'
      target.resources_build_phase.add_file_reference(notices)
    end
  end
  project.save
  scheme = Xcodeproj::XCScheme.new
  scheme.add_build_target(target); scheme.set_launch_target(target)
  scheme.save_as(project_path, target.name, true) unless File.exist?(File.join(project_path, "xcshareddata/xcschemes/#{target.name}.xcscheme"))
end
create_project(root, 'examples/ios-native', 'NativeConsumer', ['ODAIKitCore', 'ODAIKitFace', 'ODAIKitAppleVision'], '../../apple', ['NativeConsumerApp.swift'])
voice_sources = %w[RealtimeVoiceAudio.swift RealtimeVoiceAudioUnit.cpp ../realtimevoice/RealtimeVoice.cpp WalkieLink.swift WalkieAudio.swift]
create_project(root, 'demo/iosApp', 'OnDeviceAIDemo',
  %w[ODAIKitCore ODAIKitFace ODAIKitAppleVision ODAIKitSpeech ODAIKitAppleSpeech ODAIKitVoiceEffects ODAIKitAppleVoiceEffects ODAIKitVideo ODAIKitAppleVideo], '../../apple',
  %w[OnDeviceAIDemoApp.swift DemoController.swift IOSFaceBridge.swift CameraSource.swift CameraLifecycle.swift PhotoSubmission.swift
     PlaybackEnhancementHost.swift PlaybackEnhancementMetalRenderer.swift PlaybackEnhancementSR.swift PlaybackEnhancementSystemSR.swift PlaybackFrameChoice.swift
     PlaybackEnhancementShaders.metal PlaybackEnhancementCuNNy.metal PlaybackEnhancementSpatial.metal SpeechHost.swift SpeechFilePicker.swift SpeechInputStore.swift SpeechAudioSession.swift
     VoiceEffectsHost.swift VoiceEffectsInputStore.swift VoiceEffectsWave.swift
     VideoHost.swift VideoInputStore.swift VideoFilePicker.swift
     ../../kmp-binding/apple/IOSSpeechBridge.swift ../../kmp-binding/apple/IOSSpeechAudioInput.swift
     ../../kmp-binding/apple/IOSVideoBridge.swift ../../kmp-binding/apple/IOSVideoInput.swift
     ../../kmp-binding/apple/IOSVoiceEffectsBridge.swift] + voice_sources)
load File.join(__dir__, 'configure-ios-ui-tests.rb')
