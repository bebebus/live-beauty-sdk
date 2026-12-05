#import "FLTVideoEffects.h"
#import "FLTFaceGeometrySmoother.h"
#import "FLTFaceLandmarkTracker.h"
#import <CoreGraphics/CoreGraphics.h>
#import <CoreVideo/CoreVideo.h>
#import <TargetConditionals.h>
#import <arpa/inet.h>
#import <math.h>
#import <stdatomic.h>
#if TARGET_OS_IPHONE
#import <UIKit/UIKit.h>
#endif

// CIKL 书写约束（规格 4.3）：不用函数外全局常量，不用 mat2/3/4；uniform 只用 float/vec2/vec3/vec4。
// 违反时 kernelWithString 仍可能返回非 nil，渲染却静默不写目标缓冲，所以首次使用前必须自检。
// 公式与 reference/beauty_ref.py 逐式一致；滤镜编号与公式以 Android 现有着色器为准。
NSString *const FLTVideoEffectsDemoSiteURL = @"https://dh.video";
NSString *const FLTVideoEffectsKernelCommon =
    @"float skinWeight(vec3 c) {"
     " float cb = 0.5 + dot(c, vec3(-0.168736, -0.331264, 0.5));"
     " float cr = 0.5 + dot(c, vec3(0.5, -0.418688, -0.081312));"
     " return smoothstep(0.26, 0.34, cb) * (1.0 - smoothstep(0.48, 0.56, cb)) *"
     "  smoothstep(0.50, 0.55, cr) * (1.0 - smoothstep(0.72, 0.80, cr)); }\n"
     "vec3 lift(vec3 x, float a) { return x * (1.0 + a) / (vec3(1.0) + a * x); }\n"
     "float ellipseE(vec2 p, vec4 c, vec2 axis, float rmin) {"
     " vec2 d = p - c.xy;"
     " float a = clamp(dot(d, axis) / max(c.z, rmin), -4.0, 4.0);"
     " float b = clamp(dot(d, vec2(-axis.y, axis.x)) / max(c.w, rmin), -4.0, 4.0);"
     " return a * a + b * b; }\n";

// Adapted from GPUPixel v1.3.1 FaceReshapeFilter, Copyright PixPark, Apache-2.0.
// MediaPipe indices, four bounded cheek warps, pixel-space metric and CI ROI are local changes.
NSString *const FLTVideoEffectsKernelWarp =
    @"vec2 cheek(vec2 uv, vec4 c, float amount) {"
     " float radius = max(distance(c.xy, c.zw), 0.001);"
     " float weight = clamp(1.0 - distance(uv, c.xy) / radius, 0.0, 1.0);"
     " return uv - (c.zw - c.xy) * amount * weight; }\n"
     "vec2 eye(vec2 uv, vec3 e, float amount) {"
     " float ratio = distance(uv, e.xy) / max(e.z, 0.001);"
     " float weight = clamp(1.0 - (1.0 - ratio * ratio) * amount, 0.0, 1.0);"
     " return e.xy + (uv - e.xy) * weight; }\n";

// 遮罩在采样坐标处求值：parts = (oval, eye0, eye1, mouth)，返回 (face, excl)。
NSString *const FLTVideoEffectsKernelMasks =
    @"vec4 maskParts(vec2 p, vec4 oval, vec2 axis, vec4 mouth, vec4 eyeMask0, vec4 eyeMask1, float rmin) {"
     " return vec4(1.0 - smoothstep(0.50, 1.0, ellipseE(p, oval, axis, rmin)),"
     "  1.0 - smoothstep(0.55, 1.0, ellipseE(p, eyeMask0, axis, rmin)),"
     "  1.0 - smoothstep(0.55, 1.0, ellipseE(p, eyeMask1, axis, rmin)),"
     "  1.0 - smoothstep(0.65, 1.0, ellipseE(p, mouth, axis, rmin))); }\n"
     "vec2 faceMasks(vec4 parts, float presence) {"
     " float keep = (1.0 - parts.y) * (1.0 - parts.z) * (1.0 - parts.w);"
     " return presence * parts.x * vec2(keep, 1.0 - keep); }\n";

// p0 = (smoothing, skinOnly, sharpness, saturation)，p1 = (whiten, rosy, brightness, filterIntensity)，
// style：none 0、warm 1、cool 2、monochrome 3、sepia 4、rose 5。调用方保证 processing 为真。
NSString *const FLTVideoEffectsKernelComposite =
    @"vec3 beautyColor(vec3 I, vec3 mean, float v, vec3 avg4, float face, float excl, vec4 p0, vec4 p1, float style) {"
     " vec3 lum = vec3(0.2126, 0.7152, 0.0722);"
     " float gate = skinWeight(I);"
     " float mSkin = face * mix(0.85, 1.0, gate) + (1.0 - face) * gate * (1.0 - 0.55 * excl);"
     " vec3 color = I;"
     " float k = 0.0;"
     " if (p0.x > 0.0) {"
     "  float r = v / 0.15;"
     "  k = p0.x * 0.9 * (p0.y > 0.5 ? mSkin : 1.0) / (1.0 + r * r);"
     "  color = mix(I, mean, k);"
     " }\n"
     " if (p0.z > 0.0) {"
     "  float detail = dot(I - avg4, lum);"
     "  detail *= smoothstep(0.008, 0.03, abs(detail));"
     "  color += vec3(clamp(detail, -0.1, 0.1) * p0.z * 0.8 * (1.0 - 0.6 * mSkin) * (1.0 - k));"
     " }\n"
     " color = clamp(color, 0.0, 1.0);"
     " if (p1.x > 0.0) {"
     "  float y = clamp(dot(color, lum), 0.0, 1.0);"
     "  vec3 lighter = min(color * (vec3(1.0) + 0.5 * p1.x * (vec3(1.0) - mix(color, vec3(y), 0.5))), vec3(1.0));"
     "  color = mix(color, lighter, mix(0.15, 1.0, mSkin));"
     " }\n"
     " if (p1.y > 0.0) { float d = 0.03 * p1.y * mSkin; color += vec3(1.402 * d, -0.714 * d, 0.0); }"
     " if (p1.z > 0.0) { color = lift(color, 0.5 * p1.z); }\n"
     " color = mix(vec3(dot(color, lum)), color, p0.w);"
     " vec3 toned = color;"
     " if (style > 4.5) { toned = color + vec3(0.045, -0.005, 0.025); }"
     " else if (style > 3.5) { toned = vec3(dot(color, vec3(0.393, 0.769, 0.189)),"
     "  dot(color, vec3(0.349, 0.686, 0.168)), dot(color, vec3(0.272, 0.534, 0.131))); }"
     " else if (style > 2.5) { toned = vec3(dot(color, vec3(0.299, 0.587, 0.114))); }"
     " else if (style > 1.5) { toned = color + vec3(-0.025, 0.0, 0.045); }"
     " else if (style > 0.5) { toned = color + vec3(0.045, 0.008, -0.025); }"
     " color = mix(color, clamp(toned, 0.0, 1.0), p1.w);"
     " return clamp(color, 0.0, 1.0); }\n";

// T0：每个 1/4 像素在 ±1 原始像素处取 4 个双线性抽头，即 4×4 盒式均值；不得用两次 0.5 倍仿射代替
// （iOS 默认 HighQualityDownsample=NO 时会退化成单个 2×2 抽头）。
static NSString *const FLTBoxKernelSource =
    @"kernel vec4 box4(sampler s) {"
     " vec2 d = destCoord() * 4.0;"
     " return 0.25 * (sample(s, samplerTransform(s, d + vec2(-1.0, -1.0))) + sample(s, samplerTransform(s, d + vec2(1.0, -1.0)))"
     " + sample(s, samplerTransform(s, d + vec2(-1.0, 1.0))) + sample(s, samplerTransform(s, d + vec2(1.0, 1.0)))); }";

static NSString *const FLTVarianceKernelSource =
    @"kernel vec4 variance(__sample t0, __sample mean) {"
     " float d = dot(t0.rgb - mean.rgb, vec3(0.2126, 0.7152, 0.0722)) * 7.07;"
     " float v = min(d * d, 1.0);"
     " return vec4(v, v, v, 1.0); }";

static NSString *const FLTWarpKernelSource =
    @"kernel vec2 face(vec4 c0, vec4 c1, vec4 c2, vec4 c3, vec3 e0, vec3 e1, vec2 size, float slim, float big) {"
     " vec2 uv = destCoord();"
     " if (slim > 0.0) { uv = cheek(uv, c0, slim); uv = cheek(uv, c1, slim); uv = cheek(uv, c2, slim); uv = cheek(uv, c3, slim); }"
     " if (big > 0.0) { uv = eye(uv, e0, big); uv = eye(uv, e1, big); }"
     " return clamp(uv, vec2(0.5), size - vec2(0.5)); }";

// 颜色内核由 destCoord() 用同一段 cheek()/eye() 重算采样坐标，遮罩与 Android 一样在采样坐标处求值；
// mean/var/avg 来自变形后的图像，与 Android 先采样后计算等价到重采样误差。
static NSString *const FLTBeautyKernelSource =
    @"kernel vec4 beauty(__sample src, __sample meanUp, __sample varUp, __sample avg,"
     "  vec4 oval, vec2 axis, vec4 mouth, vec4 eyeMask0, vec4 eyeMask1, vec3 eye0, vec3 eye1,"
     "  vec4 c0, vec4 c1, vec4 c2, vec4 c3, float presence, vec2 size, vec2 warp, vec4 p0, vec4 p1, float style) {"
     " vec2 masks = vec2(0.0);"
     " if (presence > 0.0) {"
     "  vec2 uv = destCoord();"
     "  if (warp.x > 0.0) { uv = cheek(uv, c0, warp.x); uv = cheek(uv, c1, warp.x); uv = cheek(uv, c2, warp.x); uv = cheek(uv, c3, warp.x); }"
     "  if (warp.y > 0.0) { uv = eye(uv, eye0, warp.y); uv = eye(uv, eye1, warp.y); }"
     "  uv = clamp(uv, vec2(0.5), size - vec2(0.5));"
     "  masks = faceMasks(maskParts(uv, oval, axis, mouth, eyeMask0, eyeMask1, 0.0001 * size.x), presence);"
     " }\n"
     " return vec4(beautyColor(src.rgb, meanUp.rgb, varUp.r, avg.rgb, masks.x, masks.y, p0, p1, style), src.a); }";

// 与 Android 9 抽头（sigma 2，±4 截断后归一化）完全一致，用作 CIConvolution9Horizontal/Vertical 的权重。
const CGFloat FLTVideoEffectsGaussianWeights[9] = {
    0.027631, 0.066282, 0.123832, 0.180174, 0.204164, 0.180174, 0.123832, 0.066282, 0.027631};
static const CGFloat FLTNeighbourWeights[9] = {0, 0.25, 0, 0.25, 0, 0.25, 0, 0.25, 0};
static const int FLTMaxConsecutiveFailures = 30;

static CIKernel *FLTBoxKernel;
static CIColorKernel *FLTVarianceKernel, *FLTBeautyKernel;
static CIWarpKernel *FLTWarpKernel;

// 内核与上下文无关，进程内只编译一次；任一为 nil 都按永久故障处理。
static BOOL FLTLoadKernels(void) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        FLTBoxKernel = [CIKernel kernelWithString:FLTBoxKernelSource];
        FLTVarianceKernel = [CIColorKernel kernelWithString:FLTVarianceKernelSource];
        FLTWarpKernel = [CIWarpKernel kernelWithString:[FLTVideoEffectsKernelWarp stringByAppendingString:FLTWarpKernelSource]];
        FLTBeautyKernel = [CIColorKernel kernelWithString:[@[FLTVideoEffectsKernelCommon, FLTVideoEffectsKernelWarp,
            FLTVideoEffectsKernelMasks, FLTVideoEffectsKernelComposite, FLTBeautyKernelSource] componentsJoinedByString:@""]];
#pragma clang diagnostic pop
    });
    return FLTBoxKernel && FLTVarianceKernel && FLTWarpKernel && FLTBeautyKernel;
}

static double FLTNumber(NSDictionary *config, NSString *key, double fallback) {
    id value = config[key];
    return value ? [value doubleValue] : fallback;
}
static BOOL FLTActive(NSDictionary *config) {
    return [config[@"enabled"] boolValue] && ![config[@"compareOriginal"] boolValue];
}
static BOOL FLTShaping(NSDictionary *config) {
    return FLTNumber(config, @"faceSlim", 0) > 0 || FLTNumber(config, @"eyeEnlarge", 0) > 0;
}
// 人脸跟踪启用谓词（与 Android 共用同一判定）：enabled && !compareOriginal && faceHealthy && healthy &&
// (塑形 || whiten || rosy || skinOnly 磨皮 || P1-P4 扩展能力 || 实时美妆)。渲染故障会清空配置，因此 healthy 已含在 enabled 里。
static BOOL FLTExtendedFaceWanted(NSDictionary *config) {
    NSArray<NSString *> *keys = @[
        @"chinShape", @"foreheadShape", @"cranialTop", @"noseSlim", @"vFace", @"faceNarrow",
        @"faceSmall", @"cheekboneSlim", @"eyeDistance", @"eyeCorner", @"noseLength",
        @"mouthSize", @"mouthSmile", @"darkCircles", @"brightEyes", @"teethWhiten",
        @"nasolabial", @"radiance", @"relight", @"oilControl", @"neckTone", @"blemishRemove",
        @"lipstick", @"blush", @"eyebrow", @"eyeshadow", @"eyeliner", @"aegyoSal",
        @"contour", @"highlight", @"contactLens", @"catchlight",
        @"hairDye", @"hairShine",
    ];
    for (NSString *k in keys) {
        if (fabs(FLTNumber(config, k, 0)) > 1e-4) return YES;
    }
    NSString *ar = [config[@"arAccessory"] isKindOfClass:[NSString class]] ? config[@"arAccessory"] : @"none";
    if (ar.length > 0 && ![ar isEqualToString:@"none"]) return YES;
    return NO;
}
static BOOL FLTBodyOrBgWanted(NSDictionary *config) {
    // v3.10.2 (#9/#10): Do not let unimplemented iOS gestureEffects force full GPU pipeline on neutral configs;
    // do honor explicit external backgroundMode from standalone Flutter/iOS integrations.
    if ([config[@"chromaKeyEnabled"] boolValue]) return YES;
    NSString *bgMode = [config[@"backgroundMode"] isKindOfClass:[NSString class]] ? config[@"backgroundMode"] : @"none";
    if (bgMode.length > 0 && ![bgMode isEqualToString:@"none"]) return YES;
    NSArray<NSString *> *keys = @[
        @"waistSlim", @"bustEnhance", @"legLengthen", @"shoulderSlim", @"neckLengthen", @"backgroundBlur",
    ];
    for (NSString *k in keys) {
        if (fabs(FLTNumber(config, k, 0)) > 1e-4) return YES;
    }
    NSString *vbg = [config[@"virtualBgPreset"] isKindOfClass:[NSString class]] ? config[@"virtualBgPreset"] : @"none";
    return vbg.length > 0 && ![vbg isEqualToString:@"none"];
}
static BOOL FLTFaceTrackingWanted(NSDictionary *config, BOOL faceHealthy) {
    if (!faceHealthy || !FLTActive(config)) return NO;
    NSString *vbg = [config[@"virtualBgPreset"] isKindOfClass:[NSString class]] ? config[@"virtualBgPreset"] : @"none";
    NSString *bgMode = [config[@"backgroundMode"] isKindOfClass:[NSString class]] ? config[@"backgroundMode"] : @"none";
    const BOOL bgNeedsFaceAnchor = (FLTNumber(config, @"backgroundBlur", 0) > 1e-4) ||
        (vbg.length > 0 && ![vbg isEqualToString:@"none"]) ||
        (bgMode.length > 0 && ![bgMode isEqualToString:@"none"]) ||
        [config[@"chromaKeyEnabled"] boolValue];
    return FLTShaping(config) || FLTNumber(config, @"whiten", 0) > 0 ||
        FLTNumber(config, @"rosy", 0) > 0 || ([config[@"skinOnly"] boolValue] && FLTNumber(config, @"smoothing", 0) > 0) ||
        FLTExtendedFaceWanted(config) || bgNeedsFaceAnchor;
}
// 中性参数：除塑形外不做任何处理；再加上「没有塑形几何」才严格直通。
static BOOL FLTNeutralParameters(NSDictionary *config) {
    NSString *lut = [config[@"lutUrl"] isKindOfClass:[NSString class]] ? config[@"lutUrl"] : @"";
    return FLTNumber(config, @"smoothing", 0) == 0 && FLTNumber(config, @"sharpness", 0) == 0 &&
        FLTNumber(config, @"whiten", 0) == 0 && FLTNumber(config, @"rosy", 0) == 0 &&
        FLTNumber(config, @"brightness", 0) == 0 && FLTNumber(config, @"saturation", 1) == 1 &&
        FLTNumber(config, @"bloom", 0) == 0 && FLTNumber(config, @"filmGrain", 0) == 0 &&
        fabs(FLTNumber(config, @"colorTemp", 0)) < 1e-4 && fabs(FLTNumber(config, @"colorTint", 0)) < 1e-4 &&
        FLTNumber(config, @"autoWhiteBalance", 0) == 0 &&
        ([config[@"filter"] isEqual:@"none"] || FLTNumber(config, @"filterIntensity", 1) == 0) &&
        lut.length == 0 && !FLTExtendedFaceWanted(config) && !FLTBodyOrBgWanted(config);
}
static CIImage *FLTGaussian(CIImage *image, CGRect rect) {
    NSDictionary *parameters = @{kCIInputWeightsKey: [CIVector vectorWithValues:FLTVideoEffectsGaussianWeights count:9], kCIInputBiasKey: @0};
    CIImage *horizontal = [[image imageByClampingToExtent] imageByApplyingFilter:@"CIConvolution9Horizontal"
        withInputParameters:parameters];
    return [[horizontal imageByApplyingFilter:@"CIConvolution9Vertical" withInputParameters:parameters] imageByCroppingToRect:rect];
}

// v3.10.2 (#2): 64-slot ring covers >250ms even with 4ms Bluetooth HFP SCO / 256-sample @ 48kHz audio packets.
enum { kFLTAudioDelayRingCapacity = 64 };

@implementation FLTAudioDelayQueue {
    CMSampleBufferRef _ring[kFLTAudioDelayRingCapacity];
    int _head;
    int _count;
    CMTime _lastEmittedEndPts;
    BOOL _hasLastEmittedEndPts;
    int _delayFrames;
}

- (int)delayFrames {
    @synchronized(self) { return _delayFrames; }
}

- (void)setDelayFrames:(int)delayFrames {
    int clamped = delayFrames < 0 ? 0 : (delayFrames > 4 ? 4 : delayFrames);
    @synchronized(self) { _delayFrames = clamped; }
}

static CMTime FLTSampleEndPts(CMSampleBufferRef sample, CMTime startPts) {
    if (!CMTIME_IS_VALID(startPts)) return kCMTimeInvalid;
    const CMTime dur = CMSampleBufferGetDuration(sample);
    if (CMTIME_IS_VALID(dur) && !CMTIME_IS_INDEFINITE(dur) && CMTimeGetSeconds(dur) > 0.0) {
        return CMTimeAdd(startPts, dur);
    }
    return CMTimeAdd(startPts, CMTimeMake(1, 1000));
}

static CMSampleBufferRef FLTCreateAudioSampleWithShiftedPts(CMSampleBufferRef sample, CMTime offset, CMTime minPts, BOOL enforceMin, CMTime *outPts) {
    CMItemCount timingCount = 0;
    if (CMSampleBufferGetSampleTimingInfoArray(sample, 0, NULL, &timingCount) != noErr || timingCount <= 0) {
        if (outPts) *outPts = CMSampleBufferGetPresentationTimeStamp(sample);
        return (CMSampleBufferRef)CFRetain(sample);
    }
    CMSampleTimingInfo *infos = (CMSampleTimingInfo *)malloc(sizeof(CMSampleTimingInfo) * (size_t)timingCount);
    if (!infos) {
        if (outPts) *outPts = CMSampleBufferGetPresentationTimeStamp(sample);
        return (CMSampleBufferRef)CFRetain(sample);
    }
    if (CMSampleBufferGetSampleTimingInfoArray(sample, timingCount, infos, &timingCount) != noErr) {
        free(infos);
        if (outPts) *outPts = CMSampleBufferGetPresentationTimeStamp(sample);
        return (CMSampleBufferRef)CFRetain(sample);
    }
    CMTime shift = offset;
    if (enforceMin && CMTIME_IS_VALID(infos[0].presentationTimeStamp) && CMTIME_IS_VALID(minPts)) {
        CMTime candidate = CMTimeAdd(infos[0].presentationTimeStamp, shift);
        if (CMTimeCompare(candidate, minPts) < 0) {
            shift = CMTimeSubtract(minPts, infos[0].presentationTimeStamp);
        }
    }
    for (CMItemCount i = 0; i < timingCount; ++i) {
        if (CMTIME_IS_VALID(infos[i].presentationTimeStamp)) {
            infos[i].presentationTimeStamp = CMTimeAdd(infos[i].presentationTimeStamp, shift);
        }
        if (CMTIME_IS_VALID(infos[i].decodeTimeStamp)) {
            infos[i].decodeTimeStamp = CMTimeAdd(infos[i].decodeTimeStamp, shift);
        }
    }
    const CMTime shiftedStart = infos[0].presentationTimeStamp;
    CMSampleBufferRef copy = NULL;
    OSStatus st = CMSampleBufferCreateCopyWithNewTiming(kCFAllocatorDefault, sample, timingCount, infos, &copy);
    free(infos);
    if (st != noErr || !copy) {
        if (outPts) *outPts = CMSampleBufferGetPresentationTimeStamp(sample);
        return (CMSampleBufferRef)CFRetain(sample);
    }
    if (outPts) *outPts = shiftedStart;
    return copy;
}

static void FLTAudioDelayEmitFront(
    CMSampleBufferRef front,
    CMTime offset,
    CMTime *lastEmittedEndPts,
    BOOL *hasLastEmittedEndPts,
    CMSampleBufferRef *ready,
    int *readyCount,
    int readyCapacity
) {
    const CMTime frontPts = CMSampleBufferGetPresentationTimeStamp(front);
    // v3.9.11 (#17) + v3.9.12 (#18): Discard small superseded overlap (<=250ms) when delay shrinks,
    // while treating >250ms backward PTS jumps as a clock reset so audio never goes permanently silent.
    if (*hasLastEmittedEndPts && CMTIME_IS_VALID(frontPts)) {
        const CMTime targetPts = CMTimeAdd(frontPts, offset);
        const double behindSec = CMTimeGetSeconds(CMTimeSubtract(*lastEmittedEndPts, targetPts));
        if (isfinite(behindSec) && behindSec > 0.25) {
            *hasLastEmittedEndPts = NO;
            *lastEmittedEndPts = kCMTimeInvalid;
        } else if (isfinite(behindSec) && behindSec > 0.002) {
            CFRelease(front);
            return;
        }
    }
    if (*readyCount >= readyCapacity) {
        CFRelease(front);
        return;
    }
    CMTime outPts = kCMTimeInvalid;
    CMSampleBufferRef out = FLTCreateAudioSampleWithShiftedPts(front, offset, *lastEmittedEndPts, *hasLastEmittedEndPts, &outPts);
    CFRelease(front);
    ready[(*readyCount)++] = out;
    const CMTime endPts = FLTSampleEndPts(out, outPts);
    if (CMTIME_IS_VALID(endPts)) {
        *lastEmittedEndPts = endPts;
        *hasLastEmittedEndPts = YES;
    }
}

- (void)processSample:(CMSampleBufferRef)sample emit:(void (^)(CMSampleBufferRef delayedSample))emitBlock {
    if (!sample || !emitBlock) return;
    enum { kReadyCap = kFLTAudioDelayRingCapacity + 1 };
    CMSampleBufferRef ready[kReadyCap];
    int readyCount = 0;
    @synchronized(self) {
        const int delay = _delayFrames;
        const CMTime nowPts = CMSampleBufferGetPresentationTimeStamp(sample);
        if (delay <= 0 && _count == 0) {
            if (_hasLastEmittedEndPts && CMTIME_IS_VALID(nowPts)) {
                const double behindSec = CMTimeGetSeconds(CMTimeSubtract(_lastEmittedEndPts, nowPts));
                if (isfinite(behindSec) && behindSec > 0.25) {
                    // v3.9.12 (#18): Large backward PTS jump (>250ms, e.g. audio route switch or session restart)
                    // indicates a clock reset — never drop audio permanently.
                    _hasLastEmittedEndPts = NO;
                    _lastEmittedEndPts = kCMTimeInvalid;
                } else if (isfinite(behindSec) && behindSec > 0.002) {
                    // v3.9.11 (#17): Drop stale audio sample superseded by already-emitted higher-PTS audio
                    // when video delay shrank (prevents overlapping 23ms PCM packets crammed at 1ms spacing).
                    return;
                }
            }
            if (_hasLastEmittedEndPts && CMTIME_IS_VALID(nowPts) && CMTimeCompare(nowPts, _lastEmittedEndPts) < 0) {
                CMTime shiftedPts = kCMTimeInvalid;
                CMSampleBufferRef out = FLTCreateAudioSampleWithShiftedPts(sample, kCMTimeZero, _lastEmittedEndPts, YES, &shiftedPts);
                ready[readyCount++] = out;
                const CMTime endPts = FLTSampleEndPts(out, shiftedPts);
                if (CMTIME_IS_VALID(endPts)) _lastEmittedEndPts = endPts;
            } else {
                ready[readyCount++] = (CMSampleBufferRef)CFRetain(sample);
                const CMTime endPts = FLTSampleEndPts(sample, nowPts);
                if (CMTIME_IS_VALID(endPts)) {
                    _lastEmittedEndPts = endPts;
                    _hasLastEmittedEndPts = YES;
                }
            }
        } else {
            const double delaySec = (double)delay / 30.0;
            const CMTime offset = CMTimeMakeWithSeconds(delaySec, 1000);
            // v3.10.2 (#2): On ring full (ultra-short packets), emit oldest sample instead of dropping
            // so the queue can never enter permanent starvation/silence.
            if (_count == kFLTAudioDelayRingCapacity) {
                CMSampleBufferRef oldest = _ring[_head];
                _ring[_head] = NULL;
                _head = (_head + 1) % kFLTAudioDelayRingCapacity;
                _count--;
                if (oldest) {
                    FLTAudioDelayEmitFront(oldest, offset, &_lastEmittedEndPts, &_hasLastEmittedEndPts, ready, &readyCount, kReadyCap);
                }
            }
            const int tail = (_head + _count) % kFLTAudioDelayRingCapacity;
            _ring[tail] = (CMSampleBufferRef)CFRetain(sample);
            _count++;

            while (_count > 0 && readyCount < kReadyCap) {
                CMSampleBufferRef front = _ring[_head];
                const CMTime frontPts = CMSampleBufferGetPresentationTimeStamp(front);
                const double ageSec = (CMTIME_IS_VALID(nowPts) && CMTIME_IS_VALID(frontPts))
                    ? CMTimeGetSeconds(CMTimeSubtract(nowPts, frontPts))
                    : delaySec;
                // v3.9.13 (#21): Align backward-jump dequeue threshold (-0.25s) with behindSec reset
                // threshold (>0.25s) so delayFrames > 0 has no 250-500ms silent dead-zone on route switches.
                if (!isfinite(ageSec) || ageSec < -0.25 || ageSec + 0.004 >= delaySec) {
                    _ring[_head] = NULL;
                    _head = (_head + 1) % kFLTAudioDelayRingCapacity;
                    _count--;
                    FLTAudioDelayEmitFront(front, offset, &_lastEmittedEndPts, &_hasLastEmittedEndPts, ready, &readyCount, kReadyCap);
                } else {
                    break;
                }
            }
        }
    }
    for (int i = 0; i < readyCount; ++i) {
        emitBlock(ready[i]);
        CFRelease(ready[i]);
    }
}

- (void)reset {
    @synchronized(self) {
        for (int i = 0; i < _count; ++i) {
            int idx = (_head + i) % kFLTAudioDelayRingCapacity;
            if (_ring[idx]) {
                CFRelease(_ring[idx]);
                _ring[idx] = NULL;
            }
        }
        _head = 0;
        _count = 0;
        _lastEmittedEndPts = kCMTimeInvalid;
        _hasLastEmittedEndPts = NO;
    }
}

- (void)dealloc {
    [self reset];
}

@end

@implementation FLTVideoEffects {
    CIContext *_context;
    BOOL _rendererChecked;
    CVPixelBufferPoolRef _pool;
    size_t _width, _height;
    // 以下只在 copyProcessedSample 内访问（整体 @synchronized(self)）。
    FLTFaceGeometrySmoother *_smoother;
    NSUInteger _generation;
    int _consecutiveFailures;
    NSDictionary *_countedConfiguration;
    NSDictionary *_lastMetalConfig;
    int _lastMetalFrameDelay;
    int _activeFrameDelayFrames;
    BOOL _metalBypassed;
    int64_t _lastMetalLandmarkTs;
    int64_t _lastMetalCompletedTs;
    int64_t _lastMetalFrameTs;
    NSUInteger _lastMetalGeneration;
    int64_t _lastMetalReclaimMs;
    _Atomic(BOOL) _inBackground;
    _Atomic(BOOL) _backgroundStateExplicit;
    id<NSObject> _resignObserver;
    id<NSObject> _bgObserver;
    id<NSObject> _activeObserver;
}
- (instancetype)init {
    self = [super init];
    if (self) {
        BOOL initBg = NO;
#if TARGET_OS_IPHONE
        if ([NSThread isMainThread]) {
            initBg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
        }
#endif
        atomic_init(&_inBackground, initBg);
        atomic_init(&_backgroundStateExplicit, NO);
#if TARGET_OS_IPHONE
        __weak FLTVideoEffects *weakSelf = self;
        NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
        _resignObserver = [nc addObserverForName:UIApplicationWillResignActiveNotification
                                          object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            FLTVideoEffects *s = weakSelf;
            if (s) {
                atomic_store_explicit(&s->_backgroundStateExplicit, YES, memory_order_release);
                atomic_store_explicit(&s->_inBackground, YES, memory_order_release);
            }
        }];
        _bgObserver = [nc addObserverForName:UIApplicationDidEnterBackgroundNotification
                                      object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            FLTVideoEffects *s = weakSelf;
            if (!s) return;
            atomic_store_explicit(&s->_backgroundStateExplicit, YES, memory_order_release);
            atomic_store_explicit(&s->_inBackground, YES, memory_order_release);
            // v3.10.1 (#5): Drain any in-flight CoreImage/Metal render before DidEnterBackground returns.
            @synchronized(s) {
            }
        }];
        _activeObserver = [nc addObserverForName:UIApplicationDidBecomeActiveNotification
                                          object:nil queue:nil usingBlock:^(__unused NSNotification *note) {
            FLTVideoEffects *s = weakSelf;
            if (s) {
                atomic_store_explicit(&s->_backgroundStateExplicit, YES, memory_order_release);
                atomic_store_explicit(&s->_inBackground, NO, memory_order_release);
            }
        }];
        if (![NSThread isMainThread]) {
            dispatch_async(dispatch_get_main_queue(), ^{
                FLTVideoEffects *s = weakSelf;
                if (!s || atomic_load_explicit(&s->_backgroundStateExplicit, memory_order_acquire)) return;
                BOOL bg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
                atomic_store_explicit(&s->_inBackground, bg, memory_order_release);
            });
        }
#endif
    }
    return self;
}
- (instancetype)initWithFailure:(void (^)(void))onFailure faceFailure:(void (^)(void))onFaceFailure {
    if ((self = [self init])) {
        self.onFailure = onFailure;
        FLTFaceLandmarkTracker *tracker = [[FLTFaceLandmarkTracker alloc] init];
        __weak typeof(self) weakSelf = self;
        tracker.onFailure = ^{
            __strong typeof(self) strongSelf = weakSelf;
            if (strongSelf) strongSelf.faceTrackingFailed = YES;
            if (onFaceFailure) onFaceFailure();
        };
        self.faceTracker = tracker;
    }
    return self;
}
- (void)resetFaceTracking {
    [self.faceTracker reset];
    [self.metalBackend resetTracking];
}
+ (BOOL)isSafeRemoteLutURLString:(NSString *)raw {
    if (![raw isKindOfClass:NSString.class] || raw.length == 0 || raw.length > 2048) return NO;
    if ([raw rangeOfCharacterFromSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].location != NSNotFound) return NO;
    NSURL *url = [NSURL URLWithString:raw];
    return [self isSafeRemoteLutURL:url];
}
- (BOOL)isBackgrounded {
    return atomic_load_explicit(&_inBackground, memory_order_acquire);
}
- (void)setBackgrounded:(BOOL)backgrounded {
    atomic_store_explicit(&_backgroundStateExplicit, YES, memory_order_release);
    atomic_store_explicit(&_inBackground, backgrounded, memory_order_release);
}
- (BOOL)isEffectiveBackgrounded {
    if (atomic_load_explicit(&_inBackground, memory_order_acquire)) return YES;
    id<FLTVideoEffectsMetalBackend> metal = self.metalBackend;
    return (metal != nil && [metal respondsToSelector:@selector(isBackgrounded)] && metal.isBackgrounded);
}
- (int)activeFrameDelayFrames {
    @synchronized(self) { return _activeFrameDelayFrames; }
}
static BOOL FLTIsBlockedIPv4Address(const struct in_addr *addr) {
    uint32_t ip = ntohl(addr->s_addr);
    uint8_t a = (uint8_t)((ip >> 24) & 0xFF);
    uint8_t b = (uint8_t)((ip >> 16) & 0xFF);
    if (a == 0 || a == 10 || a == 127) return YES;                           // 0/8, 10/8, 127/8
    if (a == 100 && b >= 64 && b <= 127) return YES;                         // CGNAT 100.64/10
    if (a == 169 && b == 254) return YES;                                    // Link-local 169.254/16
    if (a == 172 && b >= 16 && b <= 31) return YES;                          // Private 172.16/12
    if (a == 192 && b == 168) return YES;                                    // Private 192.168/16
    if (a == 198 && (b == 18 || b == 19)) return YES;                        // Benchmark 198.18/15
    if (a >= 224) return YES;                                                // Multicast / reserved / broadcast
    return NO;
}
static BOOL FLTIsAsciiHostAllowed(NSString *lower) {
    // v3.10.5 (#3): Reject NUL/control/non-ASCII lookalike chars (e.g. U+3002 fullwidth dot) in decoded host.
    for (NSUInteger i = 0; i < lower.length; ++i) {
        unichar ch = [lower characterAtIndex:i];
        BOOL ok = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') ||
                  ch == '.' || ch == '-' || ch == ':';
        if (!ok) return NO;
    }
    return YES;
}
static BOOL FLTIsBlockedHost(NSString *host) {
    if (!host || host.length == 0 || host.length > 255) return YES;
    NSString *lower = [host lowercaseString];
    if ([lower hasPrefix:@"["] && [lower hasSuffix:@"]"] && lower.length > 2) {
        lower = [lower substringWithRange:NSMakeRange(1, lower.length - 2)];
    }
    // v3.10.4 (#4) + v3.10.5 (#3): Reject IPv6 Zone IDs, percent signs, and non-ASCII/NUL characters.
    if ([lower containsString:@"%"] || !FLTIsAsciiHostAllowed(lower)) return YES;
    // v3.10.1 (#31): Strip trailing FQDN dots so "localhost." / "foo.local." / "metadata.google.internal." cannot bypass SSRF checks.
    while ([lower hasSuffix:@"."]) {
        lower = [lower substringToIndex:lower.length - 1];
    }
    if (lower.length == 0 || [lower containsString:@".."]) return YES;
    if ([lower isEqualToString:@"localhost"] ||
        [lower hasSuffix:@".localhost"] ||
        [lower hasSuffix:@".local"] ||
        [lower hasSuffix:@".internal"] ||
        [lower isEqualToString:@"metadata.google.internal"]) {
        return YES;
    }
    const char *cHost = [lower UTF8String];
    if (!cHost) return YES;
    struct in_addr v4p, v4a;
    // v3.10.2 (#19) + v3.10.3 (#9): Evaluate both inet_pton and inet_aton without short-circuiting so Darwin's
    // decimal-vs-octal leading-zero ambiguity (0177.0.0.1, 012.0.0.1) is always rejected.
    BOOL pOk = (inet_pton(AF_INET, cHost, &v4p) == 1);
    BOOL aOk = (inet_aton(cHost, &v4a) == 1);
    if (pOk || aOk) {
        if (pOk && aOk && v4p.s_addr != v4a.s_addr) return YES;
        if (pOk && FLTIsBlockedIPv4Address(&v4p)) return YES;
        if (aOk && FLTIsBlockedIPv4Address(&v4a)) return YES;
        return NO;
    }
    if ([lower containsString:@":"]) {
        struct in6_addr v6;
        if (inet_pton(AF_INET6, cHost, &v6) != 1) return YES;
        const uint8_t *bytes = v6.s6_addr;
        BOOL allZero = YES;
        for (int i = 0; i < 16; ++i) {
            if (bytes[i] != 0) { allZero = NO; break; }
        }
        if (allZero) return YES;                                             // ::
        BOOL isLoopback = YES;
        for (int i = 0; i < 15; ++i) {
            if (bytes[i] != 0) { isLoopback = NO; break; }
        }
        if (isLoopback && bytes[15] == 1) return YES;                        // ::1
        if ((bytes[0] & 0xFE) == 0xFC) return YES;                           // fc00::/7 ULA
        if (bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80) return YES;       // fe80::/10 link-local
        if (bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0xC0) return YES;       // fec0::/10 site-local
        if (bytes[0] == 0xFF) return YES;                                    // ff00::/8 multicast
        // v3.10.2 (#19): Block embedded-IPv4 / transition prefixes (::/96, ::ffff:0:0/96, 64:ff9b::/96, 64:ff9b:1::/48, 2002::/16, 2001::/32).
        if (bytes[0] == 0x20 && bytes[1] == 0x02) return YES;                // 6to4 2002::/16
        if (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00) return YES; // Teredo 2001::/32
        BOOL zero10 = YES;
        for (int i = 0; i < 10; ++i) {
            if (bytes[i] != 0) { zero10 = NO; break; }
        }
        if (zero10 && ((bytes[10] == 0x00 && bytes[11] == 0x00) || (bytes[10] == 0xFF && bytes[11] == 0xFF))) {
            struct in_addr mapped;
            memcpy(&mapped.s_addr, bytes + 12, 4);
            if (FLTIsBlockedIPv4Address(&mapped)) return YES;
        }
        BOOL zero8 = YES;
        for (int i = 0; i < 8; ++i) {
            if (bytes[i] != 0) { zero8 = NO; break; }
        }
        if (zero8 && bytes[8] == 0xFF && bytes[9] == 0xFF && bytes[10] == 0x00 && bytes[11] == 0x00) {
            struct in_addr mapped;
            memcpy(&mapped.s_addr, bytes + 12, 4);
            if (FLTIsBlockedIPv4Address(&mapped)) return YES;                // SIIT ::ffff:0:0/96
        }
        if (bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xFF && bytes[3] == 0x9B) {
            if (bytes[4] == 0x00 && bytes[5] == 0x01) return YES;            // NAT64 local 64:ff9b:1::/48
            BOOL nat64Zero = YES;
            for (int i = 4; i < 12; ++i) {
                if (bytes[i] != 0) { nat64Zero = NO; break; }
            }
            if (nat64Zero) {
                struct in_addr mapped;
                memcpy(&mapped.s_addr, bytes + 12, 4);
                if (FLTIsBlockedIPv4Address(&mapped)) return YES;            // NAT64 well-known 64:ff9b::/96
            }
        }
        return NO;
    }
    return NO;
}
+ (BOOL)isSafeRemoteLutURL:(NSURL *)url {
    if (!url) return NO;
    NSString *abs = url.absoluteString;
    if (!abs || abs.length == 0 || abs.length > 2048) return NO;
    if ([abs rangeOfCharacterFromSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]].location != NSNotFound ||
        [abs rangeOfCharacterFromSet:[NSCharacterSet controlCharacterSet]].location != NSNotFound) {
        return NO;
    }
    NSURLComponents *comp = [NSURLComponents componentsWithURL:url resolvingAgainstBaseURL:YES];
    if (!comp || !comp.scheme || ![[comp.scheme lowercaseString] isEqualToString:@"https"]) return NO;
    if (comp.user != nil || comp.password != nil) return NO;
    // v3.10.5 (#3): Inspect percentEncodedHost before percent-decoding so %00 / %E3%80%82 / %20 cannot slip past.
    NSString *encodedHost = comp.percentEncodedHost;
    if (!encodedHost || encodedHost.length == 0 || encodedHost.length > 255 || [encodedHost containsString:@"%"]) {
        return NO;
    }
    if (!comp.host || comp.host.length == 0) return NO;
    if (FLTIsBlockedHost(comp.host)) return NO;
    return YES;
}
+ (BOOL)validConfiguration:(NSDictionary *)values {
    if (![values isKindOfClass:NSDictionary.class]) return NO;
    for (NSString *key in @[@"enabled", @"skinOnly", @"compareOriginal", @"arExpressionTrigger", @"preferHalfFloat", @"chromaKeyEnabled", @"gestureEffects"]) {
        id value = values[key];
        if (!value && ![key isEqual:@"enabled"]) continue;
        if (![value isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)value) != CFBooleanGetTypeID()) return NO;
    }
    NSArray<NSString *> *unitKeys = @[
        @"smoothing", @"brightness", @"sharpness", @"saturation", @"filterIntensity",
        @"faceSlim", @"eyeEnlarge", @"whiten", @"rosy",
        @"skinTexture", @"radiance", @"vFace", @"faceNarrow", @"faceSmall", @"cheekboneSlim",
        @"cranialTop", @"noseSlim", @"mouthSmile",
        @"darkCircles", @"brightEyes", @"teethWhiten", @"nasolabial",
        @"backgroundBlur", @"lutIntensity",
        @"lipstick", @"blush", @"eyebrow", @"eyeshadow", @"eyeliner", @"aegyoSal",
        @"contour", @"highlight", @"contactLens", @"catchlight",
        @"waistSlim", @"bustEnhance", @"legLengthen", @"shoulderSlim", @"neckLengthen",
        @"relight", @"oilControl", @"neckTone", @"ambientMakeupBlend", @"matteTemporal", @"blemishRemove",
        @"virtualBgStrength", @"hairDye", @"hairShine",
        @"bloom", @"filmGrain", @"autoWhiteBalance",
        @"chromaKeyDespill",
    ];
    for (NSString *key in unitKeys) {
        id value = values[key];
        if (!value && ![key isEqual:@"smoothing"] && ![key isEqual:@"brightness"]) continue;
        double maximum = [key isEqual:@"saturation"] ? 2 : 1;
        if (![value isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID() ||
            !isfinite([value doubleValue]) || [value doubleValue] < 0 || [value doubleValue] > maximum) return NO;
    }
    // v3.10.3 (#14): Align chromaKeySimilarity [0.05, 0.95] & chromaKeySmoothness [0.01, 0.80] across C++/Android/iOS/Dart.
    id simVal = values[@"chromaKeySimilarity"];
    if (simVal) {
        if (![simVal isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)simVal) == CFBooleanGetTypeID() ||
            !isfinite([simVal doubleValue]) || [simVal doubleValue] < 0.05 || [simVal doubleValue] > 0.95) return NO;
    }
    id smoothVal = values[@"chromaKeySmoothness"];
    if (smoothVal) {
        if (![smoothVal isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)smoothVal) == CFBooleanGetTypeID() ||
            !isfinite([smoothVal doubleValue]) || [smoothVal doubleValue] < 0.01 || [smoothVal doubleValue] > 0.80) return NO;
    }
    for (NSString *key in @[@"chinShape", @"foreheadShape", @"eyeDistance", @"eyeCorner", @"noseLength", @"mouthSize", @"colorTemp", @"colorTint"]) {
        id value = values[key];
        if (!value) continue;
        if (![value isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID() ||
            !isfinite([value doubleValue]) || [value doubleValue] < -1 || [value doubleValue] > 1) return NO;
    }
    id maxFacesVal = values[@"maxFaces"];
    if (maxFacesVal) {
        if (![maxFacesVal isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)maxFacesVal) == CFBooleanGetTypeID() ||
            !isfinite([maxFacesVal doubleValue])) return NO;
        double mf = [maxFacesVal doubleValue];
        if (mf != floor(mf) || mf < 1 || mf > 2) return NO;
    }
    id frameDelayVal = values[@"frameDelayFrames"];
    if (frameDelayVal) {
        if (![frameDelayVal isKindOfClass:NSNumber.class] ||
            CFGetTypeID((__bridge CFTypeRef)frameDelayVal) == CFBooleanGetTypeID() ||
            !isfinite([frameDelayVal doubleValue])) return NO;
        double fd = [frameDelayVal doubleValue];
        if (fd != floor(fd) || fd < 0 || fd > 4) return NO;
    }
    id lutVal = values[@"lutUrl"];
    if (lutVal) {
        if (![lutVal isKindOfClass:NSString.class]) return NO;
        NSString *lut = (NSString *)lutVal;
        if (lut.length > 0) {
            static NSRegularExpression *assetRe = nil;
            static dispatch_once_t onceRe;
            dispatch_once(&onceRe, ^{
                assetRe = [NSRegularExpression regularExpressionWithPattern:@"^asset://luts/[a-z0-9_]{1,32}\\.png$" options:0 error:nil];
            });
            BOOL isAsset = [assetRe numberOfMatchesInString:lut options:0 range:NSMakeRange(0, lut.length)] == 1;
            NSURL *parsed = isAsset ? nil : [NSURL URLWithString:lut];
            BOOL isHttps = !isAsset && [FLTVideoEffects isSafeRemoteLutURL:parsed];
            if (!isAsset && !isHttps) return NO;
        }
    }
    for (NSString *pathKey in @[@"virtualBgImagePath", @"virtualBgVideoPath"]) {
        id vbgPathVal = values[pathKey];
        if (vbgPathVal) {
            if (![vbgPathVal isKindOfClass:NSString.class]) return NO;
            NSString *vbgPath = (NSString *)vbgPathVal;
            if (vbgPath.length > 1024) return NO;
            if (vbgPath.length > 0) {
                BOOL hasNul = NO;
                for (NSUInteger idx = 0; idx < vbgPath.length; ++idx) {
                    if ([vbgPath characterAtIndex:idx] == 0) {
                        hasNul = YES;
                        break;
                    }
                }
                if (![vbgPath hasPrefix:@"/"] || hasNul ||
                    [[vbgPath pathComponents] containsObject:@".."]) {
                    return NO;
                }
            }
        }
    }

    NSDictionary<NSString *, NSArray<NSString *> *> *enumSets = @{
        @"lipstickColor": @[@"rose_bean", @"coral_peach", @"cherry_red", @"milk_tea", @"berry_plum", @"orange_soda"],
        @"lipstickFinish": @[@"velvet", @"glossy"],
        @"blushStyle": @[@"apple", @"drunk", @"under_eye"],
        @"blushColor": @[@"peach", @"rose", @"apricot", @"berry"],
        @"eyebrowStyle": @[@"natural", @"arched"],
        @"eyebrowColor": @[@"dark_brown", @"soft_brown", @"grey_black"],
        @"eyeshadowColor": @[@"earth", @"peach_pink", @"rose_wine", @"champagne"],
        @"contactLensStyle": @[@"hazel", @"chocolate", @"mist_grey", @"sakura_pink"],
        @"relightStyle": @[@"natural", @"studio_softbox", @"butterfly", @"rembrandt"],
        @"performanceTier": @[@"auto", @"lite", @"standard", @"ultra"],
        @"virtualBgPreset": @[@"none", @"studio_warm", @"cyber_neon", @"cream_room", @"minimal_slate", @"aurora_motion", @"custom", @"custom_video"],
        // v3.10.5 (#33): Reject arbitrary invalid backgroundMode enum strings instead of falling through.
        @"backgroundMode": @[@"none", @"blur", @"virtual_image", @"virtual_blur", @"chroma_key"],
        @"arAccessory": @[@"none", @"sunglasses", @"bunny_ears", @"star_crown", @"angel_halo"],
        @"hairDyeColor": @[@"milk_tea_brown", @"haze_blue", @"ash_purple", @"rose_gold", @"cool_black", @"caramel_copper"],
        @"chromaKeyColor": @[@"green", @"blue"],
    };
    for (NSString *enumKey in enumSets) {
        id v = values[enumKey];
        if (!v) continue;
        if (![v isKindOfClass:NSString.class] || ![enumSets[enumKey] containsObject:v]) return NO;
    }
    return [@[@"none", @"warm", @"cool", @"monochrome", @"sepia", @"rose"] containsObject:values[@"filter"]];
}
+ (BOOL)prepassForImage:(CIImage *)image mean:(CIImage **)mean variance:(CIImage **)variance {
    if (!FLTLoadKernels()) return NO;
    CGRect extent = image.extent;
    // 1/4 尺寸取 ceil，原点对齐的精确 4 倍映射，边缘按复制延拓。
    CGRect quarter = CGRectMake(0, 0, ceil(extent.size.width / 4), ceil(extent.size.height / 4));
    CIImage *t0 = [FLTBoxKernel applyWithExtent:quarter roiCallback:^CGRect(int index, CGRect rect) {
        return CGRectInset(CGRectMake(rect.origin.x * 4, rect.origin.y * 4, rect.size.width * 4, rect.size.height * 4), -2, -2);
    } arguments:@[[image imageByClampingToExtent]]];
    if (!t0) return NO;
    CIImage *blurred = FLTGaussian(t0, quarter);
    CIImage *seed = blurred ? [FLTVarianceKernel applyWithExtent:quarter arguments:@[t0, blurred]] : nil;
    CIImage *spread = seed ? FLTGaussian(seed, quarter) : nil;
    if (!spread) return NO;
    // 放大前必须再 clamp，否则边缘会与透明黑混合。
    CGAffineTransform up = CGAffineTransformMakeScale(4, 4);
    *mean = [[[blurred imageByClampingToExtent] imageByApplyingTransform:up] imageByCroppingToRect:extent];
    *variance = [[[spread imageByClampingToExtent] imageByApplyingTransform:up] imageByCroppingToRect:extent];
    return YES;
}
+ (CIImage *)beautyImage:(CIImage *)image configuration:(NSDictionary *)config
                geometry:(const float *)state presence:(float)presence {
    if (!FLTLoadKernels()) return nil;
    CGRect extent = image.extent;
    CGFloat w = extent.size.width, h = extent.size.height;
    double smoothing = FLTNumber(config, @"smoothing", 0), sharpness = FLTNumber(config, @"sharpness", 0);
    NSUInteger style = [@[@"none", @"warm", @"cool", @"monochrome", @"sepia", @"rose"] indexOfObject:config[@"filter"]];
    if (style == NSNotFound) style = 0;
    // 像素空间：中心 × (w, h)，半径与眼宽 × w，axis 不变。无几何时 presence 为 0，内核跳过遮罩与变形。
    CIVector *zero = [CIVector vectorWithX:0 Y:0 Z:0 W:0];
    NSMutableArray<CIVector *> *cheeks = [NSMutableArray arrayWithObjects:zero, zero, zero, zero, nil];
    NSMutableArray<CIVector *> *eyes = [NSMutableArray arrayWithObjects:[CIVector vectorWithX:0 Y:0 Z:0], [CIVector vectorWithX:0 Y:0 Z:0], nil];
    NSMutableArray<CIVector *> *ellipses = [NSMutableArray arrayWithObjects:zero, zero, zero, zero, nil]; // oval、mouth、eyeMask0、eyeMask1
    CIVector *axis = [CIVector vectorWithX:1 Y:0];
    CGFloat slim = 0, big = 0;
    if (state) {
        for (int i = 0; i < 4; i++)
            cheeks[i] = [CIVector vectorWithX:state[4 * i] * w Y:state[4 * i + 1] * h Z:state[4 * i + 2] * w W:state[4 * i + 3] * h];
        for (int i = 0; i < 2; i++)
            eyes[i] = [CIVector vectorWithX:state[16 + 3 * i] * w Y:state[17 + 3 * i] * h Z:state[18 + 3 * i] * w];
        const int offsets[4] = {22, 28, 32, 36};
        for (int i = 0; i < 4; i++) {
            const float *e = state + offsets[i];
            ellipses[i] = [CIVector vectorWithX:e[0] * w Y:e[1] * h Z:e[2] * w W:e[3] * w];
        }
        axis = [CIVector vectorWithX:state[26] Y:state[27]];
        slim = FLTNumber(config, @"faceSlim", 0) * 0.12 * presence * state[40];
        big = FLTNumber(config, @"eyeEnlarge", 0) * 0.25 * presence * state[40];
    } else {
        presence = 0;
    }
    CIVector *size = [CIVector vectorWithX:w Y:h];
    if (slim > 0 || big > 0) {
        image = [FLTWarpKernel applyWithExtent:extent roiCallback:^CGRect(int index, CGRect dest) {
            return extent;
        } inputImage:image arguments:@[cheeks[0], cheeks[1], cheeks[2], cheeks[3], eyes[0], eyes[1], size, @(slim), @(big)]];
        if (!image) return nil;
    }
    // 未用到的输入直接用源图占位，不产生额外渲染通道；对应分支由 uniform 关闭。
    CIImage *meanUp = image, *varUp = image, *avg = image;
    if (smoothing > 0 && ![self prepassForImage:image mean:&meanUp variance:&varUp]) return nil;
    if (sharpness > 0) {
        avg = [[[image imageByClampingToExtent] imageByApplyingFilter:@"CIConvolution3X3" withInputParameters:@{
            kCIInputWeightsKey: [CIVector vectorWithValues:FLTNeighbourWeights count:9], kCIInputBiasKey: @0}]
            imageByCroppingToRect:extent];
        if (!avg) return nil;
    }
    CIVector *p0 = [CIVector vectorWithX:smoothing Y:[config[@"skinOnly"] boolValue] ? 1 : 0 Z:sharpness
        W:FLTNumber(config, @"saturation", 1)];
    CIVector *p1 = [CIVector vectorWithX:FLTNumber(config, @"whiten", 0) Y:FLTNumber(config, @"rosy", 0)
        Z:FLTNumber(config, @"brightness", 0) W:FLTNumber(config, @"filterIntensity", 1)];
    return [FLTBeautyKernel applyWithExtent:extent arguments:@[image, meanUp, varUp, avg,
        ellipses[0], axis, ellipses[1], ellipses[2], ellipses[3], eyes[0], eyes[1],
        cheeks[0], cheeks[1], cheeks[2], cheeks[3], @(presence), size,
        [CIVector vectorWithX:slim Y:big], p0, p1, @(style)]];
}
static CVPixelBufferRef FLTSolidBuffer(int side, uint8_t blue, uint8_t green, uint8_t red, uint8_t alpha) {
    CVPixelBufferRef buffer = NULL;
    if (CVPixelBufferCreate(NULL, side, side, kCVPixelFormatType_32BGRA,
        (__bridge CFDictionaryRef)@{(id)kCVPixelBufferIOSurfacePropertiesKey: @{}}, &buffer) != kCVReturnSuccess) return NULL;
    CVPixelBufferLockBaseAddress(buffer, 0);
    uint8_t *base = CVPixelBufferGetBaseAddress(buffer);
    size_t stride = CVPixelBufferGetBytesPerRow(buffer);
    for (int y = 0; y < side; y++) for (int x = 0; x < side; x++) {
        uint8_t *c = base + y * stride + x * 4;
        c[0] = blue; c[1] = green; c[2] = red; c[3] = alpha;
    }
    CVPixelBufferUnlockBaseAddress(buffer, 0);
    return buffer;
}
// 首次使用的内核自检：CIKL 后端编译失败时 render 既不抛异常也不报错，只会留下目标缓冲原值。
// 8×8 纯色 (170,115,85)，smoothing = sharpness = brightness = 1，渲染到预填哨兵值的缓冲；
// 纯色帧上只有 lift(x, 0.5) 可见，中心须为 (191,141,109) ±1 且 alpha = 255。
- (BOOL)selfTestWithContext:(CIContext *)context {
    CVPixelBufferRef input = FLTSolidBuffer(8, 85, 115, 170, 255), output = FLTSolidBuffer(8, 3, 3, 3, 3);
    BOOL passed = NO;
    if (input && output) {
        CIImage *image = [FLTVideoEffects beautyImage:[CIImage imageWithCVPixelBuffer:input options:@{kCIImageColorSpace: [NSNull null]}]
            configuration:@{@"enabled": @YES, @"smoothing": @1, @"sharpness": @1, @"brightness": @1, @"skinOnly": @NO,
                            @"filter": @"none"} geometry:NULL presence:0];
        if (image) {
            [context render:image toCVPixelBuffer:output bounds:CGRectMake(0, 0, 8, 8) colorSpace:NULL];
            CVPixelBufferLockBaseAddress(output, kCVPixelBufferLock_ReadOnly);
            const uint8_t *c = (const uint8_t *)CVPixelBufferGetBaseAddress(output) + 4 * CVPixelBufferGetBytesPerRow(output) + 4 * 4;
            passed = abs(c[2] - 191) <= 1 && abs(c[1] - 141) <= 1 && abs(c[0] - 109) <= 1 && c[3] == 255;
            CVPixelBufferUnlockBaseAddress(output, kCVPixelBufferLock_ReadOnly);
        }
    }
    if (input) CVPixelBufferRelease(input);
    if (output) CVPixelBufferRelease(output);
    return passed;
}
- (BOOL)prepareRenderer {
    if (_rendererChecked) return _context != nil;
    // v3.9.13 (#24) + v3.9.15 (#23) + v3.10.2 (#17): Never touch Metal-backed CIContext or latch _rendererChecked while backgrounded.
    if ([self isEffectiveBackgrounded]) {
        return NO;
    }
    // 不做色彩管理：所有计算在伽马编码值上进行，与 Android 一致；显式给出全部选项以消除 iOS/macOS 默认值差异。
    CIContext *context = [CIContext contextWithOptions:@{
        kCIContextWorkingColorSpace: [NSNull null], kCIContextOutputColorSpace: [NSNull null],
        kCIContextWorkingFormat: @(kCIFormatRGBAh), kCIContextHighQualityDownsample: @NO,
        kCIContextCacheIntermediates: @NO}];
    if (!context || !FLTLoadKernels() || ![self selfTestWithContext:context]) {
        if (![self isEffectiveBackgrounded]) {
            _rendererChecked = YES;
        }
        return NO;
    }
    _rendererChecked = YES;
    _context = context;
    return YES;
}
// 平滑器只在采集队列（本方法的锁内）更新；tracker 代际号变化、尺寸变化或停止跟踪时就地重置。
- (BOOL)smoothedGeometry:(float *)state presence:(float *)presence input:(CVPixelBufferRef)input config:(NSDictionary *)config {
    *presence = 0;
    id<FLTVideoEffectsMetalBackend> metal = self.metalBackend;
    const BOOL externalFaceLayers = (metal != nil && metal.isReady &&
        [metal respondsToSelector:@selector(hasExternalFaceAnchoredLayers)] &&
        metal.hasExternalFaceAnchoredLayers);
    BOOL faceEnabled = FLTFaceTrackingWanted(config, !self.faceTrackingFailed) ||
        (!self.faceTrackingFailed && FLTActive(config) && externalFaceLayers);
    NSUInteger generation = _generation;
    NSInteger sampleTimestamp = 0;
    FLTFaceGeometry *target = [self.faceTracker geometryForPixelBuffer:input enabled:faceEnabled
        generation:&generation sampleTimestamp:&sampleTimestamp];
    float aspect = input && CVPixelBufferGetHeight(input) ? (float)CVPixelBufferGetWidth(input) / CVPixelBufferGetHeight(input) : 1;
    if (!_smoother) _smoother = [[FLTFaceGeometrySmoother alloc] initWithAspect:aspect];
    if (!faceEnabled || generation != _generation || aspect != _smoother.aspect) {
        _smoother.aspect = aspect;
        [_smoother reset];
        _generation = generation;
    }
    if (!faceEnabled) return NO;
    float targetState[FLTFaceGeometryStateSize];
    if (target) [target getState:targetState];
    double now = CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock())) * 1000; // 与 tracker 的 CACurrentMediaTime 同一时钟
    BOOL tracked = [_smoother updateTarget:target ? targetState : NULL sampleTimestamp:sampleTimestamp now:now state:state];
    *presence = _smoother.presence;
    return tracked;
}
- (void)fallBackToOriginal {
    self.configuration = nil;
    _consecutiveFailures = 0;
    if (self.onFailure) self.onFailure();
}
- (CMSampleBufferRef)copyProcessedSample:(CMSampleBufferRef)sample {
    // 开播时采集委托换队列，前后两帧可能短暂并发进入；平滑器与失败计数都只在锁内读写。
    @synchronized(self) {
    @autoreleasepool {
        NSDictionary *config = self.configuration;
        if (config != _countedConfiguration) { _consecutiveFailures = 0; _countedConfiguration = config; }
        CVPixelBufferRef input = CMSampleBufferGetImageBuffer(sample);
        float state[FLTFaceGeometryStateSize], presence = 0;
        BOOL tracked = [self smoothedGeometry:state presence:&presence input:input config:config];
        id<FLTVideoEffectsMetalBackend> metal = self.metalBackend;
        const BOOL metalReady = (metal != nil && metal.isReady);
        // v3.9.10 (#28) + v3.10.2 (#9): Metal uses 478-pt MediaPipe landmarks directly and may hold
        // external stickers / 3D AR / virtual background textures that must remain rendered on neutral sliders.
        const BOOL metalShapingReady = metalReady && !self.faceTrackingFailed && FLTShaping(config);
        const BOOL hasExternalLayers = metalReady &&
            [metal respondsToSelector:@selector(hasActiveExternalLayers)] &&
            metal.hasActiveExternalLayers;
        if (!FLTActive(config) || (FLTNeutralParameters(config) && !hasExternalLayers && !((tracked && FLTShaping(config)) || metalShapingReady))) {
            _activeFrameDelayFrames = 0;
            if (metalReady) {
                // v3.9.13 (#22): Distinguish temporary compareOriginal toggle (preserve GPU LUT/VBG/AR assets
                // via one-shot setBypassed:YES) from full disable/reset (tear down AVAssetReader & VBG textures
                // via one-shot disabled setConfiguration). Guard with _metalBypassed to avoid 30fps lock spin.
                const BOOL compareToggleOnly = (config != nil && [config[@"enabled"] boolValue] &&
                                                [config[@"compareOriginal"] boolValue]);
                if (compareToggleOnly) {
                    if (!_metalBypassed) {
                        if ([metal respondsToSelector:@selector(setBypassed:)]) {
                            [metal setBypassed:YES];
                        } else if (_lastMetalConfig != nil) {
                            [metal setConfiguration:@{@"enabled": @NO, @"smoothing": @0, @"brightness": @0, @"filter": @"none"}];
                            _lastMetalConfig = nil;
                        }
                        _metalBypassed = YES;
                    }
                } else if (_lastMetalConfig != nil || !_metalBypassed) {
                    [metal setConfiguration:@{@"enabled": @NO, @"smoothing": @0, @"brightness": @0, @"filter": @"none"}];
                    _lastMetalConfig = nil;
                    _metalBypassed = YES;
                }
                // v3.9.14 (#22): Periodically tick Vision multiclass idle-reclaim (1 Hz) even while bypassed
                // so the 30-50MB MPPImageSegmenter is released after 5s of non-use.
                if ([metal respondsToSelector:@selector(reclaimIdleIfNeededAtMs:)]) {
                    int64_t nowMs = (int64_t)(CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock())) * 1000.0);
                    if (_lastMetalReclaimMs == 0 || nowMs - _lastMetalReclaimMs >= 1000) {
                        _lastMetalReclaimMs = nowMs;
                        [metal reclaimIdleIfNeededAtMs:nowMs];
                    }
                }
            }
            _consecutiveFailures = 0;
            return (CMSampleBufferRef)CFRetain(sample);
        }

        // 优先走统一 C++17 Metal 后端（v3.0 全特性）；仅未注入或未就绪时才走 Core Image 基线。
        if (metalReady && input) {
            // v3.9.14 (#4) + v3.10.1 (#5): While backgrounded/resigning active, drop frame cleanly (return NULL)
            // instead of returning raw camera sample so real-room / unretouched frames NEVER leak.
            if ([self isEffectiveBackgrounded]) {
                _activeFrameDelayFrames = 0;
                return NULL;
            }
            const BOOL extFaceAnchor = [metal respondsToSelector:@selector(hasExternalFaceAnchoredLayers)] &&
                                       [(id)metal hasExternalFaceAnchoredLayers];
            const BOOL faceTrackingNeeded = FLTFaceTrackingWanted(config, !self.faceTrackingFailed) ||
                                            (!self.faceTrackingFailed && extFaceAnchor);
            const BOOL faceWantedForDelay = (self.faceTracker != nil && config[@"frameDelayFrames"] == nil &&
                                             faceTrackingNeeded);
            int desiredDelay = 0;
            if (faceWantedForDelay) {
                desiredDelay = [self.faceTracker respondsToSelector:@selector(recommendedFrameDelayFrames)]
                    ? [(FLTFaceLandmarkTracker *)self.faceTracker recommendedFrameDelayFrames]
                    : 1;
            } else if (config[@"frameDelayFrames"] != nil) {
                desiredDelay = (int)FLTNumber(config, @"frameDelayFrames", 0);
            }
            const BOOL delayChanged = (desiredDelay != _lastMetalFrameDelay);
            if (config != _lastMetalConfig || delayChanged || _metalBypassed) {
                NSDictionary<NSString *, id> *effectiveConfig = config;
                if (faceWantedForDelay) {
                    NSMutableDictionary<NSString *, id> *mut = [config mutableCopy];
                    mut[@"frameDelayFrames"] = @(desiredDelay);
                    effectiveConfig = mut;
                }
                [metal setConfiguration:effectiveConfig];
                _lastMetalConfig = config;
                _lastMetalFrameDelay = desiredDelay;
                _metalBypassed = NO;
            }
            _activeFrameDelayFrames = desiredDelay;
            if (_generation != _lastMetalGeneration) {
                [metal resetTracking];
                _lastMetalGeneration = _generation;
                _lastMetalLandmarkTs = 0;
                _lastMetalCompletedTs = -1;
            }
            int64_t nowMs = (int64_t)(CMTimeGetSeconds(CMClockGetTime(CMClockGetHostTimeClock())) * 1000.0);
            // 与 FLTFaceLandmarkTracker 的 CACurrentMediaTime 严格统一在单调主机时钟域，避免相机硬件 PTS 时钟域错位导致 FaceTimeline 过期失效。
            int64_t frameTsMs = (_lastMetalFrameTs > 0 && nowMs <= _lastMetalFrameTs) ? (_lastMetalFrameTs + 1) : nowMs;
            _lastMetalFrameTs = frameTsMs;
            if ([self.faceTracker respondsToSelector:@selector(copyLatestRawLandmarks:maxPoints:width:height:timestampMs:)]) {
                FLTFaceLandmarkTracker *lmTracker = (FLTFaceLandmarkTracker *)self.faceTracker;
                float rawPts[478 * 2];
                float rawPts2[478 * 2];
                int nPts = 0, nPts2 = 0;
                int rawW = 0, rawH = 0;
                int64_t rawTs = 0;
                int maxFacesCfg = (int)FLTNumber(config, @"maxFaces", 1);
                if (maxFacesCfg >= 2 &&
                    [lmTracker respondsToSelector:@selector(copyLatestMultiFaceLandmarks:face0Points:face1:face1Points:maxPoints:width:height:timestampMs:)] &&
                    [metal respondsToSelector:@selector(submitMultiFaceLandmarks:face0Points:face1:face1Points:width:height:sampleTsMs:receivedMs:)]) {
                    int faceCount = [lmTracker copyLatestMultiFaceLandmarks:rawPts
                                                                face0Points:&nPts
                                                                      face1:rawPts2
                                                                face1Points:&nPts2
                                                                  maxPoints:478
                                                                      width:&rawW
                                                                     height:&rawH
                                                                timestampMs:&rawTs];
                    if (faceCount >= 1 && nPts >= 468 && rawTs != _lastMetalLandmarkTs) {
                        _lastMetalLandmarkTs = rawTs;
                        _lastMetalCompletedTs = rawTs;
                        [metal submitMultiFaceLandmarks:rawPts
                                            face0Points:nPts
                                                  face1:(faceCount >= 2 && nPts2 >= 468) ? rawPts2 : NULL
                                            face1Points:(faceCount >= 2 && nPts2 >= 468) ? nPts2 : 0
                                                  width:rawW
                                                 height:rawH
                                             sampleTsMs:rawTs
                                             receivedMs:nowMs];
                    } else if (faceCount == 0 && faceTrackingNeeded &&
                               [lmTracker respondsToSelector:@selector(latestCompletedTimestampMs:hasFace:)]) {
                        int64_t completedTs = -1;
                        BOOL hasFace = NO;
                        if ([lmTracker latestCompletedTimestampMs:&completedTs hasFace:&hasFace] &&
                            !hasFace && completedTs != _lastMetalCompletedTs) {
                            _lastMetalCompletedTs = completedTs;
                            [metal submitFaceMissAtMs:completedTs];
                        }
                    }
                } else {
                    nPts = [lmTracker copyLatestRawLandmarks:rawPts
                                                   maxPoints:478
                                                       width:&rawW
                                                      height:&rawH
                                                 timestampMs:&rawTs];
                    if (nPts >= 468 && rawTs != _lastMetalLandmarkTs) {
                        _lastMetalLandmarkTs = rawTs;
                        _lastMetalCompletedTs = rawTs;
                        [metal submitFaceLandmarks:rawPts pointCount:nPts width:rawW height:rawH sampleTsMs:rawTs receivedMs:nowMs];
                    } else if (faceTrackingNeeded &&
                               [lmTracker respondsToSelector:@selector(latestCompletedTimestampMs:hasFace:)]) {
                        int64_t completedTs = -1;
                        BOOL hasFace = NO;
                        if ([lmTracker latestCompletedTimestampMs:&completedTs hasFace:&hasFace] &&
                            !hasFace && completedTs != _lastMetalCompletedTs) {
                            _lastMetalCompletedTs = completedTs;
                            [metal submitFaceMissAtMs:completedTs];
                        }
                    }
                }
            }
            CVPixelBufferRef metalOut = [metal copyProcessedPixelBuffer:input frameTimestampMs:frameTsMs nowMs:nowMs];
            if (metalOut) {
                CVBufferPropagateAttachments(input, metalOut);
                CMVideoFormatDescriptionRef mFormat = NULL;
                CMSampleBufferRef mProcessed = NULL;
                CMSampleTimingInfo timing;
                if (CMVideoFormatDescriptionCreateForImageBuffer(NULL, metalOut, &mFormat) == noErr &&
                    CMSampleBufferGetSampleTimingInfo(sample, 0, &timing) == noErr &&
                    CMSampleBufferCreateReadyWithImageBuffer(NULL, metalOut, mFormat, &timing, &mProcessed) == noErr &&
                    mProcessed) {
                    CFRelease(mFormat);
                    CVPixelBufferRelease(metalOut);
                    _consecutiveFailures = 0;
                    return mProcessed;
                }
                if (mFormat) CFRelease(mFormat);
                CVPixelBufferRelease(metalOut);
            }
            // v3.9.14 (#4) + v3.10.1 (#5): If Metal returned NULL because the app entered background concurrently,
            // drop the frame cleanly without incrementing _consecutiveFailures or leaking raw video.
            if ([self isEffectiveBackgrounded]) {
                _activeFrameDelayFrames = 0;
                return NULL;
            }
            // v3.9.10 (#27): Metal backend is ready; transient NULL (e.g. @6 pool backpressure) must DROP the frame
            // rather than falling through to CoreImage (prevents real-room privacy flash & 12-frame double pool).
            if (++_consecutiveFailures >= FLTMaxConsecutiveFailures) {
                _activeFrameDelayFrames = 0;
                [self fallBackToOriginal];
                return (CMSampleBufferRef)CFRetain(sample);
            }
            return NULL;
        }
        _activeFrameDelayFrames = 0;
        // v3.9.14 (#4) + v3.9.15 (#23): Drop frame while backgrounded even when metalBackend is nil.
        if ([self isEffectiveBackgrounded]) {
            return NULL;
        }
        CVPixelBufferRef output = NULL;
        CMVideoFormatDescriptionRef format = NULL;
        CMSampleBufferRef processed = NULL;
        BOOL permanent = NO;
        BOOL abortedForBg = NO;
        // 预期内的失败（池超阈值、格式/样本创建失败等）一律 break 出 do/while，不用 @throw 做控制流：
        // 插件未开 -fobjc-arc-exceptions，异常离开作用域时 ARC 不释放强引用局部变量（limits、image 及其持有的相机缓冲），
        // 而池超阈值是会连续重复的常规丢帧路径。@try 只兜底 Core Image 意外抛出的异常（按瞬时故障计）。
        @try {
            do {
                if (!input) break;
                if ([self isEffectiveBackgrounded]) { abortedForBg = YES; break; }
                if (![self prepareRenderer]) {
                    if ([self isEffectiveBackgrounded]) { abortedForBg = YES; }
                    else { permanent = YES; }
                    break;
                }
                size_t width = CVPixelBufferGetWidth(input), height = CVPixelBufferGetHeight(input);
                if (!_pool || width != _width || height != _height) {
                    if (_pool) { CVPixelBufferPoolRelease(_pool); _pool = NULL; }
                    NSDictionary *attributes = @{
                        (id)kCVPixelBufferWidthKey: @(width), (id)kCVPixelBufferHeightKey: @(height),
                        (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA),
                        (id)kCVPixelBufferIOSurfacePropertiesKey: @{},
                        (id)kCVPixelBufferMetalCompatibilityKey: @YES,
                    };
                    if (CVPixelBufferPoolCreate(NULL, NULL, (__bridge CFDictionaryRef)attributes, &_pool) != kCVReturnSuccess) {
                        permanent = YES;
                        break;
                    }
                    _width = width; _height = height;
                }
                // 编码器滞留帧时限制分配，禁止无界积压；超过阈值属瞬时故障，丢帧等缓冲回池。
                NSDictionary *limits = @{(id)kCVPixelBufferPoolAllocationThresholdKey: @6};
                if (CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(NULL, _pool, (__bridge CFDictionaryRef)limits, &output) != kCVReturnSuccess)
                    break;
                CIImage *image = [CIImage imageWithCVPixelBuffer:input options:@{kCIImageColorSpace: [NSNull null]}];
                CGRect extent = image.extent;
                image = [FLTVideoEffects beautyImage:image configuration:config geometry:tracked ? state : NULL presence:presence];
                if (!image) break;
                if ([self isEffectiveBackgrounded]) { abortedForBg = YES; break; }
                CVBufferPropagateAttachments(input, output);
                [_context render:image toCVPixelBuffer:output bounds:extent colorSpace:NULL];
                if (CMVideoFormatDescriptionCreateForImageBuffer(NULL, output, &format) != noErr) break;
                CMSampleTimingInfo timing;
                if (CMSampleBufferGetSampleTimingInfo(sample, 0, &timing) != noErr ||
                    CMSampleBufferCreateReadyWithImageBuffer(NULL, output, format, &timing, &processed) != noErr) {
                    if (processed) { CFRelease(processed); processed = NULL; }
                    break;
                }
            } while (0);
        } @catch (NSException *exception) {
            if (processed) { CFRelease(processed); processed = NULL; }
        } @finally {
            if (format) CFRelease(format);
            if (output) CVPixelBufferRelease(output);
        }
        if (processed) {
            _consecutiveFailures = 0;
            return processed;
        }
        // v3.10.1 (#5): Background-induced abort must drop the frame cleanly rather than latching
        // permanent failure or leaking an unretouched camera frame.
        if (abortedForBg || [self isEffectiveBackgrounded]) {
            return NULL;
        }
        // 永久故障或连续 30 帧瞬时故障：回原画并报告一次效果故障（不映射为断流）。
        if (permanent || ++_consecutiveFailures >= FLTMaxConsecutiveFailures) {
            [self fallBackToOriginal];
            return (CMSampleBufferRef)CFRetain(sample);
        }
        return NULL;
    }
    }
}
- (void)dealloc {
    NSNotificationCenter *nc = [NSNotificationCenter defaultCenter];
    if (_resignObserver) [nc removeObserver:_resignObserver];
    if (_bgObserver) [nc removeObserver:_bgObserver];
    if (_activeObserver) [nc removeObserver:_activeObserver];
    if (_pool) CVPixelBufferPoolRelease(_pool);
}
@end
