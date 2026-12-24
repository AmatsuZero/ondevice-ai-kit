#!/usr/bin/env ruby
require 'xcodeproj'
require 'fileutils'
require 'pathname'
root = File.expand_path('..', __dir__)
fixtures = File.join('tools', 'tests', 'fixtures', 'consumers', 'apple')
speech = !!ARGV.delete('--speech')
identity = !!ARGV.delete('--identity')
multimodal = !!ARGV.delete('--multimodal')
native_source = !!ARGV.delete('--native-source')
abort('Usage: generate-binary-consumer.rb [--speech | --identity | --multimodal | --native-source]') unless ARGV.empty? && [speech, identity, multimodal, native_source].count(true) <= 1
artifacts = File.expand_path(ENV.fetch('ODAI_ARTIFACTS_DIR', 'artifacts'), root)
if native_source
  name = 'NativeConsumer'
  source = File.join(fixtures, 'ios-native', 'NativeConsumerApp.swift')
  products = ['ODAIKitCore', 'ODAIKitFace', 'ODAIKitAppleVision']
elsif multimodal
  name = 'MultimodalBinaryConsumer'
  source = File.join(fixtures, 'ios-multimodal-native', 'MultimodalConsumerApp.swift')
  products = ['ODAIKitCore', 'ODAIKitMultimodal']
else
  name = identity ? 'IdentityBinaryConsumer' : speech ? 'SpeechBinaryConsumer' : 'BinaryConsumer'
  if identity
    source = File.join(fixtures, 'ios-identity-native', 'IdentityConsumerApp.swift')
  elsif speech
    source = File.join(fixtures, 'ios-speech-native', 'SpeechConsumerApp.swift')
  else
    source = File.join(fixtures, 'ios-native', 'NativeConsumerApp.swift')
  end
  products = identity ? ['ODAIKitCore', 'ODAIKitModelStore', 'ODAIKitIdentity'] : speech ? ['ODAIKitCore', 'ODAIKitSpeech', 'ODAIKitAppleSpeech'] : ['ODAIKitCore', 'ODAIKitFace', 'ODAIKitAppleVision']
end
directory = File.join(artifacts, name)
if File.exist?(directory)
  abort(native_source ? 'Refusing to replace existing native source consumer output' : 'Refusing to replace existing binary consumer output')
end
abort("Missing source: #{source}") unless File.file?(File.join(root, source))
unless native_source
  products.each do |product|
    path = File.join(artifacts, "xcframeworks/#{product}.xcframework")
    abort("Missing framework: #{path}") unless File.directory?(path)
  end
end
FileUtils.mkdir_p(directory)
FileUtils.cp(File.join(root, source), directory)
project = Xcodeproj::Project.new(File.join(directory, "#{name}.xcodeproj"))
target = project.new_target(:application, name, :ios, '15.0')
target.source_build_phase.add_file_reference(project.main_group.new_file(File.basename(source)))
target.build_configurations.each do |configuration|
  settings = if native_source
    {
      'SWIFT_VERSION' => '5.0',
      'PRODUCT_BUNDLE_IDENTIFIER' => "io.ondeviceai.#{name.downcase}",
      'GENERATE_INFOPLIST_FILE' => 'YES',
      'INFOPLIST_KEY_UILaunchScreen_Generation' => 'YES',
      'INFOPLIST_KEY_UIApplicationSceneManifest_Generation' => 'YES',
      'TARGETED_DEVICE_FAMILY' => '1,2',
      'CODE_SIGNING_ALLOWED' => 'NO',
      'CODE_SIGNING_REQUIRED' => 'NO'
    }
  else
    {
      'SWIFT_VERSION' => '5.0',
      'ARCHS' => 'arm64',
      'PRODUCT_BUNDLE_IDENTIFIER' => "io.ondeviceai.#{name.downcase}",
      'GENERATE_INFOPLIST_FILE' => 'YES',
      'INFOPLIST_KEY_UILaunchScreen_Generation' => 'YES',
      'INFOPLIST_KEY_UIApplicationSceneManifest_Generation' => 'YES',
      'LD_RUNPATH_SEARCH_PATHS' => ['$(inherited)', '@executable_path/Frameworks']
    }
  end
  configuration.build_settings.merge!(settings)
end
if native_source
  package_root = File.join(root, 'native', 'apple')
  abort("Missing package: #{package_root}") unless File.directory?(package_root)
  package_path = Pathname.new(package_root).relative_path_from(Pathname.new(directory)).to_s
  package = project.new(Xcodeproj::Project::Object::XCLocalSwiftPackageReference)
  package.relative_path = package_path
  project.root_object.package_references << package
  products.each do |product|
    dependency = project.new(Xcodeproj::Project::Object::XCSwiftPackageProductDependency)
    dependency.product_name = product
    dependency.package = package
    target.package_product_dependencies << dependency
    build_file = project.new(Xcodeproj::Project::Object::PBXBuildFile)
    build_file.product_ref = dependency
    target.frameworks_build_phase.files << build_file
  end
else
  embed = target.new_copy_files_build_phase('Embed SDK')
  embed.dst_subfolder_spec = '10'
  products.each do |product|
    ref = project.main_group.new_file("../xcframeworks/#{product}.xcframework")
    target.frameworks_build_phase.add_file_reference(ref)
    file = embed.add_file_reference(ref)
    file.settings = {'ATTRIBUTES' => ['CodeSignOnCopy', 'RemoveHeadersOnCopy']}
  end
end
project.save
scheme = Xcodeproj::XCScheme.new
scheme.add_build_target(target)
scheme.set_launch_target(target)
scheme.save_as(project.path, target.name, true)
