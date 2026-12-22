#!/usr/bin/env ruby
require 'xcodeproj'
root=File.expand_path('..', __dir__)
required_asr_source='Sources/ODAIKitAppleSpeech/AppleSpeechRecognizerBackend.swift'
abort("Missing required source: #{required_asr_source}") unless File.file?(File.join(root,'native/apple',required_asr_source))
project_path=File.join(root,'native/apple/OnDeviceAIKit.xcodeproj')
project=File.exist?(project_path) ? Xcodeproj::Project.open(project_path) : Xcodeproj::Project.new(project_path)
names=['ODAIKitCore','ODAIKitModelStore','ODAIKitFace','ODAIKitAppleVision','ODAIKitSpeech','ODAIKitAppleSpeech','ODAIKitIdentity','ODAIKitVideo','ODAIKitAppleVideo','ODAIKitMultimodal','ODAIKitVoiceEffects','ODAIKitAppleVoiceEffects']
targets={}
names.each do |name|
 target=project.targets.find{|candidate| candidate.name==name} || project.new_target(:framework,name,:ios,'15.0');targets[name]=target
 target.build_configurations.each do |configuration|
  configuration.build_settings.merge!({'SWIFT_VERSION'=>'5.0','BUILD_LIBRARY_FOR_DISTRIBUTION'=>'YES','DEFINES_MODULE'=>'YES','SKIP_INSTALL'=>'NO','GENERATE_INFOPLIST_FILE'=>'YES','PRODUCT_BUNDLE_IDENTIFIER'=>"io.ondeviceai.#{name.downcase}",'INSTALL_PATH'=>'$(LOCAL_LIBRARY_DIR)/Frameworks','ARCHS'=>'arm64'})
 end
 Dir.glob(File.join(root,"native/apple/Sources/#{name}/*.swift")).sort.each do |source|
  relative=source.delete_prefix(File.join(root,'native/apple/'))
  reference=project.files.find{|candidate| candidate.path==relative} || project.main_group.new_file(relative)
  target.source_build_phase.add_file_reference(reference) unless target.source_build_phase.files.any?{|build| build.file_ref==reference}
 end
end
{'ODAIKitMultimodal'=>['ODAIKitCore'],'ODAIKitAppleVideo'=>['ODAIKitCore','ODAIKitVideo'],'ODAIKitVideo'=>['ODAIKitCore'],'ODAIKitIdentity'=>['ODAIKitCore','ODAIKitModelStore'],'ODAIKitModelStore'=>['ODAIKitCore'],'ODAIKitFace'=>['ODAIKitCore'],'ODAIKitAppleVision'=>['ODAIKitCore','ODAIKitFace'],'ODAIKitSpeech'=>['ODAIKitCore'],'ODAIKitAppleSpeech'=>['ODAIKitCore','ODAIKitSpeech'],'ODAIKitAppleVoiceEffects'=>['ODAIKitVoiceEffects']}.each do |name, dependencies|
 dependencies.each do |dependency|
  targets[name].add_dependency(targets[dependency])
  unless targets[name].frameworks_build_phase.files.any?{|build| build.file_ref==targets[dependency].product_reference}
   targets[name].frameworks_build_phase.add_file_reference(targets[dependency].product_reference)
  end
 end
end
unless targets['ODAIKitAppleSpeech'].source_build_phase.files.any?{|build| build.file_ref.path==required_asr_source}
 abort("Required source omitted from ODAIKitAppleSpeech: #{required_asr_source}")
end
speech_path='System/Library/Frameworks/Speech.framework'
speech=project.files.find{|reference| reference.path==speech_path && reference.source_tree=='SDKROOT'} || project.frameworks_group.new_file(speech_path,'SDKROOT')
unless targets['ODAIKitAppleSpeech'].frameworks_build_phase.files.any?{|build| build.file_ref==speech}
 targets['ODAIKitAppleSpeech'].frameworks_build_phase.add_file_reference(speech)
end
avfoundation_path='System/Library/Frameworks/AVFoundation.framework'
avfoundation=project.files.find{|reference| reference.path==avfoundation_path && reference.source_tree=='SDKROOT'} || project.frameworks_group.new_file(avfoundation_path,'SDKROOT')
unless targets['ODAIKitAppleVoiceEffects'].frameworks_build_phase.files.any?{|build| build.file_ref==avfoundation}
 targets['ODAIKitAppleVoiceEffects'].frameworks_build_phase.add_file_reference(avfoundation)
end
project.save
scheme=Xcodeproj::XCScheme.new;names.each{|name|scheme.add_build_target(targets[name])};scheme.save_as(project.path,'SDKDistribution',true)
