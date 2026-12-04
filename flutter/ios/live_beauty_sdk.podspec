Pod::Spec.new do |s|
  s.name             = 'live_beauty_sdk'
  s.version          = '3.9.14'
  s.summary          = 'Real-time GPU live beauty SDK for Flutter (iOS Metal C++17 + CoreImage + MediaPipe 478-pt).'
  s.description      = <<-DESC
    Flutter wrapper for Bebebus Live Beauty SDK on iOS (delegates to LiveBeautySDK Metal C++17 + CoreImage + MediaPipe 478-pt face geometry). Live demo & experience testbed: https://dh.video
  DESC
  s.homepage         = 'https://dh.video'
  s.license          = { :type => 'Apache-2.0', :file => '../../LICENSE' }
  s.author           = { 'Bebebus Open Source' => 'opensource@bebebus.io' }
  s.source           = { :path => '.' }
  s.source_files     = 'Classes/**/*.{h,m}'
  s.public_header_files = 'Classes/**/*.h'
  s.dependency 'Flutter'
  s.dependency 'LiveBeautySDK', '3.9.14'
  s.platform = :ios, '15.0'
  s.pod_target_xcconfig = {
    'DEFINES_MODULE' => 'YES',
    'EXCLUDED_ARCHS[sdk=iphonesimulator*]' => 'i386'
  }
end
