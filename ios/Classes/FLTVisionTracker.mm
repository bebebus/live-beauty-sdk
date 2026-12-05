#import "FLTVisionTracker.h"

#import <CoreGraphics/CoreGraphics.h>
#import <TargetConditionals.h>
#import <Vision/Vision.h>
#if TARGET_OS_IOS && __has_include(<MediaPipeTasksVision/MediaPipeTasksVision.h>)
#import <MediaPipeTasksVision/MediaPipeTasksVision.h>
#define FLT_HAS_MPP_SEGMENTER 1
#else
#define FLT_HAS_MPP_SEGMENTER 0
#endif
#include <atomic>
#include <cstring>
#include <mutex>
#include <vector>

@implementation FLTVisionTracker {
    dispatch_queue_t _queue;
    std::atomic<bool> _inFlight;
    std::atomic<bool> _inBackground;
    std::atomic<uint64_t> _epoch;
    std::mutex _lock;

    VNSequenceRequestHandler *_seqHandler API_AVAILABLE(ios(15.0), macos(12.0));
    uint64_t _seqHandlerEpoch;
    VNGeneratePersonSegmentationRequest *_segReq API_AVAILABLE(ios(15.0), macos(12.0));
    VNDetectHumanBodyPoseRequest *_poseReq API_AVAILABLE(ios(14.0), macos(11.0));
#if FLT_HAS_MPP_SEGMENTER
    MPPImageSegmenter *_multiclassSegmenter;
    CVPixelBufferRef _mcLetterboxBuf;
    BOOL _multiclassFailed;
    int64_t _lastMulticlassInferTsMs;
    int64_t _multiclassIdleSinceMs;
    std::atomic<bool> _hasMulticlassSegmenter;
#endif

    CVPixelBufferRef _latestMask;
    int64_t _latestMaskTsMs;

    float _latestPoseXyv[33 * 3];
    int64_t _latestPoseTsMs;
    bool _poseDirty;
    int64_t _latestPoseMissTsMs;
    bool _poseMissDirty;

    std::atomic<int64_t> _lastSegMs;
    std::atomic<int64_t> _lastPoseMs;
    std::atomic<int64_t> _lastAuxMs;
    std::atomic<int64_t> _lastMulticlassMs;
    std::vector<uint8_t> _auxRgba;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _qualityLevel = 1;
        _loadLevel = 0;
        _inFlight.store(false);
        _inBackground.store(false);
        _epoch.store(1);
        _seqHandlerEpoch = 0;
        _latestMask = nullptr;
        _latestMaskTsMs = -1;
        _latestPoseTsMs = -1;
        _poseDirty = false;
        _latestPoseMissTsMs = -1;
        _poseMissDirty = false;
        _lastSegMs.store(INT64_MIN, std::memory_order_relaxed);
        _lastPoseMs.store(INT64_MIN, std::memory_order_relaxed);
        _lastAuxMs.store(INT64_MIN, std::memory_order_relaxed);
        _lastMulticlassMs.store(INT64_MIN, std::memory_order_relaxed);
#if FLT_HAS_MPP_SEGMENTER
        _mcLetterboxBuf = nullptr;
        _multiclassFailed = NO;
        _lastMulticlassInferTsMs = 0;
        _multiclassIdleSinceMs = INT64_MIN;
        _hasMulticlassSegmenter.store(false, std::memory_order_relaxed);
#endif
        std::memset(_latestPoseXyv, 0, sizeof(_latestPoseXyv));

        dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(
            DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INITIATED, 0);
        _queue = dispatch_queue_create("com.bebebus.livebeauty.vision", attr);
    }
    return self;
}

- (void)dealloc {
    std::lock_guard<std::mutex> guard(_lock);
    if (_latestMask) {
        CFRelease(_latestMask);
        _latestMask = nullptr;
    }
#if FLT_HAS_MPP_SEGMENTER
    if (_mcLetterboxBuf) {
        CFRelease(_mcLetterboxBuf);
        _mcLetterboxBuf = nullptr;
    }
#endif
}

- (void)reset {
    _epoch.fetch_add(1, std::memory_order_acq_rel);
    std::lock_guard<std::mutex> guard(_lock);
    if (_latestMask) {
        CFRelease(_latestMask);
        _latestMask = nullptr;
    }
    _latestMaskTsMs = -1;
    _latestPoseTsMs = -1;
    _poseDirty = false;
    _latestPoseMissTsMs = -1;
    _poseMissDirty = false;
    _lastSegMs.store(INT64_MIN, std::memory_order_relaxed);
    _lastPoseMs.store(INT64_MIN, std::memory_order_relaxed);
    _lastAuxMs.store(INT64_MIN, std::memory_order_relaxed);
    _lastMulticlassMs.store(INT64_MIN, std::memory_order_relaxed);
}

- (void)submitPixelBuffer:(CVPixelBufferRef)pixelBuffer
          sampleTimestamp:(int64_t)sampleTsMs
         wantSegmentation:(BOOL)wantSeg
             wantBodyPose:(BOOL)wantPose
              wantFaceAux:(BOOL)wantAux
          onAuxRgbaSample:(nullable void (^)(const uint8_t *rgba, int width, int height))auxBlock {
    [self submitPixelBuffer:pixelBuffer
            sampleTimestamp:sampleTsMs
           wantSegmentation:wantSeg
               wantBodyPose:wantPose
                wantFaceAux:wantAux
             wantMulticlass:NO
            onAuxRgbaSample:auxBlock
         onMulticlassPlanes:nil];
}

+ (BOOL)shouldReclaimIdleMulticlassWithWanted:(BOOL)wantMulticlass
                                 hasSegmenter:(BOOL)hasSegmenter
                                  idleSinceMs:(int64_t)idleSinceMs
                                        nowMs:(int64_t)nowMs {
    if (wantMulticlass || !hasSegmenter || idleSinceMs == INT64_MIN) return NO;
    return (nowMs - idleSinceMs >= 5000) ? YES : NO;
}

+ (BOOL)letterboxBgraPixelBuffer:(CVPixelBufferRef)src
               into256x256Buffer:(CVPixelBufferRef)dst
                         outPadX:(nullable int *)outPadX
                         outPadY:(nullable int *)outPadY
                       outValidW:(nullable int *)outValidW
                       outValidH:(nullable int *)outValidH {
    if (!src || !dst) return NO;
    const OSType sFmt = CVPixelBufferGetPixelFormatType(src);
    const OSType dFmt = CVPixelBufferGetPixelFormatType(dst);
    if ((sFmt != kCVPixelFormatType_32BGRA && sFmt != kCVPixelFormatType_32RGBA) ||
        dFmt != kCVPixelFormatType_32BGRA) {
        return NO;
    }
    const size_t srcW = CVPixelBufferGetWidth(src);
    const size_t srcH = CVPixelBufferGetHeight(src);
    const size_t dstW = CVPixelBufferGetWidth(dst);
    const size_t dstH = CVPixelBufferGetHeight(dst);
    if (srcW == 0 || srcH == 0 || dstW != 256 || dstH != 256) return NO;

    int validW = 256;
    int validH = 256;
    if (srcW >= srcH) {
        validW = 256;
        validH = std::max(1, static_cast<int>((static_cast<uint64_t>(srcH) * 256ULL + srcW / 2ULL) / srcW));
    } else {
        validH = 256;
        validW = std::max(1, static_cast<int>((static_cast<uint64_t>(srcW) * 256ULL + srcH / 2ULL) / srcH));
    }
    const int padX = (256 - validW) / 2;
    const int padY = (256 - validH) / 2;

    if (CVPixelBufferLockBaseAddress(src, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return NO;
    if (CVPixelBufferLockBaseAddress(dst, 0) != kCVReturnSuccess) {
        CVPixelBufferUnlockBaseAddress(src, kCVPixelBufferLock_ReadOnly);
        return NO;
    }
    const uint8_t *sBase = static_cast<const uint8_t *>(CVPixelBufferGetBaseAddress(src));
    uint8_t *dBase = static_cast<uint8_t *>(CVPixelBufferGetBaseAddress(dst));
    const size_t sStride = CVPixelBufferGetBytesPerRow(src);
    const size_t dStride = CVPixelBufferGetBytesPerRow(dst);
    const bool sIsBgra = (sFmt == kCVPixelFormatType_32BGRA);

    if (!sBase || !dBase || sStride < srcW * 4 || dStride < 256 * 4) {
        CVPixelBufferUnlockBaseAddress(dst, 0);
        CVPixelBufferUnlockBaseAddress(src, kCVPixelBufferLock_ReadOnly);
        return NO;
    }

    // Fill entire 256x256 with neutral grey (128, 128, 128, 255) for padding bars (matches Android MulticlassFaceBodyParser)
    for (int y = 0; y < 256; ++y) {
        uint8_t *dRow = dBase + static_cast<size_t>(y) * dStride;
        for (int x = 0; x < 256; ++x) {
            dRow[x * 4 + 0] = 128;
            dRow[x * 4 + 1] = 128;
            dRow[x * 4 + 2] = 128;
            dRow[x * 4 + 3] = 255;
        }
    }
    for (int y = 0; y < validH; ++y) {
        const size_t sy = (static_cast<size_t>(y) * srcH) / static_cast<size_t>(validH);
        const uint8_t *sRow = sBase + sy * sStride;
        uint8_t *dRow = dBase + static_cast<size_t>(padY + y) * dStride + static_cast<size_t>(padX) * 4u;
        for (int x = 0; x < validW; ++x) {
            const size_t sx = (static_cast<size_t>(x) * srcW) / static_cast<size_t>(validW);
            const uint8_t *sp = sRow + sx * 4u;
            if (sIsBgra) {
                dRow[x * 4 + 0] = sp[0];
                dRow[x * 4 + 1] = sp[1];
                dRow[x * 4 + 2] = sp[2];
                dRow[x * 4 + 3] = 255;
            } else {
                dRow[x * 4 + 0] = sp[2];
                dRow[x * 4 + 1] = sp[1];
                dRow[x * 4 + 2] = sp[0];
                dRow[x * 4 + 3] = 255;
            }
        }
    }

    CVPixelBufferUnlockBaseAddress(dst, 0);
    CVPixelBufferUnlockBaseAddress(src, kCVPixelBufferLock_ReadOnly);
    if (outPadX) *outPadX = padX;
    if (outPadY) *outPadY = padY;
    if (outValidW) *outValidW = validW;
    if (outValidH) *outValidH = validH;
    return YES;
}

- (void)setBackgrounded:(BOOL)backgrounded {
    _inBackground.store(backgrounded == YES, std::memory_order_release);
}

- (void)waitUntilIdle {
    if (_queue) {
        dispatch_sync(_queue, ^{});
    }
}

- (void)reclaimIdleMulticlassOnQueueAtMs:(int64_t)nowMs {
#if FLT_HAS_MPP_SEGMENTER
    if (_multiclassSegmenter) {
        if (_multiclassIdleSinceMs == INT64_MIN) {
            _multiclassIdleSinceMs = nowMs;
        } else if ([FLTVisionTracker shouldReclaimIdleMulticlassWithWanted:NO
                                                              hasSegmenter:YES
                                                               idleSinceMs:_multiclassIdleSinceMs
                                                                     nowMs:nowMs]) {
            _multiclassSegmenter = nil;
            if (_mcLetterboxBuf) {
                CFRelease(_mcLetterboxBuf);
                _mcLetterboxBuf = nullptr;
            }
            _multiclassIdleSinceMs = INT64_MIN;
            _hasMulticlassSegmenter.store(false, std::memory_order_relaxed);
        }
    }
#else
    (void)nowMs;
#endif
}

- (void)reclaimIdleIfNeededAtMs:(int64_t)nowMs {
#if FLT_HAS_MPP_SEGMENTER
    if (!_hasMulticlassSegmenter.load(std::memory_order_relaxed)) return;
    bool expectedIdle = false;
    if (_inFlight.compare_exchange_strong(expectedIdle, true)) {
        dispatch_async(_queue, ^{
            [self reclaimIdleMulticlassOnQueueAtMs:nowMs];
            self->_inFlight.store(false);
        });
    }
#else
    (void)nowMs;
#endif
}

- (void)submitPixelBuffer:(CVPixelBufferRef)pixelBuffer
          sampleTimestamp:(int64_t)sampleTsMs
         wantSegmentation:(BOOL)wantSeg
             wantBodyPose:(BOOL)wantPose
              wantFaceAux:(BOOL)wantAux
           wantMulticlass:(BOOL)wantMulticlass
          onAuxRgbaSample:(nullable void (^)(const uint8_t *rgba, int width, int height))auxBlock
       onMulticlassPlanes:(nullable void (^)(const float * const _Nonnull * _Nonnull planes, int width, int height, int padX, int padY, int validW, int validH, int64_t sampleTsMs))multiclassBlock {
    // v3.9.11 (#6): Never launch new Vision/ANE requests while backgrounded.
    if (_inBackground.load(std::memory_order_acquire)) return;
    // v3.9.11 (#18): Release stale Vision person mask (>800ms) once segmentation is turned off.
    if (!wantSeg) {
        std::lock_guard<std::mutex> guard(_lock);
        if (_latestMask && (_latestMaskTsMs < 0 || std::llabs(sampleTsMs - _latestMaskTsMs) > 800)) {
            CFRelease(_latestMask);
            _latestMask = nullptr;
            _latestMaskTsMs = -1;
        }
    }
    if (!pixelBuffer || (!wantSeg && !wantPose && !wantAux && !wantMulticlass)) {
        // v3.9.11 (#4): Only dispatch standalone idle-reclaim task when no Vision work is scheduled,
        // so reclaimIdleIfNeededAtMs NEVER steals _inFlight from active seg/pose/aux tasks!
        if (!wantMulticlass) [self reclaimIdleIfNeededAtMs:sampleTsMs];
        return;
    }

    const int64_t prevSeg = _lastSegMs.load(std::memory_order_relaxed);
    const int64_t prevPose = _lastPoseMs.load(std::memory_order_relaxed);
    const int64_t prevAux = _lastAuxMs.load(std::memory_order_relaxed);
    const int64_t prevMc = _lastMulticlassMs.load(std::memory_order_relaxed);
    const int curLoad = self.loadLevel;
    const int64_t segIntervalMs = (curLoad >= 2) ? 100 : ((curLoad == 1) ? 66 : 33);
    const BOOL doSeg = wantSeg && (prevSeg == INT64_MIN || sampleTsMs - prevSeg >= segIntervalMs);
    const BOOL doPose = wantPose && (prevPose == INT64_MIN || sampleTsMs - prevPose >= 66);
    const BOOL doAux = wantAux && auxBlock != nil &&
                       (prevAux == INT64_MIN || (doSeg && prevSeg == INT64_MIN) || sampleTsMs - prevAux >= 95);
    const BOOL doMc = wantMulticlass && multiclassBlock != nil &&
                      (prevMc == INT64_MIN || sampleTsMs - prevMc >= 95);
    if (!doSeg && !doPose && !doAux && !doMc) {
        if (!wantMulticlass) [self reclaimIdleIfNeededAtMs:sampleTsMs];
        return;
    }

    bool expected = false;
    if (!_inFlight.compare_exchange_strong(expected, true)) return;

    const uint64_t reqEpoch = _epoch.load(std::memory_order_acquire);
    if (doSeg) _lastSegMs.store(sampleTsMs, std::memory_order_relaxed);
    if (doPose) _lastPoseMs.store(sampleTsMs, std::memory_order_relaxed);
    if (doAux) _lastAuxMs.store(sampleTsMs, std::memory_order_relaxed);
    if (doMc) _lastMulticlassMs.store(sampleTsMs, std::memory_order_relaxed);

    CVPixelBufferRetain(pixelBuffer);
    const int reqQuality = self.qualityLevel;
    void (^copiedAux)(const uint8_t *, int, int) = [auxBlock copy];
    void (^copiedMc)(const float * const *, int, int, int, int, int, int, int64_t) = [multiclassBlock copy];

    dispatch_async(_queue, ^{
        @autoreleasepool {
            if (!self->_inBackground.load(std::memory_order_acquire) &&
                self->_epoch.load(std::memory_order_acquire) == reqEpoch) {
                [self runOnQueueWithBuffer:pixelBuffer
                           sampleTimestamp:sampleTsMs
                                     epoch:reqEpoch
                                     doSeg:doSeg
                                    doPose:doPose
                                     doAux:doAux
                              doMulticlass:doMc
                            wantMulticlass:wantMulticlass
                              qualityLevel:reqQuality
                           onAuxRgbaSample:copiedAux
                        onMulticlassPlanes:copiedMc];
            }
        }
        CVPixelBufferRelease(pixelBuffer);
        self->_inFlight.store(false);
    });
}

+ (NSInteger)visionSegmentationQualityForTierQuality:(int)qualityLevel {
    if (@available(iOS 15.0, macOS 12.0, *)) {
        return (qualityLevel <= 0)
            ? (NSInteger)VNGeneratePersonSegmentationRequestQualityLevelFast
            : (NSInteger)VNGeneratePersonSegmentationRequestQualityLevelBalanced;
    }
    return (qualityLevel <= 0) ? 2 : 1;
}

- (void)runOnQueueWithBuffer:(CVPixelBufferRef)pb
             sampleTimestamp:(int64_t)sampleTsMs
                       epoch:(uint64_t)reqEpoch
                       doSeg:(BOOL)doSeg
                      doPose:(BOOL)doPose
                       doAux:(BOOL)doAux
                doMulticlass:(BOOL)doMulticlass
              wantMulticlass:(BOOL)wantMulticlass
                qualityLevel:(int)qualityLevel
             onAuxRgbaSample:(nullable void (^)(const uint8_t *rgba, int width, int height))auxBlock
          onMulticlassPlanes:(nullable void (^)(const float * const _Nonnull * _Nonnull planes, int width, int height, int padX, int padY, int validW, int validH, int64_t sampleTsMs))multiclassBlock {
    if (@available(iOS 15.0, macOS 12.0, *)) {
        if ((doSeg || doPose) && !_inBackground.load(std::memory_order_acquire)) {
            if (!_seqHandler || _seqHandlerEpoch != reqEpoch) {
                // v3.9.13 (#65): Recreate VNSequenceRequestHandler after reset/camera switch so stale
                // cross-camera sequence history does not bleed into the new stream.
                _seqHandler = [[VNSequenceRequestHandler alloc] init];
                _seqHandlerEpoch = reqEpoch;
            }
            NSMutableArray<VNRequest *> *requests = [NSMutableArray arrayWithCapacity:2];
            if (doSeg) {
                if (!_segReq) {
                    _segReq = [[VNGeneratePersonSegmentationRequest alloc] init];
                    _segReq.outputPixelFormat = kCVPixelFormatType_OneComponent8;
                }
                // Honor resolved qualityLevel (0 = Fast for Lite tier / L1+ overload, 1 = Balanced for Standard/Ultra L0).
                _segReq.qualityLevel = (VNGeneratePersonSegmentationRequestQualityLevel)
                    [FLTVisionTracker visionSegmentationQualityForTierQuality:qualityLevel];
                [requests addObject:_segReq];
            }
            if (doPose) {
                if (!_poseReq) {
                    _poseReq = [[VNDetectHumanBodyPoseRequest alloc] init];
                }
                [requests addObject:_poseReq];
            }

            if (_inBackground.load(std::memory_order_acquire)) return;
            NSError *err = nil;
            const BOOL ok = [_seqHandler performRequests:requests onCVPixelBuffer:pb error:&err];
            if (ok && !err && _epoch.load(std::memory_order_acquire) == reqEpoch) {
                if (doSeg) {
                    VNPixelBufferObservation *obs = _segReq.results.firstObject;
                    CVPixelBufferRef maskBuf = obs.pixelBuffer;
                    if (maskBuf) {
                        CVPixelBufferRetain(maskBuf);
                        std::lock_guard<std::mutex> guard(_lock);
                        if (_epoch.load(std::memory_order_acquire) == reqEpoch) {
                            if (_latestMask) CFRelease(_latestMask);
                            _latestMask = maskBuf;
                            _latestMaskTsMs = sampleTsMs;
                        } else {
                            CFRelease(maskBuf);
                        }
                    }
                }
                if (doPose) {
                    VNHumanBodyPoseObservation *poseObs = _poseReq.results.firstObject;
                    bool poseValid = false;
                    if (poseObs) {
                        float mapped[33 * 3];
                        if ([self mapBodyObservation:poseObs toMediaPipe33:mapped]) {
                            std::lock_guard<std::mutex> guard(_lock);
                            if (_epoch.load(std::memory_order_acquire) == reqEpoch) {
                                std::memcpy(_latestPoseXyv, mapped, sizeof(mapped));
                                _latestPoseTsMs = sampleTsMs;
                                _poseDirty = true;
                                _poseMissDirty = false;
                            }
                            poseValid = true;
                        }
                    }
                    if (!poseValid) {
                        std::lock_guard<std::mutex> guard(_lock);
                        if (_epoch.load(std::memory_order_acquire) == reqEpoch) {
                            _latestPoseMissTsMs = sampleTsMs;
                            _poseMissDirty = true;
                            _poseDirty = false;
                        }
                    }
                }
            } else if (doPose && !_inBackground.load(std::memory_order_acquire) &&
                       _epoch.load(std::memory_order_acquire) == reqEpoch) {
                std::lock_guard<std::mutex> guard(_lock);
                if (_epoch.load(std::memory_order_acquire) == reqEpoch) {
                    _latestPoseMissTsMs = sampleTsMs;
                    _poseMissDirty = true;
                    _poseDirty = false;
                }
            }
        }
    }

    if (doAux && auxBlock && !_inBackground.load(std::memory_order_acquire) &&
        _epoch.load(std::memory_order_acquire) == reqEpoch) {
        constexpr int kAuxW = 128;
        constexpr int kAuxH = 128;
        if (_auxRgba.size() != kAuxW * kAuxH * 4) {
            _auxRgba.resize(kAuxW * kAuxH * 4, 0);
        }
        if ([self downsamplePixelBuffer:pb toTopDownRgba:_auxRgba.data() dstW:kAuxW dstH:kAuxH] &&
            _epoch.load(std::memory_order_acquire) == reqEpoch) {
            auxBlock(_auxRgba.data(), kAuxW, kAuxH);
        }
    }

#if FLT_HAS_MPP_SEGMENTER
    if (!wantMulticlass) {
        [self reclaimIdleMulticlassOnQueueAtMs:sampleTsMs];
    } else if (doMulticlass && multiclassBlock && !_multiclassFailed &&
               !_inBackground.load(std::memory_order_acquire) &&
               _epoch.load(std::memory_order_acquire) == reqEpoch) {
        _multiclassIdleSinceMs = INT64_MIN;
        if (!_multiclassSegmenter) {
            NSBundle *owner = [NSBundle bundleForClass:self.class];
            NSString *bundlePath = [owner pathForResource:@"LiveBeautyModels" ofType:@"bundle"] ?:
                [NSBundle.mainBundle pathForResource:@"LiveBeautyModels" ofType:@"bundle"];
            NSString *modelPath = [[NSBundle bundleWithPath:bundlePath]
                pathForResource:@"selfie_multiclass_256x256" ofType:@"tflite"];
            if (modelPath) {
                MPPImageSegmenterOptions *opts = [MPPImageSegmenterOptions new];
                opts.baseOptions.modelAssetPath = modelPath;
                opts.runningMode = MPPRunningModeVideo;
                opts.shouldOutputConfidenceMasks = YES;
                opts.shouldOutputCategoryMask = NO;
                NSError *initErr = nil;
                _multiclassSegmenter = [[MPPImageSegmenter alloc] initWithOptions:opts error:&initErr];
                if (!_multiclassSegmenter || initErr) {
                    _multiclassSegmenter = nil;
                    // v3.9.13 (#65): Do not permanently lock out multiclass if init failed while backgrounded.
                    if (!_inBackground.load(std::memory_order_acquire)) {
                        _multiclassFailed = YES;
                    }
                } else {
                    _hasMulticlassSegmenter.store(true, std::memory_order_relaxed);
                }
            } else {
                _multiclassFailed = YES;
            }
        }
        if (_multiclassSegmenter &&
            !_inBackground.load(std::memory_order_acquire) &&
            (CVPixelBufferGetPixelFormatType(pb) == kCVPixelFormatType_32BGRA ||
             CVPixelBufferGetPixelFormatType(pb) == kCVPixelFormatType_32RGBA)) {
            // v3.9.10 (#24): Letterbox into reusable 256x256 BGRA buffer with neutral grey (128) bars
            // so MediaPipe selfie_multiclass receives upright aspect-preserving input (~1.5MB vs 22.1MB).
            if (!_mcLetterboxBuf) {
                CVPixelBufferCreate(
                    kCFAllocatorDefault, 256, 256, kCVPixelFormatType_32BGRA, nullptr, &_mcLetterboxBuf);
            }
            int padX = 0, padY = 0, validW = 256, validH = 256;
            if (_mcLetterboxBuf &&
                [FLTVisionTracker letterboxBgraPixelBuffer:pb
                                         into256x256Buffer:_mcLetterboxBuf
                                                   outPadX:&padX
                                                   outPadY:&padY
                                                 outValidW:&validW
                                                 outValidH:&validH] &&
                !_inBackground.load(std::memory_order_acquire)) {
                NSError *imgErr = nil;
                MPPImage *mppImg = [[MPPImage alloc] initWithPixelBuffer:_mcLetterboxBuf error:&imgErr];
                if (mppImg && !imgErr && !_inBackground.load(std::memory_order_acquire)) {
                    int64_t inferTs = (sampleTsMs > _lastMulticlassInferTsMs)
                        ? sampleTsMs
                        : (_lastMulticlassInferTsMs + 1);
                    _lastMulticlassInferTsMs = inferTs;
                    [_multiclassSegmenter segmentVideoFrame:mppImg
                                    timestampInMilliseconds:(NSInteger)inferTs
                                      withCompletionHandler:^(MPPImageSegmenterResult * _Nullable result,
                                                              NSError * _Nullable segErr) {
                        if (segErr || !result || result.confidenceMasks.count < 6) return;
                        if (self->_epoch.load(std::memory_order_acquire) != reqEpoch) return;
                        const float *planes[6];
                        const int mw = static_cast<int>(result.confidenceMasks[0].width);
                        const int mh = static_cast<int>(result.confidenceMasks[0].height);
                        if (mw <= 0 || mh <= 0) return;
                        for (int c = 0; c < 6; ++c) {
                            MPPMask *m = result.confidenceMasks[static_cast<NSUInteger>(c)];
                            const float *ptr = m.float32Data;
                            if (!ptr || static_cast<int>(m.width) != mw || static_cast<int>(m.height) != mh) return;
                            planes[c] = ptr;
                        }
                        const int sPadX = (mw == 256) ? padX : (padX * mw) / 256;
                        const int sPadY = (mh == 256) ? padY : (padY * mh) / 256;
                        const int sValidW = std::max(1, (mw == 256) ? validW : (validW * mw) / 256);
                        const int sValidH = std::max(1, (mh == 256) ? validH : (validH * mh) / 256);
                        multiclassBlock(planes, mw, mh, sPadX, sPadY, sValidW, sValidH, sampleTsMs);
                    }];
                }
            }
        }
    }
#else
    (void)doMulticlass;
    (void)wantMulticlass;
    (void)multiclassBlock;
#endif
}

- (BOOL)mapBodyObservation:(VNHumanBodyPoseObservation *)obs
             toMediaPipe33:(float *)outXyv99 API_AVAILABLE(ios(14.0), macos(11.0)) {
    std::memset(outXyv99, 0, sizeof(float) * 33 * 3);
    NSError *err = nil;
    NSDictionary<VNHumanBodyPoseObservationJointName, VNRecognizedPoint *> *pts =
        [obs recognizedPointsForJointsGroupName:VNHumanBodyPoseObservationJointsGroupNameAll error:&err];
    if (err || pts.count == 0) return NO;

    auto putJoint = [&](int mpIdx, VNHumanBodyPoseObservationJointName key) {
        VNRecognizedPoint *pt = pts[key];
        if (!pt || pt.confidence < 0.1f) return;
        outXyv99[mpIdx * 3 + 0] = static_cast<float>(pt.location.x);
        outXyv99[mpIdx * 3 + 1] = static_cast<float>(1.0 - pt.location.y);  // Vision bottom-left -> top-down
        outXyv99[mpIdx * 3 + 2] = static_cast<float>(pt.confidence);
    };

    putJoint(0, VNHumanBodyPoseObservationJointNameNose);
    putJoint(2, VNHumanBodyPoseObservationJointNameLeftEye);
    putJoint(5, VNHumanBodyPoseObservationJointNameRightEye);
    putJoint(7, VNHumanBodyPoseObservationJointNameLeftEar);
    putJoint(8, VNHumanBodyPoseObservationJointNameRightEar);
    putJoint(11, VNHumanBodyPoseObservationJointNameLeftShoulder);
    putJoint(12, VNHumanBodyPoseObservationJointNameRightShoulder);
    putJoint(13, VNHumanBodyPoseObservationJointNameLeftElbow);
    putJoint(14, VNHumanBodyPoseObservationJointNameRightElbow);
    putJoint(15, VNHumanBodyPoseObservationJointNameLeftWrist);
    putJoint(16, VNHumanBodyPoseObservationJointNameRightWrist);
    putJoint(23, VNHumanBodyPoseObservationJointNameLeftHip);
    putJoint(24, VNHumanBodyPoseObservationJointNameRightHip);
    putJoint(25, VNHumanBodyPoseObservationJointNameLeftKnee);
    putJoint(26, VNHumanBodyPoseObservationJointNameRightKnee);
    putJoint(27, VNHumanBodyPoseObservationJointNameLeftAnkle);
    putJoint(28, VNHumanBodyPoseObservationJointNameRightAnkle);

    // Require at least shoulders to have valid confidence
    return (outXyv99[11 * 3 + 2] >= 0.2f && outXyv99[12 * 3 + 2] >= 0.2f) ? YES : NO;
}

- (BOOL)downsamplePixelBuffer:(CVPixelBufferRef)pb
                toTopDownRgba:(uint8_t *)dst
                         dstW:(int)dstW
                         dstH:(int)dstH {
    if (!pb || !dst || dstW <= 0 || dstH <= 0) return NO;
    const OSType fmt = CVPixelBufferGetPixelFormatType(pb);
    if (fmt != kCVPixelFormatType_32BGRA && fmt != kCVPixelFormatType_32RGBA) return NO;
    if (CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return NO;

    const size_t srcW = CVPixelBufferGetWidth(pb);
    const size_t srcH = CVPixelBufferGetHeight(pb);
    const size_t stride = CVPixelBufferGetBytesPerRow(pb);
    const uint8_t *base = static_cast<const uint8_t *>(CVPixelBufferGetBaseAddress(pb));
    const bool isBgra = (fmt == kCVPixelFormatType_32BGRA);

    if (!base || srcW == 0 || srcH == 0 || stride < srcW * 4) {
        CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
        return NO;
    }

    for (int y = 0; y < dstH; ++y) {
        const size_t sy = ((static_cast<size_t>(y) * srcH) / static_cast<size_t>(dstH));
        const uint8_t *row = base + sy * stride;
        uint8_t *outRow = dst + y * dstW * 4;
        for (int x = 0; x < dstW; ++x) {
            const size_t sx = ((static_cast<size_t>(x) * srcW) / static_cast<size_t>(dstW));
            const uint8_t *p = row + sx * 4;
            if (isBgra) {
                outRow[x * 4 + 0] = p[2];
                outRow[x * 4 + 1] = p[1];
                outRow[x * 4 + 2] = p[0];
                outRow[x * 4 + 3] = p[3];
            } else {
                outRow[x * 4 + 0] = p[0];
                outRow[x * 4 + 1] = p[1];
                outRow[x * 4 + 2] = p[2];
                outRow[x * 4 + 3] = p[3];
            }
        }
    }

    CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    return YES;
}

- (nullable CVPixelBufferRef)copyLatestPersonMaskBuffer:(nullable int64_t *)outSampleTsMs {
    std::lock_guard<std::mutex> guard(_lock);
    if (!_latestMask) return nullptr;
    if (outSampleTsMs) *outSampleTsMs = _latestMaskTsMs;
    return CVPixelBufferRetain(_latestMask);
}

- (BOOL)pollLatestBodyPose:(float *)outXyv99 sampleTimestamp:(int64_t *)outSampleTsMs {
    return [self pollBodyPoseResult:outXyv99 sampleTimestamp:outSampleTsMs] == 1;
}

- (int)pollBodyPoseResult:(float *)outXyv99 sampleTimestamp:(int64_t *)outSampleTsMs {
    std::lock_guard<std::mutex> guard(_lock);
    if (_poseDirty) {
        _poseDirty = false;
        _poseMissDirty = false;
        if (outXyv99) std::memcpy(outXyv99, _latestPoseXyv, sizeof(_latestPoseXyv));
        if (outSampleTsMs) *outSampleTsMs = _latestPoseTsMs;
        return 1;
    }
    if (_poseMissDirty) {
        _poseMissDirty = false;
        if (outSampleTsMs) *outSampleTsMs = _latestPoseMissTsMs;
        return -1;
    }
    return 0;
}

- (void)recordBodyPoseMissForTestingAtMs:(int64_t)sampleTsMs {
    std::lock_guard<std::mutex> guard(_lock);
    _latestPoseMissTsMs = sampleTsMs;
    _poseMissDirty = true;
    _poseDirty = false;
}

@end
