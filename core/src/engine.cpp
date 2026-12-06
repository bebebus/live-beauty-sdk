#include "livebeauty/engine.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <limits>

namespace livebeauty {

namespace {

// Restrict full-frame semantic occlusion visibility masks (255=visible, 0=occluded) strictly to active
// face ellipse(s) so 6-class clothes (class 4) / accessories (class 5) / hair (class 1) on the neck,
// collarbone, or chest NEVER zero out rtSkinMask_.a (nonHair) in kCompositePro and punch dark
// un-whitened shadow patches across the chest.
void restrictOccMaskToFaces(
    uint8_t* occMaskR8,
    int size,
    const CropRect* primaryBounds,
    const CropRect* secondaryBounds) {
    if (!occMaskR8 || size <= 0) return;
    auto validBounds = [](const CropRect* b) {
        return b && b->width >= 0.04f && b->height >= 0.04f;
    };
    const bool hasP = validBounds(primaryBounds);
    const bool hasS = validBounds(secondaryBounds);
    if (!hasP && !hasS) {
        std::fill(occMaskR8, occMaskR8 + static_cast<size_t>(size) * static_cast<size_t>(size), uint8_t{255});
        return;
    }
    // v3.9.8 (makeup-1): Cover outer cheeks & full jawline (0.58w x 0.54h centered at 0.48h) so hands touching
    // the jaw/cheek edge are occluded cleanly without extending down onto chest clothing.
    auto evalKeep = [](float u, float v, const CropRect& b) {
        const float cx = b.left + 0.50f * b.width;
        const float cy = b.top + 0.48f * b.height;
        const float rx = std::max(0.58f * b.width, 0.02f);
        const float ry = std::max(0.54f * b.height, 0.02f);
        const float dx = (u - cx) / rx;
        const float dy = (v - cy) / ry;
        return 1.0f - detail::smoothstep(0.85f, 1.05f, dx * dx + dy * dy);
    };
    const float invSize = 1.0f / static_cast<float>(size);
    for (int y = 0; y < size; ++y) {
        const float v = (static_cast<float>(y) + 0.5f) * invSize;
        const int row = y * size;
        for (int x = 0; x < size; ++x) {
            const float u = (static_cast<float>(x) + 0.5f) * invSize;
            float keep = 0.0f;
            if (hasP) keep = std::max(keep, evalKeep(u, v, *primaryBounds));
            if (hasS) keep = std::max(keep, evalKeep(u, v, *secondaryBounds));
            if (keep <= 1e-4f) {
                occMaskR8[row + x] = 255;
            } else if (keep < 0.999f) {
                const float vis = static_cast<float>(occMaskR8[row + x]);
                occMaskR8[row + x] = static_cast<uint8_t>(
                    std::clamp(static_cast<int>(std::lround(255.0f - (255.0f - vis) * keep)), 0, 255));
            }
        }
    }
}

}  // namespace

LiveBeautyEngine::LiveBeautyEngine(rhi::IRhiDevice& device)
    : device_(device), pipeline_(device) {}

LiveBeautyEngine::~LiveBeautyEngine() {
    releaseGpuResources();
}

namespace {

// v3.9.16 (#17): Sanitize all float/int fields at entry so NaN/Inf/out-of-range inputs
// never leak into shader uniforms or defeat passthrough checks.
inline float sanitizeUnit(float v, float fallback = 0.0f) {
    return std::isfinite(v) ? detail::clampf(v, 0.0f, 1.0f) : fallback;
}
inline float sanitizeBi(float v) {
    return std::isfinite(v) ? detail::clampf(v, -1.0f, 1.0f) : 0.0f;
}
inline float sanitizeRange(float v, float lo, float hi, float fallback) {
    return std::isfinite(v) ? detail::clampf(v, lo, hi) : fallback;
}

BeautyConfig sanitizeConfig(BeautyConfig c) {
    c.smoothing = sanitizeUnit(c.smoothing);
    c.brightness = sanitizeBi(c.brightness);
    c.sharpness = sanitizeUnit(c.sharpness);
    c.saturation = sanitizeRange(c.saturation, 0.0f, 2.0f, 1.0f);
    c.filterIntensity = sanitizeUnit(c.filterIntensity, 1.0f);
    c.faceSlim = sanitizeUnit(c.faceSlim);
    c.eyeEnlarge = sanitizeUnit(c.eyeEnlarge);
    c.whiten = sanitizeUnit(c.whiten);
    c.rosy = sanitizeUnit(c.rosy);
    c.waistSlim = sanitizeUnit(c.waistSlim);
    c.bustEnhance = sanitizeUnit(c.bustEnhance);
    c.legLengthen = sanitizeUnit(c.legLengthen);
    c.shoulderSlim = sanitizeUnit(c.shoulderSlim);
    c.neckLengthen = sanitizeUnit(c.neckLengthen);
    c.chinShape = sanitizeBi(c.chinShape);
    c.foreheadShape = sanitizeBi(c.foreheadShape);
    c.noseSlim = sanitizeUnit(c.noseSlim);
    c.vFace = sanitizeUnit(c.vFace);
    c.faceNarrow = sanitizeUnit(c.faceNarrow);
    c.faceSmall = sanitizeUnit(c.faceSmall);
    c.cheekboneSlim = sanitizeUnit(c.cheekboneSlim);
    c.eyeDistance = sanitizeBi(c.eyeDistance);
    c.eyeCorner = sanitizeBi(c.eyeCorner);
    c.noseLength = sanitizeBi(c.noseLength);
    c.mouthSize = sanitizeBi(c.mouthSize);
    c.mouthSmile = sanitizeUnit(c.mouthSmile);
    c.cranialTop = sanitizeUnit(c.cranialTop);
    c.darkCircles = sanitizeUnit(c.darkCircles);
    c.brightEyes = sanitizeUnit(c.brightEyes);
    c.teethWhiten = sanitizeUnit(c.teethWhiten);
    c.nasolabial = sanitizeUnit(c.nasolabial);
    c.backgroundBlur = sanitizeUnit(c.backgroundBlur);
    c.virtualBgStrength = sanitizeUnit(c.virtualBgStrength, 1.0f);
    c.chromaKeySimilarity = sanitizeRange(c.chromaKeySimilarity, 0.05f, 0.95f, 0.38f);
    c.chromaKeySmoothness = sanitizeRange(c.chromaKeySmoothness, 0.01f, 0.80f, 0.12f);
    c.chromaKeyDespill = sanitizeUnit(c.chromaKeyDespill, 0.75f);
    c.maxFaces = std::clamp(c.maxFaces, 1, 2);
    c.frameDelayFrames = std::clamp(c.frameDelayFrames, 0, 4);
    c.lutIntensity = sanitizeUnit(c.lutIntensity, 1.0f);
    c.skinTexture = sanitizeUnit(c.skinTexture);
    c.radiance = sanitizeUnit(c.radiance);
    c.relight = sanitizeUnit(c.relight);
    c.oilControl = sanitizeUnit(c.oilControl);
    c.neckTone = sanitizeUnit(c.neckTone);
    c.ambientMakeupBlend = sanitizeUnit(c.ambientMakeupBlend, 0.55f);
    c.matteTemporal = sanitizeUnit(c.matteTemporal, 0.65f);
    c.blemishRemove = sanitizeUnit(c.blemishRemove);
    c.lipstick = sanitizeUnit(c.lipstick);
    c.blush = sanitizeUnit(c.blush);
    c.eyebrow = sanitizeUnit(c.eyebrow);
    c.eyeshadow = sanitizeUnit(c.eyeshadow);
    c.eyeliner = sanitizeUnit(c.eyeliner);
    c.aegyoSal = sanitizeUnit(c.aegyoSal);
    c.contour = sanitizeUnit(c.contour);
    c.highlight = sanitizeUnit(c.highlight);
    c.contactLens = sanitizeUnit(c.contactLens);
    c.catchlight = sanitizeUnit(c.catchlight);
    c.hairDye = sanitizeUnit(c.hairDye);
    c.hairShine = sanitizeUnit(c.hairShine);
    c.bloom = sanitizeUnit(c.bloom);
    c.filmGrain = sanitizeUnit(c.filmGrain);
    c.colorTemp = sanitizeBi(c.colorTemp);
    c.colorTint = sanitizeBi(c.colorTint);
    c.autoWhiteBalance = sanitizeUnit(c.autoWhiteBalance);
    return c;
}

}  // namespace

void LiveBeautyEngine::setConfig(const BeautyConfig& config) {
    BeautyConfig clean = sanitizeConfig(config);
    if (clean.hasBodyReshape() && !config_.hasBodyReshape()) {
        bodySmoother_.reset();
        hasPendingBody_ = false;
        pendingBodyTs_ = kTimeInvalid;
    }
    config_ = std::move(clean);
    blemishActive_.store(config_.blemishRemove > 0.05f, std::memory_order_relaxed);
}

namespace {

// v3.9.15 (#41): Overflow-safe timestamp helpers (guard kTimeInvalid / INT64_MIN signed-64 UB).
inline uint64_t safeAbsDiffMs(int64_t a, int64_t b) {
    if (a == kTimeInvalid || b == kTimeInvalid) return std::numeric_limits<uint64_t>::max();
    return (a >= b)
        ? (static_cast<uint64_t>(a) - static_cast<uint64_t>(b))
        : (static_cast<uint64_t>(b) - static_cast<uint64_t>(a));
}

inline float safeSignedDiffMsFloat(int64_t a, int64_t b) {
    if (a == kTimeInvalid || b == kTimeInvalid) return 1e9f;
    return (a >= b)
        ? static_cast<float>(static_cast<uint64_t>(a) - static_cast<uint64_t>(b))
        : -static_cast<float>(static_cast<uint64_t>(b) - static_cast<uint64_t>(a));
}

inline int64_t safeMulNs(int64_t tsMs) {
    if (tsMs == kTimeInvalid) return 0;
    constexpr int64_t kMaxMs = std::numeric_limits<int64_t>::max() / 1000000LL;
    constexpr int64_t kMinMs = std::numeric_limits<int64_t>::min() / 1000000LL;
    if (tsMs > kMaxMs) return std::numeric_limits<int64_t>::max();
    if (tsMs < kMinMs) return std::numeric_limits<int64_t>::min();
    return tsMs * 1000000LL;
}

}  // namespace

void LiveBeautyEngine::resetTracking() {
    faces_.reset();
    roiSelector_.reset();
    bodySmoother_.reset();
    guidedSpread_.reset();
    hairGate_.reset();
    pipeline_.resetTemporal();
    hasPendingBody_ = false;
    pendingBodyTs_ = kTimeInvalid;
    pendingBodyVis_ = 1.0f;
    pendingKneeVis_ = 0.0f;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        ++auxEpoch_;
        {
            std::lock_guard<std::mutex> mlock(mapperMutex_);
            mapperEpoch_ = auxEpoch_;
            occlusionSolver_.reset();
            faceParsingMapper_.reset();
        }
        expressionBus_.reset();
        particleSolver_.reset();
        activeGesture_ = math::GestureType::kNone;
        activeGestureStartMs_ = kTimeInvalid;
        activeGestureUntilMs_ = kTimeInvalid;
        handShieldCoords_ = {-10.0f, -10.0f, -10.0f, -10.0f};
        hasLatestFaceBounds_ = false;
        hasLatestSecFaceBounds_ = false;
        latestFaceRollRad_ = 0.0f;
        semanticOccActive_ = false;
        lastSemanticSubmitMs_ = kTimeInvalid;
        stagedOccDirty_ = false;
        stagedOccTsMs_ = kTimeInvalid;
        stagedLowerFaceOcc_ = 0.0f;
        stagedSecLowerFaceOcc_ = 0.0f;
        stagedParseHairDirty_ = false;
        stagedParseHairTsMs_ = kTimeInvalid;
        stagedParsePersonDirty_ = false;
        stagedParsePersonTsMs_ = kTimeInvalid;
        stagedResidualDirty_ = false;
        stagedResidualActive_ = false;
        stagedResidualIsExternal_ = false;
    }
    cameraShaking_.store(false, std::memory_order_relaxed);
    autoOccValid_ = false;
    autoOccTsMs_ = kTimeInvalid;
    lowerFaceOcc_ = 0.0f;
    secLowerFaceOcc_ = 0.0f;
    autoResidualStrength_ = 0.0f;
    autoResidualIsExternal_ = false;
    autoParseHairValid_ = false;
    autoParseHairTsMs_ = kTimeInvalid;
    autoParsePersonValid_ = false;
    autoParsePersonTsMs_ = kTimeInvalid;
    hasAutoParsePersonPose_ = false;
    lastAmbientNowMs_ = kTimeInvalid;
}

void LiveBeautyEngine::releaseGpuResources() {
    if (autoOccTex_ != rhi::kInvalidTexture) {
        device_.destroyTexture(autoOccTex_);
        autoOccTex_ = rhi::kInvalidTexture;
        autoOccTexSize_ = 0;
    }
    autoOccValid_ = false;
    autoOccTsMs_ = kTimeInvalid;
    lowerFaceOcc_ = 0.0f;
    secLowerFaceOcc_ = 0.0f;
    if (autoParseHairTex_ != rhi::kInvalidTexture) {
        device_.destroyTexture(autoParseHairTex_);
        autoParseHairTex_ = rhi::kInvalidTexture;
    }
    autoParseHairValid_ = false;
    autoParseHairTsMs_ = kTimeInvalid;
    if (autoParsePersonTex_ != rhi::kInvalidTexture) {
        device_.destroyTexture(autoParsePersonTex_);
        autoParsePersonTex_ = rhi::kInvalidTexture;
    }
    autoParsePersonValid_ = false;
    autoParsePersonTsMs_ = kTimeInvalid;
    hasAutoParsePersonPose_ = false;
    if (autoResidualTex_ != rhi::kInvalidTexture) {
        device_.destroyTexture(autoResidualTex_);
        autoResidualTex_ = rhi::kInvalidTexture;
    }
    autoResidualStrength_ = 0.0f;
    autoResidualIsExternal_ = false;
    {
        // v3.9.13 (#15) + v3.9.16 (#49): Clear all staged GPU upload flags and semantic occlusion state
        // on GPU resource release so EGL context recreation never uploads stale masks or blocks fallback.
        std::lock_guard<std::mutex> lock(auxMutex_);
        ++auxEpoch_;
        {
            std::lock_guard<std::mutex> mlock(mapperMutex_);
            mapperEpoch_ = auxEpoch_;
            occlusionSolver_.reset();
            faceParsingMapper_.reset();
        }
        semanticOccActive_ = false;
        lastSemanticSubmitMs_ = kTimeInvalid;
        stagedOccDirty_ = false;
        stagedOccTsMs_ = kTimeInvalid;
        stagedLowerFaceOcc_ = 0.0f;
        stagedSecLowerFaceOcc_ = 0.0f;
        stagedParseHairDirty_ = false;
        stagedParseHairTsMs_ = kTimeInvalid;
        stagedParsePersonDirty_ = false;
        stagedParsePersonTsMs_ = kTimeInvalid;
        stagedResidualActive_ = false;
        stagedResidualIsExternal_ = false;
        stagedResidualStrength_ = 0.0f;
        stagedResidualDirty_ = false;
    }
    pipeline_.releaseGpuResources();
}

void LiveBeautyEngine::setSticker(
    int slot, const math::StickerLayerConfig& layer, bundle::BundleTriggerRule trigger) {
    if (slot < 0 || slot >= math::kMaxStickerLayers) return;
    stickers_[slot] = layer;
    stickerTriggers_[slot] = trigger;
    int maxActive = 0;
    for (int i = 0; i < math::kMaxStickerLayers; ++i) {
        if (stickers_[i].enabled && stickers_[i].texture != rhi::kInvalidTexture) {
            maxActive = i + 1;
        }
    }
    stickerCount_ = maxActive;
}

void LiveBeautyEngine::clearStickers() {
    for (auto& s : stickers_) s = math::StickerLayerConfig{};
    stickerTriggers_.fill(bundle::BundleTriggerRule::kAlways);
    stickerCount_ = 0;
}

void LiveBeautyEngine::setAr3dAccessory(
    int slot, const math::Ar3dAccessoryConfig& layer, bundle::BundleTriggerRule trigger) {
    if (slot < 0 || slot >= math::kMaxAr3dLayers) return;
    math::Ar3dAccessoryConfig stored = layer;
    const auto* candVerts = !layer.ownedVertices.empty() ? layer.ownedVertices.data() : layer.customVertices;
    const int candVertCount = !layer.ownedVertices.empty() ? static_cast<int>(layer.ownedVertices.size()) : layer.customVertexCount;
    const auto* candIdx = !layer.ownedIndices.empty() ? layer.ownedIndices.data() : layer.customIndices;
    const int candIdxCount = !layer.ownedIndices.empty() ? static_cast<int>(layer.ownedIndices.size()) : layer.customIndexCount;
    if (candVerts != nullptr || candIdx != nullptr || candVertCount > 0 || candIdxCount > 0) {
        if (!math::Ar3dSolver::validateCustomMesh(candVerts, candVertCount, candIdx, candIdxCount)) {
            ar3dAccessories_[slot] = math::Ar3dAccessoryConfig{};
            ar3dTriggers_[slot] = bundle::BundleTriggerRule::kAlways;
        } else {
            stored.ownedVertices.assign(candVerts, candVerts + candVertCount);
            stored.ownedIndices.assign(candIdx, candIdx + candIdxCount);
            stored.customVertexCount = candVertCount;
            stored.customIndexCount = candIdxCount;
            stored.customMeshGeneration = ++nextAr3dMeshGen_;
            ar3dAccessories_[slot] = std::move(stored);
            ar3dAccessories_[slot].customVertices = ar3dAccessories_[slot].ownedVertices.data();
            ar3dAccessories_[slot].customIndices = ar3dAccessories_[slot].ownedIndices.data();
            ar3dTriggers_[slot] = trigger;
        }
    } else {
        stored.ownedVertices.clear();
        stored.ownedIndices.clear();
        stored.customVertices = nullptr;
        stored.customVertexCount = 0;
        stored.customIndices = nullptr;
        stored.customIndexCount = 0;
        stored.customMeshGeneration = 0;
        ar3dAccessories_[slot] = std::move(stored);
        ar3dTriggers_[slot] = trigger;
    }
    int maxActive = 0;
    for (int i = 0; i < math::kMaxAr3dLayers; ++i) {
        if (ar3dAccessories_[i].enabled && ar3dAccessories_[i].texture != rhi::kInvalidTexture) {
            maxActive = i + 1;
        }
    }
    ar3dCount_ = maxActive;
}

void LiveBeautyEngine::clearAr3dAccessories() {
    for (auto& a : ar3dAccessories_) a = math::Ar3dAccessoryConfig{};
    ar3dTriggers_.fill(bundle::BundleTriggerRule::kAlways);
    ar3dCount_ = 0;
}

bool LiveBeautyEngine::applyEffectBundle(
    const bundle::EffectBundleManifest& manifest,
    const bundle::BundleTextureResolver& textureResolver) {
    if (manifest.hasBeautySection || manifest.overridesBackground || manifest.overridesPipelineOptions) {
        BeautyConfig merged = manifest.hasBeautySection ? manifest.beauty : config_;
        if (manifest.hasBeautySection && !manifest.overridesBackground) {
            merged.backgroundBlur = config_.backgroundBlur;
            merged.backgroundMode = config_.backgroundMode;
            merged.virtualBgStrength = config_.virtualBgStrength;
            merged.chromaKeyColor = config_.chromaKeyColor;
            merged.chromaKeySimilarity = config_.chromaKeySimilarity;
            merged.chromaKeySmoothness = config_.chromaKeySmoothness;
            merged.chromaKeyDespill = config_.chromaKeyDespill;
        } else if (!manifest.hasBeautySection && manifest.overridesBackground) {
            merged.backgroundBlur = manifest.beauty.backgroundBlur;
            merged.backgroundMode = manifest.beauty.backgroundMode;
            merged.virtualBgStrength = manifest.beauty.virtualBgStrength;
            merged.chromaKeyColor = manifest.beauty.chromaKeyColor;
            merged.chromaKeySimilarity = manifest.beauty.chromaKeySimilarity;
            merged.chromaKeySmoothness = manifest.beauty.chromaKeySmoothness;
            merged.chromaKeyDespill = manifest.beauty.chromaKeyDespill;
        }
        if (manifest.hasBeautySection && !manifest.overridesPipelineOptions) {
            merged.performanceTier = config_.performanceTier;
            merged.preferHalfFloat = config_.preferHalfFloat;
            merged.maxFaces = config_.maxFaces;
            merged.frameDelayFrames = config_.frameDelayFrames;
        } else if (!manifest.hasBeautySection && manifest.overridesPipelineOptions) {
            merged.performanceTier = manifest.beauty.performanceTier;
            merged.preferHalfFloat = manifest.beauty.preferHalfFloat;
            merged.maxFaces = manifest.beauty.maxFaces;
            merged.frameDelayFrames = manifest.beauty.frameDelayFrames;
        }
        setConfig(merged);
    }
    clearStickers();
    for (const auto& s : manifest.stickers) {
        auto layer = s.layer;
        if (layer.texture == rhi::kInvalidTexture && textureResolver && !s.assetPath.empty()) {
            layer.texture = textureResolver(s.assetPath);
        }
        setSticker(s.slot, layer, s.trigger);
    }
    clearAr3dAccessories();
    for (const auto& a : manifest.ar3d) {
        auto layer = a.layer;
        if (layer.texture == rhi::kInvalidTexture && textureResolver && !a.assetPath.empty()) {
            layer.texture = textureResolver(a.assetPath);
        }
        setAr3dAccessory(a.slot, layer, a.trigger);
    }
    return true;
}

bool LiveBeautyEngine::applyEffectBundleJson(
    const std::string& manifestJson,
    const bundle::BundleTextureResolver& textureResolver,
    std::string* outError) {
    bundle::EffectBundleManifest parsed{};
    if (!bundle::EffectBundleParser::parseJson(manifestJson, parsed, outError)) {
        return false;
    }
    return applyEffectBundle(parsed, textureResolver);
}

void LiveBeautyEngine::setHardwareProfile(const std::string& gpuRenderer, int cpuCores, int totalRamMb) {
    hardwareTier_ = math::DeviceTierPolicy::classify(gpuRenderer, cpuCores, totalRamMb);
}

void LiveBeautyEngine::setHostLoadLevel(int level) {
    hostLoadLevel_.store(std::clamp(level, 0, 3), std::memory_order_relaxed);
}

void LiveBeautyEngine::prewarmShaders(int startIdx, int count) {
    const int total = static_cast<int>(rhi::ShaderId::kCount);
    const int from = std::max(0, startIdx);
    const int to = std::min(total, from + std::max(0, count));
    for (int i = from; i < to; ++i) {
        device_.prewarmShader(static_cast<rhi::ShaderId>(i));
    }
}

void LiveBeautyEngine::setAmbientRgb(float r, float g, float b) {
    targetAmbientRgb_ = {
        detail::clampf(r, 0.65f, 1.35f),
        detail::clampf(g, 0.65f, 1.35f),
        detail::clampf(b, 0.65f, 1.35f),
    };
    if (lastAmbientNowMs_ == kTimeInvalid) {
        ambientRgb_ = targetAmbientRgb_;
    }
}

void LiveBeautyEngine::setOcclusionMask(rhi::TextureId occlusionMaskTex) {
    occlusionMaskTex_ = occlusionMaskTex;
}

void LiveBeautyEngine::setAiResidual(rhi::TextureId residualTex, const CropRect& roi, float strength) {
    aiResidualTex_ = residualTex;
    aiResidualRect_ = roi;
    aiResidualStrength_ = detail::clampf(strength, 0.0f, 1.0f);
}

void LiveBeautyEngine::submitFaceBlendshapes(const math::BlendshapeInput& blendshapes) {
    std::lock_guard<std::mutex> lock(auxMutex_);
    expressionBus_.update(&blendshapes);
}

math::ExpressionReaction LiveBeautyEngine::expressionReaction() const {
    std::lock_guard<std::mutex> lock(auxMutex_);
    return expressionBus_.latest();
}

bool LiveBeautyEngine::submitAuxRgbaSample(
    const uint8_t* rgbaTopDown,
    int srcWidth,
    int srcHeight,
    float retouchStrength,
    uint64_t expectedAuxEpoch) {
    if (!rgbaTopDown || srcWidth <= 0 || srcHeight <= 0) return false;
    bool hasBounds = false;
    CropRect bounds{};
    float rollRad = 0.0f;
    bool semanticAlive = false;
    bool externalResidualActive = false;
    uint64_t reqEpoch = 0;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (expectedAuxEpoch != UINT64_MAX && auxEpoch_ != expectedAuxEpoch) return false;
        reqEpoch = auxEpoch_;
        hasBounds = hasLatestFaceBounds_;
        bounds = latestFaceBounds_;
        rollRad = latestFaceRollRad_;
        semanticAlive = semanticOccActive_;
        externalResidualActive = stagedResidualIsExternal_;
        if (!hasBounds) {
            // v3.9.11 (#11): Never clear an externally-submitted neural residual tensor on temporary face loss.
            if (!stagedResidualIsExternal_) {
                stagedResidualActive_ = false;
                stagedResidualStrength_ = 0.0f;
                stagedResidualDirty_ = true;
            }
            return false;
        }
    }

    // Run heavy NEON occlusion & ROI residual compute under mapperMutex_ (never blocks GL thread's auxMutex_).
    std::array<uint8_t, math::FaceOcclusionSolver::kMaskPixels> localOcc{};
    float localLowerOcc = 0.0f;
    bool computedOcc = false;

    const float clampedStrength = detail::clampf(retouchStrength, 0.0f, 1.0f);
    // v3.9.12 (#11): Do not overwrite an externally-submitted neural residual tensor with CPU micro-kernel output.
    const bool wantResidual = !externalResidualActive && (clampedStrength > 0.02f) &&
                              blemishActive_.load(std::memory_order_relaxed);
    std::array<uint8_t, math::FaceRoiResidualSolver::kRoiPixels * 4> localResidual{};
    bool computedResidual = false;
    {
        std::lock_guard<std::mutex> mlock(mapperMutex_);
        if (reqEpoch != mapperEpoch_) return false;
        if (!semanticAlive) {
            occlusionSolver_.compute(rgbaTopDown, srcWidth, srcHeight, &bounds, localOcc.data(), rollRad);
            localLowerOcc = occlusionSolver_.lowerFaceOcclusion();
            computedOcc = true;
        }
        if (wantResidual) {
            std::array<uint8_t, math::FaceRoiResidualSolver::kRoiPixels * 4> biRes{};
            std::array<uint8_t, math::NeuralSkinResidualAdapter::kOutPixels * 4> microRes{};
            if (residualSolver_.compute(rgbaTopDown, srcWidth, srcHeight, bounds, clampedStrength, biRes.data(), rollRad) &&
                neuralResidualAdapter_.evaluateMicroKernel(rgbaTopDown, srcWidth, srcHeight, bounds, clampedStrength, microRes.data(), rollRad)) {
                for (size_t i = 0; i < localResidual.size(); i += 4) {
                    for (size_t c = 0; c < 3; ++c) {
                        const int d0 = static_cast<int>(biRes[i + c]) - 128;
                        const int d1 = static_cast<int>(microRes[i + c]) - 128;
                        localResidual[i + c] = static_cast<uint8_t>(std::clamp(128 + d0 + (d1 * 3) / 4, 0, 255));
                    }
                    localResidual[i + 3] = std::max(biRes[i + 3], microRes[i + 3]);
                }
                computedResidual = true;
            }
        }
    }

    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (reqEpoch != auxEpoch_) return false;
        if (computedOcc && !semanticOccActive_) {
            std::copy(localOcc.begin(), localOcc.end(), stagedOccMask_.begin());
            stagedOccSize_ = math::FaceOcclusionSolver::kMaskSize;
            stagedOccTsMs_ = kTimeInvalid;
            stagedLowerFaceOcc_ = localLowerOcc;
            stagedSecLowerFaceOcc_ = 0.0f;
            stagedOccDirty_ = true;
        }
        if (computedResidual && !stagedResidualIsExternal_) {
            stagedResidualRgba_ = localResidual;
            stagedResidualActive_ = true;
            stagedResidualIsExternal_ = false;
            stagedResidualRect_ = bounds;
            stagedResidualStrength_ = clampedStrength;
            stagedResidualDirty_ = true;
        } else if (!stagedResidualIsExternal_) {
            stagedResidualActive_ = false;
            stagedResidualStrength_ = 0.0f;
            stagedResidualDirty_ = true;
        }
    }
    return true;
}

bool LiveBeautyEngine::submitFaceParsingClassMap(
    const uint8_t* classIds, int srcWidth, int srcHeight, int64_t sampleTsMs) {
    if (!classIds || srcWidth <= 0 || srcHeight <= 0) return false;
    bool hasP = false, hasS = false;
    CropRect pBounds{}, sBounds{};
    int64_t prevSemMs = kTimeInvalid;
    uint64_t reqEpoch = 0;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        reqEpoch = auxEpoch_;
        hasP = hasLatestFaceBounds_;
        pBounds = latestFaceBounds_;
        hasS = hasLatestSecFaceBounds_;
        sBounds = latestSecFaceBounds_;
        prevSemMs = lastSemanticSubmitMs_;
    }

    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localOcc{};
    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localHair{};
    {
        std::lock_guard<std::mutex> mlock(mapperMutex_);
        if (reqEpoch != mapperEpoch_) return false;
        if (prevSemMs != kTimeInvalid && safeAbsDiffMs(sampleTsMs, prevSemMs) > 800ULL) {
            faceParsingMapper_.reset();
        }
        if (!faceParsingMapper_.mapClassIds(
                classIds, srcWidth, srcHeight, localOcc.data(), localHair.data(), nullptr)) {
            return false;
        }
    }
    const int outS = math::FaceParsingMapper::kOutSize;
    const float lowerOcc = hasP ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, pBounds) : 0.0f;
    const float secLowerOcc = hasS ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, sBounds) : 0.0f;
    restrictOccMaskToFaces(localOcc.data(), outS, hasP ? &pBounds : nullptr, hasS ? &sBounds : nullptr);

    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (reqEpoch != auxEpoch_) return false;
        stagedOccMask_ = localOcc;
        stagedParseHair_ = localHair;
        semanticOccActive_ = true;
        lastSemanticSubmitMs_ = sampleTsMs;
        stagedOccSize_ = outS;
        stagedOccTsMs_ = sampleTsMs;
        stagedLowerFaceOcc_ = lowerOcc;
        stagedSecLowerFaceOcc_ = secLowerOcc;
        stagedOccDirty_ = true;
        stagedParseHairDirty_ = true;
        stagedParseHairTsMs_ = sampleTsMs;
    }
    return true;
}

bool LiveBeautyEngine::submitFaceParsingLogits(
    const float* logitsNchw, int numClasses, int srcWidth, int srcHeight, int64_t sampleTsMs) {
    if (!logitsNchw || numClasses < 19 || srcWidth <= 0 || srcHeight <= 0) return false;
    bool hasP = false, hasS = false;
    CropRect pBounds{}, sBounds{};
    int64_t prevSemMs = kTimeInvalid;
    uint64_t reqEpoch = 0;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        reqEpoch = auxEpoch_;
        hasP = hasLatestFaceBounds_;
        pBounds = latestFaceBounds_;
        hasS = hasLatestSecFaceBounds_;
        sBounds = latestSecFaceBounds_;
        prevSemMs = lastSemanticSubmitMs_;
    }

    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localOcc{};
    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localHair{};
    {
        std::lock_guard<std::mutex> mlock(mapperMutex_);
        if (reqEpoch != mapperEpoch_) return false;
        if (prevSemMs != kTimeInvalid && safeAbsDiffMs(sampleTsMs, prevSemMs) > 800ULL) {
            faceParsingMapper_.reset();
        }
        if (!faceParsingMapper_.mapLogitsNchw(
                logitsNchw, numClasses, srcWidth, srcHeight, localOcc.data(), localHair.data(), nullptr)) {
            return false;
        }
    }
    const int outS = math::FaceParsingMapper::kOutSize;
    const float lowerOcc = hasP ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, pBounds) : 0.0f;
    const float secLowerOcc = hasS ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, sBounds) : 0.0f;
    restrictOccMaskToFaces(localOcc.data(), outS, hasP ? &pBounds : nullptr, hasS ? &sBounds : nullptr);

    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (reqEpoch != auxEpoch_) return false;
        stagedOccMask_ = localOcc;
        stagedParseHair_ = localHair;
        semanticOccActive_ = true;
        lastSemanticSubmitMs_ = sampleTsMs;
        stagedOccSize_ = outS;
        stagedOccTsMs_ = sampleTsMs;
        stagedLowerFaceOcc_ = lowerOcc;
        stagedSecLowerFaceOcc_ = secLowerOcc;
        stagedOccDirty_ = true;
        stagedParseHairDirty_ = true;
        stagedParseHairTsMs_ = sampleTsMs;
    }
    return true;
}

bool LiveBeautyEngine::submitMulticlass6Logits(
    const float* logitsNhwc6, int srcWidth, int srcHeight, int64_t sampleTsMs) {
    return submitMulticlass6LogitsRegion(logitsNhwc6, srcWidth, srcHeight, 0, 0, srcWidth, srcHeight, sampleTsMs);
}

bool LiveBeautyEngine::submitMulticlass6LogitsRegion(
    const float* logitsNhwc6,
    int srcWidth, int srcHeight,
    int padX, int padY, int validW, int validH,
    int64_t sampleTsMs) {
    if (!logitsNhwc6 || srcWidth <= 0 || srcHeight <= 0 || validW <= 0 || validH <= 0) return false;
    bool hasP = false, hasS = false;
    CropRect pBounds{}, sBounds{};
    int64_t prevSemMs = kTimeInvalid;
    uint64_t reqEpoch = 0;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        reqEpoch = auxEpoch_;
        hasP = hasLatestFaceBounds_;
        pBounds = latestFaceBounds_;
        hasS = hasLatestSecFaceBounds_;
        sBounds = latestSecFaceBounds_;
        prevSemMs = lastSemanticSubmitMs_;
    }

    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localOcc{};
    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localHair{};
    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localPerson{};
    {
        std::lock_guard<std::mutex> mlock(mapperMutex_);
        if (reqEpoch != mapperEpoch_) return false;
        if (prevSemMs != kTimeInvalid && safeAbsDiffMs(sampleTsMs, prevSemMs) > 800ULL) {
            faceParsingMapper_.reset();
        }
        if (!faceParsingMapper_.mapMulticlass6LogitsNhwcRegion(
                logitsNhwc6, srcWidth, srcHeight, padX, padY, validW, validH,
                localOcc.data(), localHair.data(), localPerson.data(),
                hasP ? &pBounds : nullptr, hasS ? &sBounds : nullptr)) {
            return false;
        }
    }
    const int outS = math::FaceParsingMapper::kOutSize;
    const float lowerOcc = hasP ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, pBounds) : 0.0f;
    const float secLowerOcc = hasS ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, sBounds) : 0.0f;
    restrictOccMaskToFaces(localOcc.data(), outS, hasP ? &pBounds : nullptr, hasS ? &sBounds : nullptr);

    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (reqEpoch != auxEpoch_) return false;
        stagedOccMask_ = localOcc;
        stagedParseHair_ = localHair;
        stagedParsePerson_ = localPerson;
        semanticOccActive_ = true;
        lastSemanticSubmitMs_ = sampleTsMs;
        stagedOccSize_ = outS;
        stagedOccTsMs_ = sampleTsMs;
        stagedLowerFaceOcc_ = lowerOcc;
        stagedSecLowerFaceOcc_ = secLowerOcc;
        stagedOccDirty_ = true;
        stagedParseHairDirty_ = true;
        stagedParseHairTsMs_ = sampleTsMs;
        stagedParsePersonDirty_ = true;
        stagedParsePersonTsMs_ = sampleTsMs;
    }
    return true;
}

bool LiveBeautyEngine::submitMulticlass6Planar(
    const float* const planes[6], int srcWidth, int srcHeight, int64_t sampleTsMs) {
    return submitMulticlass6PlanarRegion(planes, srcWidth, srcHeight, 0, 0, srcWidth, srcHeight, sampleTsMs);
}

bool LiveBeautyEngine::submitMulticlass6PlanarRegion(
    const float* const planes[6],
    int srcWidth, int srcHeight,
    int padX, int padY, int validW, int validH,
    int64_t sampleTsMs,
    uint64_t expectedAuxEpoch) {
    if (!planes || srcWidth <= 0 || srcHeight <= 0 || validW <= 0 || validH <= 0) return false;
    bool hasP = false, hasS = false;
    CropRect pBounds{}, sBounds{};
    int64_t prevSemMs = kTimeInvalid;
    uint64_t reqEpoch = 0;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (expectedAuxEpoch != UINT64_MAX && auxEpoch_ != expectedAuxEpoch) return false;
        reqEpoch = auxEpoch_;
        hasP = hasLatestFaceBounds_;
        pBounds = latestFaceBounds_;
        hasS = hasLatestSecFaceBounds_;
        sBounds = latestSecFaceBounds_;
        prevSemMs = lastSemanticSubmitMs_;
    }

    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localOcc{};
    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localHair{};
    std::array<uint8_t, math::FaceParsingMapper::kOutPixels> localPerson{};
    {
        std::lock_guard<std::mutex> mlock(mapperMutex_);
        if (reqEpoch != mapperEpoch_) return false;
        if (prevSemMs != kTimeInvalid && safeAbsDiffMs(sampleTsMs, prevSemMs) > 800ULL) {
            faceParsingMapper_.reset();
        }
        if (!faceParsingMapper_.mapMulticlass6PlanarProbabilitiesRegion(
                planes, srcWidth, srcHeight, padX, padY, validW, validH,
                localOcc.data(), localHair.data(), localPerson.data(),
                hasP ? &pBounds : nullptr, hasS ? &sBounds : nullptr)) {
            return false;
        }
    }
    const int outS = math::FaceParsingMapper::kOutSize;
    const float lowerOcc = hasP ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, pBounds) : 0.0f;
    const float secLowerOcc = hasS ? math::FaceParsingMapper::estimateLowerFaceOcclusion(localOcc.data(), outS, sBounds) : 0.0f;
    restrictOccMaskToFaces(localOcc.data(), outS, hasP ? &pBounds : nullptr, hasS ? &sBounds : nullptr);

    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (reqEpoch != auxEpoch_) return false;
        stagedOccMask_ = localOcc;
        stagedParseHair_ = localHair;
        stagedParsePerson_ = localPerson;
        semanticOccActive_ = true;
        lastSemanticSubmitMs_ = sampleTsMs;
        stagedOccSize_ = outS;
        stagedOccTsMs_ = sampleTsMs;
        stagedLowerFaceOcc_ = lowerOcc;
        stagedSecLowerFaceOcc_ = secLowerOcc;
        stagedOccDirty_ = true;
        stagedParseHairDirty_ = true;
        stagedParseHairTsMs_ = sampleTsMs;
        stagedParsePersonDirty_ = true;
        stagedParsePersonTsMs_ = sampleTsMs;
    }
    return true;
}

void LiveBeautyEngine::triggerGesture(
    math::GestureType gesture, float normX, float normY, int64_t nowMs) {
    std::lock_guard<std::mutex> lock(auxMutex_);
    if (gesture == math::GestureType::kNone || nowMs == kTimeInvalid) return;
    particleSolver_.triggerBurst(gesture, normX, normY, nowMs);
    activeGesture_ = gesture;
    activeGestureStartMs_ = nowMs;
    constexpr int64_t kGestureDurMs = 1200;
    activeGestureUntilMs_ = (nowMs > std::numeric_limits<int64_t>::max() - kGestureDurMs)
        ? std::numeric_limits<int64_t>::max()
        : (nowMs + kGestureDurMs);
}

void LiveBeautyEngine::setHandShieldCoords(
    float hand0X, float hand0Y, float hand1X, float hand1Y) {
    std::lock_guard<std::mutex> lock(auxMutex_);
    const bool h0Valid = (hand0X >= 0.0f && hand0X <= 1.0f && hand0Y >= 0.0f && hand0Y <= 1.0f);
    const bool h1Valid = (hand1X >= 0.0f && hand1X <= 1.0f && hand1Y >= 0.0f && hand1Y <= 1.0f);
    handShieldCoords_ = {
        h0Valid ? hand0X : -10.0f,
        h0Valid ? (1.0f - hand0Y) : -10.0f,
        h1Valid ? hand1X : -10.0f,
        h1Valid ? (1.0f - hand1Y) : -10.0f,
    };
}

bool LiveBeautyEngine::submitNeuralResidualTensor(
    const float* tensorNchw,
    int channels,
    int srcWidth,
    int srcHeight,
    const CropRect& roiRect,
    float strength) {
    std::lock_guard<std::mutex> lock(auxMutex_);
    const float clamped = detail::clampf(strength, 0.0f, 1.0f);
    if (clamped <= 0.01f) {
        stagedResidualActive_ = false;
        stagedResidualIsExternal_ = false;
        stagedResidualStrength_ = 0.0f;
        stagedResidualDirty_ = true;
        return true;
    }
    if (!math::NeuralSkinResidualAdapter::packExternalTensorNchw(
            tensorNchw, channels, srcWidth, srcHeight, stagedResidualRgba_.data())) {
        return false;
    }
    stagedResidualActive_ = true;
    stagedResidualIsExternal_ = true;
    stagedResidualRect_ = roiRect;
    stagedResidualStrength_ = clamped;
    stagedResidualDirty_ = true;
    return true;
}

bool LiveBeautyEngine::submitFaceLandmarks(
    int64_t sampleTsMs, const float* mpXy, int pointCount,
    int frameWidth, int frameHeight, int64_t receivedMs) {
    math::MultiFaceTracker::RawFaceInput raw{mpXy, pointCount};
    return submitMultiFaceLandmarks(sampleTsMs, &raw, 1, frameWidth, frameHeight, receivedMs) > 0;
}

int LiveBeautyEngine::submitMultiFaceLandmarks(
    int64_t sampleTsMs, const math::MultiFaceTracker::RawFaceInput* faces, int faceCount,
    int frameWidth, int frameHeight, int64_t receivedMs) {
    if (frameWidth <= 0 || frameHeight <= 0) return 0;
    const float aspect = static_cast<float>(frameWidth) / static_cast<float>(frameHeight);
    if (frameWidth != lastWidth_ || frameHeight != lastHeight_) {
        faces_.setAspect(aspect);
        lastWidth_ = frameWidth;
        lastHeight_ = frameHeight;
    }

    const int effLoadLevel = std::max(governor_.level(), hostLoadLevel_.load(std::memory_order_relaxed));
    const int tierDownshiftLoad = (effLoadLevel >= 2 && loadFades_.face() > 1e-3f) ? 1 : effLoadLevel;
    const auto tierCaps = math::DeviceTierPolicy::resolve(config_.performanceTier, hardwareTier_, tierDownshiftLoad);
    const int effectiveMaxFaces = std::min(
        std::clamp(config_.maxFaces, 1, math::MultiFaceTracker::kMaxFaces), tierCaps.maxFacesCap);
    const int cappedCount = std::min(faceCount, effectiveMaxFaces);
    float cx = 0.0f, cy = 0.0f, fw = 0.0f;
    const int valid = faces_.submitFaces(
        sampleTsMs, faces, cappedCount, frameWidth, frameHeight, receivedMs, &cx, &cy, &fw, effectiveMaxFaces);
    if (valid > 0 && fw > 0.0f && faces && faceCount > 0) {
        // Select the raw input closest to primary slot(0)'s top-down center (cx, 1 - cy)
        const float targetTopDownCy = 1.0f - cy;
        int bestIdx = -1;
        float bestDist2 = 1e9f;
        for (int i = 0; i < cappedCount; ++i) {
            if (!faces[i].mpXy || faces[i].pointCount < 468) continue;
            CropRect cand{};
            if (!math::FaceOcclusionSolver::boundsFromLandmarks(faces[i].mpXy, faces[i].pointCount, cand)) continue;
            const float candCx = cand.left + 0.5f * cand.width;
            const float candCy = cand.top + 0.5f * cand.height;
            const float d2 = (candCx - cx) * (candCx - cx) + (candCy - targetTopDownCy) * (candCy - targetTopDownCy);
            if (d2 < bestDist2) {
                bestDist2 = d2;
                bestIdx = i;
            }
        }
        if (bestIdx >= 0) {
            CropRect fb{};
            float roll = 0.0f;
            if (math::FaceOcclusionSolver::boundsFromLandmarks(
                    faces[bestIdx].mpXy, faces[bestIdx].pointCount, fb, &roll, aspect)) {
                std::lock_guard<std::mutex> lock(auxMutex_);
                latestFaceBounds_ = fb;
                latestFaceRollRad_ = roll;
                hasLatestFaceBounds_ = true;
            }
            // Track secondary face bounds independently for dual-face lower-face occlusion gating
            bool foundSec = false;
            CropRect secFb{};
            for (int i = 0; i < cappedCount; ++i) {
                if (i == bestIdx || !faces[i].mpXy || faces[i].pointCount < 468) continue;
                if (math::FaceOcclusionSolver::boundsFromLandmarks(faces[i].mpXy, faces[i].pointCount, secFb, nullptr, aspect)) {
                    foundSec = true;
                    break;
                }
            }
            std::lock_guard<std::mutex> lock(auxMutex_);
            hasLatestSecFaceBounds_ = foundSec;
            if (foundSec) latestSecFaceBounds_ = secFb;
        }
    } else if (valid > 0 && fw <= 0.0f) {
        // v3.9.12 (#13): Primary slot 0 was not assigned in this submission (only secondary face present):
        // clear stale primary bounds AND refresh secondary face bounds for occlusion gating.
        bool foundSec = false;
        CropRect secFb{};
        for (int i = 0; i < cappedCount; ++i) {
            if (!faces[i].mpXy || faces[i].pointCount < 468) continue;
            if (math::FaceOcclusionSolver::boundsFromLandmarks(faces[i].mpXy, faces[i].pointCount, secFb, nullptr, aspect)) {
                foundSec = true;
                break;
            }
        }
        std::lock_guard<std::mutex> lock(auxMutex_);
        hasLatestFaceBounds_ = false;
        latestFaceRollRad_ = 0.0f;
        hasLatestSecFaceBounds_ = foundSec;
        if (foundSec) latestSecFaceBounds_ = secFb;
    } else if (valid == 0) {
        std::lock_guard<std::mutex> lock(auxMutex_);
        hasLatestFaceBounds_ = false;
        hasLatestSecFaceBounds_ = false;
        latestFaceRollRad_ = 0.0f;
        expressionBus_.update(nullptr);
    }
    if (valid > 0 && fw > 0.0f && cappedCount == 1) {
        roiSelector_.onFace(cx, cy, fw, sampleTsMs, receivedMs);
    } else if (valid == 0 || cappedCount > 1) {
        // Multi-face mode uses full frame so secondary faces outside primary ROI remain visible
        roiSelector_.onMiss();
    }
    return valid;
}

void LiveBeautyEngine::submitFaceMiss(int64_t sampleTsMs) {
    faces_.submitAllMiss(sampleTsMs);
    roiSelector_.onMiss();
    std::lock_guard<std::mutex> lock(auxMutex_);
    hasLatestFaceBounds_ = false;
    hasLatestSecFaceBounds_ = false;
    stagedLowerFaceOcc_ = 0.0f;
    stagedSecLowerFaceOcc_ = 0.0f;
    expressionBus_.update(nullptr);
}

bool LiveBeautyEngine::submitBodyPose(
    int64_t sampleTsMs, const math::PoseLandmark* pose33, int count,
    int frameWidth, int frameHeight) {
    if (frameWidth <= 0 || frameHeight <= 0) return false;
    const float aspect = static_cast<float>(frameWidth) / static_cast<float>(frameHeight);
    math::BodyGeometry bg{};
    if (!math::BodyGeometry::fromPose(pose33, count, aspect, bg)) {
        hasPendingBody_ = false;
        return false;
    }
    bg.toState(pendingBodyState_.data());
    pendingBodyVis_ = bg.visibility;
    pendingKneeVis_ = bg.kneeVisibility;
    pendingBodyTs_ = sampleTsMs;
    hasPendingBody_ = true;
    return true;
}

void LiveBeautyEngine::submitBodyMiss(int64_t /*sampleTsMs*/) {
    hasPendingBody_ = false;
    pendingBodyVis_ = 0.0f;
    pendingKneeVis_ = 0.0f;
}

CropRect LiveBeautyEngine::selectFaceRoi(int frameWidth, int frameHeight, int64_t nowMs) {
    if (config_.maxFaces >= 2) return CropRect::full();
    if (cameraShaking_.load(std::memory_order_relaxed)) {
        return CropRect::full();
    }
    if (faces_.slot(0).speed() > 1.15f) {
        roiSelector_.onMiss();
        return CropRect::full();
    }
    return roiSelector_.select(frameWidth, frameHeight, nowMs);
}

rhi::TextureId LiveBeautyEngine::processFrame(
    rhi::TextureId inputTexture,
    int width, int height,
    int64_t frameTimestampMs,
    int64_t nowMs,
    rhi::TextureId personMaskTex,
    float lightLuma,
    float bitrateRatio,
    rhi::TextureId hairMaskTex,
    int64_t hairMaskStampMs,
    rhi::RenderTargetId outputRt) {
    if (width <= 0 || height <= 0 || inputTexture == rhi::kInvalidTexture) return inputTexture;
    const float aspect = static_cast<float>(width) / static_cast<float>(height);
    if (width != lastWidth_ || height != lastHeight_) {
        faces_.setAspect(aspect);
        lastWidth_ = width;
        lastHeight_ = height;
    }

    // Smooth ambient RGB damping (tau = 4000ms) prevents sudden WB flicker when moving across lamps.
    if (lastAmbientNowMs_ != kTimeInvalid && nowMs > lastAmbientNowMs_) {
        const float dtAmb = static_cast<float>(std::min<int64_t>(nowMs - lastAmbientNowMs_, 500));
        const float aAmb = 1.0f - std::exp(-dtAmb / 4000.0f);
        ambientRgb_.x += aAmb * (targetAmbientRgb_.x - ambientRgb_.x);
        ambientRgb_.y += aAmb * (targetAmbientRgb_.y - ambientRgb_.y);
        ambientRgb_.z += aAmb * (targetAmbientRgb_.z - ambientRgb_.z);
    } else {
        ambientRgb_ = targetAmbientRgb_;
    }
    lastAmbientNowMs_ = nowMs;

    const auto t0 = std::chrono::steady_clock::now();
    const int effLoadLevel = std::max(governor_.level(), hostLoadLevel_.load(std::memory_order_relaxed));
    loadFades_.update(effLoadLevel, nowMs);
    // v3.9.8 (Task 2.3): Defer L2 Standard -> Lite capability shutoff until loadFades_.face() ramps to 0
    // so relight3d / matteRefine / blemishHeal / ar3d / dual-face fade smoothly instead of hard-cutting in 1 frame.
    const int tierDownshiftLoad = (effLoadLevel >= 2 && loadFades_.face() > 1e-3f) ? 1 : effLoadLevel;
    const math::TierCapabilities tierCaps =
        math::DeviceTierPolicy::resolve(config_.performanceTier, hardwareTier_, tierDownshiftLoad);
    const math::PerformanceTier resolvedTier = tierCaps.resolvedTier;

    // Sync staged C++17 + NEON occlusion, multiclass parsing, particles & residual maps onto GPU RHI textures
    math::ExpressionReaction exprReaction{};
    math::GestureType activeGesture = math::GestureType::kNone;
    Vec4 handShield{-10.0f, -10.0f, -10.0f, -10.0f};
    int particleQuads = 0;
    bool faceBoundsAlive = false;
    bool secFaceBoundsAlive = false;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        exprReaction = expressionBus_.latest();
        faceBoundsAlive = hasLatestFaceBounds_;
        secFaceBoundsAlive = hasLatestSecFaceBounds_;
        handShield = handShieldCoords_;
        if (activeGestureUntilMs_ != kTimeInvalid && nowMs != kTimeInvalid) {
            if (activeGestureStartMs_ != kTimeInvalid && nowMs < activeGestureStartMs_) {
                // v3.9.15 (#13): Clear stale/other-domain gesture on clock jump backwards.
                if (safeAbsDiffMs(activeGestureStartMs_, nowMs) > 1000ULL) {
                    activeGesture_ = math::GestureType::kNone;
                    activeGestureStartMs_ = kTimeInvalid;
                    activeGestureUntilMs_ = kTimeInvalid;
                }
            } else if (nowMs <= activeGestureUntilMs_) {
                activeGesture = activeGesture_;
            } else {
                activeGesture_ = math::GestureType::kNone;
                activeGestureStartMs_ = kTimeInvalid;
                activeGestureUntilMs_ = kTimeInvalid;
            }
        }
        if (config_.enabled && !config_.compareOriginal && nowMs != kTimeInvalid &&
            particleSolver_.hasActiveParticles(nowMs)) {
            particleQuads = particleSolver_.buildBatch(nowMs, aspect, particleVerts_.data());
        } else if (nowMs != kTimeInvalid) {
            // Reap expired or clock-jumped particles so they don't linger in the pool.
            particleSolver_.buildBatch(nowMs, aspect, nullptr);
        }
        if (stagedOccDirty_) {
            stagedOccDirty_ = false;
            const int occS = stagedOccSize_;
            if (autoOccTex_ != rhi::kInvalidTexture && autoOccTexSize_ != occS) {
                device_.destroyTexture(autoOccTex_);
                autoOccTex_ = rhi::kInvalidTexture;
            }
            if (autoOccTex_ == rhi::kInvalidTexture) {
                autoOccTex_ = device_.createTexture2D(occS, occS, rhi::TextureFormat::kR8, stagedOccMask_.data());
                autoOccTexSize_ = occS;
            } else {
                device_.updateTexture2D(autoOccTex_, occS, occS, rhi::TextureFormat::kR8, stagedOccMask_.data());
            }
            autoOccValid_ = (autoOccTex_ != rhi::kInvalidTexture);
            autoOccTsMs_ = stagedOccTsMs_;
            lowerFaceOcc_ = stagedLowerFaceOcc_;
            secLowerFaceOcc_ = stagedSecLowerFaceOcc_;
        }
        if (stagedParseHairDirty_) {
            stagedParseHairDirty_ = false;
            constexpr int kHairS = math::FaceParsingMapper::kOutSize;
            if (autoParseHairTex_ == rhi::kInvalidTexture) {
                autoParseHairTex_ = device_.createTexture2D(kHairS, kHairS, rhi::TextureFormat::kR8, stagedParseHair_.data());
            } else {
                device_.updateTexture2D(autoParseHairTex_, kHairS, kHairS, rhi::TextureFormat::kR8, stagedParseHair_.data());
            }
            autoParseHairValid_ = (autoParseHairTex_ != rhi::kInvalidTexture);
            autoParseHairTsMs_ = stagedParseHairTsMs_;
        }
        if (stagedParsePersonDirty_) {
            stagedParsePersonDirty_ = false;
            constexpr int kPerS = math::FaceParsingMapper::kOutSize;
            if (autoParsePersonTex_ == rhi::kInvalidTexture) {
                autoParsePersonTex_ = device_.createTexture2D(kPerS, kPerS, rhi::TextureFormat::kR8, stagedParsePerson_.data());
            } else {
                device_.updateTexture2D(autoParsePersonTex_, kPerS, kPerS, rhi::TextureFormat::kR8, stagedParsePerson_.data());
            }
            autoParsePersonValid_ = (autoParsePersonTex_ != rhi::kInvalidTexture);
            autoParsePersonTsMs_ = stagedParsePersonTsMs_;
            hasAutoParsePersonPose_ = false;
        }
        if (stagedResidualDirty_) {
            stagedResidualDirty_ = false;
            if (stagedResidualActive_) {
                constexpr int kResS = math::FaceRoiResidualSolver::kRoiSize;
                if (autoResidualTex_ == rhi::kInvalidTexture) {
                    autoResidualTex_ = device_.createTexture2D(kResS, kResS, rhi::TextureFormat::kRgba8, stagedResidualRgba_.data());
                } else {
                    device_.updateTexture2D(autoResidualTex_, kResS, kResS, rhi::TextureFormat::kRgba8, stagedResidualRgba_.data());
                }
                autoResidualRect_ = stagedResidualRect_;
                autoResidualStrength_ = stagedResidualStrength_;
                autoResidualIsExternal_ = stagedResidualIsExternal_;
            } else {
                autoResidualStrength_ = 0.0f;
                autoResidualIsExternal_ = false;
            }
        }
    }

    // v3.9.12 (#15): Evaluate trigger-gated stickers/AR3D and residual load fading BEFORE pushing FrameDelayRing
    // so dormant trigger bundles don't pay ring copies or misreport displayedTimestampMs on bypass frames.
    std::array<math::StickerLayerConfig, math::kMaxStickerLayers> modulatedStickers = stickers_;
    bool hasActiveSticker = false;
    for (int i = 0; i < stickerCount_; ++i) {
        if (!modulatedStickers[i].enabled) continue;
        if (stickerTriggers_[i] != bundle::BundleTriggerRule::kAlways) {
            const float gain = bundle::EffectBundleParser::evaluateTriggerGain(
                stickerTriggers_[i], exprReaction, activeGesture);
            modulatedStickers[i].opacity *= gain;
            if (modulatedStickers[i].opacity <= 1e-4f) modulatedStickers[i].enabled = false;
        }
        if (modulatedStickers[i].enabled && modulatedStickers[i].texture != rhi::kInvalidTexture &&
            modulatedStickers[i].opacity > 1e-4f) {
            hasActiveSticker = true;
        }
    }

    std::array<math::Ar3dAccessoryConfig, math::kMaxAr3dLayers> modulatedAr3d{};
    bool hasActiveAr3d = false;
    for (int i = 0; i < ar3dCount_; ++i) {
        const auto& src = ar3dAccessories_[i];
        auto& dst = modulatedAr3d[i];
        dst.enabled = src.enabled;
        dst.anchor = src.anchor;
        dst.meshPreset = src.meshPreset;
        dst.texture = src.texture;
        dst.scale = src.scale;
        dst.offsetX = src.offsetX;
        dst.offsetY = src.offsetY;
        dst.offsetZ = src.offsetZ;
        dst.yawOffsetRad = src.yawOffsetRad;
        dst.pitchOffsetRad = src.pitchOffsetRad;
        dst.rollOffsetRad = src.rollOffsetRad;
        dst.opacity = src.opacity;
        dst.textureAspect = src.textureAspect;
        dst.springStiffness = src.springStiffness;
        dst.springDamping = src.springDamping;
        dst.headOcclusion = src.headOcclusion;
        dst.customVertices = !src.ownedVertices.empty() ? src.ownedVertices.data() : src.customVertices;
        dst.customVertexCount = !src.ownedVertices.empty() ? static_cast<int>(src.ownedVertices.size()) : src.customVertexCount;
        dst.customIndices = !src.ownedIndices.empty() ? src.ownedIndices.data() : src.customIndices;
        dst.customIndexCount = !src.ownedIndices.empty() ? static_cast<int>(src.ownedIndices.size()) : src.customIndexCount;
        dst.customMeshGeneration = src.customMeshGeneration;
        if (!dst.enabled) continue;
        if (ar3dTriggers_[i] != bundle::BundleTriggerRule::kAlways) {
            const float gain = bundle::EffectBundleParser::evaluateTriggerGain(
                ar3dTriggers_[i], exprReaction, activeGesture);
            dst.opacity *= gain;
            if (dst.opacity <= 1e-4f) {
                dst.enabled = false;
                continue;
            }
        }
        if (expressionReactive_) {
            dst.scale *= exprReaction.scaleMultiplier;
            dst.offsetY += exprReaction.offsetYBoost;
            dst.opacity = detail::clampf(dst.opacity * exprReaction.opacityBoost, 0.0f, 1.0f);
        }
        if (dst.enabled && dst.texture != rhi::kInvalidTexture && dst.opacity > 1e-4f) {
            hasActiveAr3d = true;
        }
    }

    const float resLoadKeep = loadFades_.body();
    const bool hasAnyPotentialResidual =
        (aiResidualTex_ != rhi::kInvalidTexture && aiResidualStrength_ * resLoadKeep > 1e-4f) ||
        (autoResidualIsExternal_ && autoResidualTex_ != rhi::kInvalidTexture && autoResidualStrength_ * resLoadKeep > 1e-4f) ||
        (config_.blemishRemove > 0.05f && faceBoundsAlive && autoResidualTex_ != rhi::kInvalidTexture &&
         autoResidualStrength_ * resLoadKeep > 1e-4f);

    const bool processing = config_.isProcessing() ||
        (config_.enabled && !config_.compareOriginal &&
         (hasActiveSticker || hasActiveAr3d || particleQuads > 0 || hasAnyPotentialResidual));

    // Optional cross-backend FrameDelayRing (0..4 frames; aligns displayed camera frame with async MediaPipe landmarks)
    rhi::TextureId displayTex = inputTexture;
    int64_t displayTsMs = frameTimestampMs;
    const int delayFrames = processing ? std::clamp(config_.frameDelayFrames, 0, 4) : 0;
    if (delayFrames > 0) {
        pipeline_.pushFrameDelay(inputTexture, frameTimestampMs, delayFrames, width, height, displayTex, displayTsMs);
    } else {
        pipeline_.resetFrameDelay();
    }

    faces_.update(nowMs, displayTsMs);
    const int effectiveMaxFaces = std::min(config_.maxFaces, tierCaps.maxFacesCap);
    if (effectiveMaxFaces < 2) {
        faces_.promoteSecondaryIfPrimaryEmpty();
    }
    auto& primaryTl = faces_.slot(0);
    const uint64_t promoCount = faces_.promotionCount();
    if (primaryTl.runId() != deformerRunId_ || promoCount != deformerPromotionCount_) {
        deformerRunId_ = primaryTl.runId();
        deformerPromotionCount_ = promoCount;
        pipeline_.resetDeformerTemporal();
    }
    const float* state41 = primaryTl.at(displayTsMs);
    const float* dilatedState41 = (state41 != nullptr)
        ? primaryTl.dilate(state41, dilatedState_.data())
        : nullptr;
    math::FaceTimeline::SmoothedMeshView meshView{};
    const bool hasMesh = primaryTl.meshAt(displayTsMs, meshView);
    if (hasMesh) {
        guidedSpread_.update(meshView.faceWidth() * static_cast<float>(width));
    }

    // Optional secondary face (slot 1), gated by resolved hardware tier
    auto& secondaryTl = faces_.slot(1);
    const float* secState41 = (effectiveMaxFaces >= 2) ? secondaryTl.at(displayTsMs) : nullptr;
    math::FaceTimeline::SmoothedMeshView secMeshView{};
    const bool hasSecMesh = (effectiveMaxFaces >= 2) && secondaryTl.meshAt(displayTsMs, secMeshView);

    // Stale body pose timeout (>400ms without fresh pose -> fade out body warp cleanly)
    if (hasPendingBody_ && pendingBodyTs_ != kTimeInvalid &&
        (frameTimestampMs == kTimeInvalid ||
         (frameTimestampMs > pendingBodyTs_ && safeAbsDiffMs(frameTimestampMs, pendingBodyTs_) > 400ULL))) {
        hasPendingBody_ = false;
    }
    const float* bodyState = bodySmoother_.update(
        hasPendingBody_ ? pendingBodyState_.data() : nullptr, pendingBodyTs_, nowMs,
        pendingBodyVis_, pendingKneeVis_, displayTsMs);

    // Hair semantic temporal gate & rigid head-motion compensation affine (using aligned displayTsMs).
    // v3.9.9 (seg-10): Bind internal 6-class autoParseHairTex_ for BOTH hair dye/shine AND background blur
    // (so Android can skip running legacy 512^2 CPU HairSegmenter alongside healthy multiclass). When only
    // blur is active (no dye/shine), hairLoadKeep stays on loadFades_.body() and hairBlurOnlyGuard activates
    // strict outside-face protection so 11Hz INT8 hairline fluctuations never punch forehead holes.
    const bool wantHairStyle = config_.enabled && !config_.compareOriginal &&
                               (config_.hairDye > 1e-4f || config_.hairShine > 1e-4f);
    const bool wantAutoHairForBlur = config_.enabled && !config_.compareOriginal &&
                                     config_.backgroundBlur > 1e-4f &&
                                     config_.backgroundMode != BackgroundMode::kVirtualImage &&
                                     config_.backgroundMode != BackgroundMode::kVirtualBlur &&
                                     config_.backgroundMode != BackgroundMode::kChromaKey;
    const bool wantAutoHair = wantHairStyle || wantAutoHairForBlur;
    const rhi::TextureId resolvedHairTex = (hairMaskTex != rhi::kInvalidTexture)
        ? hairMaskTex
        : ((autoParseHairValid_ && wantAutoHair) ? autoParseHairTex_ : rhi::kInvalidTexture);
    const int64_t resolvedHairStampArg = (hairMaskTex != rhi::kInvalidTexture) ? hairMaskStampMs : autoParseHairTsMs_;
    const bool hasHairTex = (resolvedHairTex != rhi::kInvalidTexture);
    const int64_t effHairStamp = (resolvedHairStampArg != kTimeInvalid) ? resolvedHairStampArg : displayTsMs;
    // Active hair dye / shine is a core user-visible feature (not optional body warp): follow loadFades_.smooth()
    // so mild thermal loadLevel == 1 never silently switches hair coloring off.
    const float hairLoadKeep = wantHairStyle ? loadFades_.smooth() : loadFades_.body();
    const float hairLevel = hairGate_.update(
        hasHairTex, effHairStamp, displayTsMs,
        hairLoadKeep, primaryTl.latest(), primaryTl.missSince(), nowMs);
    const float neckWeight = (bodyState != nullptr && config_.neckLengthen > 0.0f) ? bodySmoother_.presence() : 0.0f;
    const float hairShown = hasHairTex ? hairGate_.shown(neckWeight) : 0.0f;
    const float hairBgShown = hasHairTex ? hairLevel : 0.0f;

    const bool shaking = cameraShaking_.load(std::memory_order_relaxed);
    if (shaking) {
        pipeline_.resetPixelTemporal();
    }
    const float shakeGate = shaking ? 0.0f : 1.0f;

    auto computePoseAffineFor = [&](const math::FaceTimeline& tl, const float* st41, int64_t stamp,
                                    std::array<float, math::HairMaskTuning::kAffineSize>& outAff) -> bool {
        math::HairMaskTuning::identity(outAff.data());
        if (st41 == nullptr || stamp == kTimeInvalid) return true;
        float poseDisplay[math::HairMaskTuning::kPoseSize];
        for (int i = 0; i < math::HairMaskTuning::kPoseSize; ++i) {
            poseDisplay[i] = st41[22 + i];
        }
        float poseMask[math::HairMaskTuning::kPoseSize];
        const int64_t newest = tl.latest();
        bool hasMaskPose = false;
        if (newest != kTimeInvalid) {
            if (stamp <= newest) {
                hasMaskPose = tl.poseAt(stamp, poseMask);
            } else if (tl.poseAt(newest, poseMask)) {
                if (displayTsMs > newest) {
                    const float g = std::min(1.0f,
                        static_cast<float>(stamp - newest) / static_cast<float>(displayTsMs - newest));
                    for (int i = 0; i < math::HairMaskTuning::kPoseSize; ++i) {
                        poseMask[i] += g * (poseDisplay[i] - poseMask[i]);
                    }
                }
                hasMaskPose = true;
            }
        }
        if (hasMaskPose) {
            return math::HairMaskTuning::affine(poseMask, poseDisplay, aspect, outAff.data());
        }
        return (newest == kTimeInvalid);
    };

    std::array<float, math::HairMaskTuning::kAffineSize> hairAffine{};
    math::HairMaskTuning::identity(hairAffine.data());
    bool hairAffineValid = true;
    if (hasHairTex && hairLevel > 1e-4f) {
        hairAffineValid = computePoseAffineFor(primaryTl, state41, effHairStamp, hairAffine);
    }

    std::array<float, math::HairMaskTuning::kAffineSize> occAffine{};
    math::HairMaskTuning::identity(occAffine.data());
    bool occAffineValid = true;
    bool secOccAffineValid = true;
    if (autoOccValid_ && autoOccTex_ != rhi::kInvalidTexture && autoOccTsMs_ != kTimeInvalid) {
        if (hasMesh && !(hasSecMesh && effectiveMaxFaces >= 2)) {
            occAffineValid = computePoseAffineFor(primaryTl, state41, autoOccTsMs_, occAffine);
        } else if (!hasMesh && hasSecMesh && effectiveMaxFaces >= 2) {
            secOccAffineValid = computePoseAffineFor(secondaryTl, secState41, autoOccTsMs_, occAffine);
        } else if (hasMesh && hasSecMesh && effectiveMaxFaces >= 2) {
            // Dual-face active: check motion validity independently, keep screen-space identity affine for shared
            // occlusionMaskTex so primary head shift never displaces the secondary person's occlusion mask (#13).
            std::array<float, math::HairMaskTuning::kAffineSize> tmpAff{};
            occAffineValid = computePoseAffineFor(primaryTl, state41, autoOccTsMs_, tmpAff);
            secOccAffineValid = computePoseAffineFor(secondaryTl, secState41, autoOccTsMs_, tmpAff);
            math::HairMaskTuning::identity(occAffine.data());
        }
    }

    rhi::FrameInputs in{};
    in.inputTexture = displayTex;
    in.width = width;
    in.height = height;
    in.nowMs = nowMs;
    in.outputRt = outputRt;
    in.hasFaceState = (state41 != nullptr);
    in.faceState41 = state41;
    in.dilatedFaceState41 = dilatedState41;
    in.hasFaceMesh = hasMesh;
    in.landmarks478x2 = hasMesh ? meshView.landmarks : nullptr;
    in.faceMeta15 = hasMesh ? meshView.meta : nullptr;
    in.hasIris = hasMesh && meshView.hasIris;
    in.facePresence = primaryTl.presence();
    in.steadyFace = primaryTl.steadyFace();
    in.steadyEye = primaryTl.steadyEye();
    in.eyeMakeupKeep = primaryTl.eyeMakeupKeep();
    in.denoiseKeep = primaryTl.denoiseKeep() * shakeGate;

    const float asyncMaskKeep = hairAffineValid ? (in.denoiseKeep * shakeGate) : 0.0f;
    // Active hair styling and background hair merge already track live head motion via rigid hairAffine;
    // decouple both from the 16ms denoiseKeep_ micro-motion gate so slight head sway never flashes hair masks.
    const float hairMotionKeep = (hairAffineValid ? 1.0f : 0.0f) * shakeGate * in.steadyFace;
    // v3.9.8 (skin-d2 / seg-8): Tighter freshness window for background bokeh hair masks (240..420ms vs 420..650ms
    // for hair dye) prevents floating halos on fast head motion; in blurOnlyHair mode, keep strict high-confidence
    // outside-face hair guard active (0 forehead holes + dark hair protected from smoothing/whitening).
    const bool bgBlurActive = config_.backgroundBlur > 1e-4f &&
                              config_.backgroundMode != BackgroundMode::kVirtualImage &&
                              config_.backgroundMode != BackgroundMode::kVirtualBlur &&
                              config_.backgroundMode != BackgroundMode::kChromaKey;
    const float bgBlurFresh = (hasHairTex && bgBlurActive)
        ? math::HairMaskTuning::fresh(
              safeSignedDiffMsFloat(effHairStamp, displayTsMs),
              math::HairMaskTuning::kBgBlurFreshFullMs,
              static_cast<float>(math::HairMaskTuning::kBgBlurFreshMs))
        : 1.0f;
    const bool blurOnlyHair = !wantHairStyle && bgBlurActive;
    const float effHairShown = blurOnlyHair
        ? (hairShown * asyncMaskKeep * bgBlurFresh)
        : (hairShown * (wantHairStyle ? hairMotionKeep : asyncMaskKeep));
    const float effHairBgShown = hairBgShown * hairMotionKeep * bgBlurFresh;
    in.hairBlurOnlyGuard = blurOnlyHair;

    in.secondaryFace.hasState = (secState41 != nullptr);
    in.secondaryFace.state41 = secState41;
    in.secondaryFace.hasMesh = hasSecMesh;
    in.secondaryFace.landmarks478x2 = hasSecMesh ? secMeshView.landmarks : nullptr;
    in.secondaryFace.meta15 = hasSecMesh ? secMeshView.meta : nullptr;
    in.secondaryFace.hasIris = hasSecMesh && secMeshView.hasIris;
    in.secondaryFace.presence = (effectiveMaxFaces >= 2) ? secondaryTl.presence() : 0.0f;
    in.secondaryFace.steadyFace = secondaryTl.steadyFace();
    in.secondaryFace.steadyEye = secondaryTl.steadyEye();
    in.secondaryFace.eyeMakeupKeep = secondaryTl.eyeMakeupKeep();
    in.primaryPromotionCount = promoCount;

    std::array<float, math::BodyGeometry::kStateSize> faceFallbackBodyState{};
    const float* resolvedBodyState = bodyState;
    float resolvedBodyPresence = bodySmoother_.presence();
    if (!resolvedBodyState && config_.enabled && !config_.compareOriginal &&
        config_.hasBodyReshape() && hasMesh && meshView.landmarks != nullptr &&
        meshView.meta != nullptr && primaryTl.presence() > 0.20f) {
        if (meshView.yawWeight() > 0.20f && std::fabs(meshView.axisX()) > 0.70f) {
            const float chinX = meshView.landmarks[152 * 2];
            const float chinY = meshView.landmarks[152 * 2 + 1];
            const float fw = meshView.faceWidth();
            const float fh = meshView.faceHeight();
            if (std::isfinite(chinX) && std::isfinite(chinY) &&
                chinY >= 0.08f && fw >= 0.04f && fh >= 0.04f) {
                const float rx = meshView.axisX();
                const float ry = meshView.axisY();
                const float downMixX = 0.25f * ry;
                const float downMixY = 0.25f * (-rx) - 0.75f;
                const float dLen = std::hypot(downMixX, downMixY);
                if (dLen > 1e-4f) {
                    const float ax = downMixX / dLen;
                    const float ay = downMixY / dLen;
                    const float half = detail::clampf(1.22f * fw, 0.08f, 0.55f);
                    const float torso = detail::clampf(2.90f * half, 0.22f, 1.35f);
                    const float shMx = chinX + ax * (0.50f * fh);
                    const float shMy = chinY / aspect + ay * (0.50f * fh);
                    const float hipMx = shMx + ax * torso;
                    const float hipMy = shMy + ay * torso;
                    faceFallbackBodyState = {hipMx, hipMy * aspect, ax, ay, torso, half, 0.0f};
                    resolvedBodyState = faceFallbackBodyState.data();
                    resolvedBodyPresence = primaryTl.presence() * detail::smoothstep(0.08f, 0.20f, chinY);
                }
            }
        }
    }
    in.hasBody = (resolvedBodyState != nullptr);
    in.bodyState7 = resolvedBodyState;
    in.bodyPresence = resolvedBodyPresence;
    in.handShieldCoords = handShield;
    const bool bgMaskNeeded = config_.enabled && !config_.compareOriginal &&
        ((config_.backgroundMode == BackgroundMode::kVirtualImage ||
          config_.backgroundMode == BackgroundMode::kVirtualBlur) ||
         config_.backgroundBlur > 1e-4f);
    if (autoParsePersonValid_ && autoParsePersonTsMs_ != kTimeInvalid &&
        safeAbsDiffMs(displayTsMs, autoParsePersonTsMs_) > 800ULL) {
        autoParsePersonValid_ = false;
        hasAutoParsePersonPose_ = false;
    }
    in.personMaskTex = (personMaskTex != rhi::kInvalidTexture)
        ? personMaskTex
        : ((autoParsePersonValid_ && (bgMaskNeeded || shakeGate > 0.5f))
            ? autoParsePersonTex_
            : rhi::kInvalidTexture);
    math::HairMaskTuning::identity(in.personAffine.data());
    in.hasPersonAffine = false;
    in.personPriorMotionKeep = 1.0f;
    if (in.personMaskTex == autoParsePersonTex_ &&
        autoParsePersonValid_ &&
        autoParsePersonTex_ != rhi::kInvalidTexture &&
        autoParsePersonTsMs_ != kTimeInvalid) {
        if (hasMesh && !(hasSecMesh && effectiveMaxFaces >= 2)) {
            bool personAffValid = true;
            if (state41 != nullptr) {
                const int64_t newest = primaryTl.latest();
                if (!hasAutoParsePersonPose_ && newest != kTimeInvalid && autoParsePersonTsMs_ <= newest) {
                    std::array<float, math::HairMaskTuning::kPoseSize> stampPose{};
                    if (primaryTl.poseAt(autoParsePersonTsMs_, stampPose.data())) {
                        autoParsePersonPose_ = stampPose;
                        hasAutoParsePersonPose_ = true;
                    }
                }
                if (hasAutoParsePersonPose_) {
                    float poseDisplay[math::HairMaskTuning::kPoseSize];
                    for (int i = 0; i < math::HairMaskTuning::kPoseSize; ++i) {
                        poseDisplay[i] = state41[22 + i];
                    }
                    personAffValid = math::HairMaskTuning::affine(
                        autoParsePersonPose_.data(), poseDisplay, aspect, in.personAffine.data());
                } else {
                    personAffValid = computePoseAffineFor(primaryTl, state41, autoParsePersonTsMs_, in.personAffine);
                }
            }
            in.hasPersonAffine = personAffValid;
            if (!personAffValid && !bgMaskNeeded) {
                in.personPriorMotionKeep = 0.0f;
            }
        } else if (!hasMesh && hasSecMesh && effectiveMaxFaces >= 2) {
            const bool personAffValid = computePoseAffineFor(secondaryTl, secState41, autoParsePersonTsMs_, in.personAffine);
            in.hasPersonAffine = personAffValid;
            if (!personAffValid && !bgMaskNeeded) {
                in.personPriorMotionKeep = 0.0f;
            }
        } else if (hasMesh && hasSecMesh && effectiveMaxFaces >= 2) {
            std::array<float, math::HairMaskTuning::kAffineSize> tmpAff{};
            const bool priValid = computePoseAffineFor(primaryTl, state41, autoParsePersonTsMs_, tmpAff);
            const bool secValid = computePoseAffineFor(secondaryTl, secState41, autoParsePersonTsMs_, tmpAff);
            math::HairMaskTuning::identity(in.personAffine.data());
            in.hasPersonAffine = false;
            if ((!priValid || !secValid) && !bgMaskNeeded) {
                in.personPriorMotionKeep = 0.0f;
            }
        }
    }
    in.hairMaskTex = (effHairShown > 1e-4f || effHairBgShown > 1e-4f) ? resolvedHairTex : rhi::kInvalidTexture;
    bool semanticOccAlive = false;
    {
        std::lock_guard<std::mutex> lock(auxMutex_);
        if (semanticOccActive_ && lastSemanticSubmitMs_ != kTimeInvalid &&
            safeAbsDiffMs(displayTsMs, lastSemanticSubmitMs_) > 800ULL) {
            // Multiclass stopped arriving (>800ms): yield cleanly back to fallback occlusionSolver_
            // and clear secondary-face occlusion state (v3.9.5 segmentation-c2).
            semanticOccActive_ = false;
            stagedSecLowerFaceOcc_ = 0.0f;
            secLowerFaceOcc_ = 0.0f;
        }
        semanticOccAlive = semanticOccActive_;
    }
    const bool wantMakeupOcc = config_.enabled && !config_.compareOriginal && config_.hasMakeup();
    const bool wantLowerOccGate = config_.enabled && !config_.compareOriginal &&
                                  (config_.hasMakeup() || config_.teethWhiten > 1e-4f);
    if (occlusionMaskTex_ != rhi::kInvalidTexture) {
        in.occlusionMaskTex = occlusionMaskTex_;
        in.occlusionShown = 1.0f;
    } else if (wantLowerOccGate && autoOccValid_ && autoOccTex_ != rhi::kInvalidTexture) {
        const float occFresh = (autoOccTsMs_ != kTimeInvalid)
            ? math::HairMaskTuning::fresh(safeSignedDiffMsFloat(autoOccTsMs_, displayTsMs))
            : 1.0f;
        // v3.9.12 (#12/#13): Decouple primary & secondary face occlusion gating so secondary face
        // retains hand/cup lower-face gating even when primary is missing or moving quickly.
        const bool priOccAlive = hasMesh && (faceBoundsAlive || semanticOccAlive);
        const bool secOccAlive = hasSecMesh && effectiveMaxFaces >= 2 && (secFaceBoundsAlive || semanticOccAlive);
        float priOccShown = 0.0f;
        if (priOccAlive) {
            const float occMotionKeep = (occAffineValid ? 1.0f : 0.0f) * shakeGate * in.steadyFace;
            priOccShown = detail::clampf(occFresh * occMotionKeep, 0.0f, 1.0f);
            if (priOccShown > 1e-4f) {
                in.lowerMakeupKeep = math::BeautyQualityTuning::lowerFaceMakeupKeep(lowerFaceOcc_ * priOccShown);
            }
        }
        float secOccShown = 0.0f;
        if (secOccAlive) {
            const float secMotionKeep = (secOccAffineValid ? 1.0f : 0.0f) * shakeGate * in.secondaryFace.steadyFace;
            secOccShown = detail::clampf(occFresh * secMotionKeep, 0.0f, 1.0f);
            if (secOccShown > 1e-4f) {
                in.secondaryFace.lowerMakeupKeep =
                    math::BeautyQualityTuning::lowerFaceMakeupKeep(secLowerFaceOcc_ * secOccShown);
            }
        }
        if (wantMakeupOcc) {
            // v3.9.13 (#14): In dual-face mode the shared full-frame occlusion mask runs without
            // per-face affine compensation (hasOccAffine=false). Require BOTH faces to be steady
            // (min instead of max) so a stationary partner cannot force an uncompensated stale
            // occlusion cutout onto a fast-moving face's makeup.
            const bool dualOcc = hasMesh && hasSecMesh && effectiveMaxFaces >= 2;
            const float maskOccShown = dualOcc
                ? std::min(priOccShown, secOccShown)
                : (hasMesh ? priOccShown : secOccShown);
            in.occlusionShown = maskOccShown;
            in.occlusionMaskTex = (maskOccShown > 1e-4f) ? autoOccTex_ : rhi::kInvalidTexture;
        }
    }
    in.hairShown = effHairShown;
    in.hairBgShown = effHairBgShown;
    in.hairAffine = hairAffine;
    const bool dualFacesForOcc = hasMesh && hasSecMesh && effectiveMaxFaces >= 2;
    const bool useAutoOccAffine = (in.occlusionMaskTex == autoOccTex_ &&
                                   autoOccValid_ &&
                                   autoOccTex_ != rhi::kInvalidTexture &&
                                   autoOccTsMs_ != kTimeInvalid &&
                                   !dualFacesForOcc);
    if (useAutoOccAffine) {
        in.occAffine = occAffine;
        in.hasOccAffine = true;
    } else {
        math::HairMaskTuning::identity(in.occAffine.data());
        in.hasOccAffine = false;
    }
    in.ambientRgb = ambientRgb_;
    const bool wantAutoResidual = config_.enabled && !config_.compareOriginal &&
                                  config_.blemishRemove > 0.05f;
    if (aiResidualTex_ != rhi::kInvalidTexture && aiResidualStrength_ * resLoadKeep > 1e-4f) {
        in.aiResidualTex = aiResidualTex_;
        in.aiResidualRect = aiResidualRect_;
        in.aiResidualStrength = aiResidualStrength_ * resLoadKeep;
    } else if (autoResidualIsExternal_ && config_.enabled && !config_.compareOriginal &&
               autoResidualTex_ != rhi::kInvalidTexture && autoResidualStrength_ * resLoadKeep > 1e-4f) {
        in.aiResidualTex = autoResidualTex_;
        in.aiResidualRect = autoResidualRect_;
        in.aiResidualStrength = autoResidualStrength_ * resLoadKeep;
    } else if (wantAutoResidual && faceBoundsAlive && hasMesh && autoResidualTex_ != rhi::kInvalidTexture &&
               autoResidualStrength_ * resLoadKeep > 1e-4f) {
        const float rcx = autoResidualRect_.left + 0.5f * autoResidualRect_.width;
        const float rcy = autoResidualRect_.top + 0.5f * autoResidualRect_.height;
        const float curCx = meshView.centerX();
        const float curCy = 1.0f - meshView.centerY();
        const float dx = curCx - rcx;
        const float dy = curCy - rcy;
        const float fw = std::max(meshView.faceWidth(), 0.04f);
        const float centerShift = std::hypot(dx, dy / std::max(aspect, 0.1f));
        const float shiftKeep = (1.0f - detail::smoothstep(0.025f * fw, 0.075f * fw, centerShift)) *
                                (1.0f - detail::smoothstep(0.12f, 0.30f, primaryTl.speed()));
        const float effResStrength = autoResidualStrength_ * shiftKeep * shakeGate * in.steadyFace * resLoadKeep;
        if (effResStrength > 1e-4f) {
            in.aiResidualTex = autoResidualTex_;
            in.aiResidualRect = autoResidualRect_;
            in.aiResidualRect.left += dx;
            in.aiResidualRect.top += dy;
            in.aiResidualStrength = effResStrength;
        }
    }
    in.stickers = modulatedStickers;
    in.stickerCount = stickerCount_;
    in.ar3dAccessories = modulatedAr3d;
    in.ar3dCount = ar3dCount_;
    in.particleVertices = (particleQuads > 0) ? particleVerts_.data() : nullptr;
    in.particleQuadCount = particleQuads;
    in.tierCaps = tierCaps;
    in.loadFadeBody = loadFades_.body();
    in.loadFadeFace = loadFades_.face();
    in.loadFadeSmooth = loadFades_.smooth();
    in.shakeGate = shakeGate;
    in.guidedSpread = guidedSpread_.value();
    in.lightLuma = lightLuma;
    in.bitratePressure = math::BitrateEffectsTuning::pressure(bitrateRatio);

    device_.beginFrameGpuTimer();
    const rhi::TextureId outTex = pipeline_.render(config_, in);
    device_.endFrameGpuTimer();

    const auto t1 = std::chrono::steady_clock::now();
    const int64_t cpuWorkNs = std::chrono::duration_cast<std::chrono::nanoseconds>(t1 - t0).count();
    const int64_t gpuWorkNs = device_.lastGpuFrameTimeNs();
    const int64_t workNs = std::max(cpuWorkNs, gpuWorkNs);
    governor_.onFrame(safeMulNs(frameTimestampMs), workNs, processing, nowMs);

    const float frameMs = static_cast<float>(workNs) * 1e-6f;
    stats_.lastFrameMs = frameMs;
    stats_.emaFrameMs = (stats_.frameCount == 0) ? frameMs : (stats_.emaFrameMs * 0.9f + frameMs * 0.1f);
    if (lastStatsNowMs_ != kTimeInvalid && nowMs > lastStatsNowMs_) {
        const float instFps = 1000.0f / static_cast<float>(nowMs - lastStatsNowMs_);
        stats_.fps = (stats_.fps <= 0.0f) ? instFps : (stats_.fps * 0.9f + instFps * 0.1f);
    }
    lastStatsNowMs_ = nowMs;
    stats_.loadLevel = std::max(governor_.level(), hostLoadLevel_.load(std::memory_order_relaxed));
    stats_.resolvedTier = static_cast<int>(resolvedTier);
    stats_.facePresence = std::max(primaryTl.presence(), (effectiveMaxFaces >= 2) ? secondaryTl.presence() : 0.0f);
    stats_.hairShown = hairShown;
    stats_.activePassesMask = pipeline_.lastActivePassesMask() | (delayFrames > 0 ? rhi::kPassFrameDelay : 0u);
    stats_.frameCount++;
    stats_.activeFaces = faces_.activeFaceCount();
    // v3.9.12 (#15): If render() bypassed writing outputRt (host will present raw inputTexture directly),
    // report frameTimestampMs instead of an older delayed displayTsMs so A/V timestamps stay aligned.
    const bool bypassedExternalFbo = (outputRt != rhi::kInvalidRenderTarget && !pipeline_.lastWroteOutputRt());
    stats_.displayedTimestampMs = bypassedExternalFbo ? frameTimestampMs : displayTsMs;

    return outTex;
}

}  // namespace livebeauty
