Pod::Spec.new do |s|
  s.name = 'ODAIKitCore'
  s.version = '0.1.0-video.1'
  s.summary = 'Core utilities for the OnDevice AI Kit video bridge.'
  s.homepage = 'https://github.com/AmatsuZero/ondevice-ai-kit'
  s.license = { :type => 'proprietary', :file => 'LICENSE' }
  s.author = 'OnDeviceAIKit'
  s.source = { :git => 'https://github.com/AmatsuZero/ondevice-ai-kit.git', :tag => '0.1.0-video.1' }
  s.ios.deployment_target = '15.0'
  s.swift_version = '5.0'
  s.static_framework = true
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
  s.source_files = 'Sources/ODAIKitCore/**/*.swift'
end
