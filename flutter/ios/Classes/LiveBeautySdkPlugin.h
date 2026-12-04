#import <Flutter/Flutter.h>
#if __has_include(<LiveBeautySDK/FLTVideoEffects.h>)
#import <LiveBeautySDK/FLTVideoEffects.h>
#import <LiveBeautySDK/FLTLiveBeautyMetalEngine.h>
#else
#import "FLTVideoEffects.h"
#import "FLTLiveBeautyMetalEngine.h"
#endif

NS_ASSUME_NONNULL_BEGIN

/// Exposes the shared `FLTVideoEffects` & `FLTLiveBeautyMetalEngine` processors so host iOS camera /
/// WebRTC / RTC capture pipelines inside the same Flutter app can drive C++17 Metal or CoreImage.
@interface LiveBeautySdkPlugin : NSObject <FlutterPlugin, FlutterStreamHandler>

@property(class, nonatomic, readonly, nullable) FLTVideoEffects *sharedEffects;
@property(class, nonatomic, readonly, nullable) FLTLiveBeautyMetalEngine *sharedMetalEngine;

@end

NS_ASSUME_NONNULL_END
