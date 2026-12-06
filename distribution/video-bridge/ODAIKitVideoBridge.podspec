Pod::Spec.new do |s|
  s.name = 'ODAIKitVideoBridge'
  s.version = '0.1.0-video.1'
  s.summary = 'On-device video bridge adapter for the OnDevice AI Kit.'
  s.homepage = 'https://github.com/AmatsuZero/ondevice-ai-kit'
  s.license = { :type => 'proprietary', :file => 'LICENSE' }
  s.author = 'OnDeviceAIKit'
  s.source = { :git => 'https://github.com/AmatsuZero/ondevice-ai-kit.git', :tag => '0.1.0-video.1' }
  s.ios.deployment_target = '15.0'
  s.swift_version = '5.0'
  s.static_framework = true
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.source_files = 'Sources/ODAIKitVideoBridge/**/*.swift'
  s.vendored_frameworks = 'Vendor/ODAIKitBinding.xcframework'
  s.libraries = 'c++', 'sqlite3'
  s.dependency 'ODAIKitCore', '0.1.0-video.1'
  s.dependency 'ODAIKitVideo', '0.1.0-video.1'
end
