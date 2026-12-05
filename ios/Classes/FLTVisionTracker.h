#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

/**
 * Asynchronous Apple Vision Neural Engine (ANE) tracker for iOS 15+ / macOS 12+:
 * - `VNGeneratePersonSegmentationRequest`: 0 MB bundle overhead, hardware-accelerated soft-alpha portrait matte (`OneComponent8` CVPixelBuffer);
 * - `VNDetectHumanBodyPoseRequest`: 19-joint body skeleton mapped into MediaPipe 33-landmark top-down layout (`x, y, confidence`);
 * - Optional lightweight 128x128 top-down RGBA downsample for C++17 + ARM NEON foreground occlusion & Face-ROI skin residual.
 */
@interface FLTVisionTracker : NSObject

/** Quality tier: 0 = Fast (Lite), 1 = Balanced (Standard/Ultra). */
@property(nonatomic, assign) int qualityLevel;

/** Current engine load level (0..3) used to pace Vision segmentation interval (33/66/100ms). */
@property(nonatomic, assign) int loadLevel;

/** v3.9.11 (#6): Background gate preventing ANE/Metal Vision dispatch after entering background. */
- (void)setBackgrounded:(BOOL)backgrounded;

/** v3.9.14 (#20): Synchronously drain any in-flight Vision GPU/ANE block before DidEnterBackground returns. */
- (void)waitUntilIdle;

/** Submit a camera CVPixelBuffer asynchronously; drops immediately if a request is already in flight. */
- (void)submitPixelBuffer:(CVPixelBufferRef)pixelBuffer
          sampleTimestamp:(int64_t)sampleTsMs
         wantSegmentation:(BOOL)wantSeg
             wantBodyPose:(BOOL)wantPose
              wantFaceAux:(BOOL)wantAux
          onAuxRgbaSample:(nullable void (^)(const uint8_t *rgba, int width, int height))auxBlock;

/** v3.9/v3.9.10: Extended async submission with aspect-preserving 256x256 MediaPipe 6-class selfie_multiclass planar masks (~10 Hz). */
- (void)submitPixelBuffer:(CVPixelBufferRef)pixelBuffer
          sampleTimestamp:(int64_t)sampleTsMs
         wantSegmentation:(BOOL)wantSeg
             wantBodyPose:(BOOL)wantPose
              wantFaceAux:(BOOL)wantAux
           wantMulticlass:(BOOL)wantMulticlass
          onAuxRgbaSample:(nullable void (^)(const uint8_t *rgba, int width, int height))auxBlock
       onMulticlassPlanes:(nullable void (^)(const float * const _Nonnull * _Nonnull planes, int width, int height, int padX, int padY, int validW, int validH, int64_t sampleTsMs))multiclassBlock;

/** v3.9.10 (#23): Reclaim idle MediaPipe multiclass segmenter after 5s of non-use even when bypassed. */
- (void)reclaimIdleIfNeededAtMs:(int64_t)nowMs;

/** Pure helper shared by runtime and unit tests (#23). */
+ (BOOL)shouldReclaimIdleMulticlassWithWanted:(BOOL)wantMulticlass
                                 hasSegmenter:(BOOL)hasSegmenter
                                  idleSinceMs:(int64_t)idleSinceMs
                                        nowMs:(int64_t)nowMs;

/** Pure helper shared by runtime and unit tests (#24): aspect-preserving 256x256 BGRA letterbox with 128 grey padding. */
+ (BOOL)letterboxBgraPixelBuffer:(CVPixelBufferRef)src
               into256x256Buffer:(CVPixelBufferRef)dst
                         outPadX:(nullable int *)outPadX
                         outPadY:(nullable int *)outPadY
                       outValidW:(nullable int *)outValidW
                       outValidH:(nullable int *)outValidH;

/** Copy latest OneComponent8 person segmentation CVPixelBuffer (caller must CFRelease if non-null). */
- (nullable CVPixelBufferRef)copyLatestPersonMaskBuffer:(nullable int64_t *)outSampleTsMs CF_RETURNS_RETAINED;

/** Poll latest 33-point MediaPipe-compatible top-down pose array (`33 * 3` floats: x, y, visibility) if updated since last poll. */
- (BOOL)pollLatestBodyPose:(float *)outXyv99 sampleTimestamp:(int64_t *)outSampleTsMs;

/**
 * Poll latest body pose outcome since last call:
 * - `1`: valid 33-point pose copied into `outXyv99` and timestamp written to `outSampleTsMs`;
 * - `-1`: body pose inference ran and detected no valid subject (miss timestamp written to `outSampleTsMs`);
 * - `0`: no new body pose result since last poll.
 */
- (int)pollBodyPoseResult:(float *)outXyv99 sampleTimestamp:(int64_t *)outSampleTsMs;

/** Test helper to inject a body pose miss event cleanly without requiring live camera Vision inference. */
- (void)recordBodyPoseMissForTestingAtMs:(int64_t)sampleTsMs;

/** Map tier/load quality (0=Fast, 1=Balanced) to VNGeneratePersonSegmentationRequestQualityLevel raw value. */
+ (NSInteger)visionSegmentationQualityForTierQuality:(int)qualityLevel;

- (void)reset;

@end

NS_ASSUME_NONNULL_END
