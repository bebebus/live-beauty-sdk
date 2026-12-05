#import "FLTLiveBeautyMetalEngine.h"
#import "FLTVisionTracker.h"

#import <AVFoundation/AVFoundation.h>
#import <CommonCrypto/CommonDigest.h>
#import <CoreGraphics/CoreGraphics.h>
#import <ImageIO/ImageIO.h>
#import <QuartzCore/QuartzCore.h>
#import <TargetConditionals.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <sys/socket.h>
#if TARGET_OS_IPHONE
#import <UIKit/UIKit.h>
#endif
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "livebeauty/config.h"
#include "livebeauty/engine.h"
#include "metal_device.h"

namespace {

/**
 * Decode a CGImageRef into straight (unpremultiplied) top-down RGBA8 bytes.
 * Essential for channel-packed atlases (`eye_makeup.png` stores R=eyeshadow main, G=eyeshadow deep,
 * B=eyeliner, A=aegyoSal where A=0 across 100% of eyeshadow/eyeliner pixels) and straight-alpha
 * `iris_atlas.png` / 3D AR prop textures.
 */
bool decodeStraightRgba(CGImageRef image, std::vector<uint8_t>& outRgba, size_t& outW, size_t& outH) {
    if (!image) return false;
    const size_t w = CGImageGetWidth(image);
    const size_t h = CGImageGetHeight(image);
    if (w == 0 || h == 0 || w > 8192 || h > 8192) return false;
    outW = w;
    outH = h;
    outRgba.assign(w * h * 4, 0);

    const size_t bpc = CGImageGetBitsPerComponent(image);
    const size_t bpp = CGImageGetBitsPerPixel(image);
    const size_t bpr = CGImageGetBytesPerRow(image);
    const CGBitmapInfo bmpInfo = CGImageGetBitmapInfo(image);
    const CGImageAlphaInfo alphaInfo = static_cast<CGImageAlphaInfo>(bmpInfo & kCGBitmapAlphaInfoMask);
    const uint32_t byteOrder = bmpInfo & kCGBitmapByteOrderMask;
    CGColorSpaceRef srcCs = CGImageGetColorSpace(image);
    const bool isRgbSpace = (srcCs != nullptr && CGColorSpaceGetModel(srcCs) == kCGColorSpaceModelRGB);

    if (isRgbSpace && bpc == 8 && (bpp == 32 || bpp == 24) && (bmpInfo & kCGBitmapFloatComponents) == 0) {
        CGDataProviderRef provider = CGImageGetDataProvider(image);
        CFDataRef rawData = provider ? CGDataProviderCopyData(provider) : nullptr;
        if (rawData) {
            const size_t bytesPerPx = bpp / 8;
            const size_t minNeeded = (h - 1) * bpr + w * bytesPerPx;
            const size_t rawLen = static_cast<size_t>(CFDataGetLength(rawData));
            const uint8_t* src = CFDataGetBytePtr(rawData);
            if (src && rawLen >= minNeeded) {
                int rIdx = 0, gIdx = 1, bIdx = 2, aIdx = 3;
                bool hasAlpha = (bpp == 32);
                bool isPremul = false;
                if (bpp == 32) {
                    const bool little = (byteOrder == kCGBitmapByteOrder32Little);
                    const bool alphaFirst = (alphaInfo == kCGImageAlphaPremultipliedFirst ||
                                             alphaInfo == kCGImageAlphaFirst ||
                                             alphaInfo == kCGImageAlphaNoneSkipFirst);
                    hasAlpha = (alphaInfo != kCGImageAlphaNone &&
                                alphaInfo != kCGImageAlphaNoneSkipLast &&
                                alphaInfo != kCGImageAlphaNoneSkipFirst);
                    isPremul = (alphaInfo == kCGImageAlphaPremultipliedLast ||
                                alphaInfo == kCGImageAlphaPremultipliedFirst);
                    if (little) {
                        if (alphaFirst) { rIdx = 2; gIdx = 1; bIdx = 0; aIdx = 3; }  // BGRA
                        else            { aIdx = 0; bIdx = 1; gIdx = 2; rIdx = 3; }  // ABGR
                    } else {
                        if (alphaFirst) { aIdx = 0; rIdx = 1; gIdx = 2; bIdx = 3; }  // ARGB
                        else            { rIdx = 0; gIdx = 1; bIdx = 2; aIdx = 3; }  // RGBA
                    }
                }
                for (size_t y = 0; y < h; ++y) {
                    const uint8_t* row = src + y * bpr;
                    uint8_t* dst = outRgba.data() + y * w * 4;
                    for (size_t x = 0; x < w; ++x) {
                        const uint8_t* p = row + x * bytesPerPx;
                        int r = p[rIdx];
                        int g = p[gIdx];
                        int b = p[bIdx];
                        const int a = hasAlpha ? p[aIdx] : 255;
                        if (isPremul && a > 0 && a < 255) {
                            r = std::min(255, (r * 255 + a / 2) / a);
                            g = std::min(255, (g * 255 + a / 2) / a);
                            b = std::min(255, (b * 255 + a / 2) / a);
                        }
                        dst[x * 4 + 0] = static_cast<uint8_t>(r);
                        dst[x * 4 + 1] = static_cast<uint8_t>(g);
                        dst[x * 4 + 2] = static_cast<uint8_t>(b);
                        dst[x * 4 + 3] = static_cast<uint8_t>(a);
                    }
                }
                CFRelease(rawData);
                return true;
            }
            CFRelease(rawData);
        }
    }

    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef ctx = CGBitmapContextCreate(
        outRgba.data(), w, h, 8, w * 4, cs,
        kCGImageAlphaPremultipliedLast | kCGBitmapByteOrder32Big);
    CGColorSpaceRelease(cs);
    if (!ctx) return false;
    CGContextDrawImage(ctx, CGRectMake(0, 0, static_cast<CGFloat>(w), static_cast<CGFloat>(h)), image);
    CGContextRelease(ctx);
    for (size_t i = 0; i < w * h * 4; i += 4) {
        const int a = outRgba[i + 3];
        if (a > 0 && a < 255) {
            outRgba[i + 0] = static_cast<uint8_t>(std::min(255, (outRgba[i + 0] * 255 + a / 2) / a));
            outRgba[i + 1] = static_cast<uint8_t>(std::min(255, (outRgba[i + 1] * 255 + a / 2) / a));
            outRgba[i + 2] = static_cast<uint8_t>(std::min(255, (outRgba[i + 2] * 255 + a / 2) / a));
        }
    }
    return true;
}

livebeauty::math::BlendshapeInput distillBlendshapesFromLandmarks(const float* mpXy, int pointCount) {
    livebeauty::math::BlendshapeInput bs{};
    if (!mpXy || pointCount < 468) return bs;
    auto pt = [&](int idx, float& x, float& y) {
        x = mpXy[idx * 2 + 0];
        y = mpXy[idx * 2 + 1];
    };
    float x234, y234, x454, y454, x10, y10, x152, y152;
    pt(234, x234, y234); pt(454, x454, y454);
    pt(10, x10, y10);    pt(152, x152, y152);
    const float fw = std::max(std::hypot(x454 - x234, y454 - y234), 1e-3f);
    const float fh = std::max(std::hypot(x152 - x10, y152 - y10), 1e-3f);

    float x13, y13, x14, y14, x61, y61, x291, y291;
    pt(13, x13, y13); pt(14, x14, y14);
    pt(61, x61, y61); pt(291, x291, y291);
    const float lipOpen = std::hypot(x14 - x13, y14 - y13) / fh;
    bs.jawOpen = livebeauty::detail::clampf((lipOpen - 0.025f) / 0.135f, 0.0f, 1.0f);

    const float mouthW = std::hypot(x291 - x61, y291 - y61) / fw;
    const float cornerLift = ((0.5f * (y13 + y14)) - (0.5f * (y61 + y291))) / fh;
    bs.smile = livebeauty::detail::clampf((mouthW - 0.37f) * 4.2f + cornerLift * 5.5f, 0.0f, 1.0f);

    float x33, y33, x133, y133, x159, y159, x145, y145;
    float x263, y263, x362, y362, x386, y386, x374, y374;
    pt(33, x33, y33);     pt(133, x133, y133); pt(159, x159, y159); pt(145, x145, y145);
    pt(263, x263, y263);  pt(362, x362, y362); pt(386, x386, y386); pt(374, x374, y374);
    const float earL = std::hypot(x159 - x145, y159 - y145) / std::max(std::hypot(x133 - x33, y133 - y33), 1e-4f);
    const float earR = std::hypot(x386 - x374, y386 - y374) / std::max(std::hypot(x263 - x362, y263 - y362), 1e-4f);
    bs.blink = livebeauty::detail::clampf((0.19f - std::min(earL, earR)) / 0.11f, 0.0f, 1.0f);

    float x105, y105, x334, y334;
    pt(105, x105, y105); pt(334, x334, y334);
    const float browLift = (0.5f * ((y159 - y105) + (y386 - y334))) / fh;
    bs.browUp = livebeauty::detail::clampf((browLift - 0.088f) / 0.045f, 0.0f, 1.0f);
    return bs;
}

float dictFloat(NSDictionary* d, NSString* key, float fallback) {
    id val = d[key];
    if ([val isKindOfClass:[NSNumber class]] &&
        CFGetTypeID((__bridge CFTypeRef)val) != CFBooleanGetTypeID()) {
        const float f = [(NSNumber*)val floatValue];
        if (std::isfinite(f)) return f;
    }
    return fallback;
}

bool dictBool(NSDictionary* d, NSString* key, bool fallback) {
    id val = d[key];
    if ([val isKindOfClass:[NSNumber class]]) return [(NSNumber*)val boolValue];
    return fallback;
}

std::string dictString(NSDictionary* d, NSString* key, const char* fallback) {
    id val = d[key];
    if ([val isKindOfClass:[NSString class]]) {
        const char* s = [(NSString*)val UTF8String];
        return s ? std::string(s) : std::string(fallback);
    }
    return std::string(fallback);
}

livebeauty::BeautyConfig parseObjcConfig(NSDictionary<NSString*, id>* d) {
    livebeauty::BeautyConfig c{};
    c.enabled = dictBool(d, @"enabled", true);
    c.smoothing = dictFloat(d, @"smoothing", 0.0f);
    c.brightness = dictFloat(d, @"brightness", 0.0f);
    c.filter = livebeauty::parseFilterStyle(dictString(d, @"filter", "none"));
    c.skinOnly = dictBool(d, @"skinOnly", false);
    c.sharpness = dictFloat(d, @"sharpness", 0.0f);
    c.saturation = dictFloat(d, @"saturation", 1.0f);
    c.filterIntensity = dictFloat(d, @"filterIntensity", 1.0f);
    c.compareOriginal = dictBool(d, @"compareOriginal", false);
    c.faceSlim = dictFloat(d, @"faceSlim", 0.0f);
    c.eyeEnlarge = dictFloat(d, @"eyeEnlarge", 0.0f);
    c.whiten = dictFloat(d, @"whiten", 0.0f);
    c.rosy = dictFloat(d, @"rosy", 0.0f);
    c.waistSlim = dictFloat(d, @"waistSlim", 0.0f);
    c.bustEnhance = dictFloat(d, @"bustEnhance", 0.0f);
    c.legLengthen = dictFloat(d, @"legLengthen", 0.0f);
    c.shoulderSlim = dictFloat(d, @"shoulderSlim", 0.0f);
    c.neckLengthen = dictFloat(d, @"neckLengthen", 0.0f);
    c.chinShape = dictFloat(d, @"chinShape", 0.0f);
    c.foreheadShape = dictFloat(d, @"foreheadShape", 0.0f);
    c.noseSlim = dictFloat(d, @"noseSlim", 0.0f);
    c.vFace = dictFloat(d, @"vFace", 0.0f);
    c.faceNarrow = dictFloat(d, @"faceNarrow", 0.0f);
    c.faceSmall = dictFloat(d, @"faceSmall", 0.0f);
    c.cheekboneSlim = dictFloat(d, @"cheekboneSlim", 0.0f);
    c.eyeDistance = dictFloat(d, @"eyeDistance", 0.0f);
    c.eyeCorner = dictFloat(d, @"eyeCorner", 0.0f);
    c.noseLength = dictFloat(d, @"noseLength", 0.0f);
    c.mouthSize = dictFloat(d, @"mouthSize", 0.0f);
    c.mouthSmile = dictFloat(d, @"mouthSmile", 0.0f);
    c.cranialTop = dictFloat(d, @"cranialTop", 0.0f);
    c.darkCircles = dictFloat(d, @"darkCircles", 0.0f);
    c.brightEyes = dictFloat(d, @"brightEyes", 0.0f);
    c.teethWhiten = dictFloat(d, @"teethWhiten", 0.0f);
    c.nasolabial = dictFloat(d, @"nasolabial", 0.0f);
    c.backgroundBlur = dictFloat(d, @"backgroundBlur", 0.0f);
    c.lutUrl = dictString(d, @"lutUrl", "");
    c.lutIntensity = dictFloat(d, @"lutIntensity", 1.0f);
    c.skinTexture = dictFloat(d, @"skinTexture", 0.0f);
    c.radiance = dictFloat(d, @"radiance", 0.0f);
    c.lipstick = dictFloat(d, @"lipstick", 0.0f);
    c.lipstickColor = livebeauty::parseLipstickColor(dictString(d, @"lipstickColor", "rose_bean"));
    c.lipstickFinish = livebeauty::parseLipstickFinish(dictString(d, @"lipstickFinish", "velvet"));
    c.blush = dictFloat(d, @"blush", 0.0f);
    c.blushStyle = livebeauty::parseBlushStyle(dictString(d, @"blushStyle", "apple"));
    c.blushColor = livebeauty::parseBlushColor(dictString(d, @"blushColor", "peach"));
    c.eyebrow = dictFloat(d, @"eyebrow", 0.0f);
    c.eyebrowStyle = livebeauty::parseEyebrowStyle(dictString(d, @"eyebrowStyle", "natural"));
    c.eyebrowColor = livebeauty::parseEyebrowColor(dictString(d, @"eyebrowColor", "dark_brown"));
    c.eyeshadow = dictFloat(d, @"eyeshadow", 0.0f);
    c.eyeshadowColor = livebeauty::parseEyeshadowColor(dictString(d, @"eyeshadowColor", "earth"));
    c.eyeliner = dictFloat(d, @"eyeliner", 0.0f);
    c.aegyoSal = dictFloat(d, @"aegyoSal", 0.0f);
    c.contour = dictFloat(d, @"contour", 0.0f);
    c.highlight = dictFloat(d, @"highlight", 0.0f);
    c.contactLens = dictFloat(d, @"contactLens", 0.0f);
    c.contactLensStyle = livebeauty::parseContactLensStyle(dictString(d, @"contactLensStyle", "hazel"));
    c.catchlight = dictFloat(d, @"catchlight", 0.0f);
    c.relight = dictFloat(d, @"relight", 0.0f);
    c.relightStyle = livebeauty::parseRelightStyle(dictString(d, @"relightStyle", "natural"));
    c.oilControl = dictFloat(d, @"oilControl", 0.0f);
    c.neckTone = dictFloat(d, @"neckTone", 0.0f);
    c.ambientMakeupBlend = dictFloat(d, @"ambientMakeupBlend", 0.5f);
    c.matteTemporal = dictFloat(d, @"matteTemporal", 0.6f);
    c.blemishRemove = dictFloat(d, @"blemishRemove", 0.0f);
    c.performanceTier = livebeauty::parsePerformanceTier(dictString(d, @"performanceTier", "auto"));
    c.hairDye = dictFloat(d, @"hairDye", 0.0f);
    c.hairDyeColor = livebeauty::parseHairDyeColor(dictString(d, @"hairDyeColor", "milk_tea_brown"));
    c.hairShine = dictFloat(d, @"hairShine", 0.0f);
    c.bloom = dictFloat(d, @"bloom", 0.0f);
    c.filmGrain = dictFloat(d, @"filmGrain", 0.0f);
    c.colorTemp = dictFloat(d, @"colorTemp", 0.0f);
    c.colorTint = dictFloat(d, @"colorTint", 0.0f);
    c.autoWhiteBalance = dictFloat(d, @"autoWhiteBalance", 0.0f);
    c.preferHalfFloat = dictBool(d, @"preferHalfFloat", true);
    c.maxFaces = static_cast<int>(livebeauty::detail::clampf(std::round(dictFloat(d, @"maxFaces", 1.0f)), 1.0f, 2.0f));
    c.frameDelayFrames = static_cast<int>(livebeauty::detail::clampf(std::round(dictFloat(d, @"frameDelayFrames", 0.0f)), 0.0f, 4.0f));
    c.chromaKeyColor = livebeauty::parseChromaKeyColor(dictString(d, @"chromaKeyColor", "green"));
    c.chromaKeySimilarity = livebeauty::detail::clampf(dictFloat(d, @"chromaKeySimilarity", 0.38f), 0.05f, 0.95f);
    c.chromaKeySmoothness = livebeauty::detail::clampf(dictFloat(d, @"chromaKeySmoothness", 0.12f), 0.01f, 0.80f);
    c.chromaKeyDespill = livebeauty::detail::clampf(dictFloat(d, @"chromaKeyDespill", 0.75f), 0.0f, 1.0f);
    // v3.10.5 (#12): Parse explicit virtualBgStrength even when virtualBgPreset == "none" (e.g. standalone manual VBG).
    c.virtualBgStrength = livebeauty::detail::clampf(dictFloat(d, @"virtualBgStrength", 1.0f), 0.0f, 1.0f);
    return c;
}

livebeauty::BackgroundMode resolveBackgroundModeForConfig(
    NSDictionary<NSString*, id>* config,
    const livebeauty::BeautyConfig& parsed,
    bool vbgActive,
    bool hasVbgTex) {
    const bool chromaKeyEnabled = dictBool(config, @"chromaKeyEnabled", false);
    if (vbgActive && hasVbgTex) {
        if (chromaKeyEnabled) {
            return livebeauty::BackgroundMode::kChromaKey;
        }
        return (parsed.backgroundBlur > 0.05f)
            ? livebeauty::BackgroundMode::kVirtualBlur
            : livebeauty::BackgroundMode::kVirtualImage;
    }
    if (config[@"backgroundMode"]) {
        const auto explicitMode = livebeauty::parseBackgroundMode(dictString(config, @"backgroundMode", "none"));
        if (explicitMode == livebeauty::BackgroundMode::kBlur) {
            return explicitMode;
        }
        if (explicitMode != livebeauty::BackgroundMode::kNone && hasVbgTex) {
            return explicitMode;
        }
    }
    if (parsed.backgroundBlur > 1e-4f) {
        return livebeauty::BackgroundMode::kBlur;
    }
    return livebeauty::BackgroundMode::kNone;
}

void drawSoftOrb(CGContextRef ctx, CGFloat cx, CGFloat cy, CGFloat radius, CGFloat r, CGFloat g, CGFloat b, CGFloat a) {
    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    const CGFloat comps[8] = {r, g, b, a, r, g, b, 0.0};
    const CGFloat locs[2] = {0.0, 1.0};
    CGGradientRef grad = CGGradientCreateWithColorComponents(cs, comps, locs, 2);
    if (grad) {
        CGContextDrawRadialGradient(ctx, grad, CGPointMake(cx, cy), 0, CGPointMake(cx, cy), radius, 0);
        CGGradientRelease(grad);
    }
    CGColorSpaceRelease(cs);
}

CGImageRef createProceduralVirtualBg(const std::string& preset, float phaseRad) CF_RETURNS_RETAINED {
    const size_t w = 360, h = 640;
    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef ctx = CGBitmapContextCreate(nullptr, w, h, 8, w * 4, cs,
                                             kCGImageAlphaPremultipliedLast | kCGBitmapByteOrder32Big);
    if (!ctx) { CGColorSpaceRelease(cs); return nullptr; }
    // Flip Y so top-down coordinates match Android VirtualBackgroundManager
    CGContextTranslateCTM(ctx, 0, h);
    CGContextScaleCTM(ctx, 1, -1);

    CGFloat c0[4], c1[4], c2[4];
    if (preset == "aurora_motion") {
        c0[0]=10/255.0; c0[1]=18/255.0; c0[2]=38/255.0; c0[3]=1;
        c1[0]=18/255.0; c1[1]=36/255.0; c1[2]=58/255.0; c1[3]=1;
        c2[0]=14/255.0; c2[1]=14/255.0; c2[2]=30/255.0; c2[3]=1;
    } else if (preset == "studio_warm") {
        c0[0]=42/255.0; c0[1]=30/255.0; c0[2]=28/255.0; c0[3]=1;
        c1[0]=86/255.0; c1[1]=56/255.0; c1[2]=44/255.0; c1[3]=1;
        c2[0]=28/255.0; c2[1]=20/255.0; c2[2]=22/255.0; c2[3]=1;
    } else if (preset == "cyber_neon") {
        c0[0]=12/255.0; c0[1]=16/255.0; c0[2]=42/255.0; c0[3]=1;
        c1[0]=34/255.0; c1[1]=16/255.0; c1[2]=62/255.0; c1[3]=1;
        c2[0]=10/255.0; c2[1]=26/255.0; c2[2]=46/255.0; c2[3]=1;
    } else if (preset == "cream_room") {
        c0[0]=245/255.0; c0[1]=236/255.0; c0[2]=226/255.0; c0[3]=1;
        c1[0]=228/255.0; c1[1]=214/255.0; c1[2]=198/255.0; c1[3]=1;
        c2[0]=198/255.0; c2[1]=180/255.0; c2[2]=164/255.0; c2[3]=1;
    } else {
        c0[0]=30/255.0; c0[1]=36/255.0; c0[2]=48/255.0; c0[3]=1;
        c1[0]=52/255.0; c1[1]=62/255.0; c1[2]=78/255.0; c1[3]=1;
        c2[0]=24/255.0; c2[1]=28/255.0; c2[2]=38/255.0; c2[3]=1;
    }
    const CGFloat comps[12] = {c0[0],c0[1],c0[2],1, c1[0],c1[1],c1[2],1, c2[0],c2[1],c2[2],1};
    const CGFloat locs[3] = {0.0, 0.55, 1.0};
    CGGradientRef bg = CGGradientCreateWithColorComponents(cs, comps, locs, 3);
    if (bg) {
        const CGFloat endX = (preset == "aurora_motion") ? (w * 0.6) : static_cast<CGFloat>(w);
        CGContextDrawLinearGradient(ctx, bg, CGPointMake(0, 0), CGPointMake(endX, h), 0);
        CGGradientRelease(bg);
    }
    if (preset == "aurora_motion") {
        const CGFloat ox0 = w * (0.28 + 0.16 * std::sin(phaseRad));
        const CGFloat oy0 = h * (0.26 + 0.08 * std::cos(phaseRad * 0.8f));
        const CGFloat ox1 = w * (0.74 + 0.14 * std::cos(phaseRad * 1.1f));
        const CGFloat oy1 = h * (0.48 + 0.10 * std::sin(phaseRad * 0.9f));
        const CGFloat ox2 = w * (0.46 + 0.18 * std::sin(phaseRad * 0.7f + 1.4f));
        const CGFloat oy2 = h * (0.76 + 0.07 * std::cos(phaseRad * 1.2f));
        drawSoftOrb(ctx, ox0, oy0, w * 0.68, 56/255.0, 232/255.0, 196/255.0, 150/255.0);
        drawSoftOrb(ctx, ox1, oy1, w * 0.62, 138/255.0, 92/255.0, 255/255.0, 145/255.0);
        drawSoftOrb(ctx, ox2, oy2, w * 0.52, 255/255.0, 112/255.0, 184/255.0, 120/255.0);
    } else if (preset == "studio_warm") {
        drawSoftOrb(ctx, w * 0.25, h * 0.26, w * 0.65, 1.0, 0.78, 0.54, 0.56);
        drawSoftOrb(ctx, w * 0.82, h * 0.62, w * 0.55, 1.0, 0.57, 0.42, 0.43);
    } else if (preset == "cyber_neon") {
        drawSoftOrb(ctx, w * 0.18, h * 0.30, w * 0.62, 1.0, 0.23, 0.66, 0.60);
        drawSoftOrb(ctx, w * 0.85, h * 0.42, w * 0.58, 0.16, 0.89, 1.0, 0.60);
    } else if (preset == "cream_room") {
        drawSoftOrb(ctx, w * 0.78, h * 0.22, w * 0.68, 1.0, 0.97, 0.92, 0.53);
        drawSoftOrb(ctx, w * 0.20, h * 0.68, w * 0.52, 0.96, 0.84, 0.73, 0.37);
    } else {
        drawSoftOrb(ctx, w * 0.50, h * 0.34, w * 0.72, 0.59, 0.72, 0.90, 0.35);
    }
    CGImageRef img = CGBitmapContextCreateImage(ctx);
    CGContextRelease(ctx);
    CGColorSpaceRelease(cs);
    return img;
}

CGImageRef createProceduralArAccessory(const std::string& id, float* outAspect) CF_RETURNS_RETAINED {
    size_t w = 512, h = 256;
    if (id == "bunny_ears") h = 512;
    else if (id == "star_crown") h = 320;
    else if (id == "angel_halo") h = 220;
    if (outAspect) *outAspect = static_cast<float>(w) / static_cast<float>(h);

    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef ctx = CGBitmapContextCreate(nullptr, w, h, 8, w * 4, cs,
                                             kCGImageAlphaPremultipliedLast | kCGBitmapByteOrder32Big);
    if (!ctx) { CGColorSpaceRelease(cs); return nullptr; }
    CGContextClearRect(ctx, CGRectMake(0, 0, w, h));
    CGContextTranslateCTM(ctx, 0, h);
    CGContextScaleCTM(ctx, 1, -1);

    if (id == "sunglasses") {
        auto drawLens = [&](CGRect r) {
            CGPathRef p = CGPathCreateWithRoundedRect(r, 42, 42, nullptr);
            CGContextSetRGBFillColor(ctx, 0.24, 0.12, 0.34, 0.88);
            CGContextAddPath(ctx, p);
            CGContextFillPath(ctx);
            CGContextSetRGBStrokeColor(ctx, 0.13, 0.13, 0.16, 1.0);
            CGContextSetLineWidth(ctx, 14.0);
            CGContextAddPath(ctx, p);
            CGContextStrokePath(ctx);
            CGPathRelease(p);
        };
        drawLens(CGRectMake(32, 54, 196, 144));
        drawLens(CGRectMake(284, 54, 196, 144));
        CGContextSetRGBStrokeColor(ctx, 0.13, 0.13, 0.16, 1.0);
        CGContextSetLineWidth(ctx, 14.0);
        CGContextMoveToPoint(ctx, 226, 108);
        CGContextAddQuadCurveToPoint(ctx, 256, 84, 286, 108);
        CGContextStrokePath(ctx);
    } else if (id == "bunny_ears") {
        auto drawEar = [&](CGFloat cx, CGFloat deg) {
            CGContextSaveGState(ctx);
            CGContextTranslateCTM(ctx, cx, 420);
            CGContextRotateCTM(ctx, deg * M_PI / 180.0);
            CGContextSetRGBFillColor(ctx, 0.99, 0.97, 0.98, 1.0);
            CGContextFillEllipseInRect(ctx, CGRectMake(-64, -374, 128, 384));
            CGContextSetRGBFillColor(ctx, 1.0, 0.72, 0.82, 0.95);
            CGContextFillEllipseInRect(ctx, CGRectMake(-34, -324, 68, 300));
            CGContextRestoreGState(ctx);
        };
        drawEar(160, -14);
        drawEar(352, 14);
    } else if (id == "star_crown") {
        CGContextSetRGBFillColor(ctx, 0.96, 0.80, 0.34, 0.98);
        CGContextBeginPath(ctx);
        CGContextMoveToPoint(ctx, 64, 260);
        CGContextAddLineToPoint(ctx, 44, 108);
        CGContextAddLineToPoint(ctx, 156, 178);
        CGContextAddLineToPoint(ctx, 256, 54);
        CGContextAddLineToPoint(ctx, 356, 178);
        CGContextAddLineToPoint(ctx, 468, 108);
        CGContextAddLineToPoint(ctx, 448, 260);
        CGContextClosePath(ctx);
        CGContextFillPath(ctx);
        CGContextSetRGBFillColor(ctx, 1.0, 0.40, 0.66, 1.0);
        CGContextFillEllipseInRect(ctx, CGRectMake(236, 166, 40, 40));
    } else {
        CGRect oval = CGRectMake(56, 52, 400, 116);
        CGContextSetRGBStrokeColor(ctx, 1.0, 0.90, 0.51, 0.38);
        CGContextSetLineWidth(ctx, 40.0);
        CGContextStrokeEllipseInRect(ctx, oval);
        CGContextSetRGBStrokeColor(ctx, 1.0, 0.98, 0.92, 0.96);
        CGContextSetLineWidth(ctx, 10.0);
        CGContextStrokeEllipseInRect(ctx, oval);
    }
    CGImageRef img = CGBitmapContextCreateImage(ctx);
    CGContextRelease(ctx);
    CGColorSpaceRelease(cs);
    return img;
}

bool hasSafeDirectoryPrefix(NSString* resolvedPath, NSString* dirPath) {
    if (!resolvedPath || !dirPath || dirPath.length == 0) return false;
    NSString* stdDir = [[dirPath stringByResolvingSymlinksInPath] stringByStandardizingPath];
    if (stdDir.length == 0) return false;
    NSString* prefix = [stdDir hasSuffix:@"/"] ? stdDir : [stdDir stringByAppendingString:@"/"];
    return [resolvedPath hasPrefix:prefix];
}

bool isAllowedSandboxImagePath(NSString* rawPath, NSString** outResolvedPath) {
    if (!rawPath || rawPath.length == 0 || rawPath.length > 1024) return false;
    if (![rawPath hasPrefix:@"/"] || [[rawPath pathComponents] containsObject:@".."]) return false;
    NSString* resolved = [[rawPath stringByResolvingSymlinksInPath] stringByStandardizingPath];
    if (!resolved || resolved.length == 0) return false;
    NSString* tmpDir = NSTemporaryDirectory();
    NSString* cachesDir = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, YES).firstObject;
    NSString* docsDir = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
    // v3.9.11 (#1): Allow Application Support so persisted custom VBG files (Library/Application Support/live_vbg) load on iOS!
    NSString* appSupportDir = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, YES).firstObject;
    if (!hasSafeDirectoryPrefix(resolved, tmpDir) &&
        !hasSafeDirectoryPrefix(resolved, cachesDir) &&
        !hasSafeDirectoryPrefix(resolved, docsDir) &&
        !hasSafeDirectoryPrefix(resolved, appSupportDir)) {
        return false;
    }
    if (outResolvedPath) *outResolvedPath = resolved;
    return true;
}

static bool isBlockedIPv4Address(const struct in_addr* addr) {
    const uint32_t ip = ntohl(addr->s_addr);
    const uint8_t a = static_cast<uint8_t>((ip >> 24) & 0xFF);
    const uint8_t b = static_cast<uint8_t>((ip >> 16) & 0xFF);
    if (a == 0 || a == 10 || a == 127) return true;
    if (a == 100 && b >= 64 && b <= 127) return true;
    if (a == 169 && b == 254) return true;
    if (a == 172 && b >= 16 && b <= 31) return true;
    if (a == 192 && b == 168) return true;
    if (a == 198 && (b == 18 || b == 19)) return true;
    if (a >= 224) return true;
    return false;
}

static bool isBlockedIPv6Address(const struct in6_addr* v6) {
    if (!v6) return true;
    const uint8_t* bytes = v6->s6_addr;
    bool allZero = true;
    for (int i = 0; i < 16; ++i) { if (bytes[i] != 0) { allZero = false; break; } }
    if (allZero) return true;
    bool isLoopback = true;
    for (int i = 0; i < 15; ++i) { if (bytes[i] != 0) { isLoopback = false; break; } }
    if (isLoopback && bytes[15] == 1) return true;
    if ((bytes[0] & 0xFE) == 0xFC) return true;
    if (bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80) return true;
    if (bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0xC0) return true;
    if (bytes[0] == 0xFF) return true;
    // v3.10.2 (#19): Block embedded-IPv4 / transition prefixes (::/96, ::ffff:0:0/96, 64:ff9b::/96, 64:ff9b:1::/48, 2002::/16, 2001::/32).
    if (bytes[0] == 0x20 && bytes[1] == 0x02) return true;
    if (bytes[0] == 0x20 && bytes[1] == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00) return true;
    bool zero10 = true;
    for (int i = 0; i < 10; ++i) { if (bytes[i] != 0) { zero10 = false; break; } }
    if (zero10 && ((bytes[10] == 0x00 && bytes[11] == 0x00) || (bytes[10] == 0xFF && bytes[11] == 0xFF))) {
        struct in_addr mapped;
        std::memcpy(&mapped.s_addr, bytes + 12, 4);
        if (isBlockedIPv4Address(&mapped)) return true;
    }
    bool zero8 = true;
    for (int i = 0; i < 8; ++i) { if (bytes[i] != 0) { zero8 = false; break; } }
    if (zero8 && bytes[8] == 0xFF && bytes[9] == 0xFF && bytes[10] == 0x00 && bytes[11] == 0x00) {
        struct in_addr mapped;
        std::memcpy(&mapped.s_addr, bytes + 12, 4);
        if (isBlockedIPv4Address(&mapped)) return true;
    }
    if (bytes[0] == 0x00 && bytes[1] == 0x64 && bytes[2] == 0xFF && bytes[3] == 0x9B) {
        if (bytes[4] == 0x00 && bytes[5] == 0x01) return true;
        bool nat64Zero = true;
        for (int i = 4; i < 12; ++i) { if (bytes[i] != 0) { nat64Zero = false; break; } }
        if (nat64Zero) {
            struct in_addr mapped;
            std::memcpy(&mapped.s_addr, bytes + 12, 4);
            if (isBlockedIPv4Address(&mapped)) return true;
        }
    }
    return false;
}

static bool isAsciiHostAllowed(NSString* lower) {
    // v3.10.5 (#3): Disallow NUL/control/non-ASCII characters (e.g. %00 or fullwidth U+3002).
    for (NSUInteger i = 0; i < lower.length; ++i) {
        unichar ch = [lower characterAtIndex:i];
        bool ok = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') ||
                  ch == '.' || ch == '-' || ch == ':';
        if (!ok) return false;
    }
    return true;
}

static bool isPublicResolvedIpString(NSString* ip) {
    if (!ip || ip.length == 0 || ip.length > 64) return false;
    NSString* lower = [ip lowercaseString];
    if ([lower hasPrefix:@"["] && [lower hasSuffix:@"]"] && lower.length > 2) {
        lower = [lower substringWithRange:NSMakeRange(1, lower.length - 2)];
    }
    if ([lower containsString:@"%"] || !isAsciiHostAllowed(lower)) return false;
    const char* cIp = [lower UTF8String];
    if (!cIp || std::strlen(cIp) != lower.length) return false;
    struct in_addr v4;
    if (inet_pton(AF_INET, cIp, &v4) == 1) {
        return !isBlockedIPv4Address(&v4);
    }
    struct in6_addr v6;
    if (inet_pton(AF_INET6, cIp, &v6) == 1) {
        return !isBlockedIPv6Address(&v6);
    }
    return false;
}

static bool isSafeRemoteLutUrl(NSURL* url) {
    if (!url) return false;
    NSString* abs = url.absoluteString;
    if (!abs || abs.length == 0 || abs.length > 2048) return false;
    if ([abs rangeOfCharacterFromSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]].location != NSNotFound ||
        [abs rangeOfCharacterFromSet:[NSCharacterSet controlCharacterSet]].location != NSNotFound) {
        return false;
    }
    NSURLComponents* comp = [NSURLComponents componentsWithURL:url resolvingAgainstBaseURL:YES];
    if (!comp || !comp.scheme || ![[comp.scheme lowercaseString] isEqualToString:@"https"]) return false;
    if (comp.user != nil || comp.password != nil) return false;
    // v3.10.5 (#3): Check percentEncodedHost before decoding so %00 / %E3%80%82 / %20 cannot slip past.
    NSString* encodedHost = comp.percentEncodedHost;
    if (!encodedHost || encodedHost.length == 0 || encodedHost.length > 255 || [encodedHost containsString:@"%"]) {
        return false;
    }
    if (!comp.host || comp.host.length == 0 || comp.host.length > 255) return false;
    NSString* lower = [comp.host lowercaseString];
    if ([lower hasPrefix:@"["] && [lower hasSuffix:@"]"] && lower.length > 2) {
        lower = [lower substringWithRange:NSMakeRange(1, lower.length - 2)];
    }
    // v3.10.4 (#4) + v3.10.5 (#3): Reject IPv6 Zone IDs, percent signs, and non-ASCII/NUL characters before IP parsing.
    if ([lower containsString:@"%"] || !isAsciiHostAllowed(lower)) return false;
    // v3.10.1 (#31): Strip trailing FQDN dots so "localhost." / "foo.local." cannot bypass SSRF checks.
    while ([lower hasSuffix:@"."]) {
        lower = [lower substringToIndex:lower.length - 1];
    }
    if (lower.length == 0 || [lower containsString:@".."]) return false;
    if ([lower isEqualToString:@"localhost"] ||
        [lower hasSuffix:@".localhost"] ||
        [lower hasSuffix:@".local"] ||
        [lower hasSuffix:@".internal"] ||
        [lower isEqualToString:@"metadata.google.internal"]) {
        return false;
    }
    const char* cHost = [lower UTF8String];
    if (!cHost) return false;
    struct in_addr v4p, v4a;
    // v3.10.2 (#19) + v3.10.3 (#9): Evaluate both inet_pton and inet_aton without short-circuiting so Darwin's
    // decimal-vs-octal leading-zero ambiguity (0177.0.0.1, 012.0.0.1) is always rejected.
    const bool pOk = (inet_pton(AF_INET, cHost, &v4p) == 1);
    const bool aOk = (inet_aton(cHost, &v4a) == 1);
    if (pOk || aOk) {
        if (pOk && aOk && v4p.s_addr != v4a.s_addr) return false;
        if (pOk && isBlockedIPv4Address(&v4p)) return false;
        if (aOk && isBlockedIPv4Address(&v4a)) return false;
        return true;
    }
    if ([lower containsString:@":"]) {
        struct in6_addr v6;
        if (inet_pton(AF_INET6, cHost, &v6) != 1) return false;
        if (isBlockedIPv6Address(&v6)) return false;
        return true;
    }
    return true;
}

// v3.10.4 (#4): Resolve hostname off the main thread and verify every DNS A/AAAA record is a public IP.
static bool resolvesToSafePublicIPs(NSURL* url) {
    if (!isSafeRemoteLutUrl(url)) return false;
    NSURLComponents* comp = [NSURLComponents componentsWithURL:url resolvingAgainstBaseURL:YES];
    if (!comp || !comp.host) return false;
    NSString* lower = [comp.host lowercaseString];
    if ([lower hasPrefix:@"["] && [lower hasSuffix:@"]"] && lower.length > 2) {
        lower = [lower substringWithRange:NSMakeRange(1, lower.length - 2)];
    }
    while ([lower hasSuffix:@"."]) {
        lower = [lower substringToIndex:lower.length - 1];
    }
    const char* cHost = [lower UTF8String];
    if (!cHost || cHost[0] == '\0') return false;
    struct addrinfo hints{};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    struct addrinfo* res = nullptr;
    if (getaddrinfo(cHost, nullptr, &hints, &res) != 0 || !res) {
        return false;
    }
    bool hasAny = false;
    bool allSafe = true;
    for (struct addrinfo* p = res; p != nullptr; p = p->ai_next) {
        if (p->ai_family == AF_INET && p->ai_addr) {
            hasAny = true;
            const auto* sin = reinterpret_cast<const struct sockaddr_in*>(p->ai_addr);
            if (isBlockedIPv4Address(&sin->sin_addr)) { allSafe = false; break; }
        } else if (p->ai_family == AF_INET6 && p->ai_addr) {
            hasAny = true;
            const auto* sin6 = reinterpret_cast<const struct sockaddr_in6*>(p->ai_addr);
            if (isBlockedIPv6Address(&sin6->sin6_addr)) { allSafe = false; break; }
        }
    }
    freeaddrinfo(res);
    return hasAny && allSafe;
}

static bool readImageDimensions(CGImageSourceRef src, size_t& outW, size_t& outH) {
    outW = 0;
    outH = 0;
    if (!src) return false;
    CFDictionaryRef props = CGImageSourceCopyPropertiesAtIndex(src, 0, nullptr);
    if (!props) return false;
    NSDictionary* dict = (__bridge NSDictionary*)props;
    NSNumber* wNum = dict[(NSString*)kCGImagePropertyPixelWidth];
    NSNumber* hNum = dict[(NSString*)kCGImagePropertyPixelHeight];
    const long long w = wNum ? wNum.longLongValue : 0;
    const long long h = hNum ? hNum.longLongValue : 0;
    CFRelease(props);
    if (w <= 0 || h <= 0) return false;
    outW = static_cast<size_t>(w);
    outH = static_cast<size_t>(h);
    return true;
}

static void pruneLutCacheDirectory(NSString* dir, NSUInteger maxFiles, unsigned long long maxBytes) {
    if (!dir || dir.length == 0) return;
    NSFileManager* fm = [NSFileManager defaultManager];
    NSURL* dirUrl = [NSURL fileURLWithPath:dir isDirectory:YES];
    NSArray<NSURL*>* files = [fm contentsOfDirectoryAtURL:dirUrl
                               includingPropertiesForKeys:@[NSURLContentModificationDateKey, NSURLFileSizeKey]
                                                  options:NSDirectoryEnumerationSkipsHiddenFiles
                                                    error:nil];
    if (!files || files.count == 0) return;
    NSMutableArray<NSDictionary*>* entries = [NSMutableArray arrayWithCapacity:files.count];
    unsigned long long totalBytes = 0;
    for (NSURL* u in files) {
        NSDate* mtime = nil;
        NSNumber* fsize = nil;
        [u getResourceValue:&mtime forKey:NSURLContentModificationDateKey error:nil];
        [u getResourceValue:&fsize forKey:NSURLFileSizeKey error:nil];
        unsigned long long sz = fsize ? fsize.unsignedLongLongValue : 0ULL;
        totalBytes += sz;
        [entries addObject:@{
            @"url": u,
            @"mtime": mtime ?: [NSDate distantPast],
            @"size": @(sz),
        }];
    }
    if (entries.count <= maxFiles && totalBytes <= maxBytes) return;
    [entries sortUsingComparator:^NSComparisonResult(NSDictionary* a, NSDictionary* b) {
        return [a[@"mtime"] compare:b[@"mtime"]];
    }];
    NSUInteger remaining = entries.count;
    for (NSDictionary* e in entries) {
        if (remaining <= maxFiles && totalBytes <= maxBytes) break;
        NSURL* u = e[@"url"];
        unsigned long long sz = [e[@"size"] unsignedLongLongValue];
        if ([fm removeItemAtURL:u error:nil]) {
            if (remaining > 0) --remaining;
            totalBytes = (totalBytes > sz) ? (totalBytes - sz) : 0ULL;
        }
    }
}

}  // namespace

// v3.9.11 (#39) + v3.9.15 (#24/#46): Enforce streaming 2MB cap, safe HTTPS redirect validation
// (max 3 redirects, no private/loopback/credential hosts), and active-task cancellation.
@interface FLTLutSessionDelegate : NSObject <NSURLSessionTaskDelegate, NSURLSessionDataDelegate>
- (NSURLSessionDataTask*)startDownloadURL:(NSURL*)url
                                  session:(NSURLSession*)session
                               completion:(void (^)(NSData* _Nullable data, NSURLResponse* _Nullable response, NSError* _Nullable error))completion;
@end

@implementation FLTLutSessionDelegate {
    NSMutableDictionary<NSNumber*, NSMutableData*>* _buffers;
    NSMutableDictionary<NSNumber*, NSNumber*>* _redirectCounts;
    NSMutableDictionary<NSNumber*, void (^)(NSData* _Nullable, NSURLResponse* _Nullable, NSError* _Nullable)>* _completions;
    NSMutableSet<NSNumber*>* _unsafeTasks;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _buffers = [NSMutableDictionary dictionary];
        _redirectCounts = [NSMutableDictionary dictionary];
        _completions = [NSMutableDictionary dictionary];
        _unsafeTasks = [NSMutableSet set];
    }
    return self;
}

- (NSURLSessionDataTask*)startDownloadURL:(NSURL*)url
                                  session:(NSURLSession*)session
                               completion:(void (^)(NSData* _Nullable, NSURLResponse* _Nullable, NSError* _Nullable))completion {
    NSURLSessionDataTask* task = [session dataTaskWithURL:url];
    NSNumber* key = @(task.taskIdentifier);
    @synchronized(self) {
        _buffers[key] = [NSMutableData data];
        _redirectCounts[key] = @0;
        [_unsafeTasks removeObject:key];
        if (completion) _completions[key] = [completion copy];
    }
    [task resume];
    return task;
}

- (void)URLSession:(NSURLSession*)session
              task:(NSURLSessionTask*)task
willPerformHTTPRedirection:(NSHTTPURLResponse*)response
        newRequest:(NSURLRequest*)request
 completionHandler:(void (^)(NSURLRequest* _Nullable))completionHandler {
    (void)session;
    (void)response;
    NSNumber* key = @(task.taskIdentifier);
    NSInteger count = 0;
    @synchronized(self) {
        count = [_redirectCounts[key] integerValue] + 1;
        _redirectCounts[key] = @(count);
    }
    if (count <= 3 && resolvesToSafePublicIPs(request.URL)) {
        completionHandler(request);
    } else {
        completionHandler(nil);
    }
}

- (void)URLSession:(NSURLSession*)session
          dataTask:(NSURLSessionDataTask*)dataTask
didReceiveResponse:(NSURLResponse*)response
 completionHandler:(void (^)(NSURLSessionResponseDisposition))completionHandler {
    (void)session;
    constexpr int64_t kMaxLutBytes = 2LL * 1024LL * 1024LL;
    const BOOL httpOk = ![response isKindOfClass:[NSHTTPURLResponse class]] ||
                        [(NSHTTPURLResponse*)response statusCode] == 200;
    const BOOL safeFinal = isSafeRemoteLutUrl(response.URL) ? YES : NO;
    const BOOL sizeOk = (response.expectedContentLength == NSURLResponseUnknownLength ||
                         (response.expectedContentLength >= 0 && response.expectedContentLength <= kMaxLutBytes));
    if (!httpOk || !safeFinal || !sizeOk) {
        completionHandler(NSURLSessionResponseCancel);
        return;
    }
    completionHandler(NSURLSessionResponseAllow);
}

- (void)URLSession:(NSURLSession*)session
          dataTask:(NSURLSessionDataTask*)dataTask
    didReceiveData:(NSData*)data {
    (void)session;
    constexpr NSUInteger kMaxLutBytes = 2u * 1024u * 1024u;
    NSNumber* key = @(dataTask.taskIdentifier);
    BOOL overflow = NO;
    @synchronized(self) {
        NSMutableData* buf = _buffers[key];
        if (!buf || buf.length + data.length > kMaxLutBytes) {
            [_buffers removeObjectForKey:key];
            overflow = YES;
        } else {
            [buf appendData:data];
        }
    }
    if (overflow) {
        [dataTask cancel];
    }
}

// v3.10.5 (#3): Verify actual connected socket remote IP from URLSessionTaskMetrics to defeat DNS rebinding TOCTOU.
- (void)URLSession:(NSURLSession*)session
              task:(NSURLSessionTask*)task
didFinishCollectingMetrics:(NSURLSessionTaskMetrics*)metrics {
    (void)session;
    if (@available(iOS 13.0, macOS 10.15, *)) {
        for (NSURLSessionTaskTransactionMetrics* tx in metrics.transactionMetrics) {
            NSString* remoteIp = tx.remoteAddress;
            if (remoteIp.length > 0 && !isPublicResolvedIpString(remoteIp)) {
                @synchronized(self) {
                    [_unsafeTasks addObject:@(task.taskIdentifier)];
                }
                break;
            }
        }
    }
}

- (void)URLSession:(NSURLSession*)session
              task:(NSURLSessionTask*)task
didCompleteWithError:(nullable NSError*)error {
    (void)session;
    NSNumber* key = @(task.taskIdentifier);
    NSMutableData* buf = nil;
    void (^completion)(NSData* _Nullable, NSURLResponse* _Nullable, NSError* _Nullable) = nil;
    BOOL unsafeRemote = NO;
    @synchronized(self) {
        buf = _buffers[key];
        completion = _completions[key];
        unsafeRemote = [_unsafeTasks containsObject:key];
        [_buffers removeObjectForKey:key];
        [_redirectCounts removeObjectForKey:key];
        [_completions removeObjectForKey:key];
        [_unsafeTasks removeObject:key];
    }
    if (completion) {
        NSError* finalErr = error;
        if (!finalErr && unsafeRemote) {
            finalErr = [NSError errorWithDomain:NSURLErrorDomain
                                           code:NSURLErrorNoPermissionsToReadFile
                                       userInfo:@{NSLocalizedDescriptionKey : @"Blocked non-public remote LUT peer"}];
        }
        completion(finalErr ? nil : buf, task.response, finalErr);
    }
}
@end

static NSString* lutCachePathForUrl(NSString* urlString) {
    if (!urlString || urlString.length == 0) return nil;
    NSData* data = [urlString dataUsingEncoding:NSUTF8StringEncoding];
    if (!data) return nil;
    uint8_t digest[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256(data.bytes, static_cast<CC_LONG>(data.length), digest);
    NSMutableString* hex = [NSMutableString stringWithCapacity:CC_SHA256_DIGEST_LENGTH * 2];
    for (int i = 0; i < CC_SHA256_DIGEST_LENGTH; ++i) {
        [hex appendFormat:@"%02x", digest[i]];
    }
    NSArray<NSString*>* caches = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, YES);
    NSString* baseDir = caches.firstObject ?: NSTemporaryDirectory();
    NSString* dir = [baseDir stringByAppendingPathComponent:@"live_beauty_luts"];
    [[NSFileManager defaultManager] createDirectoryAtPath:dir
                              withIntermediateDirectories:YES
                                               attributes:nil
                                                    error:nil];
    return [dir stringByAppendingPathComponent:[hex stringByAppendingString:@".png"]];
}

@implementation FLTLiveBeautyMetalEngine {
    std::mutex _mutex;
    std::unique_ptr<livebeauty::rhi::metal::MetalDevice> _device;
    std::unique_ptr<livebeauty::LiveBeautyEngine> _engine;
    livebeauty::rhi::PipelineAssets _assets;
    livebeauty::rhi::TextureId _occWrappedTex;
    livebeauty::rhi::TextureId _aiResidualWrappedTex;
    std::array<livebeauty::rhi::TextureId, livebeauty::math::kMaxAr3dLayers> _ar3dWrappedTex;
    std::array<livebeauty::rhi::TextureId, livebeauty::math::kMaxStickerLayers> _stickerWrappedTex;
    CVMetalTextureCacheRef _textureCache;
    CVPixelBufferPoolRef _outputPool;
    size_t _poolW;
    size_t _poolH;
    OSType _poolFormat;
    uint64_t _frameCounter;
    FLTVisionTracker* _visionTracker;
    BOOL _bundledMakeupLoaded;
    NSString* _loadedLutUrl;
    uint64_t _lutDownloadGeneration;
    std::string _loadedVbgKey;
    std::string _loadedArId;
    livebeauty::rhi::TextureId _ownedArTex;
    livebeauty::rhi::TextureId _synthHairTex;
    int _synthHairTexW;
    int _synthHairTexH;
    int64_t _synthHairStampMs;
    livebeauty::rhi::TextureId _cpuUploadTex;
    int _cpuUploadW;
    int _cpuUploadH;
    std::vector<uint8_t> _cpuUploadRgba;
    std::vector<uint8_t> _stagedSynthHairR8;
    int _stagedSynthHairW;
    int _stagedSynthHairH;
    int64_t _stagedSynthHairTs;
    bool _stagedSynthHairDirty;
    bool _hasSemanticMulticlass;
    int64_t _lastMulticlassSubmitMs;
    bool _chromaKeyEnabled;
    bool _desiredVbgActive;
    float _desiredVbgStrength;
    bool _hasManualVbg;
    livebeauty::BackgroundMode _manualVbgMode;
    float _manualVbgStrength;
    bool _autoAr3dOwned;
    std::string _activeVbgPreset;
    std::string _activeVbgVideoPath;
    std::string _vbgFailedKey;
    int _vbgConsecutiveFailures;
    int _vbgTexW;
    int _vbgTexH;
    uint64_t _vbgAnimGeneration;
    int64_t _lastVbgTickMs;
    std::atomic<bool> _vbgTickInFlight;
    dispatch_queue_t _vbgQueue;
    // v3.10.5 (#2): Dedicated serial LUT queue isolated from DidEnterBackground dispatch_sync(_vbgQueue).
    dispatch_queue_t _lutQueue;
    // Accessed EXCLUSIVELY on serial _vbgQueue (never on _dispatchQueue or main thread).
    AVAssetReader* _vbgVideoReader;
    AVAssetReaderTrackOutput* _vbgVideoOutput;
    NSString* _vbgVideoLoadedPath;
    CGAffineTransform _vbgVideoTransform;
    std::vector<uint8_t> _stagedVbgRgba;
    int _stagedVbgW;
    int _stagedVbgH;
    bool _stagedVbgDirty;
    std::atomic<float> _bitrateRatio;
    std::atomic<int> _thermalLoadLevel;
    std::atomic<bool> _inBackground;
    std::atomic<bool> _backgroundStateExplicit;
    std::atomic<bool> _ready;
    uint64_t _trackingEpoch;
    id<NSObject> _thermalObserver;
    id<NSObject> _resignObserver;
    id<NSObject> _bgObserver;
    id<NSObject> _activeObserver;
    NSURLSession* _lutSession;
    FLTLutSessionDelegate* _lutDelegate;
    NSURLSessionDataTask* _activeLutTask;
    std::string _lastFailedLutUrl;
    int64_t _lastFailedLutMs;
    std::vector<livebeauty::rhi::TextureId> _ownedBundleTextures;
    std::vector<float> _latestLandmarks;
    int _latestLandmarkCount;
    int64_t _lastAmbientSampleMs;
    float _lightLuma;
    bool _lowLightDark;
    int _lowLightStreak;
    int64_t _lastBodyPoseMs;
    bool _lastBodyKneesVisible;
    bool _legsHidden;
    int64_t _legsHoldSinceMs;
    int _reportedLoadLevel;
    bool _explicitBlendshapes;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        _occWrappedTex = livebeauty::rhi::kInvalidTexture;
        _aiResidualWrappedTex = livebeauty::rhi::kInvalidTexture;
        _ar3dWrappedTex.fill(livebeauty::rhi::kInvalidTexture);
        _stickerWrappedTex.fill(livebeauty::rhi::kInvalidTexture);
        _loadedVbgKey = "none";
        _loadedArId = "none";
        _hasManualVbg = false;
        _manualVbgMode = livebeauty::BackgroundMode::kNone;
        _manualVbgStrength = 1.0f;
        _autoAr3dOwned = false;
        _outputPool = nullptr;
        _poolW = 0;
        _poolH = 0;
        _poolFormat = 0;
        _frameCounter = 0;
        _lutDownloadGeneration = 0;
        _ownedArTex = livebeauty::rhi::kInvalidTexture;
        _synthHairTex = livebeauty::rhi::kInvalidTexture;
        _synthHairTexW = 0;
        _synthHairTexH = 0;
        _synthHairStampMs = livebeauty::kTimeInvalid;
        _cpuUploadTex = livebeauty::rhi::kInvalidTexture;
        _cpuUploadW = 0;
        _cpuUploadH = 0;
        _stagedSynthHairW = 0;
        _stagedSynthHairH = 0;
        _stagedSynthHairTs = livebeauty::kTimeInvalid;
        _stagedSynthHairDirty = false;
        _hasSemanticMulticlass = false;
        _lastMulticlassSubmitMs = INT64_MIN;
        _chromaKeyEnabled = false;
        _desiredVbgActive = false;
        _desiredVbgStrength = 1.0f;
        _vbgConsecutiveFailures = 0;
        _vbgTexW = 0;
        _vbgTexH = 0;
        _vbgAnimGeneration = 0;
        _lastVbgTickMs = INT64_MIN;
        _vbgTickInFlight.store(false, std::memory_order_relaxed);
        dispatch_queue_attr_t vbgAttr = dispatch_queue_attr_make_with_qos_class(
            DISPATCH_QUEUE_SERIAL, QOS_CLASS_UTILITY, 0);
        _vbgQueue = dispatch_queue_create("com.bebebus.livebeauty.vbg", vbgAttr);
        _lutQueue = dispatch_queue_create("com.bebebus.livebeauty.lut", vbgAttr);
        _vbgVideoTransform = CGAffineTransformIdentity;
        _stagedVbgW = 0;
        _stagedVbgH = 0;
        _stagedVbgDirty = false;
        _bitrateRatio.store(1.0f, std::memory_order_relaxed);
        _thermalLoadLevel.store(
            [FLTLiveBeautyMetalEngine hostLoadLevelForThermalState:[NSProcessInfo processInfo].thermalState],
            std::memory_order_relaxed);
        BOOL initBg = NO;
#if TARGET_OS_IPHONE
        if ([NSThread isMainThread]) {
            initBg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
        }
#endif
        _inBackground.store(initBg == YES, std::memory_order_relaxed);
        _backgroundStateExplicit.store(false, std::memory_order_relaxed);
        _ready.store(false, std::memory_order_relaxed);
        _trackingEpoch = 1;
        _lastAmbientSampleMs = INT64_MIN;
        _lightLuma = 0.30f;
        _lowLightDark = false;
        _lowLightStreak = 0;
        _lastBodyPoseMs = INT64_MIN;
        _lastBodyKneesVisible = true;
        _legsHidden = false;
        _legsHoldSinceMs = INT64_MIN;
        _reportedLoadLevel = 0;
        _explicitBlendshapes = false;
        _lastFailedLutMs = INT64_MIN;
        FLTLiveBeautyMetalEngine* __weak weakSelf = self;
        // v3.9.15 (#2) + v3.10.1 (#4/#27/#28/#32): Register lifecycle observers BEFORE Metal shader compilation
        // and publish _device/_engine/_textureCache/_visionTracker atomically under _mutex so observers never race.
#if TARGET_OS_IPHONE
        NSNotificationCenter* nc = [NSNotificationCenter defaultCenter];
        _resignObserver = [nc addObserverForName:UIApplicationWillResignActiveNotification
                                          object:nil queue:nil usingBlock:^(__unused NSNotification* note) {
            FLTLiveBeautyMetalEngine* s = weakSelf;
            if (!s) return;
            FLTVisionTracker* vt = nil;
            // v3.9.13 (#24) + v3.10.1 (#27) + v3.10.2 (#18): Synchronize _inBackground & _visionTracker under _mutex.
            {
                std::lock_guard<std::mutex> guard(s->_mutex);
                s->_backgroundStateExplicit.store(true, std::memory_order_release);
                s->_inBackground.store(true, std::memory_order_release);
                ++s->_trackingEpoch;
                vt = s->_visionTracker;
                [vt setBackgrounded:YES];
                if (s->_device) s->_device->flush();
                if (s->_engine) s->_engine->resetTracking();
                s->_hasSemanticMulticlass = false;
                s->_lastMulticlassSubmitMs = INT64_MIN;
                s->_stagedSynthHairDirty = false;
                s->_synthHairStampMs = livebeauty::kTimeInvalid;
                s->_lastBodyPoseMs = INT64_MIN;
            }
            [vt reset];
        }];
        _bgObserver = [nc addObserverForName:UIApplicationDidEnterBackgroundNotification
                                      object:nil queue:nil usingBlock:^(__unused NSNotification* note) {
            FLTLiveBeautyMetalEngine* s = weakSelf;
            if (!s) return;
            FLTVisionTracker* vt = nil;
            // v3.9.11 (#19) + v3.10.1 (#27) + v3.10.2 (#18): Synchronize _inBackground & _visionTracker under _mutex.
            {
                std::lock_guard<std::mutex> guard(s->_mutex);
                s->_backgroundStateExplicit.store(true, std::memory_order_release);
                s->_inBackground.store(true, std::memory_order_release);
                ++s->_trackingEpoch;
                vt = s->_visionTracker;
                [vt setBackgrounded:YES];
                if (s->_device) s->_device->flush();
                if (s->_engine) s->_engine->resetTracking();
                s->_hasSemanticMulticlass = false;
                s->_lastMulticlassSubmitMs = INT64_MIN;
                s->_stagedSynthHairDirty = false;
                s->_synthHairStampMs = livebeauty::kTimeInvalid;
                s->_lastBodyPoseMs = INT64_MIN;
                if (s->_textureCache) CVMetalTextureCacheFlush(s->_textureCache, 0);
            }
            [vt reset];
            // v3.9.14 (#20): Wait outside _mutex for any in-flight Vision ANE/Metal work to finish
            // before DidEnterBackground returns so iOS never SIGKILLs the app for background GPU work.
            [vt waitUntilIdle];
            // v3.10.1 (#28): Synchronously drain _vbgQueue and cancel any in-flight AVAssetReader before
            // DidEnterBackground returns so hardware video decode never runs in background.
            if (s->_vbgQueue) {
                dispatch_sync(s->_vbgQueue, ^{
                    if (s->_vbgVideoReader) {
                        [s->_vbgVideoReader cancelReading];
                        s->_vbgVideoReader = nil;
                        s->_vbgVideoOutput = nil;
                    }
                });
            }
            // v3.9.15 (#11): Final mutex barrier guarantees any in-flight render exited before background return.
            {
                std::lock_guard<std::mutex> drain(s->_mutex);
            }
        }];
        _activeObserver = [nc addObserverForName:UIApplicationDidBecomeActiveNotification
                                          object:nil queue:nil usingBlock:^(__unused NSNotification* note) {
            FLTLiveBeautyMetalEngine* s = weakSelf;
            if (s) {
                [s setBackgrounded:NO];
            }
        }];
        if (![NSThread isMainThread]) {
            dispatch_async(dispatch_get_main_queue(), ^{
                FLTLiveBeautyMetalEngine* s = weakSelf;
                if (!s) return;
                BOOL bg = ([UIApplication sharedApplication].applicationState != UIApplicationStateActive);
                std::lock_guard<std::mutex> guard(s->_mutex);
                if (s->_backgroundStateExplicit.load(std::memory_order_acquire)) return;
                s->_inBackground.store(bg == YES, std::memory_order_release);
                [s->_visionTracker setBackgrounded:bg];
            });
        }
#endif
        auto localDevice = std::make_unique<livebeauty::rhi::metal::MetalDevice>();
        std::unique_ptr<livebeauty::LiveBeautyEngine> localEngine;
        CVMetalTextureCacheRef localCache = nullptr;
        FLTVisionTracker* localTracker = nil;
        if (localDevice->isReady()) {
            localEngine = std::make_unique<livebeauty::LiveBeautyEngine>(*localDevice);
            NSProcessInfo* pi = [NSProcessInfo processInfo];
            const char* gpuName = localDevice->nativeDevice().name.UTF8String;
            const int cores = static_cast<int>(pi.processorCount);
            const int ramMb = static_cast<int>(pi.physicalMemory / (1024ULL * 1024ULL));
            localEngine->setHardwareProfile(gpuName ? std::string(gpuName) : std::string("Apple GPU"), cores, ramMb);
            localEngine->setHostLoadLevel(_thermalLoadLevel.load(std::memory_order_relaxed));
            CVMetalTextureCacheCreate(kCFAllocatorDefault, nullptr, localDevice->nativeDevice(), nullptr, &localCache);
            localTracker = [[FLTVisionTracker alloc] init];
        }
        {
            std::lock_guard<std::mutex> lock(_mutex);
            _device = std::move(localDevice);
            _engine = std::move(localEngine);
            _textureCache = localCache;
            _visionTracker = localTracker;
            if (localTracker) {
                [localTracker setBackgrounded:_inBackground.load(std::memory_order_acquire) ? YES : NO];
            }
            const bool isReadyNow = (_device && _device->isReady() && _engine != nullptr);
            _ready.store(isReadyNow, std::memory_order_release);
        }
        _thermalObserver = [[NSNotificationCenter defaultCenter]
            addObserverForName:NSProcessInfoThermalStateDidChangeNotification
                        object:nil
                         queue:nil
                    usingBlock:^(__unused NSNotification* note) {
            FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
            if (!strongSelf) return;
            const int lvl = [FLTLiveBeautyMetalEngine hostLoadLevelForThermalState:[NSProcessInfo processInfo].thermalState];
            strongSelf->_thermalLoadLevel.store(lvl, std::memory_order_relaxed);
            std::lock_guard<std::mutex> guard(strongSelf->_mutex);
            if (strongSelf->_engine) strongSelf->_engine->setHostLoadLevel(lvl);
        }];
    }
    return self;
}

- (nullable FLTVisionTracker*)copyVisionTracker {
    std::lock_guard<std::mutex> lock(_mutex);
    return _visionTracker;
}

- (BOOL)isBackgrounded {
    return _inBackground.load(std::memory_order_acquire) ? YES : NO;
}

- (void)setBackgroundedForTesting:(BOOL)backgrounded {
    [self setBackgrounded:backgrounded];
}

- (BOOL)hasActiveExternalLayers {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture &&
        _engine && _engine->config().backgroundMode != livebeauty::BackgroundMode::kNone) {
        return YES;
    }
    if (_ownedArTex != livebeauty::rhi::kInvalidTexture) return YES;
    if (!_ownedBundleTextures.empty()) return YES;
    for (const auto& t : _ar3dWrappedTex) {
        if (t != livebeauty::rhi::kInvalidTexture) return YES;
    }
    for (const auto& t : _stickerWrappedTex) {
        if (t != livebeauty::rhi::kInvalidTexture) return YES;
    }
    return NO;
}

- (BOOL)hasExternalFaceAnchoredLayers {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_ownedArTex != livebeauty::rhi::kInvalidTexture) return YES;
    if (!_ownedBundleTextures.empty()) return YES;
    for (const auto& t : _ar3dWrappedTex) {
        if (t != livebeauty::rhi::kInvalidTexture) return YES;
    }
    for (const auto& t : _stickerWrappedTex) {
        if (t != livebeauty::rhi::kInvalidTexture) return YES;
    }
    return NO;
}

- (void)setBackgrounded:(BOOL)backgrounded {
    if (backgrounded) {
        std::lock_guard<std::mutex> guard(_mutex);
        _backgroundStateExplicit.store(true, std::memory_order_release);
        _inBackground.store(true, std::memory_order_release);
        [_visionTracker setBackgrounded:YES];
        return;
    }
    // v3.10.1 (#28) + v3.10.2 (#18): Reset transient VBG failure state and flip _inBackground + _visionTracker
    // atomically under _mutex so concurrent background/foreground transitions can never desync Vision.
    if (_vbgQueue) {
        FLTLiveBeautyMetalEngine* __weak weakSelf = self;
        dispatch_async(_vbgQueue, ^{
            FLTLiveBeautyMetalEngine* strong = weakSelf;
            if (strong && strong->_vbgVideoReader &&
                strong->_vbgVideoReader.status != AVAssetReaderStatusReading) {
                [strong->_vbgVideoReader cancelReading];
                strong->_vbgVideoReader = nil;
                strong->_vbgVideoOutput = nil;
            }
        });
    }
    {
        std::lock_guard<std::mutex> guard(_mutex);
        _backgroundStateExplicit.store(true, std::memory_order_release);
        _vbgFailedKey.clear();
        _vbgConsecutiveFailures = 0;
        _lastVbgTickMs = INT64_MIN;
        [_visionTracker setBackgrounded:NO];
        _inBackground.store(false, std::memory_order_release);
    }
}

- (void)waitUntilVisionIdle {
    FLTVisionTracker* vt = [self copyVisionTracker];
    [vt waitUntilIdle];
}

- (void)reclaimIdleIfNeededAtMs:(int64_t)nowMs {
    FLTVisionTracker* vt = [self copyVisionTracker];
    [vt reclaimIdleIfNeededAtMs:nowMs];
}

- (void)setCameraShaking:(BOOL)shaking {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_engine) _engine->setCameraShaking(shaking == YES);
}

- (void)setBypassed:(BOOL)bypassed {
    bool clearDark = false;
    bool clearLegs = false;
    bool clearLoad = false;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (_engine) {
            auto cfg = _engine->config();
            cfg.enabled = !bypassed;
            _engine->setConfig(cfg);
        }
        if (bypassed) {
            if (_lowLightDark) { _lowLightDark = false; clearDark = true; }
            _lowLightStreak = 0;
            if (_legsHidden) { _legsHidden = false; clearLegs = true; }
            _legsHoldSinceMs = INT64_MIN;
            if (_reportedLoadLevel > 0) { _reportedLoadLevel = 0; clearLoad = true; }
        }
    }
    if (bypassed) {
        const int64_t nowMs = static_cast<int64_t>(CACurrentMediaTime() * 1000.0);
        [[self copyVisionTracker] reclaimIdleIfNeededAtMs:nowMs];
    }
    if (clearDark && self.onLowLightChanged) self.onLowLightChanged(NO);
    if (clearLegs && self.onBodyLegsHiddenChanged) self.onBodyLegsHiddenChanged(NO);
    if (clearLoad && self.onEffectsReducedChanged) self.onEffectsReducedChanged(0);
}

- (float)bitrateRatio {
    return _bitrateRatio.load(std::memory_order_relaxed);
}

- (void)setBitrateRatio:(float)bitrateRatio {
    const float clamped = std::isfinite(bitrateRatio)
        ? livebeauty::detail::clampf(bitrateRatio, 0.1f, 1.0f)
        : 1.0f;
    _bitrateRatio.store(clamped, std::memory_order_relaxed);
}

- (void)dealloc {
    NSNotificationCenter* nc = [NSNotificationCenter defaultCenter];
    if (_thermalObserver) { [nc removeObserver:_thermalObserver]; _thermalObserver = nil; }
    if (_resignObserver) { [nc removeObserver:_resignObserver]; _resignObserver = nil; }
    if (_bgObserver) { [nc removeObserver:_bgObserver]; _bgObserver = nil; }
    if (_activeObserver) { [nc removeObserver:_activeObserver]; _activeObserver = nil; }
    if (_activeLutTask) {
        [_activeLutTask cancel];
        _activeLutTask = nil;
    }
    if (_lutSession) {
        [_lutSession invalidateAndCancel];
        _lutSession = nil;
    }
    AVAssetReader* readerToCancel = _vbgVideoReader;
    dispatch_queue_t vbgQueue = _vbgQueue;
    _vbgVideoReader = nil;
    _vbgVideoOutput = nil;
    _vbgVideoLoadedPath = nil;
    if (readerToCancel) {
        if (vbgQueue) {
            dispatch_async(vbgQueue, ^{
                [readerToCancel cancelReading];
            });
        } else {
            [readerToCancel cancelReading];
        }
    }
    std::lock_guard<std::mutex> lock(_mutex);
    if (_device) {
        for (auto tex : _ownedBundleTextures) {
            if (tex != livebeauty::rhi::kInvalidTexture) _device->destroyTexture(tex);
        }
        _ownedBundleTextures.clear();
        for (auto& t : _stickerWrappedTex) {
            if (t != livebeauty::rhi::kInvalidTexture) {
                _device->destroyTexture(t);
                t = livebeauty::rhi::kInvalidTexture;
            }
        }
        if (_ownedArTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_ownedArTex);
            _ownedArTex = livebeauty::rhi::kInvalidTexture;
        }
        if (_synthHairTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_synthHairTex);
            _synthHairTex = livebeauty::rhi::kInvalidTexture;
        }
        if (_cpuUploadTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_cpuUploadTex);
            _cpuUploadTex = livebeauty::rhi::kInvalidTexture;
        }
    }
    if (_engine) _engine->releaseGpuResources();
    if (_outputPool) {
        CVPixelBufferPoolRelease(_outputPool);
        _outputPool = nullptr;
    }
    if (_textureCache) {
        CVMetalTextureCacheFlush(_textureCache, 0);
        CFRelease(_textureCache);
        _textureCache = nullptr;
    }
}

- (BOOL)isReady {
    return _ready.load(std::memory_order_acquire) ? YES : NO;
}

- (nullable NSBundle*)resourceBundle {
    NSBundle* owner = [NSBundle bundleForClass:[self class]];
    NSString* bundlePath = [owner pathForResource:@"LiveBeautyModels" ofType:@"bundle"]
        ?: [NSBundle.mainBundle pathForResource:@"LiveBeautyModels" ofType:@"bundle"];
    return bundlePath ? [NSBundle bundleWithPath:bundlePath] : nil;
}

- (nullable CGImageRef)createPngImageNamed:(NSString*)fileName inBundle:(NSBundle*)bundle CF_RETURNS_RETAINED {
    if (!bundle || !fileName) return nullptr;
    NSString* path = [bundle pathForResource:fileName ofType:nil];
    if (!path) return nullptr;
    NSURL* url = [NSURL fileURLWithPath:path];
    CGImageSourceRef src = CGImageSourceCreateWithURL((__bridge CFURLRef)url, nullptr);
    if (!src) return nullptr;
    CGImageRef img = CGImageSourceCreateImageAtIndex(src, 0, nullptr);
    CFRelease(src);
    return img;
}

- (void)loadBundledAssetsIfNeededForConfig:(NSDictionary<NSString*, id>*)config {
    if (!self.isReady) return;
    NSBundle* bundle = [self resourceBundle];
    bool needMakeup = false;
    NSString* lutUrl = [config[@"lutUrl"] isKindOfClass:[NSString class]] ? config[@"lutUrl"] : @"";
    bool needLutChange = false;
    uint64_t lutGen = 0;
    NSURLSessionDataTask* taskToCancel = nil;
    const int64_t nowMs = static_cast<int64_t>(CACurrentMediaTime() * 1000.0);
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (bundle && !_bundledMakeupLoaded) {
            _bundledMakeupLoaded = YES;
            needMakeup = true;
        }
        if (![lutUrl isEqualToString:(_loadedLutUrl ?: @"")]) {
            const std::string lutStd = lutUrl.UTF8String ? std::string(lutUrl.UTF8String) : std::string();
            const bool inFailureBackoff = !lutStd.empty() &&
                lutStd == _lastFailedLutUrl &&
                _lastFailedLutMs != INT64_MIN &&
                (nowMs - _lastFailedLutMs) >= 0 &&
                (nowMs - _lastFailedLutMs) < 10000;
            if (!inFailureBackoff) {
                _loadedLutUrl = [lutUrl copy];
                lutGen = ++_lutDownloadGeneration;
                taskToCancel = _activeLutTask;
                _activeLutTask = nil;
                needLutChange = true;
            }
        }
    }
    if (taskToCancel) {
        [taskToCancel cancel];
    }
    if (needMakeup && bundle) {
        NSDictionary<NSString*, NSString*>* slots = @{
            @"blush": @"blush_atlas.png",
            @"eyebrow": @"eyebrow_atlas.png",
            @"eye_makeup": @"eye_makeup.png",
            @"contour_highlight": @"contour_highlight.png",
            @"iris": @"iris_atlas.png",
        };
        for (NSString* slot in slots) {
            CGImageRef img = [self createPngImageNamed:slots[slot] inBundle:bundle];
            if (img) {
                [self setAssetImage:img forSlot:slot];
                CGImageRelease(img);
            }
        }
    }
    if (needLutChange) {
        if ([lutUrl hasPrefix:@"asset://luts/"] && bundle) {
            NSString* file = [lutUrl substringFromIndex:[@"asset://luts/" length]];
            CGImageRef img = [self createPngImageNamed:file inBundle:bundle];
            [self setAssetImage:img forSlot:@"lut"];
            if (img) CGImageRelease(img);
        } else if ([[lutUrl lowercaseString] hasPrefix:@"https://"]) {
            // Immediately clear previous LUT so built-in LUT never bleeds while remote LUT downloads
            [self setAssetImage:nullptr forSlot:@"lut"];
            NSURL* remoteUrl = [NSURL URLWithString:lutUrl];
            if (remoteUrl && isSafeRemoteLutUrl(remoteUrl)) {
                NSURLSession* session = nil;
                FLTLutSessionDelegate* lutDelegate = nil;
                {
                    std::lock_guard<std::mutex> lock(_mutex);
                    if (!_lutSession) {
                        NSURLSessionConfiguration* cfg = [NSURLSessionConfiguration ephemeralSessionConfiguration];
                        cfg.timeoutIntervalForRequest = 10.0;
                        cfg.timeoutIntervalForResource = 15.0;
                        _lutDelegate = [[FLTLutSessionDelegate alloc] init];
                        _lutSession = [NSURLSession sessionWithConfiguration:cfg
                                                                    delegate:_lutDelegate
                                                               delegateQueue:nil];
                    }
                    session = _lutSession;
                    lutDelegate = _lutDelegate;
                }
                NSString* urlCopy = [lutUrl copy];
                FLTLiveBeautyMetalEngine* __weak weakSelf = self;
                auto applyLutData = ^BOOL(FLTLiveBeautyMetalEngine* strongSelf, NSData* data, BOOL persistCache, NSString* cachePath) {
                    constexpr NSUInteger kMaxLutBytes = 2u * 1024u * 1024u;
                    if (!data || data.length == 0 || data.length > kMaxLutBytes) return NO;
                    CGImageSourceRef src = CGImageSourceCreateWithData((__bridge CFDataRef)data, nullptr);
                    if (!src) return NO;
                    // v3.9.15 (#18): Pre-check pixel dimensions BEFORE decoding to block image bombs.
                    size_t propW = 0, propH = 0;
                    if (!readImageDimensions(src, propW, propH) || propW != 512 || propH != 512) {
                        CFRelease(src);
                        return NO;
                    }
                    CGImageRef img = CGImageSourceCreateImageAtIndex(src, 0, nullptr);
                    CFRelease(src);
                    if (!img) return NO;
                    std::vector<uint8_t> rgba;
                    size_t w = 0, h = 0;
                    const bool ok = decodeStraightRgba(img, rgba, w, h);
                    CGImageRelease(img);
                    // Enforce exact 512x512 64^3 3D LUT layout (matching Android LutLoader)
                    if (!ok || w != 512 || h != 512) return NO;
                    if (persistCache && cachePath) {
                        [data writeToFile:cachePath options:NSDataWritingAtomic error:nil];
                        pruneLutCacheDirectory([cachePath stringByDeletingLastPathComponent], 32, 32ULL * 1024ULL * 1024ULL);
                    }
                    std::lock_guard<std::mutex> lock(strongSelf->_mutex);
                    if (!strongSelf->_device || !strongSelf->_engine || strongSelf->_lutDownloadGeneration != lutGen) {
                        return YES;  // Superseded; do not reset _loadedLutUrl
                    }
                    strongSelf->_lastFailedLutUrl.clear();
                    strongSelf->_lastFailedLutMs = INT64_MIN;
                    if (strongSelf->_assets.lutTex != livebeauty::rhi::kInvalidTexture) {
                        strongSelf->_device->destroyTexture(strongSelf->_assets.lutTex);
                    }
                    strongSelf->_assets.lutTex = strongSelf->_device->createTexture2D(
                        static_cast<int>(w), static_cast<int>(h),
                        livebeauty::rhi::TextureFormat::kRgba8, rgba.data());
                    strongSelf->_engine->setAssets(strongSelf->_assets);
                    return YES;
                };
                auto resetOnFailure = ^(FLTLiveBeautyMetalEngine* strongSelf) {
                    const int64_t failMs = static_cast<int64_t>(CACurrentMediaTime() * 1000.0);
                    std::lock_guard<std::mutex> lock(strongSelf->_mutex);
                    if (strongSelf->_lutDownloadGeneration == lutGen) {
                        strongSelf->_loadedLutUrl = @"";
                        strongSelf->_activeLutTask = nil;
                        strongSelf->_lastFailedLutUrl = urlCopy.UTF8String ? std::string(urlCopy.UTF8String) : std::string();
                        strongSelf->_lastFailedLutMs = failMs;
                    }
                };
                // v3.10.5 (#2): Check disk cache and run DNS check off _vbgQueue so DidEnterBackground dispatch_sync never deadlocks.
                dispatch_async(_lutQueue ?: dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
                    @autoreleasepool {
                        FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
                        if (!strongSelf) return;
                        {
                            std::lock_guard<std::mutex> lock(strongSelf->_mutex);
                            if (strongSelf->_lutDownloadGeneration != lutGen) return;
                        }
                        NSString* cachePath = lutCachePathForUrl(urlCopy);
                        if (cachePath) {
                            NSFileManager* fm = [NSFileManager defaultManager];
                            NSDictionary* attrs = [fm attributesOfItemAtPath:cachePath error:nil];
                            unsigned long long fsize = [attrs fileSize];
                            constexpr unsigned long long kMaxLutFileBytes = 2ULL * 1024ULL * 1024ULL;
                            if (attrs && (fsize == 0 || fsize > kMaxLutFileBytes)) {
                                [fm removeItemAtPath:cachePath error:nil];
                            } else if (attrs) {
                                NSData* cachedData = [NSData dataWithContentsOfFile:cachePath];
                                if (cachedData && applyLutData(strongSelf, cachedData, NO, nil)) {
                                    [fm setAttributes:@{NSFileModificationDate: [NSDate date]} ofItemAtPath:cachePath error:nil];
                                    return;
                                }
                                if (cachedData) {
                                    [fm removeItemAtPath:cachePath error:nil];
                                }
                            }
                        }
                        if (!resolvesToSafePublicIPs(remoteUrl)) {
                            resetOnFailure(strongSelf);
                            return;
                        }
                        NSURLSessionDataTask* task = [lutDelegate startDownloadURL:remoteUrl
                                                                           session:session
                                                                        completion:^(NSData* data, NSURLResponse* resp, NSError* error) {
                            FLTLiveBeautyMetalEngine* s = weakSelf;
                            if (!s) return;
                            const BOOL httpOk = ![resp isKindOfClass:[NSHTTPURLResponse class]] ||
                                                [(NSHTTPURLResponse*)resp statusCode] == 200;
                            const BOOL safeFinal = isSafeRemoteLutUrl(resp.URL) ? YES : NO;
                            if (error || !httpOk || !safeFinal || !applyLutData(s, data, YES, cachePath)) {
                                resetOnFailure(s);
                            } else {
                                std::lock_guard<std::mutex> lock(s->_mutex);
                                if (s->_lutDownloadGeneration == lutGen) {
                                    s->_activeLutTask = nil;
                                }
                            }
                        }];
                        BOOL shouldCancel = NO;
                        {
                            std::lock_guard<std::mutex> lock(strongSelf->_mutex);
                            if (strongSelf->_lutDownloadGeneration != lutGen) {
                                shouldCancel = YES;
                            } else {
                                strongSelf->_activeLutTask = task;
                            }
                        }
                        if (shouldCancel) {
                            [task cancel];
                        }
                    }
                });
            }
        } else {
            [self setAssetImage:nullptr forSlot:@"lut"];
        }
    }
}

- (BOOL)decodeNextCustomVideoFrameForPath:(NSString*)resolvedPath
                                  outRgba:(std::vector<uint8_t>&)outRgba
                                     outW:(int&)outW
                                     outH:(int&)outH {
    if (!resolvedPath || resolvedPath.length == 0) return NO;
    auto openReader = [&]() -> BOOL {
        if (_vbgVideoReader) {
            [_vbgVideoReader cancelReading];
            _vbgVideoReader = nil;
            _vbgVideoOutput = nil;
        }
        NSURL* url = [NSURL fileURLWithPath:resolvedPath];
        AVURLAsset* asset = [AVURLAsset URLAssetWithURL:url options:nil];
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        AVAssetTrack* track = [asset tracksWithMediaType:AVMediaTypeVideo].firstObject;
#pragma clang diagnostic pop
        if (!track) return NO;
        NSError* err = nil;
        AVAssetReader* reader = [[AVAssetReader alloc] initWithAsset:asset error:&err];
        if (!reader || err) return NO;
        NSDictionary* outSettings = @{
            (NSString*)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        };
        AVAssetReaderTrackOutput* output = [[AVAssetReaderTrackOutput alloc] initWithTrack:track outputSettings:outSettings];
        output.alwaysCopiesSampleData = NO;
        if (![reader canAddOutput:output]) return NO;
        [reader addOutput:output];
        if (![reader startReading]) return NO;
        _vbgVideoReader = reader;
        _vbgVideoOutput = output;
        _vbgVideoLoadedPath = [resolvedPath copy];
        _vbgVideoTransform = track.preferredTransform;
        return YES;
    };

    if (!_vbgVideoReader || !_vbgVideoOutput || ![resolvedPath isEqualToString:(_vbgVideoLoadedPath ?: @"")]) {
        if (!openReader()) return NO;
    }
    // v3.10.1 (#53): Skip up to 4 non-image samples (e.g. metadata/empty leading samples) and allow one EOF loop.
    CMSampleBufferRef sample = NULL;
    CVPixelBufferRef pb = NULL;
    bool loopedOnce = false;
    for (int attempt = 0; attempt < 4; ++attempt) {
        sample = [_vbgVideoOutput copyNextSampleBuffer];
        if (!sample) {
            if (loopedOnce || !openReader()) return NO;
            loopedOnce = true;
            sample = [_vbgVideoOutput copyNextSampleBuffer];
            if (!sample) return NO;
        }
        pb = CMSampleBufferGetImageBuffer(sample);
        if (pb) break;
        CFRelease(sample);
        sample = NULL;
    }
    if (!sample || !pb) {
        if (sample) CFRelease(sample);
        return NO;
    }
    BOOL ok = NO;
    if (pb && CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) == kCVReturnSuccess) {
        const size_t srcW = CVPixelBufferGetWidth(pb);
        const size_t srcH = CVPixelBufferGetHeight(pb);
        const size_t stride = CVPixelBufferGetBytesPerRow(pb);
        const uint8_t* base = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pb));
        if (base && srcW > 0 && srcH > 0 && stride >= srcW * 4) {
            constexpr size_t kMaxSide = 720;
            const size_t maxPixels = kMaxSide * kMaxSide;
            outRgba.resize(maxPixels * 4);
            int dstW = 0, dstH = 0;
            ok = [FLTLiveBeautyMetalEngine transformBgraPixels:base
                                                          width:srcW
                                                         height:srcH
                                                    bytesPerRow:stride
                                             preferredTransform:_vbgVideoTransform
                                                        maxSide:kMaxSide
                                                     outRgbaBuf:outRgba.data()
                                                outRgbaCapBytes:outRgba.size()
                                                       outWidth:&dstW
                                                      outHeight:&dstH];
            if (ok && dstW > 0 && dstH > 0) {
                outRgba.resize(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 4);
                outW = dstW;
                outH = dstH;
            } else {
                outRgba.clear();
                ok = NO;
            }
        }
        CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    }
    CFRelease(sample);
    return ok;
}

- (void)pumpDynamicVirtualBgAtMs:(int64_t)nowMs {
    std::string preset;
    std::string videoPath;
    std::string vbgKey;
    uint64_t gen = 0;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (_activeVbgPreset != "aurora_motion" && _activeVbgPreset != "custom_video") return;
        if (!_vbgFailedKey.empty() && _vbgFailedKey == _loadedVbgKey) return;
        const int64_t intervalMs = (_activeVbgPreset == "aurora_motion") ? 60 : 40;
        if (_lastVbgTickMs != INT64_MIN && nowMs - _lastVbgTickMs < intervalMs) return;
        bool expected = false;
        if (!_vbgTickInFlight.compare_exchange_strong(expected, true)) return;
        _lastVbgTickMs = nowMs;
        preset = _activeVbgPreset;
        videoPath = _activeVbgVideoPath;
        vbgKey = _loadedVbgKey;
        gen = _vbgAnimGeneration;
    }
    FLTLiveBeautyMetalEngine* __weak weakSelf = self;
    dispatch_async(_vbgQueue, ^{
        @autoreleasepool {
            FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
            if (!strongSelf) return;
            if (strongSelf->_inBackground.load(std::memory_order_acquire)) {
                strongSelf->_vbgTickInFlight.store(false, std::memory_order_relaxed);
                return;
            }
            std::vector<uint8_t> rgba;
            int w = 0, h = 0;
            bool decoded = false;
            if (preset == "aurora_motion") {
                const float phase = static_cast<float>(nowMs % 62832LL) * 0.0016f;
                CGImageRef img = createProceduralVirtualBg("aurora_motion", phase);
                if (img) {
                    size_t sw = 0, sh = 0;
                    decoded = decodeStraightRgba(img, rgba, sw, sh);
                    w = static_cast<int>(sw);
                    h = static_cast<int>(sh);
                    CGImageRelease(img);
                }
            } else if (preset == "custom_video" && !videoPath.empty()) {
                NSString* nsPath = [NSString stringWithUTF8String:videoPath.c_str()];
                NSString* resolvedPath = nil;
                if (isAllowedSandboxImagePath(nsPath, &resolvedPath) &&
                    [[NSFileManager defaultManager] isReadableFileAtPath:resolvedPath]) {
                    decoded = [strongSelf decodeNextCustomVideoFrameForPath:resolvedPath outRgba:rgba outW:w outH:h] == YES;
                }
                if (!decoded && strongSelf->_inBackground.load(std::memory_order_acquire)) {
                    if (strongSelf->_vbgVideoReader) {
                        [strongSelf->_vbgVideoReader cancelReading];
                        strongSelf->_vbgVideoReader = nil;
                        strongSelf->_vbgVideoOutput = nil;
                    }
                }
            }
            {
                std::lock_guard<std::mutex> lock(strongSelf->_mutex);
                if (strongSelf->_vbgAnimGeneration == gen) {
                    if (decoded && w > 0 && h > 0) {
                        strongSelf->_vbgConsecutiveFailures = 0;
                        strongSelf->_stagedVbgRgba = std::move(rgba);
                        strongSelf->_stagedVbgW = w;
                        strongSelf->_stagedVbgH = h;
                        strongSelf->_stagedVbgDirty = true;
                    } else if (preset == "custom_video" && !strongSelf->_inBackground.load(std::memory_order_acquire)) {
                        // v3.10.1 (#53): Tolerate transient single-sample glitches; latch circuit breaker after 3 consecutive failures.
                        if (++strongSelf->_vbgConsecutiveFailures >= 3) {
                            strongSelf->_vbgFailedKey = vbgKey;
                        }
                    }
                }
            }
            strongSelf->_vbgTickInFlight.store(false, std::memory_order_relaxed);
        }
    });
}

- (void)flushStagedVbgLocked {
    if (!_stagedVbgDirty || !_device || !_engine || _stagedVbgW <= 0 || _stagedVbgH <= 0 ||
        _stagedVbgRgba.size() < static_cast<size_t>(_stagedVbgW * _stagedVbgH * 4)) {
        _stagedVbgDirty = false;
        return;
    }
    if (_assets.virtualBgTex == livebeauty::rhi::kInvalidTexture ||
        _vbgTexW != _stagedVbgW || _vbgTexH != _stagedVbgH) {
        if (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_assets.virtualBgTex);
        }
        _assets.virtualBgTex = _device->createTexture2D(
            _stagedVbgW, _stagedVbgH,
            livebeauty::rhi::TextureFormat::kRgba8, _stagedVbgRgba.data());
        _vbgTexW = _stagedVbgW;
        _vbgTexH = _stagedVbgH;
        _assets.virtualBgAspect = static_cast<float>(_stagedVbgW) / static_cast<float>(_stagedVbgH);
    } else {
        _device->updateTexture2D(
            _assets.virtualBgTex, _stagedVbgW, _stagedVbgH,
            livebeauty::rhi::TextureFormat::kRgba8, _stagedVbgRgba.data());
    }
    ++_assets.virtualBgGeneration;
    _engine->setAssets(_assets);
    if (_desiredVbgActive && _assets.virtualBgTex != livebeauty::rhi::kInvalidTexture) {
        auto cfg = _engine->config();
        const auto targetMode = _chromaKeyEnabled
            ? livebeauty::BackgroundMode::kChromaKey
            : ((cfg.backgroundBlur > 0.05f)
                ? livebeauty::BackgroundMode::kVirtualBlur
                : livebeauty::BackgroundMode::kVirtualImage);
        if (cfg.backgroundMode != targetMode || std::fabs(cfg.virtualBgStrength - _desiredVbgStrength) > 1e-4f) {
            cfg.backgroundMode = targetMode;
            cfg.virtualBgStrength = _desiredVbgStrength;
            _engine->setConfig(cfg);
        }
    }
    _stagedVbgDirty = false;
}

- (void)syncHostExtensionsForConfig:(NSDictionary<NSString*, id>*)config
                         parsedBase:(livebeauty::BeautyConfig*)ioParsed {
    if (!self.isReady || !ioParsed) return;
    const std::string vbgPreset = dictString(config, @"virtualBgPreset", "none");
    const std::string vbgPath = dictString(config, @"virtualBgImagePath", "");
    const std::string vbgVideoPath = dictString(config, @"virtualBgVideoPath", "");
    const float vbgStrength = livebeauty::detail::clampf(dictFloat(config, @"virtualBgStrength", 1.0f), 0.0f, 1.0f);
    const bool chromaKeyEnabled = dictBool(config, @"chromaKeyEnabled", false);
    const std::string activePath = (vbgPreset == "custom_video") ? vbgVideoPath : vbgPath;
    const bool vbgActive = ioParsed->enabled && !ioParsed->compareOriginal &&
                           !vbgPreset.empty() && vbgPreset != "none" &&
                           ((vbgPreset != "custom" && vbgPreset != "custom_video") || !activePath.empty());
    const std::string vbgKey = vbgActive ? (vbgPreset + ":" + activePath) : "none";

    bool needVbgReload = false;
    bool needAsyncVideoKick = false;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        _chromaKeyEnabled = chromaKeyEnabled;
        _desiredVbgActive = vbgActive;
        _desiredVbgStrength = vbgStrength;
        if (vbgActive) {
            _hasManualVbg = false;
            _manualVbgMode = livebeauty::BackgroundMode::kNone;
        }
        if (vbgKey != _loadedVbgKey) {
            _loadedVbgKey = vbgKey;
            _activeVbgPreset = vbgActive ? vbgPreset : "none";
            _activeVbgVideoPath = (vbgActive && vbgPreset == "custom_video") ? vbgVideoPath : "";
            _vbgFailedKey.clear();
            _vbgConsecutiveFailures = 0;
            ++_vbgAnimGeneration;
            _lastVbgTickMs = INT64_MIN;
            _stagedVbgDirty = false;
            needVbgReload = true;
        }
    }
    if (needVbgReload) {
        if (!vbgActive || vbgPreset != "custom_video") {
            // Release any active AVAssetReader strictly on serial _vbgQueue (zero cross-queue race or leak).
            FLTLiveBeautyMetalEngine* __weak weakSelf = self;
            dispatch_async(_vbgQueue, ^{
                FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
                if (!strongSelf) return;
                if (strongSelf->_vbgVideoReader) {
                    [strongSelf->_vbgVideoReader cancelReading];
                    strongSelf->_vbgVideoReader = nil;
                    strongSelf->_vbgVideoOutput = nil;
                    strongSelf->_vbgVideoLoadedPath = nil;
                }
            });
        }
        std::vector<uint8_t> rgba;
        size_t w = 0, h = 0;
        bool decoded = false;
        if (vbgActive && vbgPreset == "custom_video") {
            // Decode strictly asynchronously on serial _vbgQueue; flushStagedVbgLocked activates mode on first frame.
            needAsyncVideoKick = true;
        } else {
            CGImageRef vbgImg = nullptr;
            if (vbgActive) {
                if (vbgPreset == "custom") {
                    NSString* nsPath = [NSString stringWithUTF8String:vbgPath.c_str()];
                    NSString* resolvedPath = nil;
                    if (isAllowedSandboxImagePath(nsPath, &resolvedPath) &&
                        [[NSFileManager defaultManager] isReadableFileAtPath:resolvedPath]) {
                        NSURL* url = [NSURL fileURLWithPath:resolvedPath];
                        CGImageSourceRef src = CGImageSourceCreateWithURL((__bridge CFURLRef)url, nullptr);
                        if (src) {
                            NSDictionary* thumbOpts = @{
                                (NSString*)kCGImageSourceCreateThumbnailFromImageAlways : @YES,
                                (NSString*)kCGImageSourceCreateThumbnailWithTransform : @YES,
                                (NSString*)kCGImageSourceThumbnailMaxPixelSize : @1080,
                            };
                            vbgImg = CGImageSourceCreateThumbnailAtIndex(src, 0, (__bridge CFDictionaryRef)thumbOpts);
                            CFRelease(src);
                        }
                    }
                } else {
                    vbgImg = createProceduralVirtualBg(vbgPreset, 0.0f);
                }
            }
            decoded = vbgImg ? decodeStraightRgba(vbgImg, rgba, w, h) : false;
            if (vbgImg) CGImageRelease(vbgImg);
        }

        std::lock_guard<std::mutex> lock(_mutex);
        if (_loadedVbgKey == vbgKey) {
            if (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture) {
                _device->destroyTexture(_assets.virtualBgTex);
                _assets.virtualBgTex = livebeauty::rhi::kInvalidTexture;
                _assets.virtualBgAspect = 0.0f;
                _vbgTexW = 0;
                _vbgTexH = 0;
            }
            if (decoded && w > 0 && h > 0) {
                _assets.virtualBgTex = _device->createTexture2D(
                    static_cast<int>(w), static_cast<int>(h),
                    livebeauty::rhi::TextureFormat::kRgba8, rgba.data());
                _vbgTexW = static_cast<int>(w);
                _vbgTexH = static_cast<int>(h);
                _assets.virtualBgAspect = static_cast<float>(w) / static_cast<float>(h);
            }
            ++_assets.virtualBgGeneration;
            _engine->setAssets(_assets);
        }
    }
    if (needAsyncVideoKick) {
        const int64_t kickNowMs = static_cast<int64_t>(CACurrentMediaTime() * 1000.0);
        [self pumpDynamicVirtualBgAtMs:kickNowMs];
    }

    const std::string arId = dictString(config, @"arAccessory", "none");
    const bool arExpr = dictBool(config, @"arExpressionTrigger", true);
    const bool arActive = ioParsed->enabled && !ioParsed->compareOriginal &&
                          (arId == "sunglasses" || arId == "bunny_ears" || arId == "star_crown" || arId == "angel_halo");
    const std::string effAr = arActive ? arId : "none";

    std::lock_guard<std::mutex> lock(_mutex);
    bool hasVbgTex = (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture);
    if (!vbgActive && config[@"backgroundMode"] == nil && _hasManualVbg && hasVbgTex) {
        // v3.10.3 (#12): Preserve manual setVirtualBackgroundImage: mode/strength across unrelated setConfiguration: calls.
        ioParsed->backgroundMode = _manualVbgMode;
        ioParsed->virtualBgStrength = _manualVbgStrength;
    } else {
        if (!vbgActive && config[@"backgroundMode"] != nil) {
            const auto explicitMode = livebeauty::parseBackgroundMode(dictString(config, @"backgroundMode", "none"));
            if (explicitMode == livebeauty::BackgroundMode::kNone ||
                explicitMode == livebeauty::BackgroundMode::kBlur) {
                // v3.10.4 (#26) + v3.10.5 (#12): Destroy stale manual VBG texture so neutral bypass & GPU memory recover cleanly.
                _hasManualVbg = false;
                _manualVbgMode = livebeauty::BackgroundMode::kNone;
                if (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture) {
                    _device->destroyTexture(_assets.virtualBgTex);
                    _assets.virtualBgTex = livebeauty::rhi::kInvalidTexture;
                    _assets.virtualBgAspect = 0.0f;
                    _vbgTexW = 0;
                    _vbgTexH = 0;
                    ++_assets.virtualBgGeneration;
                    _engine->setAssets(_assets);
                    hasVbgTex = false;
                }
            } else if (_hasManualVbg && hasVbgTex) {
                _manualVbgMode = explicitMode;
                _manualVbgStrength = vbgStrength;
            }
        }
        ioParsed->backgroundMode = resolveBackgroundModeForConfig(config, *ioParsed, vbgActive, hasVbgTex);
        if (hasVbgTex) {
            ioParsed->virtualBgStrength = vbgStrength;
        }
    }

    _engine->setExpressionReactive(arExpr);
    if (effAr != _loadedArId) {
        _loadedArId = effAr;
        if (_ownedArTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_ownedArTex);
            _ownedArTex = livebeauty::rhi::kInvalidTexture;
        }
        // v3.10.3 (#12): Manage built-in arAccessory strictly in slot 0 via _autoAr3dOwned so host slots 1..3 are preserved.
        if (_autoAr3dOwned) {
            _engine->setAr3dAccessory(0, livebeauty::math::Ar3dAccessoryConfig{});
            _autoAr3dOwned = false;
        }
        if (arActive) {
            if (_ar3dWrappedTex[0] != livebeauty::rhi::kInvalidTexture) {
                _device->destroyTexture(_ar3dWrappedTex[0]);
                _ar3dWrappedTex[0] = livebeauty::rhi::kInvalidTexture;
            }
            float aspect = 1.0f;
            CGImageRef arImg = createProceduralArAccessory(effAr, &aspect);
            if (arImg) {
                std::vector<uint8_t> rgba;
                size_t w = 0, h = 0;
                if (decodeStraightRgba(arImg, rgba, w, h)) {
                    _ownedArTex = _device->createTexture2D(
                        static_cast<int>(w), static_cast<int>(h),
                        livebeauty::rhi::TextureFormat::kRgba8, rgba.data());
                }
                CGImageRelease(arImg);
            }
            if (_ownedArTex != livebeauty::rhi::kInvalidTexture) {
                livebeauty::math::Ar3dAccessoryConfig ac{};
                ac.enabled = true;
                ac.texture = _ownedArTex;
                ac.textureAspect = aspect;
                ac.headOcclusion = true;
                if (effAr == "sunglasses") {
                    ac.anchor = livebeauty::math::Ar3dAnchor::kGlassesBridge;
                    ac.meshPreset = livebeauty::math::Ar3dMeshPreset::kCurvedGlasses;
                    ac.scale = 1.08f; ac.offsetY = 0.02f; ac.offsetZ = 0.14f; ac.opacity = 0.96f;
                } else if (effAr == "bunny_ears") {
                    ac.anchor = livebeauty::math::Ar3dAnchor::kHeadCrown;
                    ac.scale = 1.28f; ac.offsetY = -0.34f; ac.offsetZ = 0.02f; ac.opacity = 0.98f;
                    ac.springStiffness = 22.0f; ac.springDamping = 4.6f;
                } else if (effAr == "star_crown") {
                    ac.anchor = livebeauty::math::Ar3dAnchor::kHeadCrown;
                    ac.meshPreset = livebeauty::math::Ar3dMeshPreset::kCurvedTiara;
                    ac.scale = 0.88f; ac.offsetY = -0.22f; ac.offsetZ = 0.06f; ac.opacity = 0.98f;
                    ac.springStiffness = 28.0f; ac.springDamping = 6.2f;
                } else {
                    ac.anchor = livebeauty::math::Ar3dAnchor::kHeadCrown;
                    ac.scale = 1.02f; ac.offsetY = -0.36f; ac.offsetZ = 0.0f; ac.opacity = 0.95f;
                    ac.springStiffness = 18.0f; ac.springDamping = 3.8f;
                }
                _engine->setAr3dAccessory(0, ac);
                _autoAr3dOwned = true;
                [self pruneUnusedBundleTexturesLocked];
            }
        }
    }
}

- (void)setConfiguration:(NSDictionary<NSString*, id>*)config {
    if (!config) return;
    [self loadBundledAssetsIfNeededForConfig:config];
    auto parsed = parseObjcConfig(config);
    [self syncHostExtensionsForConfig:config parsedBase:&parsed];
    bool clearDark = false;
    bool clearLegs = false;
    bool clearLoad = false;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (_engine) _engine->setConfig(parsed);
        const bool inactive = !parsed.enabled || parsed.compareOriginal;
        if (inactive) {
            if (_lowLightDark) { _lowLightDark = false; clearDark = true; }
            _lowLightStreak = 0;
            if (_legsHidden) { _legsHidden = false; clearLegs = true; }
            _legsHoldSinceMs = INT64_MIN;
            if (_reportedLoadLevel > 0) { _reportedLoadLevel = 0; clearLoad = true; }
        } else if (parsed.legLengthen <= 1e-4f) {
            _legsHoldSinceMs = INT64_MIN;
            if (_legsHidden) { _legsHidden = false; clearLegs = true; }
        }
    }
    if (!parsed.enabled && !parsed.compareOriginal) {
        // v3.9.14 (#22): Immediately release cached person segmentation mask when effects are disabled.
        [[self copyVisionTracker] reset];
    }
    if (clearDark && self.onLowLightChanged) self.onLowLightChanged(NO);
    if (clearLegs && self.onBodyLegsHiddenChanged) self.onBodyLegsHiddenChanged(NO);
    if (clearLoad && self.onEffectsReducedChanged) self.onEffectsReducedChanged(0);
}

- (BOOL)setAssetImage:(nullable CGImageRef)image forSlot:(NSString*)slot {
    if (!self.isReady || !slot) return NO;
    std::vector<uint8_t> rgba;
    size_t w = 0, h = 0;
    if (image != nullptr && !decodeStraightRgba(image, rgba, w, h)) return NO;

    std::lock_guard<std::mutex> lock(_mutex);
    livebeauty::rhi::TextureId* targetSlot = nullptr;
    if ([slot isEqualToString:@"lut"]) targetSlot = &_assets.lutTex;
    else if ([slot isEqualToString:@"blush"]) targetSlot = &_assets.blushAtlas;
    else if ([slot isEqualToString:@"eyebrow"]) targetSlot = &_assets.eyebrowAtlas;
    else if ([slot isEqualToString:@"eye_makeup"]) targetSlot = &_assets.eyeMakeupAtlas;
    else if ([slot isEqualToString:@"contour_highlight"]) targetSlot = &_assets.contourHighlightAtlas;
    else if ([slot isEqualToString:@"iris"]) targetSlot = &_assets.irisAtlas;
    if (!targetSlot) return NO;

    if (*targetSlot != livebeauty::rhi::kInvalidTexture) {
        _device->destroyTexture(*targetSlot);
        *targetSlot = livebeauty::rhi::kInvalidTexture;
    }
    if (image != nullptr) {
        *targetSlot = _device->createTexture2D(
            static_cast<int>(w), static_cast<int>(h),
            livebeauty::rhi::TextureFormat::kRgba8, rgba.data());
    }
    _engine->setAssets(_assets);
    return YES;
}

- (BOOL)submitFaceLandmarks:(const float*)mpXy
                 pointCount:(int)pointCount
                      width:(int)width
                     height:(int)height
                 sampleTsMs:(int64_t)sampleTsMs
                 receivedMs:(int64_t)receivedMs {
    if (!self.isReady || !mpXy) return NO;
    std::lock_guard<std::mutex> lock(_mutex);
    if (pointCount >= 468) {
        _latestLandmarks.assign(mpXy, mpXy + pointCount * 2);
        _latestLandmarkCount = pointCount;
    }
    const bool ok = _engine->submitFaceLandmarks(sampleTsMs, mpXy, pointCount, width, height, receivedMs);
    if (ok && !_explicitBlendshapes && pointCount >= 468) {
        _engine->submitFaceBlendshapes(distillBlendshapesFromLandmarks(mpXy, pointCount));
    }
    return ok ? YES : NO;
}

- (int)submitMultiFaceLandmarks:(const float*)face0
                    face0Points:(int)face0Points
                          face1:(nullable const float*)face1
                    face1Points:(int)face1Points
                          width:(int)width
                         height:(int)height
                     sampleTsMs:(int64_t)sampleTsMs
                     receivedMs:(int64_t)receivedMs {
    if (!self.isReady || !face0 || face0Points < 468) return 0;
    std::lock_guard<std::mutex> lock(_mutex);
    _latestLandmarks.assign(face0, face0 + face0Points * 2);
    _latestLandmarkCount = face0Points;
    livebeauty::math::MultiFaceTracker::RawFaceInput inputs[2];
    int count = 0;
    inputs[count++] = {face0, face0Points};
    if (face1 && face1Points >= 468) {
        inputs[count++] = {face1, face1Points};
    }
    const int accepted = _engine->submitMultiFaceLandmarks(sampleTsMs, inputs, count, width, height, receivedMs);
    if (accepted > 0 && !_explicitBlendshapes) {
        _engine->submitFaceBlendshapes(distillBlendshapesFromLandmarks(face0, face0Points));
    }
    return accepted;
}

- (BOOL)submitMulticlass6Planar:(const float * const _Nonnull * _Nonnull)planes
                          width:(int)width
                         height:(int)height
                     sampleTsMs:(int64_t)sampleTsMs {
    return [self submitMulticlass6Planar:planes
                                   width:width
                                  height:height
                                    padX:0
                                    padY:0
                                  validW:width
                                  validH:height
                              sampleTsMs:sampleTsMs];
}

- (BOOL)submitMulticlass6Planar:(const float * const _Nonnull * _Nonnull)planes
                          width:(int)width
                         height:(int)height
                           padX:(int)padX
                           padY:(int)padY
                         validW:(int)validW
                         validH:(int)validH
                     sampleTsMs:(int64_t)sampleTsMs {
    return [self submitMulticlass6Planar:planes
                                   width:width
                                  height:height
                                    padX:padX
                                    padY:padY
                                  validW:validW
                                  validH:validH
                              sampleTsMs:sampleTsMs
                           expectedEpoch:UINT64_MAX];
}

- (BOOL)submitMulticlass6Planar:(const float * const _Nonnull * _Nonnull)planes
                          width:(int)width
                         height:(int)height
                           padX:(int)padX
                           padY:(int)padY
                         validW:(int)validW
                         validH:(int)validH
                     sampleTsMs:(int64_t)sampleTsMs
                  expectedEpoch:(uint64_t)expectedEpoch {
    return [self submitMulticlass6Planar:planes
                                   width:width
                                  height:height
                                    padX:padX
                                    padY:padY
                                  validW:validW
                                  validH:validH
                              sampleTsMs:sampleTsMs
                           expectedEpoch:expectedEpoch
                        expectedAuxEpoch:UINT64_MAX];
}

- (BOOL)submitMulticlass6Planar:(const float * const _Nonnull * _Nonnull)planes
                          width:(int)width
                         height:(int)height
                           padX:(int)padX
                           padY:(int)padY
                         validW:(int)validW
                         validH:(int)validH
                     sampleTsMs:(int64_t)sampleTsMs
                  expectedEpoch:(uint64_t)expectedEpoch
               expectedAuxEpoch:(uint64_t)expectedAuxEpoch {
    if (!self.isReady || !planes || width <= 0 || height <= 0 || validW <= 0 || validH <= 0) return NO;
    // v3.10.1 (#27) + v3.10.2 (#33) + v3.10.3 (#7): Pre-check epoch under short _mutex lock and pass
    // expectedAuxEpoch into C++ LiveBeautyEngine so split-lock TOCTOU across resetTracking() cannot dirty masks.
    livebeauty::LiveBeautyEngine* eng = nullptr;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        eng = _engine.get();
        if (!eng) return NO;
        if (expectedEpoch != UINT64_MAX &&
            (_trackingEpoch != expectedEpoch || _inBackground.load(std::memory_order_acquire))) {
            return NO;
        }
    }
    const bool ok = eng->submitMulticlass6PlanarRegion(
        planes, width, height, padX, padY, validW, validH, sampleTsMs, expectedAuxEpoch);
    if (ok) {
        std::lock_guard<std::mutex> lock(_mutex);
        if (expectedEpoch != UINT64_MAX &&
            (_trackingEpoch != expectedEpoch || _inBackground.load(std::memory_order_acquire))) {
            return NO;
        }
        _hasSemanticMulticlass = true;
        _lastMulticlassSubmitMs = sampleTsMs;
    }
    return ok ? YES : NO;
}

- (void)submitFaceMissAtMs:(int64_t)sampleTsMs {
    std::lock_guard<std::mutex> lock(_mutex);
    _latestLandmarkCount = 0;
    if (_engine) _engine->submitFaceMiss(sampleTsMs);
}

- (BOOL)submitBodyPose:(const float*)poseXyv99
            pointCount:(int)pointCount
                 width:(int)width
                height:(int)height
            sampleTsMs:(int64_t)sampleTsMs {
    if (!self.isReady || !poseXyv99 || pointCount < 33) return NO;
    livebeauty::math::PoseLandmark landmarks[33];
    for (int i = 0; i < 33; ++i) {
        landmarks[i].x = poseXyv99[i * 3 + 0];
        landmarks[i].y = poseXyv99[i * 3 + 1];
        landmarks[i].visibility = poseXyv99[i * 3 + 2];
    }
    std::lock_guard<std::mutex> lock(_mutex);
    return _engine->submitBodyPose(sampleTsMs, landmarks, 33, width, height) ? YES : NO;
}

- (void)submitBodyMissAtMs:(int64_t)sampleTsMs {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_engine) _engine->submitBodyMiss(sampleTsMs);
}

- (void)submitFaceBlendshapesWithSmile:(float)smile
                               jawOpen:(float)jawOpen
                                browUp:(float)browUp
                                 blink:(float)blink
                             cheekPuff:(float)cheekPuff
                             tongueOut:(float)tongueOut {
    if (!self.isReady) return;
    std::lock_guard<std::mutex> lock(_mutex);
    _explicitBlendshapes = true;
    livebeauty::math::BlendshapeInput bs{smile, jawOpen, browUp, blink, cheekPuff, tongueOut};
    _engine->submitFaceBlendshapes(bs);
}

- (BOOL)submitAuxRgbaSample:(const uint8_t*)rgbaTopDown
                      width:(int)width
                     height:(int)height
            retouchStrength:(float)retouchStrength {
    return [self submitAuxRgbaSample:rgbaTopDown
                               width:width
                              height:height
                     retouchStrength:retouchStrength
                    expectedAuxEpoch:UINT64_MAX];
}

- (BOOL)submitAuxRgbaSample:(const uint8_t*)rgbaTopDown
                      width:(int)width
                     height:(int)height
            retouchStrength:(float)retouchStrength
           expectedAuxEpoch:(uint64_t)expectedAuxEpoch {
    if (!self.isReady || !rgbaTopDown || width <= 0 || height <= 0) return NO;
    // LiveBeautyEngine::submitAuxRgbaSample runs heavy NEON work under internal mapperMutex_/auxMutex_,
    // so never hold the main render _mutex here.
    return _engine->submitAuxRgbaSample(rgbaTopDown, width, height, retouchStrength, expectedAuxEpoch) ? YES : NO;
}

- (BOOL)setVirtualBackgroundImage:(nullable CGImageRef)image
                             mode:(NSString*)mode
                         strength:(float)strength {
    if (!self.isReady) return NO;
    std::vector<uint8_t> rgba;
    size_t w = 0, h = 0;
    if (image != nullptr && !decodeStraightRgba(image, rgba, w, h)) return NO;

    {
        std::lock_guard<std::mutex> lock(_mutex);
        // v3.10.3 (#12): Stop any prior dynamic/video VBG preset and persist manual VBG mode/strength.
        _loadedVbgKey = "none";
        _activeVbgPreset = "none";
        _activeVbgVideoPath.clear();
        _vbgFailedKey.clear();
        _vbgConsecutiveFailures = 0;
        ++_vbgAnimGeneration;
        _lastVbgTickMs = INT64_MIN;
        _stagedVbgDirty = false;

        if (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_assets.virtualBgTex);
            _assets.virtualBgTex = livebeauty::rhi::kInvalidTexture;
            _assets.virtualBgAspect = 0.0f;
            _vbgTexW = 0;
            _vbgTexH = 0;
        }
        if (image != nullptr) {
            _assets.virtualBgTex = _device->createTexture2D(
                static_cast<int>(w), static_cast<int>(h),
                livebeauty::rhi::TextureFormat::kRgba8, rgba.data());
            _assets.virtualBgAspect = static_cast<float>(w) / static_cast<float>(h);
            _vbgTexW = static_cast<int>(w);
            _vbgTexH = static_cast<int>(h);
        }
        ++_assets.virtualBgGeneration;
        _engine->setAssets(_assets);
        const auto parsedMode = livebeauty::parseBackgroundMode(mode ? std::string(mode.UTF8String) : std::string("none"));
        const float clampedStr = livebeauty::detail::clampf(strength, 0.0f, 1.0f);
        _hasManualVbg = (image != nullptr && parsedMode != livebeauty::BackgroundMode::kNone);
        _manualVbgMode = _hasManualVbg ? parsedMode : livebeauty::BackgroundMode::kNone;
        _manualVbgStrength = clampedStr;
        auto cfg = _engine->config();
        cfg.backgroundMode = parsedMode;
        cfg.virtualBgStrength = clampedStr;
        _engine->setConfig(cfg);
    }
    if (_vbgQueue) {
        FLTLiveBeautyMetalEngine* __weak weakSelf = self;
        dispatch_async(_vbgQueue, ^{
            FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
            if (!strongSelf) return;
            if (strongSelf->_vbgVideoReader) {
                [strongSelf->_vbgVideoReader cancelReading];
                strongSelf->_vbgVideoReader = nil;
                strongSelf->_vbgVideoOutput = nil;
                strongSelf->_vbgVideoLoadedPath = nil;
            }
        });
    }
    return YES;
}

// v3.9.11 (#18): Reject stale Vision person masks (>800ms) so turning off blur/VBG never
// leaves a frozen silhouette clipping body skin beauty or overriding fresh 6-class person masks.
- (nullable CVPixelBufferRef)copyFreshPersonMaskBufferAtMs:(int64_t)frameTsMs CF_RETURNS_RETAINED {
    int64_t maskTsMs = -1;
    CVPixelBufferRef maskPb = [[self copyVisionTracker] copyLatestPersonMaskBuffer:&maskTsMs];
    if (!maskPb) return nullptr;
    if (maskTsMs < 0 || std::llabs(frameTsMs - maskTsMs) > 800) {
        CFRelease(maskPb);
        return nullptr;
    }
    return maskPb;
}

- (void)updateAneGuidedHairMaskFromRgba:(const uint8_t*)rgba
                                  width:(int)w
                                 height:(int)h
                              frameTsMs:(int64_t)frameTsMs
                          expectedEpoch:(uint64_t)expectedEpoch {
    if (!rgba || w <= 0 || h <= 0) return;
    if (expectedEpoch != UINT64_MAX && _inBackground.load(std::memory_order_acquire)) return;
    CVPixelBufferRef maskPb = [self copyFreshPersonMaskBufferAtMs:frameTsMs];
    if (!maskPb) return;
    if (CVPixelBufferLockBaseAddress(maskPb, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) {
        CFRelease(maskPb);
        return;
    }
    const uint8_t* pBase = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(maskPb));
    const size_t pStride = CVPixelBufferGetBytesPerRow(maskPb);
    const int pw = static_cast<int>(CVPixelBufferGetWidth(maskPb));
    const int ph = static_cast<int>(CVPixelBufferGetHeight(maskPb));
    if (!pBase || pw <= 0 || ph <= 0 || pStride < static_cast<size_t>(pw)) {
        CVPixelBufferUnlockBaseAddress(maskPb, kCVPixelBufferLock_ReadOnly);
        CFRelease(maskPb);
        return;
    }

    float cx = 0.5f, topY = 0.22f, botY = 0.62f, rx = 0.20f;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (_latestLandmarkCount >= 468 && _latestLandmarks.size() >= 468 * 2) {
            const float x234 = _latestLandmarks[234 * 2], y234 = _latestLandmarks[234 * 2 + 1];
            const float x454 = _latestLandmarks[454 * 2], y454 = _latestLandmarks[454 * 2 + 1];
            const float y10  = _latestLandmarks[10 * 2 + 1];
            const float y152 = _latestLandmarks[152 * 2 + 1];
            cx = 0.5f * (x234 + x454);
            rx = std::max(0.08f, 0.5f * std::hypot(x454 - x234, y454 - y234));
            topY = y10;
            botY = y152;
        }
    }
    const float fh = std::max(0.10f, botY - topY);
    const float faceCy = topY + fh * 0.52f;
    const float faceRy = fh * 0.50f;
    std::vector<uint8_t> rawHairR8(static_cast<size_t>(w * h), 0);
    for (int y = 0; y < h; ++y) {
        const float v = (static_cast<float>(y) + 0.5f) / static_cast<float>(h);
        const int py = std::clamp(static_cast<int>(v * ph), 0, std::max(0, ph - 1));
        const uint8_t* pRow = pBase + static_cast<size_t>(py) * pStride;
        for (int x = 0; x < w; ++x) {
            const float u = (static_cast<float>(x) + 0.5f) / static_cast<float>(w);
            const int px = std::clamp(static_cast<int>(u * pw), 0, std::max(0, pw - 1));
            const float person = pRow[px] / 255.0f;
            if (person < 0.15f) continue;

            const float dx = std::abs(u - cx) / (rx * 1.95f);
            const float crownTop = topY - fh * 0.95f;
            const float locksBot = botY + fh * 0.65f;
            if (dx > 1.25f || v < crownTop || v > locksBot) continue;
            const float horizGate = 1.0f - livebeauty::detail::clampf((dx - 0.88f) / 0.37f, 0.0f, 1.0f);
            const float botGate = 1.0f - livebeauty::detail::clampf((v - (botY + fh * 0.15f)) / (fh * 0.50f), 0.0f, 1.0f);

            const uint8_t* c = rgba + (y * w + x) * 4;
            const float rf = c[0] / 255.0f, gf = c[1] / 255.0f, bf = c[2] / 255.0f;
            const float luma = 0.299f * rf + 0.587f * gf + 0.114f * bf;
            const float cb = -0.1687f * rf - 0.3313f * gf + 0.5f * bf;
            const float cr =  0.5f * rf - 0.4187f * gf - 0.0813f * bf;
            const float skinDist = std::hypot((cb + 0.06f) / 0.08f, (cr - 0.10f) / 0.09f);
            const float colorNonSkin = (luma < 0.24f)
                ? 1.0f
                : livebeauty::detail::clampf((skinDist - 0.68f) / 0.60f, 0.0f, 1.0f);

            // Geometry-aware hair keep: above forehead crown and outer hair halo keep ALL hair shades
            // (including warm brown/chestnut/blonde that overlap YCbCr skin chroma), while inside the
            // face oval only dark bangs pass and center neck/collar below chin is shielded against shirt bleed.
            const float ex = (u - cx) / std::max(rx * 1.02f, 0.04f);
            const float ey = (v - faceCy) / std::max(faceRy, 0.04f);
            const float faceOvalDist = std::hypot(ex, ey);
            const float aboveCrown = livebeauty::detail::clampf(((topY - fh * 0.02f) - v) / (fh * 0.12f), 0.0f, 1.0f);
            const float sideHalo = livebeauty::detail::clampf((std::abs(u - cx) - rx * 1.05f) / (rx * 0.22f), 0.0f, 1.0f) *
                (1.0f - livebeauty::detail::clampf((v - (botY + fh * 0.10f)) / (fh * 0.25f), 0.0f, 1.0f));
            const float pureHairZone = std::max(aboveCrown, sideHalo);
            const float collarShield =
                livebeauty::detail::clampf((v - (botY + fh * 0.04f)) / (fh * 0.14f), 0.0f, 1.0f) *
                (1.0f - livebeauty::detail::clampf((std::abs(u - cx) - rx * 0.72f) / (rx * 0.32f), 0.0f, 1.0f));
            const float insideFaceKeep = (faceOvalDist < 0.96f)
                ? ((v < topY + fh * 0.28f && luma < 0.26f) ? 1.0f : 0.0f)
                : std::max(colorNonSkin, pureHairZone);

            const float wgt = livebeauty::detail::clampf(
                person * horizGate * botGate * insideFaceKeep * (1.0f - collarShield), 0.0f, 1.0f);
            rawHairR8[static_cast<size_t>(y * w + x)] = static_cast<uint8_t>(std::lround(wgt * 255.0f));
        }
    }
    CVPixelBufferUnlockBaseAddress(maskPb, kCVPixelBufferLock_ReadOnly);
    CFRelease(maskPb);

    // Center-weighted 3x3 Gaussian smoothing removes single-pixel skin/hair speckle before Metal RGB boundary matting.
    std::vector<uint8_t> hairR8(static_cast<size_t>(w * h), 0);
    for (int y = 0; y < h; ++y) {
        const int ym = std::max(0, y - 1);
        const int yp = std::min(h - 1, y + 1);
        for (int x = 0; x < w; ++x) {
            const int xm = std::max(0, x - 1);
            const int xp = std::min(w - 1, x + 1);
            const int sum =
                rawHairR8[static_cast<size_t>(ym * w + xm)] + 2 * rawHairR8[static_cast<size_t>(ym * w + x)] + rawHairR8[static_cast<size_t>(ym * w + xp)] +
                2 * rawHairR8[static_cast<size_t>(y * w + xm)] + 4 * rawHairR8[static_cast<size_t>(y * w + x)] + 2 * rawHairR8[static_cast<size_t>(y * w + xp)] +
                rawHairR8[static_cast<size_t>(yp * w + xm)] + 2 * rawHairR8[static_cast<size_t>(yp * w + x)] + rawHairR8[static_cast<size_t>(yp * w + xp)];
            hairR8[static_cast<size_t>(y * w + x)] = static_cast<uint8_t>((sum + 8) >> 4);
        }
    }

    // Stage CPU R8 bytes under mutex; discard if tracking epoch changed or app backgrounded (#27).
    std::lock_guard<std::mutex> lock(_mutex);
    if (expectedEpoch != UINT64_MAX &&
        (_trackingEpoch != expectedEpoch || _inBackground.load(std::memory_order_acquire))) {
        return;
    }
    _stagedSynthHairR8 = std::move(hairR8);
    _stagedSynthHairW = w;
    _stagedSynthHairH = h;
    _stagedSynthHairTs = frameTsMs;
    _stagedSynthHairDirty = true;
}

- (void)flushStagedSynthHairLocked {
    if (!_stagedSynthHairDirty || !_device || _stagedSynthHairW <= 0 || _stagedSynthHairH <= 0 ||
        _stagedSynthHairR8.size() < static_cast<size_t>(_stagedSynthHairW * _stagedSynthHairH)) {
        _stagedSynthHairDirty = false;
        return;
    }
    if (_synthHairTex == livebeauty::rhi::kInvalidTexture ||
        _synthHairTexW != _stagedSynthHairW || _synthHairTexH != _stagedSynthHairH) {
        if (_synthHairTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_synthHairTex);
        }
        _synthHairTex = _device->createTexture2D(
            _stagedSynthHairW, _stagedSynthHairH,
            livebeauty::rhi::TextureFormat::kR8, _stagedSynthHairR8.data());
        _synthHairTexW = _stagedSynthHairW;
        _synthHairTexH = _stagedSynthHairH;
    } else {
        _device->updateTexture2D(
            _synthHairTex, _stagedSynthHairW, _stagedSynthHairH,
            livebeauty::rhi::TextureFormat::kR8, _stagedSynthHairR8.data());
    }
    _synthHairStampMs = _stagedSynthHairTs;
    _stagedSynthHairDirty = false;
}

- (void)submitVisionPixelBuffer:(CVPixelBufferRef)pixelBuffer
               frameTimestampMs:(int64_t)frameTsMs {
    FLTVisionTracker* vt = [self copyVisionTracker];
    if (!self.isReady || !pixelBuffer || !vt) return;
    BOOL wantSeg = NO;
    BOOL wantPose = NO;
    BOOL wantAux = NO;
    BOOL needAuxCore = NO;
    BOOL wantHair = NO;
    BOOL wantMulticlass = NO;
    float retouchStr = 0.0f;
    int quality = 1;
    int curLoad = 0;
    uint64_t submitEpoch = 0;
    uint64_t submitAuxEpoch = UINT64_MAX;
    const int pbW = static_cast<int>(CVPixelBufferGetWidth(pixelBuffer));
    const int pbH = static_cast<int>(CVPixelBufferGetHeight(pixelBuffer));
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (!_engine) return;
        const auto& cfg = _engine->config();
        if (!cfg.enabled || cfg.compareOriginal) return;
        submitEpoch = _trackingEpoch;
        submitAuxEpoch = _engine->auxEpoch();
        curLoad = _engine->loadLevel();
        const bool wantVbg = (_assets.virtualBgTex != livebeauty::rhi::kInvalidTexture &&
                              (cfg.backgroundMode == livebeauty::BackgroundMode::kVirtualImage ||
                               cfg.backgroundMode == livebeauty::BackgroundMode::kVirtualBlur) &&
                              cfg.virtualBgStrength > 1e-4f);
        wantHair = (cfg.hairDye > 1e-4f || cfg.hairShine > 1e-4f) ? YES : NO;
        wantPose = (cfg.hasBodyReshape() && curLoad < 1) ? YES : NO;
        const BOOL mcFresh = _hasSemanticMulticlass &&
            [FLTLiveBeautyMetalEngine isSemanticMulticlassFreshAtMs:frameTsMs
                                                       lastSubmitMs:_lastMulticlassSubmitMs
                                                          loadLevel:curLoad];
        if (!mcFresh && frameTsMs >= _lastMulticlassSubmitMs) _hasSemanticMulticlass = false;
        const bool faceVisible = _engine->facePresence() > 0.05f;
        [FLTLiveBeautyMetalEngine resolveVisionTaskFlagsWithBgMode:static_cast<int>(cfg.backgroundMode)
                                                            bgBlur:cfg.backgroundBlur
                                                           wantVbg:wantVbg ? YES : NO
                                                          wantHair:wantHair
                                                         hasMakeup:cfg.hasMakeup() ? YES : NO
                                                     blemishRemove:cfg.blemishRemove
                                                       faceVisible:faceVisible ? YES : NO
                                                           mcFresh:mcFresh
                                                         loadLevel:curLoad
                                                        outWantSeg:&wantSeg
                                                 outWantMulticlass:&wantMulticlass
                                                    outNeedAuxCore:&needAuxCore
                                                        outWantAux:&wantAux];
        const bool wantAutoResidual = (cfg.blemishRemove > 0.05f);
        retouchStr = wantAutoResidual
            ? livebeauty::detail::clampf(cfg.blemishRemove * 0.52f + cfg.smoothing * 0.25f, 0.0f, 0.72f)
            : 0.0f;
        quality = [FLTLiveBeautyMetalEngine resolveVisionQualityForTier:_engine->stats().resolvedTier
                                                              loadLevel:curLoad];
    }
    vt.qualityLevel = quality;
    vt.loadLevel = curLoad;

    FLTLiveBeautyMetalEngine* __weak weakSelf = self;
    [vt submitPixelBuffer:pixelBuffer
                       sampleTimestamp:frameTsMs
                      wantSegmentation:wantSeg
                          wantBodyPose:wantPose
                           wantFaceAux:wantAux
                        wantMulticlass:wantMulticlass
                       onAuxRgbaSample:^(const uint8_t* rgba, int w, int h) {
        FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
        if (!strongSelf || strongSelf->_inBackground.load(std::memory_order_acquire)) return;
        if (needAuxCore) {
            [strongSelf submitAuxRgbaSample:rgba width:w height:h retouchStrength:retouchStr expectedAuxEpoch:submitAuxEpoch];
        }
        if (wantHair) {
            bool staleOrMcFresh = false;
            {
                std::lock_guard<std::mutex> lock(strongSelf->_mutex);
                if (strongSelf->_trackingEpoch != submitEpoch) {
                    staleOrMcFresh = true;
                } else {
                    staleOrMcFresh = strongSelf->_hasSemanticMulticlass &&
                        [FLTLiveBeautyMetalEngine isSemanticMulticlassFreshAtMs:frameTsMs
                                                                   lastSubmitMs:strongSelf->_lastMulticlassSubmitMs
                                                                      loadLevel:strongSelf->_engine ? strongSelf->_engine->loadLevel() : 0];
                    if (!staleOrMcFresh && frameTsMs >= strongSelf->_lastMulticlassSubmitMs) {
                        strongSelf->_hasSemanticMulticlass = false;
                    }
                }
            }
            if (!staleOrMcFresh) {
                [strongSelf updateAneGuidedHairMaskFromRgba:rgba width:w height:h frameTsMs:frameTsMs expectedEpoch:submitEpoch];
            }
        }
    }
                   onMulticlassPlanes:^(const float * const *planes, int w, int h, int padX, int padY, int validW, int validH, int64_t tsMs) {
        FLTLiveBeautyMetalEngine* strongSelf = weakSelf;
        if (!strongSelf) return;
        [strongSelf submitMulticlass6Planar:planes
                                      width:w
                                     height:h
                                       padX:padX
                                       padY:padY
                                     validW:validW
                                     validH:validH
                                 sampleTsMs:tsMs
                              expectedEpoch:submitEpoch
                           expectedAuxEpoch:submitAuxEpoch];
    }];

    float poseXyv[33 * 3];
    int64_t poseTs = -1;
    const int poseRes = [vt pollBodyPoseResult:poseXyv sampleTimestamp:&poseTs];
    if (!wantPose) {
        // v3.9.13 (#60): Clear stale handShieldCoords when body tracking is disabled/throttled
        // and discard any late in-flight pose result.
        std::lock_guard<std::mutex> lock(_mutex);
        if (_engine) _engine->setHandShieldCoords(-10.0f, -10.0f, -10.0f, -10.0f);
    } else if (poseRes == 1) {
        [self submitBodyPose:poseXyv pointCount:33 width:pbW height:pbH sampleTsMs:poseTs];
        float h0x = -10.0f, h0y = -10.0f, h1x = -10.0f, h1y = -10.0f;
        [FLTLiveBeautyMetalEngine deriveHandShieldFromPose33:poseXyv
                                                  outHand0X:&h0x
                                                  outHand0Y:&h0y
                                                  outHand1X:&h1x
                                                  outHand1Y:&h1y];
        std::lock_guard<std::mutex> lock(_mutex);
        if (_engine) _engine->setHandShieldCoords(h0x, h0y, h1x, h1y);
        _lastBodyPoseMs = poseTs;
        _lastBodyKneesVisible = (poseXyv[25 * 3 + 2] > 0.5f && poseXyv[26 * 3 + 2] > 0.5f);
    } else if (poseRes == -1) {
        [self submitBodyMissAtMs:poseTs];
        std::lock_guard<std::mutex> lock(_mutex);
        if (_engine) _engine->setHandShieldCoords(-10.0f, -10.0f, -10.0f, -10.0f);
    }
}

- (BOOL)applyEffectBundleJson:(NSString*)manifestJson {
    if (!self.isReady || !manifestJson) return NO;
    const char* utf8 = [manifestJson UTF8String];
    if (!utf8) return NO;
    NSBundle* bundle = [self resourceBundle];
    std::lock_guard<std::mutex> lock(_mutex);
    if (!_engine || !_device) return NO;
    std::vector<livebeauty::rhi::TextureId> newTextures;
    livebeauty::bundle::BundleTextureResolver resolver = [&](const std::string& assetPath) -> livebeauty::rhi::TextureId {
        if (assetPath.empty()) return livebeauty::rhi::kInvalidTexture;
        NSString* nsPath = [NSString stringWithUTF8String:assetPath.c_str()];
        if (!nsPath || nsPath.length == 0) return livebeauty::rhi::kInvalidTexture;
        CGImageRef img = nullptr;
        if (bundle && [nsPath rangeOfString:@"/"].location == NSNotFound &&
            [nsPath rangeOfString:@".."].location == NSNotFound) {
            img = [self createPngImageNamed:nsPath inBundle:bundle];
        }
        if (!img) return livebeauty::rhi::kInvalidTexture;
        std::vector<uint8_t> rgba;
        size_t w = 0, h = 0;
        const bool decoded = decodeStraightRgba(img, rgba, w, h);
        CGImageRelease(img);
        if (!decoded || w == 0 || h == 0) return livebeauty::rhi::kInvalidTexture;
        const auto texId = _device->createTexture2D(
            static_cast<int>(w), static_cast<int>(h),
            livebeauty::rhi::TextureFormat::kRgba8, rgba.data());
        if (texId != livebeauty::rhi::kInvalidTexture) {
            newTextures.push_back(texId);
        }
        return texId;
    };
    const bool ok = _engine->applyEffectBundleJson(std::string(utf8), resolver, nullptr);
    if (ok) {
        // v3.10.3 (#12): applyEffectBundleJson replaces stickers & AR3D; destroy prior owned/wrapped handles & reset _loadedArId.
        if (_ownedArTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_ownedArTex);
            _ownedArTex = livebeauty::rhi::kInvalidTexture;
        }
        _loadedArId = "none";
        _autoAr3dOwned = false;
        for (auto& t : _ar3dWrappedTex) {
            if (t != livebeauty::rhi::kInvalidTexture) {
                _device->destroyTexture(t);
                t = livebeauty::rhi::kInvalidTexture;
            }
        }
        for (auto& t : _stickerWrappedTex) {
            if (t != livebeauty::rhi::kInvalidTexture) {
                _device->destroyTexture(t);
                t = livebeauty::rhi::kInvalidTexture;
            }
        }
        for (auto oldTex : _ownedBundleTextures) {
            if (oldTex != livebeauty::rhi::kInvalidTexture) _device->destroyTexture(oldTex);
        }
        _ownedBundleTextures = std::move(newTextures);
        // v3.10.5 (#13): Immediately prune bundle textures that were overridden by duplicate slots or skipped on validation.
        [self pruneUnusedBundleTexturesLocked];
    } else {
        for (auto tex : newTextures) {
            if (tex != livebeauty::rhi::kInvalidTexture) _device->destroyTexture(tex);
        }
    }
    return ok ? YES : NO;
}

- (void)resetTracking {
    bool clearLegs = false;
    bool clearLoad = false;
    FLTVisionTracker* vt = nil;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        ++_trackingEpoch;
        vt = _visionTracker;
        _latestLandmarkCount = 0;
        _explicitBlendshapes = false;
        _synthHairStampMs = livebeauty::kTimeInvalid;
        _stagedSynthHairDirty = false;
        _hasSemanticMulticlass = false;
        _lastMulticlassSubmitMs = INT64_MIN;
        _lastBodyPoseMs = INT64_MIN;
        _legsHoldSinceMs = INT64_MIN;
        if (_legsHidden) { _legsHidden = false; clearLegs = true; }
        if (_reportedLoadLevel > 0) { _reportedLoadLevel = 0; clearLoad = true; }
        if (_engine) _engine->resetTracking();
        if (_textureCache) CVMetalTextureCacheFlush(_textureCache, 0);
    }
    [vt reset];
    if (clearLegs && self.onBodyLegsHiddenChanged) self.onBodyLegsHiddenChanged(NO);
    if (clearLoad && self.onEffectsReducedChanged) self.onEffectsReducedChanged(0);
}

- (void)setAmbientR:(float)r g:(float)g b:(float)b {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_engine) _engine->setAmbientRgb(r, g, b);
}

- (void)setOcclusionMaskTexture:(nullable id<MTLTexture>)occlusionMask {
    if (!self.isReady) return;
    std::lock_guard<std::mutex> lock(_mutex);
    if (_occWrappedTex != livebeauty::rhi::kInvalidTexture) {
        _device->destroyTexture(_occWrappedTex);
        _occWrappedTex = livebeauty::rhi::kInvalidTexture;
    }
    _occWrappedTex = occlusionMask ? _device->wrapMetalTexture(occlusionMask) : livebeauty::rhi::kInvalidTexture;
    _engine->setOcclusionMask(_occWrappedTex);
}

- (void)setAiResidualTexture:(nullable id<MTLTexture>)residualTex
                     roiLeft:(float)roiLeft
                      roiTop:(float)roiTop
                    roiWidth:(float)roiWidth
                   roiHeight:(float)roiHeight
                    strength:(float)strength {
    if (!self.isReady) return;
    std::lock_guard<std::mutex> lock(_mutex);
    if (_aiResidualWrappedTex != livebeauty::rhi::kInvalidTexture) {
        _device->destroyTexture(_aiResidualWrappedTex);
        _aiResidualWrappedTex = livebeauty::rhi::kInvalidTexture;
    }
    _aiResidualWrappedTex = residualTex ? _device->wrapMetalTexture(residualTex) : livebeauty::rhi::kInvalidTexture;
    _engine->setAiResidual(_aiResidualWrappedTex, {roiLeft, roiTop, roiWidth, roiHeight}, strength);
}

- (void)pruneUnusedBundleTexturesLocked {
    if (_ownedBundleTextures.empty() || !_device || !_engine) return;
    std::vector<livebeauty::rhi::TextureId> stillUsed;
    stillUsed.reserve(_ownedBundleTextures.size());
    for (auto t : _ownedBundleTextures) {
        if (t == livebeauty::rhi::kInvalidTexture) continue;
        bool referenced = false;
        for (int i = 0; i < livebeauty::math::kMaxStickerLayers; ++i) {
            if (_engine->stickerTextureAt(i) == t) { referenced = true; break; }
        }
        if (!referenced) {
            for (int i = 0; i < livebeauty::math::kMaxAr3dLayers; ++i) {
                if (_engine->ar3dTextureAt(i) == t) { referenced = true; break; }
            }
        }
        if (referenced) {
            stillUsed.push_back(t);
        } else {
            _device->destroyTexture(t);
        }
    }
    _ownedBundleTextures = std::move(stillUsed);
}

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
                 headOcclusion:(BOOL)headOcclusion {
    [self setAr3dAccessoryAtSlot:slot
                         enabled:enabled
                          anchor:anchor
                         texture:texture
                           scale:scale
                         offsetX:offsetX
                         offsetY:offsetY
                         offsetZ:offsetZ
                          yawRad:yawRad
                        pitchRad:pitchRad
                         rollRad:rollRad
                         opacity:opacity
                   textureAspect:textureAspect
                 springStiffness:springStiffness
                   springDamping:springDamping
                   headOcclusion:headOcclusion
                      meshPreset:0
                     triggerRule:0];
}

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
                   triggerRule:(int)triggerRule {
    if (!self.isReady || slot < 0 || slot >= livebeauty::math::kMaxAr3dLayers) return;
    std::lock_guard<std::mutex> lock(_mutex);
    if (slot == 0 && _autoAr3dOwned) {
        if (_ownedArTex != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(_ownedArTex);
            _ownedArTex = livebeauty::rhi::kInvalidTexture;
        }
        _autoAr3dOwned = false;
        _loadedArId = "none";
    }
    if (_ar3dWrappedTex[static_cast<size_t>(slot)] != livebeauty::rhi::kInvalidTexture) {
        _device->destroyTexture(_ar3dWrappedTex[static_cast<size_t>(slot)]);
        _ar3dWrappedTex[static_cast<size_t>(slot)] = livebeauty::rhi::kInvalidTexture;
    }
    livebeauty::math::Ar3dAccessoryConfig cfg{};
    cfg.enabled = (enabled == YES);
    cfg.anchor = static_cast<livebeauty::math::Ar3dAnchor>(std::clamp(anchor, 0, 5));
    cfg.meshPreset = static_cast<livebeauty::math::Ar3dMeshPreset>(std::clamp(meshPreset, 0, 2));
    // v3.10.5 (#13): Disabled AR3D/sticker slots must not wrap textures or keep neutral bypass blocked.
    if (enabled && texture) {
        _ar3dWrappedTex[static_cast<size_t>(slot)] = _device->wrapMetalTexture(texture);
        cfg.texture = _ar3dWrappedTex[static_cast<size_t>(slot)];
    }
    cfg.scale = scale;
    cfg.offsetX = offsetX;
    cfg.offsetY = offsetY;
    cfg.offsetZ = offsetZ;
    cfg.yawOffsetRad = yawRad;
    cfg.pitchOffsetRad = pitchRad;
    cfg.rollOffsetRad = rollRad;
    cfg.opacity = opacity;
    cfg.textureAspect = textureAspect;
    cfg.springStiffness = springStiffness;
    cfg.springDamping = springDamping;
    cfg.headOcclusion = (headOcclusion == YES);
    const auto trig = static_cast<livebeauty::bundle::BundleTriggerRule>(std::clamp(triggerRule, 0, 10));
    _engine->setAr3dAccessory(slot, cfg, trig);
    [self pruneUnusedBundleTexturesLocked];
}

- (void)clearAr3dAccessories {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_engine) _engine->clearAr3dAccessories();
    _loadedArId = "none";
    _autoAr3dOwned = false;
    if (_ownedArTex != livebeauty::rhi::kInvalidTexture) {
        _device->destroyTexture(_ownedArTex);
        _ownedArTex = livebeauty::rhi::kInvalidTexture;
    }
    for (auto& t : _ar3dWrappedTex) {
        if (t != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(t);
            t = livebeauty::rhi::kInvalidTexture;
        }
    }
    [self pruneUnusedBundleTexturesLocked];
}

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
             triggerRule:(int)triggerRule {
    if (!self.isReady || slot < 0 || slot >= livebeauty::math::kMaxStickerLayers) return;
    std::lock_guard<std::mutex> lock(_mutex);
    if (_stickerWrappedTex[static_cast<size_t>(slot)] != livebeauty::rhi::kInvalidTexture) {
        _device->destroyTexture(_stickerWrappedTex[static_cast<size_t>(slot)]);
        _stickerWrappedTex[static_cast<size_t>(slot)] = livebeauty::rhi::kInvalidTexture;
    }
    livebeauty::math::StickerLayerConfig cfg{};
    cfg.enabled = (enabled == YES);
    cfg.anchor = static_cast<livebeauty::math::StickerAnchor>(std::clamp(anchor, 0, 4));
    if (enabled && texture) {
        _stickerWrappedTex[static_cast<size_t>(slot)] = _device->wrapMetalTexture(texture);
        cfg.texture = _stickerWrappedTex[static_cast<size_t>(slot)];
    }
    cfg.scale = scale;
    cfg.offsetX = offsetX;
    cfg.offsetY = offsetY;
    cfg.rotationRad = rotationRad;
    cfg.opacity = opacity;
    cfg.textureAspect = textureAspect;
    const auto trig = static_cast<livebeauty::bundle::BundleTriggerRule>(std::clamp(triggerRule, 0, 10));
    _engine->setSticker(slot, cfg, trig);
    [self pruneUnusedBundleTexturesLocked];
}

- (void)clearStickers {
    std::lock_guard<std::mutex> lock(_mutex);
    if (_engine) _engine->clearStickers();
    for (auto& t : _stickerWrappedTex) {
        if (t != livebeauty::rhi::kInvalidTexture) {
            _device->destroyTexture(t);
            t = livebeauty::rhi::kInvalidTexture;
        }
    }
    [self pruneUnusedBundleTexturesLocked];
}

- (NSDictionary<NSString*, NSNumber*>*)statsDictionary {
    std::lock_guard<std::mutex> lock(_mutex);
    if (!_engine) return @{};
    const auto& st = _engine->stats();
    return @{
        @"lastFrameMs": @(st.lastFrameMs),
        @"emaFrameMs": @(st.emaFrameMs),
        @"fps": @(st.fps),
        @"loadLevel": @(st.loadLevel),
        @"resolvedTier": @(st.resolvedTier),
        @"facePresence": @(st.facePresence),
        @"hairShown": @(st.hairShown),
        @"activePassesMask": @(st.activePassesMask),
        @"frameCount": @(st.frameCount),
        @"activeFaces": @(st.activeFaces),
    };
}

- (nullable id<MTLTexture>)processTexture:(id<MTLTexture>)inputTexture
                         frameTimestampMs:(int64_t)frameTsMs
                                    nowMs:(int64_t)nowMs {
    if (!self.isReady || !inputTexture || _inBackground.load(std::memory_order_acquire)) return inputTexture;
    CVPixelBufferRef maskPb = [self copyFreshPersonMaskBufferAtMs:frameTsMs];
    CVMetalTextureRef maskCvTex = nullptr;
    id<MTLTexture> autoMaskTex = nil;
    id<MTLTexture> synthHairMtl = nil;
    int64_t synthHairTs = livebeauty::kTimeInvalid;
    float luma = 0.30f;
    const float brRatio = _bitrateRatio.load(std::memory_order_relaxed);
    [self pumpDynamicVirtualBgAtMs:nowMs];
    {
        std::lock_guard<std::mutex> lock(_mutex);
        // v3.10.5 (#31): Recheck _inBackground after locking _mutex to skip stale uploads during background transitions.
        if (_inBackground.load(std::memory_order_acquire) || !_device || !_engine) {
            if (maskPb) CFRelease(maskPb);
            return inputTexture;
        }
        if (maskPb && _textureCache) {
            const size_t mw = CVPixelBufferGetWidth(maskPb);
            const size_t mh = CVPixelBufferGetHeight(maskPb);
            if (CVMetalTextureCacheCreateTextureFromImage(
                    kCFAllocatorDefault, _textureCache, maskPb, nullptr,
                    MTLPixelFormatR8Unorm, mw, mh, 0, &maskCvTex) == kCVReturnSuccess && maskCvTex) {
                autoMaskTex = CVMetalTextureGetTexture(maskCvTex);
            }
        }
        [self flushStagedVbgLocked];
        [self flushStagedSynthHairLocked];
        const int curLoad = _engine ? _engine->loadLevel() : 0;
        const bool mcFresh = _hasSemanticMulticlass &&
            [FLTLiveBeautyMetalEngine isSemanticMulticlassFreshAtMs:frameTsMs
                                                       lastSubmitMs:_lastMulticlassSubmitMs
                                                          loadLevel:curLoad];
        if (!mcFresh) _hasSemanticMulticlass = false;
        const auto& cfg = _engine->config();
        const BOOL wantHair = (cfg.hairDye > 1e-4f || cfg.hairShine > 1e-4f) ? YES : NO;
        const bool allowAneHair = !mcFresh && _synthHairTex != livebeauty::rhi::kInvalidTexture &&
            _synthHairStampMs != livebeauty::kTimeInvalid &&
            (curLoad < 3 || [FLTLiveBeautyMetalEngine shouldHoldAneHairMaskAtMs:frameTsMs
                                                                    lastValidMs:_synthHairStampMs
                                                                      loadLevel:curLoad
                                                                       wantHair:wantHair]);
        if (allowAneHair) {
            synthHairMtl = _device->unwrapMetalTexture(_synthHairTex);
            synthHairTs = (curLoad >= 3) ? frameTsMs : _synthHairStampMs;
        }
        luma = _lightLuma;
    }
    id<MTLTexture> out = [self processTexture:inputTexture
                             frameTimestampMs:frameTsMs
                                        nowMs:nowMs
                                   personMask:autoMaskTex
                                     hairMask:synthHairMtl
                              hairMaskStampMs:synthHairTs
                                    lightLuma:luma
                                 bitrateRatio:brRatio];
    if (maskCvTex) CFRelease(maskCvTex);
    if (maskPb) CFRelease(maskPb);
    return out;
}

- (nullable id<MTLTexture>)processTexture:(id<MTLTexture>)inputTexture
                         frameTimestampMs:(int64_t)frameTsMs
                                    nowMs:(int64_t)nowMs
                               personMask:(nullable id<MTLTexture>)personMask
                                 hairMask:(nullable id<MTLTexture>)hairMask
                          hairMaskStampMs:(int64_t)hairMaskStampMs
                                lightLuma:(float)lightLuma
                             bitrateRatio:(float)bitrateRatio {
    if (!self.isReady || !inputTexture || _inBackground.load(std::memory_order_acquire)) return inputTexture;
    std::lock_guard<std::mutex> lock(_mutex);
    if (_inBackground.load(std::memory_order_acquire)) return inputTexture;
    const auto inId = _device->wrapTransientMetalTexture(inputTexture);
    const auto maskId = personMask ? _device->wrapTransientMetalTexture(personMask) : livebeauty::rhi::kInvalidTexture;
    const auto hairId = hairMask ? _device->wrapTransientMetalTexture(hairMask) : livebeauty::rhi::kInvalidTexture;
    const auto outId = _engine->processFrame(
        inId,
        static_cast<int>(inputTexture.width),
        static_cast<int>(inputTexture.height),
        frameTsMs, nowMs, maskId, lightLuma, bitrateRatio, hairId, hairMaskStampMs);
    id<MTLTexture> outMtl = (outId == inId) ? inputTexture : _device->unwrapMetalTexture(outId);
    _device->flush();
    const bool flushOk = _device->lastFlushSucceeded();
    if (_textureCache && (++_frameCounter % 120ULL) == 0ULL) {
        CVMetalTextureCacheFlush(_textureCache, 0);
    }
    return (flushOk && outMtl) ? outMtl : inputTexture;
}

- (void)sampleLightAndAmbientFromPixelBuffer:(CVPixelBufferRef)pixelBuffer nowMs:(int64_t)nowMs {
    float faceLeft = 0.0f, faceTop = 0.0f, faceWidth = 0.0f, faceHeight = 0.0f;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        if (_lastAmbientSampleMs != INT64_MIN && nowMs - _lastAmbientSampleMs < 1000) return;
        _lastAmbientSampleMs = nowMs;
        if (_latestLandmarkCount >= 468 && _latestLandmarks.size() >= 468 * 2) {
            const float x234 = _latestLandmarks[234 * 2], y234 = _latestLandmarks[234 * 2 + 1];
            const float x454 = _latestLandmarks[454 * 2], y454 = _latestLandmarks[454 * 2 + 1];
            const float x10 = _latestLandmarks[10 * 2], y10 = _latestLandmarks[10 * 2 + 1];
            const float x152 = _latestLandmarks[152 * 2], y152 = _latestLandmarks[152 * 2 + 1];
            const float minX = std::min({x234, x454, x10, x152});
            const float maxX = std::max({x234, x454, x10, x152});
            const float minY = std::min({y234, y454, y10, y152});
            const float maxY = std::max({y234, y454, y10, y152});
            faceLeft = livebeauty::detail::clampf(minX, 0.0f, 1.0f);
            faceTop = livebeauty::detail::clampf(minY, 0.0f, 1.0f);
            faceWidth = livebeauty::detail::clampf(maxX - minX, 0.0f, 1.0f);
            faceHeight = livebeauty::detail::clampf(maxY - minY, 0.0f, 1.0f);
        }
    }
    const OSType fmt = CVPixelBufferGetPixelFormatType(pixelBuffer);
    if (fmt != kCVPixelFormatType_32BGRA && fmt != kCVPixelFormatType_32RGBA) return;
    if (CVPixelBufferLockBaseAddress(pixelBuffer, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) return;

    const uint8_t* src = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pixelBuffer));
    const size_t w = CVPixelBufferGetWidth(pixelBuffer);
    const size_t h = CVPixelBufferGetHeight(pixelBuffer);
    const size_t stride = CVPixelBufferGetBytesPerRow(pixelBuffer);
    const bool isBgra = (fmt == kCVPixelFormatType_32BGRA);
    double sumR = 0.0, sumG = 0.0, sumB = 0.0;
    size_t count = 0;
    double centerLumaSum = 0.0;
    size_t centerCount = 0;
    float ar = 1.0f, ag = 1.0f, ab = 1.0f;
    if (src && w > 0 && h > 0 && stride >= w * 4) {
        [FLTLiveBeautyMetalEngine estimateAmbientRgbFromPixels:src
                                                         width:w
                                                        height:h
                                                   bytesPerRow:stride
                                                        isBgra:isBgra ? YES : NO
                                                      faceLeft:faceLeft
                                                       faceTop:faceTop
                                                     faceWidth:faceWidth
                                                    faceHeight:faceHeight
                                                          outR:&ar
                                                          outG:&ag
                                                          outB:&ab];
        const size_t stepX = std::max<size_t>(1, w / 16);
        const size_t stepY = std::max<size_t>(1, h / 16);
        for (size_t y = stepY / 2; y < h; y += stepY) {
            const uint8_t* row = src + y * stride;
            for (size_t x = stepX / 2; x < w; x += stepX) {
                sumR += isBgra ? row[x * 4 + 2] : row[x * 4 + 0];
                sumG += row[x * 4 + 1];
                sumB += isBgra ? row[x * 4 + 0] : row[x * 4 + 2];
                ++count;
            }
        }
        // Center 60%x60% Rec.601 mean luma matching Android LowLightDetector.meanLuma
        const size_t x0 = w / 5;
        const size_t x1 = std::max<size_t>(x0 + 1, w - x0);
        const size_t y0 = h / 5;
        const size_t y1 = std::max<size_t>(y0 + 1, h - y0);
        for (size_t y = y0; y < y1; y += 4) {
            const uint8_t* row = src + y * stride;
            for (size_t x = x0; x < x1; x += 4) {
                const uint8_t pr = isBgra ? row[x * 4 + 2] : row[x * 4 + 0];
                const uint8_t pg = row[x * 4 + 1];
                const uint8_t pb = isBgra ? row[x * 4 + 0] : row[x * 4 + 2];
                centerLumaSum += 0.299 * pr + 0.587 * pg + 0.114 * pb;
                ++centerCount;
            }
        }
    }
    CVPixelBufferUnlockBaseAddress(pixelBuffer, kCVPixelBufferLock_ReadOnly);
    if (count == 0) return;

    const float r = static_cast<float>(sumR / static_cast<double>(count));
    const float g = static_cast<float>(sumG / static_cast<double>(count));
    const float b = static_cast<float>(sumB / static_cast<double>(count));
    const float luma = livebeauty::detail::clampf(
        (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255.0f, 0.0f, 1.0f);
    const float centerLuma = (centerCount > 0)
        ? livebeauty::detail::clampf(static_cast<float>(centerLumaSum / static_cast<double>(centerCount) / 255.0), 0.0f, 1.0f)
        : luma;

    bool emitLowLight = false;
    bool newDarkState = false;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        _lightLuma += 0.35f * (luma - _lightLuma);
        if (_engine) {
            _engine->setAmbientRgb(ar, ag, ab);
            const auto& cfg = _engine->config();
            if (cfg.enabled && !cfg.compareOriginal) {
                const bool toward = _lowLightDark ? (centerLuma > 0.32f) : (centerLuma < 0.25f);
                _lowLightStreak = toward ? (_lowLightStreak + 1) : 0;
                if (_lowLightStreak >= 3) {
                    _lowLightStreak = 0;
                    _lowLightDark = !_lowLightDark;
                    newDarkState = _lowLightDark;
                    emitLowLight = true;
                }
            }
        }
    }
    if (emitLowLight && self.onLowLightChanged) {
        self.onLowLightChanged(newDarkState ? YES : NO);
    }
}

- (nullable CVPixelBufferRef)dequeueOutputPixelBufferWithWidth:(size_t)w
                                                        height:(size_t)h
                                                        format:(OSType)fmt {
    std::lock_guard<std::mutex> lock(_mutex);
    if (!_outputPool || _poolW != w || _poolH != h || _poolFormat != fmt) {
        if (_outputPool) {
            CVPixelBufferPoolRelease(_outputPool);
            _outputPool = nullptr;
        }
        NSDictionary* pbAttrs = @{
            (NSString*)kCVPixelBufferPixelFormatTypeKey : @(fmt),
            (NSString*)kCVPixelBufferWidthKey : @(w),
            (NSString*)kCVPixelBufferHeightKey : @(h),
            (NSString*)kCVPixelBufferIOSurfacePropertiesKey : @{},
            (NSString*)kCVPixelBufferMetalCompatibilityKey : @YES,
        };
        if (CVPixelBufferPoolCreate(
                kCFAllocatorDefault, nullptr, (__bridge CFDictionaryRef)pbAttrs, &_outputPool) != kCVReturnSuccess ||
            !_outputPool) {
            _outputPool = nullptr;
            return nullptr;
        }
        _poolW = w;
        _poolH = h;
        _poolFormat = fmt;
    }
    // Enforce bounded @6 allocation threshold matching FLTVideoEffects CoreImage pool backpressure
    CVPixelBufferRef outPb = nullptr;
    NSDictionary* limits = @{(NSString*)kCVPixelBufferPoolAllocationThresholdKey : @6};
    if (CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(
            kCFAllocatorDefault, _outputPool, (__bridge CFDictionaryRef)limits, &outPb) != kCVReturnSuccess) {
        return nullptr;
    }
    return outPb;
}

- (nullable CVPixelBufferRef)copyProcessedPixelBuffer:(CVPixelBufferRef)pixelBuffer
                                     frameTimestampMs:(int64_t)frameTsMs
                                                nowMs:(int64_t)nowMs {
    if (!self.isReady || !pixelBuffer || !_textureCache || _inBackground.load(std::memory_order_acquire)) {
        return nullptr;
    }
    const size_t w = CVPixelBufferGetWidth(pixelBuffer);
    const size_t h = CVPixelBufferGetHeight(pixelBuffer);
    if (w == 0 || h == 0) return nullptr;

    const OSType inFmt = CVPixelBufferGetPixelFormatType(pixelBuffer);
    if (inFmt != kCVPixelFormatType_32BGRA && inFmt != kCVPixelFormatType_32RGBA) {
        return nullptr;
    }
    const MTLPixelFormat inMtlFmt = (inFmt == kCVPixelFormatType_32RGBA)
        ? MTLPixelFormatRGBA8Unorm
        : MTLPixelFormatBGRA8Unorm;
    // Apple IOSurface natively backs 32BGRA for zero-copy Metal RenderTarget + VideoToolbox/FlutterTexture
    const OSType outIoFmt = kCVPixelFormatType_32BGRA;
    const MTLPixelFormat outMtlFmt = MTLPixelFormatBGRA8Unorm;

    [self sampleLightAndAmbientFromPixelBuffer:pixelBuffer nowMs:nowMs];
    [self submitVisionPixelBuffer:pixelBuffer frameTimestampMs:frameTsMs];
    [self pumpDynamicVirtualBgAtMs:nowMs];

    CVMetalTextureRef inCvTex = nullptr;
    if (CVPixelBufferGetIOSurface(pixelBuffer) != nullptr) {
        std::lock_guard<std::mutex> lock(_mutex);
        if (_textureCache) {
            CVMetalTextureCacheCreateTextureFromImage(
                kCFAllocatorDefault, _textureCache, pixelBuffer, nullptr,
                inMtlFmt, w, h, 0, &inCvTex);
        }
    }
    bool hasCpuFallback = false;
    if (!inCvTex) {
        if (CVPixelBufferLockBaseAddress(pixelBuffer, kCVPixelBufferLock_ReadOnly) != kCVReturnSuccess) {
            return nullptr;
        }
        const uint8_t* base = static_cast<const uint8_t*>(CVPixelBufferGetBaseAddress(pixelBuffer));
        const size_t stride = CVPixelBufferGetBytesPerRow(pixelBuffer);
        if (base && stride >= w * 4) {
            std::lock_guard<std::mutex> lock(_mutex);
            _cpuUploadRgba.resize(w * h * 4);
            const bool isBgra = (inFmt == kCVPixelFormatType_32BGRA);
            for (size_t y = 0; y < h; ++y) {
                const uint8_t* srcRow = base + y * stride;
                uint8_t* dstRow = _cpuUploadRgba.data() + y * w * 4;
                if (!isBgra) {
                    std::memcpy(dstRow, srcRow, w * 4);
                } else {
                    for (size_t x = 0; x < w; ++x) {
                        dstRow[x * 4 + 0] = srcRow[x * 4 + 2];
                        dstRow[x * 4 + 1] = srcRow[x * 4 + 1];
                        dstRow[x * 4 + 2] = srcRow[x * 4 + 0];
                        dstRow[x * 4 + 3] = srcRow[x * 4 + 3];
                    }
                }
            }
            hasCpuFallback = true;
        }
        CVPixelBufferUnlockBaseAddress(pixelBuffer, kCVPixelBufferLock_ReadOnly);
        if (!hasCpuFallback) return nullptr;
    }

    CVPixelBufferRef outPb = [self dequeueOutputPixelBufferWithWidth:w height:h format:outIoFmt];
    if (!outPb) {
        if (inCvTex) CFRelease(inCvTex);
        return nullptr;
    }

    NSDictionary* dstTexAttrs = @{
        (NSString*)kCVMetalTextureUsage : @(MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead),
    };
    CVPixelBufferRef maskPb = [self copyFreshPersonMaskBufferAtMs:frameTsMs];
    CVMetalTextureRef outCvTex = nullptr;
    CVMetalTextureRef maskCvTex = nullptr;
    id<MTLTexture> autoMaskTex = nil;
    id<MTLTexture> inMtl = inCvTex ? CVMetalTextureGetTexture(inCvTex) : nil;
    id<MTLTexture> dstMtl = nil;
    bool rendered = false;
    bool emitLoad = false;
    int newLoadLevel = 0;
    bool emitLegs = false;
    bool newLegsHidden = false;
    {
        std::lock_guard<std::mutex> lock(_mutex);
        // v3.9.11 (#6) + v3.9.12 (#16): Serialize CVMetalTextureCacheCreateTextureFromImage under _mutex
        // alongside CVMetalTextureCacheFlush and re-check _inBackground to eliminate TOCTOU/cache races.
        if (_inBackground.load(std::memory_order_acquire) || !_device || !_engine || !_textureCache ||
            CVMetalTextureCacheCreateTextureFromImage(
                kCFAllocatorDefault, _textureCache, outPb, (__bridge CFDictionaryRef)dstTexAttrs,
                outMtlFmt, w, h, 0, &outCvTex) != kCVReturnSuccess || !outCvTex) {
            rendered = false;
        } else {
        dstMtl = CVMetalTextureGetTexture(outCvTex);
        if (maskPb) {
            const size_t mw = CVPixelBufferGetWidth(maskPb);
            const size_t mh = CVPixelBufferGetHeight(maskPb);
            if (CVMetalTextureCacheCreateTextureFromImage(
                    kCFAllocatorDefault, _textureCache, maskPb, nullptr,
                    MTLPixelFormatR8Unorm, mw, mh, 0, &maskCvTex) == kCVReturnSuccess && maskCvTex) {
                autoMaskTex = CVMetalTextureGetTexture(maskCvTex);
            }
        }
        _engine->setHostLoadLevel(_thermalLoadLevel.load(std::memory_order_relaxed));
        [self flushStagedVbgLocked];
        [self flushStagedSynthHairLocked];
        livebeauty::rhi::TextureId inId = livebeauty::rhi::kInvalidTexture;
        if (inMtl) {
            inId = _device->wrapTransientMetalTexture(inMtl);
        } else if (hasCpuFallback) {
            if (_cpuUploadTex == livebeauty::rhi::kInvalidTexture ||
                _cpuUploadW != static_cast<int>(w) || _cpuUploadH != static_cast<int>(h)) {
                if (_cpuUploadTex != livebeauty::rhi::kInvalidTexture) {
                    _device->destroyTexture(_cpuUploadTex);
                }
                _cpuUploadTex = _device->createTexture2D(
                    static_cast<int>(w), static_cast<int>(h),
                    livebeauty::rhi::TextureFormat::kRgba8, _cpuUploadRgba.data());
                _cpuUploadW = static_cast<int>(w);
                _cpuUploadH = static_cast<int>(h);
            } else {
                _device->updateTexture2D(
                    _cpuUploadTex, static_cast<int>(w), static_cast<int>(h),
                    livebeauty::rhi::TextureFormat::kRgba8, _cpuUploadRgba.data());
            }
            inId = _cpuUploadTex;
        }
        const auto maskId = autoMaskTex ? _device->wrapTransientMetalTexture(autoMaskTex) : livebeauty::rhi::kInvalidTexture;
        const int preLoad = _engine->loadLevel();
        const bool mcFresh = _hasSemanticMulticlass &&
            [FLTLiveBeautyMetalEngine isSemanticMulticlassFreshAtMs:frameTsMs
                                                       lastSubmitMs:_lastMulticlassSubmitMs
                                                          loadLevel:preLoad];
        if (!mcFresh) _hasSemanticMulticlass = false;
        const auto& cfgPre = _engine->config();
        const BOOL wantHairPre = (cfgPre.hairDye > 1e-4f || cfgPre.hairShine > 1e-4f) ? YES : NO;
        const bool allowAneHair = !mcFresh && _synthHairTex != livebeauty::rhi::kInvalidTexture &&
            _synthHairStampMs != livebeauty::kTimeInvalid &&
            (preLoad < 3 || [FLTLiveBeautyMetalEngine shouldHoldAneHairMaskAtMs:frameTsMs
                                                                    lastValidMs:_synthHairStampMs
                                                                      loadLevel:preLoad
                                                                       wantHair:wantHairPre]);
        const auto hairId = allowAneHair ? _synthHairTex : livebeauty::rhi::kInvalidTexture;
        const int64_t hairTs = allowAneHair ? ((preLoad >= 3) ? frameTsMs : _synthHairStampMs) : livebeauty::kTimeInvalid;
        const float brRatio = _bitrateRatio.load(std::memory_order_relaxed);
        const auto outId = _engine->processFrame(
            inId, static_cast<int>(w), static_cast<int>(h),
            frameTsMs, nowMs, maskId, _lightLuma, brRatio, hairId, hairTs);
        rendered = _device->renderToExternalTexture(outId, dstMtl);
        _device->flush();
        // v3.9.11 (#42): Drop frame if Metal command buffer completed with GPU error.
        if (rendered && !_device->lastFlushSucceeded()) {
            rendered = false;
        }
        if ((++_frameCounter % 120ULL) == 0ULL) {
            CVMetalTextureCacheFlush(_textureCache, 0);
        }

        const int curLoad = _engine->loadLevel();
        if (curLoad != _reportedLoadLevel) {
            _reportedLoadLevel = curLoad;
            newLoadLevel = curLoad;
            emitLoad = true;
        }
        const auto& cfg = _engine->config();
        const bool wantLegs = cfg.enabled && !cfg.compareOriginal && curLoad < 1 && cfg.legLengthen > 1e-4f;
        if (!wantLegs) {
            _legsHoldSinceMs = INT64_MIN;
            if (_legsHidden) {
                _legsHidden = false;
                newLegsHidden = false;
                emitLegs = true;
            }
        } else {
            const bool bodyPresent = (_lastBodyPoseMs != INT64_MIN && frameTsMs - _lastBodyPoseMs <= 600);
            if (!bodyPresent) {
                _legsHoldSinceMs = INT64_MIN;
            } else {
                const bool targetHidden = !_lastBodyKneesVisible;
                if (targetHidden == _legsHidden) {
                    _legsHoldSinceMs = INT64_MIN;
                } else {
                    if (_legsHoldSinceMs == INT64_MIN) _legsHoldSinceMs = nowMs;
                    if (nowMs - _legsHoldSinceMs >= 1000) {
                        _legsHoldSinceMs = INT64_MIN;
                        _legsHidden = targetHidden;
                        newLegsHidden = targetHidden;
                        emitLegs = true;
                    }
                }
            }
        }
        }
    }

    if (emitLoad && self.onEffectsReducedChanged) {
        self.onEffectsReducedChanged(newLoadLevel);
    }
    if (emitLegs && self.onBodyLegsHiddenChanged) {
        self.onBodyLegsHiddenChanged(newLegsHidden ? YES : NO);
    }

    if (maskCvTex) CFRelease(maskCvTex);
    if (maskPb) CFRelease(maskPb);
    if (outCvTex) CFRelease(outCvTex);
    if (inCvTex) CFRelease(inCvTex);
    if (!rendered) {
        CVPixelBufferRelease(outPb);
        return nullptr;
    }
    return outPb;
}

#pragma mark - Pure Host Parity Helpers

+ (void)estimateAmbientRgbFromPixels:(const uint8_t*)pixels
                               width:(size_t)width
                              height:(size_t)height
                         bytesPerRow:(size_t)bytesPerRow
                              isBgra:(BOOL)isBgra
                            faceLeft:(float)faceLeft
                             faceTop:(float)faceTop
                           faceWidth:(float)faceWidth
                          faceHeight:(float)faceHeight
                                outR:(float*)outR
                                outG:(float*)outG
                                outB:(float*)outB {
    auto writeNeutral = [&]() {
        if (outR) *outR = 1.0f;
        if (outG) *outG = 1.0f;
        if (outB) *outB = 1.0f;
    };
    if (!pixels || width == 0 || height == 0 || bytesPerRow < width * 4) {
        writeNeutral();
        return;
    }
    const bool hasFaceZone = (faceWidth > 0.01f && faceHeight > 0.01f);
    const float fCx = faceLeft + 0.5f * faceWidth;
    const float fCy = faceTop + 0.5f * faceHeight;
    const float fRx = std::max(faceWidth * 0.85f, 0.05f);
    const float fRy = std::max(faceHeight * 0.90f, 0.05f);
    const size_t stepX = std::max<size_t>(1, width / 16);
    const size_t stepY = std::max<size_t>(1, height / 16);
    double neutralR = 0.0, neutralG = 0.0, neutralB = 0.0, neutralWeight = 0.0;
    float wpLuma[300];
    int wpR[300], wpG[300], wpB[300];
    int wpCount = 0;

    for (size_t y = stepY / 2; y < height; y += stepY) {
        const float ny = static_cast<float>(y) / static_cast<float>(height);
        const uint8_t* row = pixels + y * bytesPerRow;
        for (size_t x = stepX / 2; x < width; x += stepX) {
            const float nx = static_cast<float>(x) / static_cast<float>(width);
            const uint8_t* px = row + x * 4;
            const int r = isBgra ? px[2] : px[0];
            const int g = px[1];
            const int b = isBgra ? px[0] : px[2];
            const int maxC = std::max({r, g, b});
            const int minC = std::min({r, g, b});
            const float luma = 0.299f * r + 0.587f * g + 0.114f * b;
            const float sat = (maxC > 0) ? static_cast<float>(maxC - minC) / static_cast<float>(maxC) : 0.0f;
            bool inPortraitZone = false;
            if (hasFaceZone) {
                const float dx = (nx - fCx) / fRx;
                const float dy = (ny - fCy) / fRy;
                inPortraitZone = (dx * dx + dy * dy <= 1.25f) ||
                                 (ny > fCy && std::fabs(nx - fCx) <= faceWidth * 0.90f);
            } else {
                inPortraitZone = (nx >= 0.24f && nx <= 0.76f && ny >= 0.18f && ny <= 0.88f);
            }
            bool isSkin = false;
            if (inPortraitZone) {
                const float cb = 128.0f - 0.168736f * r - 0.331264f * g + 0.5f * b;
                const float cr = 128.0f + 0.5f * r - 0.418688f * g - 0.081312f * b;
                isSkin = (cb >= 77.0f && cb <= 127.0f && cr >= 133.0f && cr <= 173.0f && r > g && r > b);
            }
            if (luma >= 36.0f && luma <= 240.0f && !isSkin) {
                const float tSat = livebeauty::detail::clampf((sat - 0.25f) / 0.20f, 0.0f, 1.0f);
                const float satW = 1.0f - tSat * tSat * (3.0f - 2.0f * tSat);
                if (satW > 1e-3f) {
                    neutralR += r * satW;
                    neutralG += g * satW;
                    neutralB += b * satW;
                    neutralWeight += satW;
                }
                if (sat < 0.50f && wpCount < 300) {
                    wpLuma[wpCount] = luma;
                    wpR[wpCount] = r;
                    wpG[wpCount] = g;
                    wpB[wpCount] = b;
                    ++wpCount;
                }
            }
        }
    }

    float rf = 1.0f, gf = 1.0f, bf = 1.0f;
    if (neutralWeight >= 6.0) {
        rf = static_cast<float>(neutralR / neutralWeight);
        gf = static_cast<float>(neutralG / neutralWeight);
        bf = static_cast<float>(neutralB / neutralWeight);
    } else if (wpCount >= 12) {
        int order[300];
        for (int i = 0; i < wpCount; ++i) order[i] = i;
        for (int i = 1; i < wpCount; ++i) {
            const int key = order[i];
            const float kl = wpLuma[key];
            int j = i - 1;
            while (j >= 0 && wpLuma[order[j]] < kl) {
                order[j + 1] = order[j];
                --j;
            }
            order[j + 1] = key;
        }
        const int topN = std::max(4, wpCount / 10);
        double sr = 0.0, sg = 0.0, sb = 0.0;
        for (int k = 0; k < topN; ++k) {
            const int idx = order[k];
            sr += wpR[idx];
            sg += wpG[idx];
            sb += wpB[idx];
        }
        rf = static_cast<float>(sr / static_cast<double>(topN));
        gf = static_cast<float>(sg / static_cast<double>(topN));
        bf = static_cast<float>(sb / static_cast<double>(topN));
    } else {
        writeNeutral();
        return;
    }
    const float avg = std::max((rf + gf + bf) / 3.0f, 16.0f);
    if (outR) *outR = std::clamp(rf / avg, 0.75f, 1.25f);
    if (outG) *outG = std::clamp(gf / avg, 0.75f, 1.25f);
    if (outB) *outB = std::clamp(bf / avg, 0.75f, 1.25f);
}

+ (int)hostLoadLevelForThermalState:(NSProcessInfoThermalState)thermalState {
    switch (thermalState) {
        case NSProcessInfoThermalStateCritical: return 2;
        case NSProcessInfoThermalStateSerious:  return 1;
        case NSProcessInfoThermalStateFair:
        case NSProcessInfoThermalStateNominal:
        default:                                return 0;
    }
}

+ (int)resolveVisionQualityForTier:(int)resolvedTier loadLevel:(int)loadLevel {
    // DeviceTier enum: kLite = 1, kStandard = 2, kUltra = 3
    return (resolvedTier <= 1 || loadLevel >= 1) ? 0 : 1;
}

+ (BOOL)isSemanticMulticlassFreshAtMs:(int64_t)nowMs
                         lastSubmitMs:(int64_t)lastSubmitMs
                            loadLevel:(int)loadLevel {
    if (loadLevel >= 2 || lastSubmitMs == INT64_MIN) return NO;
    // Allow newer multiclass timestamps submitted while an older async callback was in flight (Minor #5).
    const int64_t absAge = (nowMs >= lastSubmitMs) ? (nowMs - lastSubmitMs) : (lastSubmitMs - nowMs);
    return (absAge <= 800) ? YES : NO;
}

+ (BOOL)shouldHoldAneHairMaskAtMs:(int64_t)nowMs
                      lastValidMs:(int64_t)lastValidMs
                        loadLevel:(int)loadLevel
                         wantHair:(BOOL)wantHair {
    if (!wantHair || loadLevel < 3 || lastValidMs == INT64_MIN || lastValidMs == livebeauty::kTimeInvalid) return NO;
    const int64_t age = nowMs - lastValidMs;
    return (age >= 0 && age <= 450) ? YES : NO;
}

+ (nullable CGImageRef)createProceduralVirtualBackgroundForPreset:(NSString*)preset
                                                     phaseRadians:(float)phaseRad {
    const std::string p = (preset && preset.UTF8String) ? std::string(preset.UTF8String) : std::string("minimal_slate");
    return createProceduralVirtualBg(p, phaseRad);
}

+ (BOOL)inspectConfig:(NSDictionary<NSString*, id>*)config
            hasVbgTex:(BOOL)hasVbgTex
    outBackgroundMode:(nullable int*)outBackgroundMode
       outChromaColor:(nullable int*)outChromaColor
        outSimilarity:(nullable float*)outSimilarity
        outSmoothness:(nullable float*)outSmoothness
           outDespill:(nullable float*)outDespill {
    if (!config) return NO;
    auto parsed = parseObjcConfig(config);
    const std::string vbgPreset = dictString(config, @"virtualBgPreset", "none");
    const std::string vbgPath = dictString(config, @"virtualBgImagePath", "");
    const std::string vbgVideoPath = dictString(config, @"virtualBgVideoPath", "");
    const std::string activePath = (vbgPreset == "custom_video") ? vbgVideoPath : vbgPath;
    const bool vbgActive = parsed.enabled && !parsed.compareOriginal &&
                           !vbgPreset.empty() && vbgPreset != "none" &&
                           ((vbgPreset != "custom" && vbgPreset != "custom_video") || !activePath.empty());
    parsed.backgroundMode = resolveBackgroundModeForConfig(config, parsed, vbgActive, hasVbgTex == YES);
    if (outBackgroundMode) *outBackgroundMode = static_cast<int>(parsed.backgroundMode);
    if (outChromaColor) *outChromaColor = static_cast<int>(parsed.chromaKeyColor);
    if (outSimilarity) *outSimilarity = parsed.chromaKeySimilarity;
    if (outSmoothness) *outSmoothness = parsed.chromaKeySmoothness;
    if (outDespill) *outDespill = parsed.chromaKeyDespill;
    return YES;
}

+ (void)resolveVisionTaskFlagsWithBgMode:(int)bgMode
                                  bgBlur:(float)bgBlur
                                 wantVbg:(BOOL)wantVbg
                                wantHair:(BOOL)wantHair
                               hasMakeup:(BOOL)hasMakeup
                           blemishRemove:(float)blemishRemove
                             faceVisible:(BOOL)faceVisible
                                 mcFresh:(BOOL)mcFresh
                               loadLevel:(int)loadLevel
                              outWantSeg:(nullable BOOL*)outWantSeg
                       outWantMulticlass:(nullable BOOL*)outWantMulticlass
                          outNeedAuxCore:(nullable BOOL*)outNeedAuxCore
                              outWantAux:(nullable BOOL*)outWantAux {
    const bool isChromaKeyActive = (bgMode == static_cast<int>(livebeauty::BackgroundMode::kChromaKey));
    const bool bgNeedsSeg = (!isChromaKeyActive && (bgBlur > 1e-4f || wantVbg));
    const bool needAneHair = (wantHair && !mcFresh && loadLevel < 3);
    const bool wantSeg = bgNeedsSeg || needAneHair;
    const bool wantMulticlass = (loadLevel < 2 && (wantHair || hasMakeup || bgNeedsSeg));
    const bool wantAutoResidual = (blemishRemove > 0.05f);
    const bool wantAutoOccFallback = (!mcFresh && hasMakeup);
    const bool needAuxCore = (faceVisible && loadLevel < 2 && (wantAutoResidual || wantAutoOccFallback));
    const bool wantAux = (needAuxCore || needAneHair);
    if (outWantSeg) *outWantSeg = wantSeg ? YES : NO;
    if (outWantMulticlass) *outWantMulticlass = wantMulticlass ? YES : NO;
    if (outNeedAuxCore) *outNeedAuxCore = needAuxCore ? YES : NO;
    if (outWantAux) *outWantAux = wantAux ? YES : NO;
}

+ (BOOL)transformBgraPixels:(const uint8_t*)srcBgra
                      width:(size_t)srcW
                     height:(size_t)srcH
                bytesPerRow:(size_t)stride
         preferredTransform:(CGAffineTransform)transform
                    maxSide:(size_t)maxSide
                 outRgbaBuf:(uint8_t*)outRgba
             outRgbaCapBytes:(size_t)outCapBytes
                   outWidth:(int*)outW
                  outHeight:(int*)outH {
    if (!srcBgra || !outRgba || srcW == 0 || srcH == 0 || stride < srcW * 4 || maxSide == 0) return NO;
    // v3.9.10 (#25): Quantize 2x2 linear part [[a, c], [b, d]] directly into exact signed permutation
    // matrix M in D4 (handles all 8 dihedral orientations including mirrored det < 0 transforms uniformly).
    const bool swapAxes = (std::fabs(static_cast<double>(transform.b)) + std::fabs(static_cast<double>(transform.c))) >
                          (std::fabs(static_cast<double>(transform.a)) + std::fabs(static_cast<double>(transform.d)));
    const int m00 = (!swapAxes) ? ((transform.a < 0.0) ? -1 : 1) : 0;
    const int m11 = (!swapAxes) ? ((transform.d < 0.0) ? -1 : 1) : 0;
    const int m01 = swapAxes ? ((transform.c < 0.0) ? -1 : 1) : 0;
    const int m10 = swapAxes ? ((transform.b < 0.0) ? -1 : 1) : 0;

    const size_t dispW = swapAxes ? srcH : srcW;
    const size_t dispH = swapAxes ? srcW : srcH;
    const size_t longEdge = std::max(dispW, dispH);
    const size_t dstW = (longEdge > maxSide) ? std::max<size_t>(1, (dispW * maxSide) / longEdge) : dispW;
    const size_t dstH = (longEdge > maxSide) ? std::max<size_t>(1, (dispH * maxSide) / longEdge) : dispH;
    if (dstW * dstH * 4 > outCapBytes) return NO;

    for (size_t y = 0; y < dstH; ++y) {
        const size_t dy = (y * dispH) / dstH;
        uint8_t* dstRow = outRgba + y * dstW * 4;
        for (size_t x = 0; x < dstW; ++x) {
            const size_t dx = (x * dispW) / dstW;
            size_t sx = 0, sy = 0;
            if (!swapAxes) {
                sx = (m00 > 0) ? dx : (srcW - 1) - dx;
                sy = (m11 > 0) ? dy : (srcH - 1) - dy;
            } else {
                sx = (m10 > 0) ? dy : (srcW - 1) - dy;
                sy = (m01 > 0) ? dx : (srcH - 1) - dx;
            }
            const uint8_t* p = srcBgra + sy * stride + sx * 4;
            dstRow[x * 4 + 0] = p[2];
            dstRow[x * 4 + 1] = p[1];
            dstRow[x * 4 + 2] = p[0];
            dstRow[x * 4 + 3] = 255;
        }
    }
    if (outW) *outW = static_cast<int>(dstW);
    if (outH) *outH = static_cast<int>(dstH);
    return YES;
}

+ (void)deriveHandShieldFromPose33:(const float*)poseXyv99
                         outHand0X:(float*)outH0X
                         outHand0Y:(float*)outH0Y
                         outHand1X:(float*)outH1X
                         outHand1Y:(float*)outH1Y {
    float h0x = -10.0f, h0y = -10.0f, h1x = -10.0f, h1y = -10.0f;
    if (poseXyv99) {
        auto palm = [&](int elbowIdx, int wristIdx, float& px, float& py) {
            const float wx = poseXyv99[wristIdx * 3 + 0];
            const float wy = poseXyv99[wristIdx * 3 + 1];
            const float wv = poseXyv99[wristIdx * 3 + 2];
            if (wv < 0.35f || !std::isfinite(wx) || !std::isfinite(wy)) return;
            const float ex = poseXyv99[elbowIdx * 3 + 0];
            const float ey = poseXyv99[elbowIdx * 3 + 1];
            const float ev = poseXyv99[elbowIdx * 3 + 2];
            if (ev >= 0.25f && std::isfinite(ex) && std::isfinite(ey)) {
                px = livebeauty::detail::clampf(wx + (wx - ex) * 0.28f, 0.0f, 1.0f);
                py = livebeauty::detail::clampf(wy + (wy - ey) * 0.28f, 0.0f, 1.0f);
            } else {
                px = livebeauty::detail::clampf(wx, 0.0f, 1.0f);
                py = livebeauty::detail::clampf(wy, 0.0f, 1.0f);
            }
        };
        palm(13, 15, h0x, h0y);
        palm(14, 16, h1x, h1y);
    }
    if (outH0X) *outH0X = h0x;
    if (outH0Y) *outH0Y = h0y;
    if (outH1X) *outH1X = h1x;
    if (outH1Y) *outH1Y = h1y;
}

+ (BOOL)isShakeDetectedWithHasAccel:(BOOL)hasAccel
                             accelX:(double)ax y:(double)ay z:(double)az
                            hasGyro:(BOOL)hasGyro
                              gyroX:(double)gx y:(double)gy z:(double)gz {
    // v3.9.11 (#5): Never evaluate |accelMag - 1.0| when accelerometerData is nil (would yield 1.0 > 0.35!).
    BOOL accelShake = NO;
    if (hasAccel) {
        const double accelMag = std::sqrt(ax * ax + ay * ay + az * az);
        accelShake = (std::fabs(accelMag - 1.0) > 0.35);
    }
    BOOL gyroShake = NO;
    if (hasGyro) {
        const double gyroMag = std::sqrt(gx * gx + gy * gy + gz * gz);
        gyroShake = (gyroMag > 2.2);
    }
    return (accelShake || gyroShake) ? YES : NO;
}

+ (BOOL)isShakeDetectedWithAccelX:(double)ax y:(double)ay z:(double)az
                            gyroX:(double)gx y:(double)gy z:(double)gz {
    return [self isShakeDetectedWithHasAccel:YES accelX:ax y:ay z:az hasGyro:YES gyroX:gx y:gy z:gz];
}

+ (BOOL)isAllowedSandboxPath:(NSString*)rawPath {
    return isAllowedSandboxImagePath(rawPath, nullptr) ? YES : NO;
}

@end
