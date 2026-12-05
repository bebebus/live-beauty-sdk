#import "FLTFaceLandmarkTracker.h"
#import <QuartzCore/QuartzCore.h>
#import <TargetConditionals.h>
#if TARGET_OS_IOS
#import <UIKit/UIKit.h>
#endif
#if __has_include(<MediaPipeTasksVision/MediaPipeTasksVision.h>)
#import <MediaPipeTasksVision/MediaPipeTasksVision.h>
#define LB_HAS_MEDIAPIPE 1
#else
#define LB_HAS_MEDIAPIPE 0
#endif

@implementation FLTFaceLandmarkTracker {
    dispatch_queue_t _worker;
#if LB_HAS_MEDIAPIPE
    MPPFaceLandmarker *_detector; // 仅worker访问。
#endif
    CIContext *_context;
    BOOL _busy, _enabled, _inBackground;
    BOOL _failed; // 模型加载或推理失败后置位，本实例内不复位、不再提交（规格 1.3：本次预览内不重试）。
    NSUInteger _epoch;
    NSInteger _lastSample, _lastSubmitted, _resultTime;
    size_t _width, _height;
    FLTFaceGeometry *_geometry;
#if TARGET_OS_IOS
    id<NSObject> _resignObserver;
    id<NSObject> _bgObserver;
    id<NSObject> _fgObserver;
#endif
}
- (instancetype)init {
    if ((self=[super init])) {
        dispatch_queue_attr_t attr = dispatch_queue_attr_make_with_qos_class(
            DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0);
        _worker=dispatch_queue_create("io.bebebus.livebeauty.face-landmarks", attr);
        _lastSample=-1000; _lastSubmitted=-1;
#if TARGET_OS_IOS
        if ([NSThread isMainThread]) {
            _inBackground = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
        }
        __weak typeof(self) weakSelf = self;
        NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
        _resignObserver = [nc addObserverForName:UIApplicationWillResignActiveNotification object:nil queue:nil usingBlock:^(NSNotification * _Nonnull note) {
            __strong typeof(weakSelf) strong = weakSelf;
            if (!strong) return;
            @synchronized(strong) { strong->_inBackground = YES; }
        }];
        _bgObserver = [nc addObserverForName:UIApplicationDidEnterBackgroundNotification object:nil queue:nil usingBlock:^(NSNotification * _Nonnull note) {
            __strong typeof(weakSelf) strong = weakSelf;
            if (!strong) return;
            @synchronized(strong) { strong->_inBackground = YES; }
        }];
        _fgObserver = [nc addObserverForName:UIApplicationDidBecomeActiveNotification object:nil queue:nil usingBlock:^(NSNotification * _Nonnull note) {
            __strong typeof(weakSelf) strong = weakSelf;
            if (!strong) return;
            @synchronized(strong) { strong->_inBackground = NO; }
        }];
        if (![NSThread isMainThread]) {
            dispatch_async(dispatch_get_main_queue(), ^{
                __strong typeof(weakSelf) strong = weakSelf;
                if (!strong) return;
                BOOL bg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
                @synchronized(strong) { strong->_inBackground = bg; }
            });
        }
#endif
    }
    return self;
}
- (void)dealloc {
#if TARGET_OS_IOS
    NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
    if (_resignObserver) [nc removeObserver:_resignObserver];
    if (_bgObserver) [nc removeObserver:_bgObserver];
    if (_fgObserver) [nc removeObserver:_fgObserver];
#endif
}
- (void)setBackgrounded:(BOOL)backgrounded {
    @synchronized(self) { _inBackground = backgrounded; }
}
- (void)reset {
    @synchronized(self) { _epoch++; _geometry=nil; _lastSample=-1000; }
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
        if (!enabled || _failed || _busy || _inBackground || now <= _lastSubmitted || now-_lastSample < 14) return current;
        _busy=YES; _lastSample=now; _lastSubmitted=now; epoch=_epoch;
    }
    CVPixelBufferRetain(buffer); // 最多一帧在后台；不阻塞采集等待推理。
    dispatch_async(_worker, ^{
        @autoreleasepool {
            BOOL failed=NO;
            BOOL abortedForBg=NO;
            FLTFaceGeometry *geometry=nil;
            CVPixelBufferRef source=buffer,small=NULL;
            @try {
                do {
                    @synchronized(self) { if (self->_inBackground) { abortedForBg=YES; break; } }
                    // 先缩小到 256 px 并立即把采集缓冲还回相机池，模型冷加载与推理期间只持有小图。
                    CGFloat scale=256.0/MAX(width,height);
                    size_t w=MAX(1,(size_t)(width*scale)),h=MAX(1,(size_t)(height*scale));
                    if (CVPixelBufferCreate(NULL,w,h,kCVPixelFormatType_32BGRA,
                        (__bridge CFDictionaryRef)@{(id)kCVPixelBufferIOSurfacePropertiesKey:@{}},&small) != kCVReturnSuccess) {
                        failed=YES; break;
                    }
                    @autoreleasepool { // 使用软件 CIContext 避免后台 Metal 渲染崩溃。
                        if (!self->_context) self->_context=[CIContext contextWithOptions:@{kCIContextUseSoftwareRenderer:@YES, kCIContextCacheIntermediates:@NO}];
                        CIImage *image=[[CIImage imageWithCVPixelBuffer:source] imageByApplyingTransform:CGAffineTransformMakeScale((CGFloat)w/width,(CGFloat)h/height)];
                        CGColorSpaceRef space=CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
                        [self->_context render:image toCVPixelBuffer:small bounds:CGRectMake(0,0,w,h) colorSpace:space];
                        CGColorSpaceRelease(space);
                    }
                    CVPixelBufferRelease(source); source=NULL;
                    @synchronized(self) { if (self->_inBackground) { abortedForBg=YES; break; } }
#if LB_HAS_MEDIAPIPE
                    if (!self->_detector) {
                        NSBundle *owner=[NSBundle bundleForClass:self.class];
                        NSString *bundlePath=[owner pathForResource:@"LiveBeautyModels" ofType:@"bundle"] ?:
                            [NSBundle.mainBundle pathForResource:@"LiveBeautyModels" ofType:@"bundle"];
                        NSString *path=bundlePath ? [[NSBundle bundleWithPath:bundlePath] pathForResource:@"face_landmarker" ofType:@"task"] :
                            ([owner pathForResource:@"face_landmarker" ofType:@"task"] ?: [NSBundle.mainBundle pathForResource:@"face_landmarker" ofType:@"task"]);
                        if (!path) { failed=YES; break; }
                        MPPFaceLandmarkerOptions *options=[MPPFaceLandmarkerOptions new];
                        options.baseOptions.modelAssetPath=path;
                        options.runningMode=MPPRunningModeVideo;
                        options.numFaces=2;
                        options.minFaceDetectionConfidence=0.5; options.minFacePresenceConfidence=0.5;
                        options.minTrackingConfidence=0.35;
                        self->_detector=[[MPPFaceLandmarker alloc] initWithOptions:options error:nil];
                        if (!self->_detector) { failed=YES; break; }
                    }
                    MPPImage *input=[[MPPImage alloc] initWithPixelBuffer:small error:nil];
                    if (!input) { failed=YES; break; }
                    MPPFaceLandmarkerResult *result=[self->_detector detectVideoFrame:input timestampInMilliseconds:now error:nil];
                    if (!result) { failed=YES; break; }
                    if (result.faceLandmarks.count >= 1) {
                        // 双人同屏时优先选最大主脸，避免 == 1 丢弃所有人的关键点。
                        NSArray<MPPNormalizedLandmark *> *bestFace = result.faceLandmarks.firstObject;
                        CGFloat bestSpan = -1.0;
                        for (NSArray<MPPNormalizedLandmark *> *face in result.faceLandmarks) {
                            if (face.count < 468) continue;
                            CGFloat dx = face[454].x - face[234].x;
                            CGFloat dy = face[454].y - face[234].y;
                            CGFloat span = hypot(dx, dy);
                            if (span > bestSpan) { bestSpan = span; bestFace = face; }
                        }
                        NSMutableArray *points=[NSMutableArray new];
                        for (MPPNormalizedLandmark *point in bestFace)
                            [points addObject:@[@(point.x),@(point.y)]];
                        geometry=[FLTFaceGeometry fromMesh:points aspect:(CGFloat)width/height];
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
                if (failed) {
                    // 与 Android 一致：人脸故障与代际、启用状态无关（期间 reset/关闭跟踪也照样报告），
                    // 本实例停止跟踪且至多报告一次。
                    report=!self->_failed;
                    self->_failed=YES;
                    self->_geometry=nil;
                } else if (!abortedForBg && epoch == self->_epoch && self->_enabled) {
                    self->_geometry=CACurrentMediaTime()*1000-now <= 250 ? geometry : nil;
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
