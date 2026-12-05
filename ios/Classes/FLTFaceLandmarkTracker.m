#import "FLTFaceLandmarkTracker.h"
#import "FLTFaceAnchorSelector.h"
#if __has_include(<MediaPipeTasksVision/MediaPipeTasksVision.h>)
#import <MediaPipeTasksVision/MediaPipeTasksVision.h>
#define LB_HAS_MEDIAPIPE 1
#else
#define LB_HAS_MEDIAPIPE 0
#endif
#import <QuartzCore/QuartzCore.h>
#import <TargetConditionals.h>
#import <stdatomic.h>
#if TARGET_OS_IPHONE
#import <UIKit/UIKit.h>
#endif

@implementation FLTFaceLandmarkTracker {
    dispatch_queue_t _worker;
#if LB_HAS_MEDIAPIPE
    MPPFaceLandmarker *_detector; // 仅worker访问。
#endif
    CIContext *_context;
    BOOL _busy, _enabled;
    BOOL _failed; // 模型加载或推理失败后置位，本实例内不复位、不再提交（规格 1.3：本次预览内不重试）。
    NSUInteger _epoch;
    NSInteger _lastSample, _lastSubmitted, _resultTime;
    int64_t _lastCompletedMs;
    BOOL _lastCompletedHasFace;
    size_t _width, _height;
    FLTFaceGeometry *_geometry;
    float _rawLandmarks[478 * 2];
    int _rawPointCount;
    float _rawLandmarks2[478 * 2];
    int _rawPointCount2;
    int _rawWidth;
    int _rawHeight;
    FLTFaceAnchorSelector *_anchorSelector; // 仅worker访问。
    NSUInteger _anchorEpoch;
    float _emaInferMs;
    int _lastRecommendedDelay;
    int64_t _idleSinceMs;
    BOOL _hasDetector;
    _Atomic(BOOL) _inBackground;
    _Atomic(BOOL) _backgroundStateExplicit;
    id<NSObject> _resignObserver;
    id<NSObject> _bgObserver;
    id<NSObject> _activeObserver;
}
- (instancetype)init {
    if ((self=[super init])) {
        dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(
            DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0);
        _worker=dispatch_queue_create("io.bebebus.livebeauty.face-landmarks", attr);
        _lastSample=-1000; _lastSubmitted=-1; _lastCompletedMs=-1; _lastCompletedHasFace=NO;
        _anchorSelector = [[FLTFaceAnchorSelector alloc] init];
        _emaInferMs = 0.0f;
        _lastRecommendedDelay = 0;
        _idleSinceMs = INT64_MIN;
        _hasDetector = NO;
        BOOL initBg = NO;
#if TARGET_OS_IPHONE
        if ([NSThread isMainThread]) {
            initBg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
        }
#endif
        atomic_init(&_inBackground, initBg);
        atomic_init(&_backgroundStateExplicit, NO);
#if TARGET_OS_IPHONE
        __weak FLTFaceLandmarkTracker *weakSelf = self;
        NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
        _resignObserver = [nc addObserverForName:UIApplicationWillResignActiveNotification
                                          object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            FLTFaceLandmarkTracker *s = weakSelf;
            if (s) {
                atomic_store_explicit(&s->_backgroundStateExplicit, YES, memory_order_release);
                atomic_store_explicit(&s->_inBackground, YES, memory_order_release);
            }
        }];
        _bgObserver = [nc addObserverForName:UIApplicationDidEnterBackgroundNotification
                                      object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            FLTFaceLandmarkTracker *s = weakSelf;
            if (s) {
                atomic_store_explicit(&s->_backgroundStateExplicit, YES, memory_order_release);
                atomic_store_explicit(&s->_inBackground, YES, memory_order_release);
            }
        }];
        _activeObserver = [nc addObserverForName:UIApplicationDidBecomeActiveNotification
                                          object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            FLTFaceLandmarkTracker *s = weakSelf;
            if (s) {
                atomic_store_explicit(&s->_backgroundStateExplicit, YES, memory_order_release);
                atomic_store_explicit(&s->_inBackground, NO, memory_order_release);
            }
        }];
        // v3.9.15 (#2) + v3.10.1 (#32): Align real foreground/background state on main queue only if no explicit state was set.
        if (![NSThread isMainThread]) {
            dispatch_async(dispatch_get_main_queue(), ^{
                FLTFaceLandmarkTracker *s = weakSelf;
                if (!s || atomic_load_explicit(&s->_backgroundStateExplicit, memory_order_acquire)) return;
                BOOL bg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
                atomic_store_explicit(&s->_inBackground, bg, memory_order_release);
            });
        }
#endif
    }
    return self;
}
- (void)dealloc {
    NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
    if (_resignObserver) [nc removeObserver:_resignObserver];
    if (_bgObserver) [nc removeObserver:_bgObserver];
    if (_activeObserver) [nc removeObserver:_activeObserver];
}
- (void)setBackgrounded:(BOOL)backgrounded {
    atomic_store_explicit(&_backgroundStateExplicit, YES, memory_order_release);
    atomic_store_explicit(&_inBackground, backgrounded, memory_order_release);
}
- (int)recommendedFrameDelayFrames {
    @synchronized(self) {
        _lastRecommendedDelay = [FLTFaceAnchorSelector recommendedFrameDelayFramesForEmaInferMs:_emaInferMs
                                                                                  currentDelay:_lastRecommendedDelay];
        return _lastRecommendedDelay;
    }
}
- (void)reset {
    @synchronized(self) {
        _epoch++; _geometry=nil; _rawPointCount=0; _rawPointCount2=0; _lastSample=-1000;
        _lastCompletedMs=-1; _lastCompletedHasFace=NO; _lastRecommendedDelay=0;
    }
}
- (BOOL)latestCompletedTimestampMs:(int64_t *)outTsMs hasFace:(BOOL *)outHasFace {
    @synchronized(self) {
        if (!_enabled || _failed || _lastCompletedMs < 0) return NO;
        if (outTsMs) *outTsMs = _lastCompletedMs;
        if (outHasFace) *outHasFace = _lastCompletedHasFace;
        return YES;
    }
}
- (int)copyLatestRawLandmarks:(float *)outXy
                    maxPoints:(int)maxPoints
                        width:(int *)outWidth
                       height:(int *)outHeight
                  timestampMs:(int64_t *)outTsMs {
    if (!outXy || maxPoints <= 0) return 0;
    NSInteger now = (NSInteger)(CACurrentMediaTime() * 1000);
    @synchronized(self) {
        if (!_enabled || _failed || _rawPointCount <= 0 || now - _resultTime > 250) return 0;
        int n = MIN(_rawPointCount, maxPoints);
        memcpy(outXy, _rawLandmarks, (size_t)n * 2 * sizeof(float));
        if (outWidth) *outWidth = _rawWidth;
        if (outHeight) *outHeight = _rawHeight;
        if (outTsMs) *outTsMs = (int64_t)_resultTime;
        return n;
    }
}
- (int)copyLatestMultiFaceLandmarks:(float *)outFace0
                        face0Points:(int *)outPts0
                              face1:(float *)outFace1
                        face1Points:(int *)outPts1
                          maxPoints:(int)maxPoints
                              width:(int *)outWidth
                             height:(int *)outHeight
                        timestampMs:(int64_t *)outTsMs {
    if (!outFace0 || maxPoints <= 0) return 0;
    NSInteger now = (NSInteger)(CACurrentMediaTime() * 1000);
    @synchronized(self) {
        if (!_enabled || _failed || _rawPointCount <= 0 || now - _resultTime > 250) return 0;
        int n0 = MIN(_rawPointCount, maxPoints);
        memcpy(outFace0, _rawLandmarks, (size_t)n0 * 2 * sizeof(float));
        if (outPts0) *outPts0 = n0;
        int faces = 1;
        if (outFace1 && _rawPointCount2 >= 468) {
            int n1 = MIN(_rawPointCount2, maxPoints);
            memcpy(outFace1, _rawLandmarks2, (size_t)n1 * 2 * sizeof(float));
            if (outPts1) *outPts1 = n1;
            faces = 2;
        } else if (outPts1) {
            *outPts1 = 0;
        }
        if (outWidth) *outWidth = _rawWidth;
        if (outHeight) *outHeight = _rawHeight;
        if (outTsMs) *outTsMs = (int64_t)_resultTime;
        return faces;
    }
}
- (FLTFaceGeometry *)geometryForPixelBuffer:(CVPixelBufferRef)buffer enabled:(BOOL)enabled
                                 generation:(NSUInteger *)generation sampleTimestamp:(NSInteger *)sampleTimestamp {
    if (!buffer) return nil;
    NSInteger now=(NSInteger)(CACurrentMediaTime()*1000);
    size_t width=CVPixelBufferGetWidth(buffer),height=CVPixelBufferGetHeight(buffer);
    if (width == 0 || height == 0) return nil;
    __block NSUInteger epoch;
    FLTFaceGeometry *current;
    @synchronized(self) {
        if (_enabled != enabled || width != _width || height != _height) {
            [self reset]; _enabled=enabled; _width=width; _height=height;
        }
        // 几何、代际号与采样时间戳在同一把锁内取出；平滑器以时间戳变化识别新样本。
        current=_enabled && !_failed && now-_resultTime <= 250 ? _geometry : nil;
        if (generation) *generation=_epoch;
        if (sampleTimestamp) *sampleTimestamp=_resultTime;
        if (!enabled) {
            if (_idleSinceMs == INT64_MIN) _idleSinceMs = (int64_t)now;
            if (_hasDetector && !_busy &&
                [FLTFaceAnchorSelector shouldReclaimIdleDetectorWithEnabled:NO idleSinceMs:_idleSinceMs nowMs:(int64_t)now]) {
                _busy = YES;
                _idleSinceMs = INT64_MIN;
                dispatch_async(_worker, ^{
#if LB_HAS_MEDIAPIPE
                    self->_detector = nil;
#endif
                    self->_context = nil;
                    [self->_anchorSelector reset];
                    @synchronized(self) {
                        self->_hasDetector = NO;
                        self->_busy = NO;
                    }
                });
            }
            return current;
        }
        _idleSinceMs = INT64_MIN;
        if (atomic_load_explicit(&_inBackground, memory_order_acquire)) return current;
        if (_failed || _busy || now <= _lastSubmitted || now-_lastSample < 14) return current;
        _busy=YES; _lastSample=now; _lastSubmitted=now; epoch=_epoch;
    }
    CVPixelBufferRetain(buffer); // 最多一帧在后台；不阻塞采集等待推理。
    dispatch_async(_worker, ^{
        @autoreleasepool {
            BOOL failed=NO;
            BOOL abortedForBg=NO;
            FLTFaceGeometry *geometry=nil;
            CVPixelBufferRef source=buffer,small=NULL;
            float inferElapsedMs = 0.0f;
            float rawPts[478 * 2];
            int rawCount = 0;
            float rawPts2[478 * 2];
            int rawCount2 = 0;
            // 预期内的失败用 failed + break，不用 @throw 做控制流：插件未开 -fobjc-arc-exceptions，
            // 异常离开作用域时 ARC 不释放强引用局部变量。@try 只兜底 MediaPipe/Core Image 意外抛出的异常。
            @try {
                do {
                    if (atomic_load_explicit(&self->_inBackground, memory_order_acquire)) { abortedForBg=YES; break; }
                    // 缩小到 384 px（与 Android FaceTextureSampler maxSide=384 对齐）提升远景与细部关键点精度。
                    CGFloat scale=384.0/MAX(width,height);
                    size_t w=MAX(1,(size_t)(width*scale)),h=MAX(1,(size_t)(height*scale));
                    if (CVPixelBufferCreate(NULL,w,h,kCVPixelFormatType_32BGRA,
                        (__bridge CFDictionaryRef)@{(id)kCVPixelBufferIOSurfacePropertiesKey:@{}},&small) != kCVReturnSuccess) {
                        failed=YES; break;
                    }
                    @autoreleasepool { // CIImage 持有采集缓冲：出作用域即释放，之后才能真正还回相机池。
                        if (atomic_load_explicit(&self->_inBackground, memory_order_acquire)) { abortedForBg=YES; break; }
                        // v3.9.11 (#6): Use software renderer for 384px downscale so background transitions never
                        // submit Metal GPU command buffers from _worker.
                        if (!self->_context) self->_context=[CIContext contextWithOptions:@{
                            kCIContextCacheIntermediates:@NO,
                            kCIContextUseSoftwareRenderer:@YES,
                        }];
                        CIImage *image=[[CIImage imageWithCVPixelBuffer:source] imageByApplyingTransform:CGAffineTransformMakeScale((CGFloat)w/width,(CGFloat)h/height)];
                        CGColorSpaceRef space=CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
                        [self->_context render:image toCVPixelBuffer:small bounds:CGRectMake(0,0,w,h) colorSpace:space];
                        CGColorSpaceRelease(space);
                    }
                    if (atomic_load_explicit(&self->_inBackground, memory_order_acquire)) { abortedForBg=YES; break; }
                    CVPixelBufferRelease(source); source=NULL;
#if LB_HAS_MEDIAPIPE
                    if (!self->_detector) {
                        NSBundle *owner=[NSBundle bundleForClass:self.class];
                        NSString *bundlePath=[owner pathForResource:@"LiveBeautyModels" ofType:@"bundle"] ?:
                            [NSBundle.mainBundle pathForResource:@"LiveBeautyModels" ofType:@"bundle"];
                        NSString *path=[[NSBundle bundleWithPath:bundlePath] pathForResource:@"face_landmarker" ofType:@"task"];
                        if (!path) { failed=YES; break; }
                        MPPFaceLandmarkerOptions *options=[MPPFaceLandmarkerOptions new];
                        options.baseOptions.modelAssetPath=path;
                        options.runningMode=MPPRunningModeVideo;
                        options.numFaces=2;
                        options.minFaceDetectionConfidence=0.5; options.minFacePresenceConfidence=0.5;
                        options.minTrackingConfidence=0.35;
                        self->_detector=[[MPPFaceLandmarker alloc] initWithOptions:options error:nil];
                        if (!self->_detector) { failed=YES; break; }
                        @synchronized(self) { self->_hasDetector = YES; }
                    }
                    MPPImage *input=[[MPPImage alloc] initWithPixelBuffer:small error:nil];
                    if (!input) { failed=YES; break; }
                    CFTimeInterval t0 = CACurrentMediaTime();
                    MPPFaceLandmarkerResult *result=[self->_detector detectVideoFrame:input timestampInMilliseconds:now error:nil];
                    inferElapsedMs = (float)((CACurrentMediaTime() - t0) * 1000.0);
                    if (!result) { failed=YES; break; }
                    if (self->_anchorEpoch != epoch) {
                        self->_anchorEpoch = epoch;
                        [self->_anchorSelector reset];
                    }
                    if (result.faceLandmarks.count >= 1) {
                        NSUInteger nFaces = MIN(result.faceLandmarks.count, (NSUInteger)2);
                        const float aspectInv = (width > 0) ? ((float)height / (float)width) : 1.0f;
                        float cxs[2] = {0.5f, 0.5f}, cys[2] = {0.5f, 0.5f}, fws[2] = {0.0f, 0.0f};
                        for (NSUInteger fi = 0; fi < nFaces; fi++) {
                            NSArray<MPPNormalizedLandmark *> *f = result.faceLandmarks[fi];
                            if (f.count >= 468) {
                                cxs[fi] = 0.25f * (f[234].x + f[454].x + f[10].x + f[152].x);
                                cys[fi] = 0.25f * (f[234].y + f[454].y + f[10].y + f[152].y);
                                // v3.10.3 (#27): Weight vertical delta by aspectInv to match FLTFaceAnchorSelector & Android.
                                fws[fi] = hypotf(f[454].x - f[234].x, (f[454].y - f[234].y) * aspectInv);
                            }
                        }
                        FLTFaceAnchorSelection sel = [self->_anchorSelector selectFromCentersX:cxs
                                                                                      centersY:cys
                                                                                        widths:fws
                                                                                         count:(int)nFaces
                                                                                     aspectInv:aspectInv
                                                                                    sampleTsMs:(int64_t)now];
                        if (sel.primaryIndex >= 0 && (NSUInteger)sel.primaryIndex < nFaces) {
                            NSArray<MPPNormalizedLandmark *> *firstFace = result.faceLandmarks[(NSUInteger)sel.primaryIndex];
                            NSMutableArray *points=[NSMutableArray new];
                            for (MPPNormalizedLandmark *point in firstFace) {
                                [points addObject:@[@(point.x),@(point.y)]];
                                if (rawCount < 478) {
                                    rawPts[rawCount * 2 + 0] = point.x;
                                    rawPts[rawCount * 2 + 1] = point.y;
                                    rawCount++;
                                }
                            }
                            if (sel.secondaryIndex >= 0 && (NSUInteger)sel.secondaryIndex < nFaces) {
                                NSArray<MPPNormalizedLandmark *> *secFace = result.faceLandmarks[(NSUInteger)sel.secondaryIndex];
                                for (MPPNormalizedLandmark *point in secFace) {
                                    if (rawCount2 < 478) {
                                        rawPts2[rawCount2 * 2 + 0] = point.x;
                                        rawPts2[rawCount2 * 2 + 1] = point.y;
                                        rawCount2++;
                                    }
                                }
                            }
                            // Always compute primary FLTFaceGeometry even in dual-face mode so _smoother stays
                            // tracked and faceSlim/eyeEnlarge-only configs never bypass Metal after 400ms (v3.9.9 Important #10).
                            geometry=[FLTFaceGeometry fromMesh:points aspect:(CGFloat)width/height];
                        }
                    } else {
                        [self->_anchorSelector recordMissAtMs:(int64_t)now];
                    }
#else
                    failed=YES;
#endif
                } while (0);
            } @catch (NSException *exception) {
                failed=YES;
            } @finally {
                if (small) CVPixelBufferRelease(small);
                if (source) CVPixelBufferRelease(source);
            }
            BOOL report=NO;
            @synchronized(self) {
                self->_busy=NO;
                if (!failed && inferElapsedMs > 0.0f && inferElapsedMs < 500.0f) {
                    if (self->_emaInferMs <= 0.0f) self->_emaInferMs = inferElapsedMs;
                    else self->_emaInferMs += 0.20f * (inferElapsedMs - self->_emaInferMs);
                }
                if (failed && !atomic_load_explicit(&self->_inBackground, memory_order_acquire)) {
                    // 与 Android 一致：人脸故障与代际、启用状态无关（期间 reset/关闭跟踪也照样报告），
                    // 本实例停止跟踪且至多报告一次。后台切换导致的 Metal/CI 中断不永久置位 _failed (#5)。
                    report=!self->_failed;
                    self->_failed=YES;
                    self->_geometry=nil;
                    self->_rawPointCount=0;
                    self->_rawPointCount2=0;
                } else if (!failed && !abortedForBg && epoch == self->_epoch && self->_enabled) {
                    BOOL fresh = CACurrentMediaTime()*1000-now <= 250;
                    self->_geometry = fresh ? geometry : nil;
                    if (fresh && rawCount >= 468) {
                        memcpy(self->_rawLandmarks, rawPts, (size_t)rawCount * 2 * sizeof(float));
                        self->_rawPointCount = rawCount;
                        if (rawCount2 >= 468) {
                            memcpy(self->_rawLandmarks2, rawPts2, (size_t)rawCount2 * 2 * sizeof(float));
                            self->_rawPointCount2 = rawCount2;
                        } else {
                            self->_rawPointCount2 = 0;
                        }
                        self->_rawWidth = (int)width;
                        self->_rawHeight = (int)height;
                        self->_lastCompletedHasFace = YES;
                    } else {
                        self->_rawPointCount = 0;
                        self->_rawPointCount2 = 0;
                        self->_lastCompletedHasFace = NO;
                    }
                    self->_lastCompletedMs = (int64_t)now;
                    self->_resultTime=now;
                }
            }
            void (^failure)(void)=self.onFailure;
            if (report && failure) failure();
        }
    });
    return current;
}
@end
