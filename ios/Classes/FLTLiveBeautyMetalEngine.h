#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import "FLTVideoEffects.h"

NS_ASSUME_NONNULL_BEGIN

/**
 * Full-featured iOS/macOS Metal beauty engine backed by the unified C++17 core (`livebeauty::LiveBeautyEngine`).
 * Provides full v3.5 parity with Android: 15-axis C∞ diffeomorphic mesh warp, 3D normal studio relighting,
 * T-zone oil control, seamless neck-face continuity, ambient WB & bangs/occlusion-gated PBR UV makeup,
 * salon hair dye & Angel-Ring shine, Apple Vision ANE portrait matting & 33-pt 5-axis body reshape,
 * isolated blemish healer + C++17 NEON residual, and 3D curved head-occluded AR accessories.
 */
@interface FLTLiveBeautyMetalEngine : NSObject <FLTVideoEffectsMetalBackend>

@property(nonatomic, readonly) BOOL isReady;

/** Current live RTMP bitrate ratio in [0.1, 1.0] (1.0 when previewing or full bitrate). */
@property(atomic, assign) float bitrateRatio;
/** YES while iOS app is resigning active / backgrounded; Metal GPU submissions are skipped safely (#5). */
@property(atomic, readonly) BOOL isBackgrounded;

/** v3.9.10 (#5): Test hook to exercise background Metal submission gate cleanly. */
- (void)setBackgroundedForTesting:(BOOL)backgrounded;

/** v3.9.14 (#41): Synchronize initial/host background state into Metal engine and Vision tracker. */
- (void)setBackgrounded:(BOOL)backgrounded;

/** v3.9.15 (#17): Drain any in-flight Vision worker work synchronously during camera teardown. */
- (void)waitUntilVisionIdle;

/** v3.9.14 (#22): Forward idle-reclaim tick to Vision multiclass segmenter even while bypassed. */
- (void)reclaimIdleIfNeededAtMs:(int64_t)nowMs;

/** v3.9.10 (#26): Temporarily bypass processing (e.g. compareOriginal) without tearing down GPU LUT/VBG/AR assets. */
- (void)setBypassed:(BOOL)bypassed;

/** v3.9.10 (#29): Notify C++ engine when device IMU detects rapid camera shake. */
- (void)setCameraShaking:(BOOL)shaking;

/** Optional native telemetry callbacks aligned with Android DartMessenger EventChannel events. */
@property(atomic, copy, nullable) void (^onLowLightChanged)(BOOL dark);
@property(atomic, copy, nullable) void (^onBodyLegsHiddenChanged)(BOOL hidden);
@property(atomic, copy, nullable) void (^onEffectsReducedChanged)(int level);

- (instancetype)init;

/** Thread-safe configuration update using the unified 50+ key dictionary contract. */
- (void)setConfiguration:(NSDictionary<NSString *, id> *)config;

/** Load RGBA8 atlas or 512x512 3D LUT image from CGImageRef into Metal GPU texture. */
- (BOOL)setAssetImage:(nullable CGImageRef)image forSlot:(NSString *)slot;

/** Update ambient illuminant RGB white-balance ratios [0.65..1.35] for makeup color adaptation. */
- (void)setAmbientR:(float)r g:(float)g b:(float)b;

/** Bind optional R8 face-parsing / hand-occlusion mask texture (255=visible skin, 0=occluded). */
- (void)setOcclusionMaskTexture:(nullable id<MTLTexture>)occlusionMask;

/** Bind optional face-ROI neural retouching residual delta texture (RGBA8, 0.5=zero delta, A=confidence). */
- (void)setAiResidualTexture:(nullable id<MTLTexture>)residualTex
                     roiLeft:(float)roiLeft
                      roiTop:(float)roiTop
                    roiWidth:(float)roiWidth
                   roiHeight:(float)roiHeight
                    strength:(float)strength;

/** Configure a 3D head-occluded AR accessory slot (0..3) with optional spring pendulum physics. */
- (void)setAr3dAccessoryAtSlot:(int)slot
                       enabled:(BOOL)enabled
                        anchor:(int)anchor
                       texture:(nullable id<MTLTexture>)texture
                         scale:(float)scale
                       offsetX:(float)offsetX
                       offsetY:(float)offsetY
                       offsetZ:(float)offsetZ
                        yawRad:(float)yawRad
                      pitchRad:(float)pitchRad
                       rollRad:(float)rollRad
                       opacity:(float)opacity
                 textureAspect:(float)textureAspect
               springStiffness:(float)springStiffness
                 springDamping:(float)springDamping
                 headOcclusion:(BOOL)headOcclusion;

/** Extended 3D AR accessory configuration with curved mesh preset & expression trigger rule. */
- (void)setAr3dAccessoryAtSlot:(int)slot
                       enabled:(BOOL)enabled
                        anchor:(int)anchor
                       texture:(nullable id<MTLTexture>)texture
                         scale:(float)scale
                       offsetX:(float)offsetX
                       offsetY:(float)offsetY
                       offsetZ:(float)offsetZ
                        yawRad:(float)yawRad
                      pitchRad:(float)pitchRad
                       rollRad:(float)rollRad
                       opacity:(float)opacity
                 textureAspect:(float)textureAspect
               springStiffness:(float)springStiffness
                 springDamping:(float)springDamping
                 headOcclusion:(BOOL)headOcclusion
                    meshPreset:(int)meshPreset
                   triggerRule:(int)triggerRule;

- (void)clearAr3dAccessories;

/** v3.9.14 (#17): Configure or clear a 2D face-anchored AR sticker layer (`slot` 0..3). */
- (void)setStickerAtSlot:(int)slot
                 enabled:(BOOL)enabled
                  anchor:(int)anchor
                 texture:(nullable id<MTLTexture>)texture
                   scale:(float)scale
                 offsetX:(float)offsetX
                 offsetY:(float)offsetY
             rotationRad:(float)rotationRad
                 opacity:(float)opacity
           textureAspect:(float)textureAspect
             triggerRule:(int)triggerRule;
- (void)clearStickers;

/** Submit 468/478-pt MediaPipe normalized face landmarks (y-down, interleaved x0,y0,x1,y1,...). */
- (BOOL)submitFaceLandmarks:(const float *)mpXy
                 pointCount:(int)pointCount
                      width:(int)width
                     height:(int)height
                 sampleTsMs:(int64_t)sampleTsMs
                 receivedMs:(int64_t)receivedMs;

/** v3.9: Submit 1..2 simultaneous 468/478-pt faces for dual-face co-streaming parity. */
- (int)submitMultiFaceLandmarks:(const float *)face0
                    face0Points:(int)face0Points
                          face1:(nullable const float *)face1
                    face1Points:(int)face1Points
                          width:(int)width
                         height:(int)height
                     sampleTsMs:(int64_t)sampleTsMs
                     receivedMs:(int64_t)receivedMs;

/** v3.9: Submit 6-plane MediaPipe selfie_multiclass confidence masks `[0=bg..5=accessories]` in `[0..1]`. */
- (BOOL)submitMulticlass6Planar:(const float * const _Nonnull * _Nonnull)planes
                          width:(int)width
                         height:(int)height
                     sampleTsMs:(int64_t)sampleTsMs;

/** v3.9.10 (#24): Letterbox-aware 6-plane MediaPipe selfie_multiclass confidence masks submission. */
- (BOOL)submitMulticlass6Planar:(const float * const _Nonnull * _Nonnull)planes
                          width:(int)width
                         height:(int)height
                           padX:(int)padX
                           padY:(int)padY
                         validW:(int)validW
                         validH:(int)validH
                     sampleTsMs:(int64_t)sampleTsMs;

- (void)submitFaceMissAtMs:(int64_t)sampleTsMs;

/** v3.2: Submit 33-point top-down body pose (`33 * 3` floats: x, y, visibility). */
- (BOOL)submitBodyPose:(const float *)poseXyv99
            pointCount:(int)pointCount
                 width:(int)width
                height:(int)height
            sampleTsMs:(int64_t)sampleTsMs;
- (void)submitBodyMissAtMs:(int64_t)sampleTsMs;

/** v3.2: Submit distilled Face Blendshapes for reactive 3D AR / sticker animation. */
- (void)submitFaceBlendshapesWithSmile:(float)smile
                               jawOpen:(float)jawOpen
                                browUp:(float)browUp
                                 blink:(float)blink
                             cheekPuff:(float)cheekPuff
                             tongueOut:(float)tongueOut;

/** v3.2: Submit top-down RGBA sample for built-in C++17 + ARM NEON occlusion & Face-ROI skin residual. */
- (BOOL)submitAuxRgbaSample:(const uint8_t *)rgbaTopDown
                      width:(int)width
                     height:(int)height
            retouchStrength:(float)retouchStrength;

/** v3.2: Configure virtual background CGImage (`mode`: @"none" / @"blur" / @"virtual_image" / @"virtual_blur"). */
- (BOOL)setVirtualBackgroundImage:(nullable CGImageRef)image
                             mode:(NSString *)mode
                         strength:(float)strength;

/**
 * v3.2: Drive built-in asynchronous Apple Vision ANE tracker (`VNGeneratePersonSegmentationRequest` +
 * `VNDetectHumanBodyPoseRequest` + C++17 NEON face aux) directly from a camera `CVPixelBufferRef`.
 */
- (void)submitVisionPixelBuffer:(CVPixelBufferRef)pixelBuffer
               frameTimestampMs:(int64_t)frameTsMs;

/** v3.5: Parse and apply a declarative `.lbfx` Effect Bundle JSON manifest. */
- (BOOL)applyEffectBundleJson:(NSString *)manifestJson;

- (void)resetTracking;

/** Query live C++17 performance telemetry & resolved hardware tier. */
- (NSDictionary<NSString *, NSNumber *> *)statsDictionary;

/** Process an RGBA8/BGRA8 Metal texture directly (zero-copy GPU-to-GPU). */
- (nullable id<MTLTexture>)processTexture:(id<MTLTexture>)inputTexture
                         frameTimestampMs:(int64_t)frameTsMs
                                    nowMs:(int64_t)nowMs;

/** Extended Metal processing with optional person/hair masks, light luma & bitrate ratio. */
- (nullable id<MTLTexture>)processTexture:(id<MTLTexture>)inputTexture
                         frameTimestampMs:(int64_t)frameTsMs
                                    nowMs:(int64_t)nowMs
                               personMask:(nullable id<MTLTexture>)personMask
                                 hairMask:(nullable id<MTLTexture>)hairMask
                          hairMaskStampMs:(int64_t)hairMaskStampMs
                                lightLuma:(float)lightLuma
                             bitrateRatio:(float)bitrateRatio;

/** Process a BGRA/RGBA CVPixelBuffer via CVMetalTextureCache zero-copy bridge. Caller owns returned buffer. */
- (nullable CVPixelBufferRef)copyProcessedPixelBuffer:(CVPixelBufferRef)pixelBuffer
                                     frameTimestampMs:(int64_t)frameTsMs
                                                nowMs:(int64_t)nowMs CF_RETURNS_RETAINED;

/** Pure host parity helpers shared by runtime and unit tests. */
+ (void)estimateAmbientRgbFromPixels:(const uint8_t *)pixels
                               width:(size_t)width
                              height:(size_t)height
                         bytesPerRow:(size_t)bytesPerRow
                              isBgra:(BOOL)isBgra
                            faceLeft:(float)faceLeft
                             faceTop:(float)faceTop
                           faceWidth:(float)faceWidth
                          faceHeight:(float)faceHeight
                                outR:(float *)outR
                                outG:(float *)outG
                                outB:(float *)outB;

+ (int)hostLoadLevelForThermalState:(NSProcessInfoThermalState)thermalState;
+ (int)resolveVisionQualityForTier:(int)resolvedTier loadLevel:(int)loadLevel;
+ (BOOL)isSemanticMulticlassFreshAtMs:(int64_t)nowMs
                         lastSubmitMs:(int64_t)lastSubmitMs
                            loadLevel:(int)loadLevel;
+ (BOOL)shouldHoldAneHairMaskAtMs:(int64_t)nowMs
                      lastValidMs:(int64_t)lastValidMs
                        loadLevel:(int)loadLevel
                         wantHair:(BOOL)wantHair;
+ (nullable CGImageRef)createProceduralVirtualBackgroundForPreset:(NSString *)preset
                                                     phaseRadians:(float)phaseRad CF_RETURNS_RETAINED;
+ (BOOL)inspectConfig:(NSDictionary<NSString *, id> *)config
            hasVbgTex:(BOOL)hasVbgTex
    outBackgroundMode:(nullable int *)outBackgroundMode
       outChromaColor:(nullable int *)outChromaColor
        outSimilarity:(nullable float *)outSimilarity
        outSmoothness:(nullable float *)outSmoothness
           outDespill:(nullable float *)outDespill;

/** Pure Vision/aux task gating helper shared by submitVisionPixelBuffer and unit tests (v3.9.9). */
+ (void)resolveVisionTaskFlagsWithBgMode:(int)bgMode
                                  bgBlur:(float)bgBlur
                                 wantVbg:(BOOL)wantVbg
                                wantHair:(BOOL)wantHair
                               hasMakeup:(BOOL)hasMakeup
                           blemishRemove:(float)blemishRemove
                             faceVisible:(BOOL)faceVisible
                                 mcFresh:(BOOL)mcFresh
                               loadLevel:(int)loadLevel
                              outWantSeg:(nullable BOOL *)outWantSeg
                       outWantMulticlass:(nullable BOOL *)outWantMulticlass
                          outNeedAuxCore:(nullable BOOL *)outNeedAuxCore
                              outWantAux:(nullable BOOL *)outWantAux;

/** Pure BGRA -> RGBA + preferredTransform rotation/scale helper for custom_video VBG (v3.9.9/v3.9.10). */
+ (BOOL)transformBgraPixels:(const uint8_t *)srcBgra
                      width:(size_t)srcW
                     height:(size_t)srcH
                bytesPerRow:(size_t)stride
         preferredTransform:(CGAffineTransform)transform
                    maxSide:(size_t)maxSide
                 outRgbaBuf:(uint8_t *)outRgba
             outRgbaCapBytes:(size_t)outCapBytes
                   outWidth:(int *)outW
                  outHeight:(int *)outH;

/** Pure helper shared by runtime and unit tests (#29): derive top-down hand palm shield coords from 33-pt pose. */
+ (void)deriveHandShieldFromPose33:(const float *)poseXyv99
                         outHand0X:(float *)outH0X
                         outHand0Y:(float *)outH0Y
                         outHand1X:(float *)outH1X
                         outHand1Y:(float *)outH1Y;

/** Pure helper shared by runtime and unit tests (#29/#5): detect camera shake from optional accelerometer (g) + gyro (rad/s). */
+ (BOOL)isShakeDetectedWithHasAccel:(BOOL)hasAccel
                             accelX:(double)ax y:(double)ay z:(double)az
                            hasGyro:(BOOL)hasGyro
                              gyroX:(double)gx y:(double)gy z:(double)gz;

+ (BOOL)isShakeDetectedWithAccelX:(double)ax y:(double)ay z:(double)az
                            gyroX:(double)gx y:(double)gy z:(double)gz;

/** Pure helper shared by runtime and unit tests (#1): validate app-sandbox VBG/bundle paths (tmp, Caches, Documents, Application Support). */
+ (BOOL)isAllowedSandboxPath:(NSString *)rawPath;

@end

NS_ASSUME_NONNULL_END
