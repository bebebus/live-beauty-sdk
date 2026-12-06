Pod::Spec.new do |s|
  s.name             = 'LiveBeautySDK'
  s.version          = '3.10.11'
  s.summary          = 'Real-time GPU face reshape, guided skin smoothing, makeup, and 3D LUT beauty SDK for iOS.'
  s.description      = <<-DESC
Bebebus Live Beauty SDK provides real-time CoreImage, Metal C++17 & MediaPipe face tracking, skin-aware variance-guided smoothing, whitening, rosy tone, facial reshape, UV makeup, and 3D LUT filters for live streaming and RTC pipelines on iOS. Live demo & experience testbed: https://dh.video
                       DESC
  s.homepage         = 'https://dh.video'
  s.license          = { :type => 'Apache-2.0', :file => 'LICENSE' }
  s.author           = { 'Bebebus Open Source' => 'opensource@bebebus.io' }
  s.source           = { :git => 'https://github.com/bebebus/live-beauty-sdk.git', :tag => "v#{s.version}" }
  s.source_files     = [
    'ios/Classes/**/*.{h,m,mm}',
    'core/include/**/*.h',
    'core/src/config.cpp',
    'core/src/engine.cpp',
    'core/src/bundle/*.cpp',
    'core/src/math/*.cpp',
    'core/src/rhi/render_pipeline.cpp',
    'core/src/rhi/metal/*.{h,mm}',
  ]
  s.public_header_files = 'ios/Classes/**/*.h'
  s.static_framework = true
  s.frameworks       = 'Foundation', 'AVFoundation', 'Accelerate', 'CoreImage', 'CoreGraphics', 'CoreMedia', 'CoreVideo', 'ImageIO', 'QuartzCore', 'Metal', 'Vision'
  s.libraries        = 'c++'
  s.resource_bundles = {
    'LiveBeautyModels' => [
      'ios/Resources/face_landmarker.task',
      'ios/Resources/selfie_multiclass_256x256.tflite',
      'android/live-beauty/src/main/assets/luts/*.png',
      'android/live-beauty/src/main/assets/makeup/*.png',
    ]
  }
  s.dependency 'MediaPipeTasksVision', '0.10.35'
  s.platform         = :ios, '15.0'
  s.pod_target_xcconfig = {
    'DEFINES_MODULE' => 'YES',
    'CLANG_CXX_LANGUAGE_STANDARD' => 'c++17',
    'COMPRESS_PNG_FILES' => 'NO',
    'STRIP_PNG_TEXT' => 'NO',
    'HEADER_SEARCH_PATHS' => '"$(PODS_TARGET_SRCROOT)/core/include" "$(PODS_TARGET_SRCROOT)/core/src/rhi/metal"',
  }
end
