#pragma once

#include <array>
#include <cstdint>
#include "livebeauty/types.h"

namespace livebeauty::math {

struct PoseLandmark {
    float x = 0.0f;
    float y = 0.0f;
    float visibility = 0.0f;
};

struct BodyGeometry {
    static constexpr int kStateSize = 7;
    static constexpr float kVisibilityAcquire = 0.40f;
    static constexpr float kVisibilityKeep = 0.25f;

    float hipX = 0.0f;
    float hipY = 0.0f;
    float axisX = 0.0f;
    float axisY = -1.0f;
    float torso = 0.0f;
    float half = 0.0f;
    float legs = 0.0f;
    float visibility = 1.0f;
    float kneeVisibility = 0.0f;

    void toState(float outState[kStateSize]) const {
        outState[0] = hipX;
        outState[1] = hipY;
        outState[2] = axisX;
        outState[3] = axisY;
        outState[4] = torso;
        outState[5] = half;
        outState[6] = legs;
    }

    static bool fromPose(const PoseLandmark* points, int count, float aspect, BodyGeometry& out);
};

class BodyGeometrySmoother {
public:
    static constexpr float kHoldMs = 67.0f;
    static constexpr float kFadeOutMs = 100.0f;
    static constexpr float kLegsRampMs = 300.0f;

    float presence() const { return presence_; }
    bool hasState() const { return hasState_; }
    const float* state() const { return hasState_ ? outState_.data() : nullptr; }

    void reset();
    const float* update(
        const float* targetState,
        int64_t sampleTimestampMs,
        int64_t nowMs,
        float torsoVis = 1.0f,
        float kneeVis = -1.0f,
        int64_t displayTsMs = kTimeInvalid);

private:
    static constexpr float kTauSteadyMs = 95.0f;
    static constexpr float kTauFastMs = 28.0f;
    static constexpr float kMaxLeadDisp = 0.025f;
    static constexpr float kMaxVelPerMs = 0.0020f;
    static constexpr float kFadeInMs = 200.0f;

    float presence_ = 0.0f;
    bool hasState_ = false;
    bool legsOn_ = false;
    int legsDropCount_ = 0;
    float legsWeight_ = 0.0f;
    std::array<float, BodyGeometry::kStateSize> state_{};
    std::array<float, BodyGeometry::kStateSize> outState_{};
    float prevTargetX_ = 0.0f;
    float prevTargetY_ = 0.0f;
    float velX_ = 0.0f;
    float velY_ = 0.0f;
    float lastLeadX_ = 0.0f;
    float lastLeadY_ = 0.0f;
    float lastAlpha_ = 0.5f;
    float lastSampleIntervalMs_ = 67.0f;
    int64_t ts_ = kTimeInvalid;
    float missing_ = 0.0f;
    int64_t last_ = kTimeInvalid;
};

struct NeckLift {
    static void applyFaceState(
        const float* face41, const float* body7, float neck, float aspect, float* out41,
        float bandOverride = -1.0f);
    static void applyLandmarks(
        const float* landmarks, int coordCount,
        float faceCenterX, float faceCenterY,
        const float* body7, float neck, float aspect,
        float* outLandmarks,
        float bandOverride = -1.0f);
};

}  // namespace livebeauty::math
