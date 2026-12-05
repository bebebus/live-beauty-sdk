#include "livebeauty/math/body_geometry.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#include "livebeauty/math/face_geometry.h"

namespace livebeauty::math {

bool BodyGeometry::fromPose(const PoseLandmark* points, int count, float aspect, BodyGeometry& out) {
    if (!points || count < 33 || !std::isfinite(aspect) || aspect <= 0.0f) return false;
    constexpr int kNose = 0;
    constexpr int kLShoulder = 11;
    constexpr int kRShoulder = 12;
    constexpr int kLHip = 23;
    constexpr int kRHip = 24;
    constexpr int kLKnee = 25;
    constexpr int kRKnee = 26;
    constexpr float kMinVis = 0.35f;

    auto visibleBox = [&](int idx, float loX, float hiX, float loY, float hiY, float minVis) {
        const auto& pt = points[idx];
        return std::isfinite(pt.x) && std::isfinite(pt.y) && pt.visibility >= minVis &&
               pt.x >= loX && pt.x <= hiX &&
               pt.y >= loY && pt.y <= hiY;
    };
    auto visible = [&](int idx, float margin, float minVis) {
        return visibleBox(idx, -margin, 1.0f + margin, -margin, 1.0f + margin, minVis);
    };
    if (!visible(kLShoulder, 0.1f, kVisibilityKeep) || !visible(kRShoulder, 0.1f, kVisibilityKeep)) {
        return false;
    }

    const double ratio = static_cast<double>(aspect);
    auto px = [&](int idx) { return static_cast<double>(points[idx].x); };
    auto py = [&](int idx) { return 1.0 - static_cast<double>(points[idx].y); };
    auto mx = [&](int idx) { return px(idx); };
    auto my = [&](int idx) { return py(idx) / ratio; };

    const double shX = 0.5 * (px(kLShoulder) + px(kRShoulder));
    const double shY = 0.5 * (py(kLShoulder) + py(kRShoulder));
    const double msX = shX;
    const double msY = shY / ratio;
    const double shSpan = std::hypot(mx(kLShoulder) - mx(kRShoulder), my(kLShoulder) - my(kRShoulder));
    if (shSpan < 0.04 || shSpan > 1.6) return false;

    const bool lHipOk = visibleBox(kLHip, -0.1f, 1.1f, -0.1f, 1.15f, kVisibilityKeep);
    const bool rHipOk = visibleBox(kRHip, -0.1f, 1.1f, -0.1f, 1.15f, kVisibilityKeep);

    if (lHipOk && rHipOk) {
        const double hipX = 0.5 * (px(kLHip) + px(kRHip));
        const double hipY = 0.5 * (py(kLHip) + py(kRHip));
        const double mhX = hipX;
        const double mhY = hipY / ratio;
        const double dx = mhX - msX;
        const double dy = mhY - msY;
        const double torso = std::hypot(dx, dy);
        if (torso < 0.05 || torso > 1.5) return false;

        const double hipSpan = std::hypot(mx(kLHip) - mx(kRHip), my(kLHip) - my(kRHip));
        const double half = 0.5 * std::max(shSpan, hipSpan);
        if (half < 0.02 || half > 0.8) return false;

        const double ax = dx / torso;
        const double ay = dy / torso;
        if (-ay < 0.64) return false;

        auto belowHip = [&](int idx, float minVis) {
            if (!visible(idx, 0.15f, minVis)) return false;
            return (mx(idx) - mhX) * ax + (my(idx) - mhY) * ay > 0.3 * torso;
        };
        auto kneeSeated = [&](int idx) {
            if (!visible(idx, 0.15f, 0.35f)) return false;
            return (mx(idx) - mhX) * ax + (my(idx) - mhY) * ay <= 0.3 * torso;
        };
        const bool lkHard = belowHip(kLKnee, kMinVis);
        const bool rkHard = belowHip(kRKnee, kMinVis);
        const bool lkSoft = belowHip(kLKnee, 0.25f);
        const bool rkSoft = belowHip(kRKnee, 0.25f);
        const bool lSeated = kneeSeated(kLKnee);
        const bool rSeated = kneeSeated(kRKnee);

        float kneeVis = 0.0f;
        float legs = 0.0f;
        if (lkSoft && rkSoft) {
            kneeVis = std::min(points[kLKnee].visibility, points[kRKnee].visibility);
            legs = (lkHard && rkHard) ? 1.0f : 0.0f;
        } else if (lkHard && !rSeated) {
            kneeVis = points[kLKnee].visibility;
            legs = 1.0f;
        } else if (rkHard && !lSeated) {
            kneeVis = points[kRKnee].visibility;
            legs = 1.0f;
        } else if (!lSeated && !rSeated && hipY >= 0.22) {
            // 3/4 standing pose with knees cropped below frame: infer straight lower legs unless seated.
            kneeVis = std::min(points[kLHip].visibility, points[kRHip].visibility);
            legs = 1.0f;
        }
        const float vis = std::min({points[kLShoulder].visibility, points[kRShoulder].visibility,
                                    points[kLHip].visibility, points[kRHip].visibility});

        out.hipX = static_cast<float>(hipX);
        out.hipY = static_cast<float>(hipY);
        out.axisX = static_cast<float>(ax);
        out.axisY = static_cast<float>(ay);
        out.torso = static_cast<float>(torso);
        out.half = static_cast<float>(half);
        out.legs = legs;
        out.visibility = vis;
        out.kneeVisibility = kneeVis;
        return true;
    }

    // Half-body / seated / close-up mode: shoulders visible while one or both hips are cropped or occluded.
    if (lHipOk && py(kLHip) >= shY - 0.02) return false;
    if (rHipOk && py(kRHip) >= shY - 0.02) return false;
    if (visible(kNose, 0.1f, 0.40f) && py(kNose) < shY - 0.05) return false;

    const double sx = mx(kLShoulder) - mx(kRShoulder);
    const double sy = my(kLShoulder) - my(kRShoulder);
    double nx = -sy;
    double ny = sx;
    if (ny > 0.0) {
        nx = -nx;
        ny = -ny;
    }
    const double nLen = std::hypot(nx, ny);
    if (nLen < 1e-5) return false;
    nx /= nLen;
    ny /= nLen;
    double ax = 0.30 * nx;
    double ay = 0.30 * ny - 0.70;
    const double aLen = std::hypot(ax, ay);
    if (aLen < 1e-5) return false;
    ax /= aLen;
    ay /= aLen;
    if (-ay < 0.64) return false;

    double torso = detail::clampd(1.45 * shSpan, 0.12, 1.35);
    if (lHipOk || rHipOk) {
        const int hipIdx = lHipOk ? kLHip : kRHip;
        const double proj = (mx(hipIdx) - msX) * ax + (my(hipIdx) - msY) * ay;
        if (proj <= 0.05) return false;
        torso = detail::clampd(proj, 1.0 * shSpan, 2.0 * shSpan);
    }
    const double half = 0.5 * shSpan;
    if (half < 0.02 || half > 0.8) return false;

    const double mhX = msX + ax * torso;
    const double mhY = msY + ay * torso;
    out.hipX = static_cast<float>(mhX);
    out.hipY = static_cast<float>(mhY * ratio);
    out.axisX = static_cast<float>(ax);
    out.axisY = static_cast<float>(ay);
    out.torso = static_cast<float>(torso);
    out.half = static_cast<float>(half);
    out.legs = 0.0f;
    out.visibility = std::min(points[kLShoulder].visibility, points[kRShoulder].visibility);
    out.kneeVisibility = 0.0f;
    return true;
}

void BodyGeometrySmoother::reset() {
    hasState_ = false;
    legsOn_ = false;
    legsDropCount_ = 0;
    legsWeight_ = 0.0f;
    prevTargetX_ = 0.0f;
    prevTargetY_ = 0.0f;
    velX_ = 0.0f;
    velY_ = 0.0f;
    lastLeadX_ = 0.0f;
    lastLeadY_ = 0.0f;
    lastAlpha_ = 0.5f;
    lastSampleIntervalMs_ = 67.0f;
    ts_ = kTimeInvalid;
    presence_ = 0.0f;
    missing_ = 0.0f;
    last_ = kTimeInvalid;
}

const float* BodyGeometrySmoother::update(
    const float* targetState,
    int64_t sampleTimestampMs,
    int64_t nowMs,
    float torsoVis,
    float kneeVis,
    int64_t displayTsMs) {
    float dt = 0.0f;
    if (nowMs != kTimeInvalid && last_ != kTimeInvalid && nowMs >= last_) {
        const uint64_t delta = static_cast<uint64_t>(nowMs) - static_cast<uint64_t>(last_);
        dt = static_cast<float>(std::min<uint64_t>(delta, 100ULL));
    }
    if (nowMs != kTimeInvalid) last_ = nowMs;
    bool targetFinite = (targetState != nullptr) && std::isfinite(torsoVis);
    if (targetFinite) {
        for (int i = 0; i < BodyGeometry::kStateSize; ++i) {
            if (!std::isfinite(targetState[i])) {
                targetFinite = false;
                break;
            }
        }
    }
    // v3.9.4 (shape-v2) + v3.9.8/v3.9.9 (shape-5): Finite guard, monotonic timestamping, gap velocity reset,
    // velocity clamping, displayTsMs alignment (FrameDelay-safe), and residual-EMA-lag lead without sudden-stop overshoot.
    const bool acceptTarget = targetFinite &&
        (hasState_ ? (torsoVis >= BodyGeometry::kVisibilityKeep) : (torsoVis >= BodyGeometry::kVisibilityAcquire));
    if (acceptTarget) {
        missing_ = 0.0f;
        const bool isOutOfOrder = hasState_ && ts_ != kTimeInvalid && sampleTimestampMs < ts_;
        const bool newSample = !hasState_ || ts_ == kTimeInvalid || sampleTimestampMs > ts_;
        if (!hasState_) {
            std::memcpy(state_.data(), targetState, sizeof(float) * BodyGeometry::kStateSize);
            prevTargetX_ = targetState[0];
            prevTargetY_ = targetState[1];
            velX_ = 0.0f;
            velY_ = 0.0f;
            lastLeadX_ = 0.0f;
            lastLeadY_ = 0.0f;
            lastAlpha_ = 0.5f;
            lastSampleIntervalMs_ = 67.0f;
            legsOn_ = (kneeVis >= 0.0f) ? (kneeVis >= 0.40f) : (targetState[6] > 0.5f);
            legsDropCount_ = 0;
            legsWeight_ = legsOn_ ? 1.0f : 0.0f;
            state_[6] = legsWeight_;
            outState_ = state_;
            ts_ = sampleTimestampMs;
            hasState_ = true;
        } else if (newSample && !isOutOfOrder) {
            const int64_t rawGapMs = (ts_ != kTimeInvalid) ? (sampleTimestampMs - ts_) : 67;
            const bool longPause = (rawGapMs > 250);
            const float sampleDt = longPause
                ? 250.0f
                : static_cast<float>(std::clamp<int64_t>(rawGapMs, 16, 250));
            if (longPause) {
                velX_ = 0.0f;
                velY_ = 0.0f;
                prevTargetX_ = targetState[0];
                prevTargetY_ = targetState[1];
            } else {
                lastSampleIntervalMs_ = lastSampleIntervalMs_ + 0.35f * (sampleDt - lastSampleIntervalMs_);
                const float instVx = detail::clampf((targetState[0] - prevTargetX_) / sampleDt, -kMaxVelPerMs, kMaxVelPerMs);
                const float instVy = detail::clampf((targetState[1] - prevTargetY_) / sampleDt, -kMaxVelPerMs, kMaxVelPerMs);
                prevTargetX_ = targetState[0];
                prevTargetY_ = targetState[1];
                velX_ = detail::clampf(velX_ + 0.65f * (instVx - velX_), -kMaxVelPerMs, kMaxVelPerMs);
                velY_ = detail::clampf(velY_ + 0.65f * (instVy - velY_), -kMaxVelPerMs, kMaxVelPerMs);
            }
            const float speedPerSec = std::hypot(velX_, velY_) * 1000.0f;
            const float moveT = detail::smoothstep(0.08f, 0.35f, speedPerSec);
            const float tauMs = kTauSteadyMs + moveT * (kTauFastMs - kTauSteadyMs);
            const float alpha = 1.0f - std::exp(-sampleDt / tauMs);
            lastAlpha_ = alpha;
            for (int i = 0; i < BodyGeometry::kStateSize - 1; ++i) {
                state_[i] += (targetState[i] - state_[i]) * alpha;
            }
            const float len = std::hypot(state_[2], state_[3]);
            if (len > 1e-4f) {
                state_[2] /= len;
                state_[3] /= len;
            }
            if (kneeVis >= 0.0f) {
                if (!legsOn_) {
                    if (kneeVis >= 0.40f) {
                        legsOn_ = true;
                        legsDropCount_ = 0;
                    }
                } else {
                    if (kneeVis < 0.25f) {
                        if (++legsDropCount_ >= 3) {
                            legsOn_ = false;
                            legsDropCount_ = 0;
                        }
                    } else {
                        legsDropCount_ = 0;
                    }
                }
            } else {
                if (!legsOn_) {
                    if (targetState[6] > 0.5f) {
                        legsOn_ = true;
                        legsDropCount_ = 0;
                    }
                } else {
                    if (targetState[6] <= 0.5f) {
                        if (++legsDropCount_ >= 3) {
                            legsOn_ = false;
                            legsDropCount_ = 0;
                        }
                    } else {
                        legsDropCount_ = 0;
                    }
                }
            }
            ts_ = sampleTimestampMs;
        }
        const float legsStep = dt / kLegsRampMs;
        legsWeight_ = legsOn_
            ? std::min(legsWeight_ + legsStep, 1.0f)
            : std::max(legsWeight_ - legsStep, 0.0f);
        state_[6] = legsWeight_;
        presence_ = std::min(presence_ + dt / kFadeInMs, 1.0f);

        // Inter-sample bounded lead aligned to displayTsMs (when provided) with residual-EMA-lag compensation only
        outState_ = state_;
        const float speedPerSec = std::hypot(velX_, velY_) * 1000.0f;
        const float moveGate = detail::smoothstep(0.08f, 0.35f, speedPerSec);
        const int64_t evalTsMs = (displayTsMs != kTimeInvalid) ? displayTsMs : nowMs;
        const float sinceSampleMs = (ts_ != kTimeInvalid && evalTsMs > ts_)
            ? static_cast<float>(std::clamp<int64_t>(evalTsMs - ts_, 0, 55))
            : 0.0f;
        const float emaResidualLagMs = std::min(
            ((1.0f - lastAlpha_) / std::max(lastAlpha_, 0.25f)) * lastSampleIntervalMs_, 10.0f);
        const float leadMs = std::min(sinceSampleMs + emaResidualLagMs, 55.0f) * moveGate;
        lastLeadX_ = detail::clampf(velX_ * leadMs, -kMaxLeadDisp, kMaxLeadDisp);
        lastLeadY_ = detail::clampf(velY_ * leadMs, -kMaxLeadDisp, kMaxLeadDisp);
        outState_[0] += lastLeadX_;
        outState_[1] += lastLeadY_;
    } else if (hasState_) {
        missing_ += dt;
        const float decay = (dt > 0.0f) ? std::exp(-dt / 45.0f) : 1.0f;
        velX_ *= decay;
        velY_ *= decay;
        lastLeadX_ *= decay;
        lastLeadY_ *= decay;
        outState_ = state_;
        outState_[0] += lastLeadX_;
        outState_[1] += lastLeadY_;
        if (missing_ > kHoldMs) {
            presence_ = std::max(presence_ - dt / kFadeOutMs, 0.0f);
        }
        if (presence_ <= 0.0f) reset();
    }
    return hasState_ ? outState_.data() : nullptr;
}

void NeckLift::applyFaceState(
    const float* face41, const float* body7, float neck, float aspect, float* out41, float bandOverride) {
    if (!face41 || !body7 || !out41) return;
    if (out41 != face41) {
        std::memcpy(out41, face41, sizeof(float) * FaceGeometryConstants::kStateSize);
    }
    if (!(neck > 0.0f) || !(aspect > 0.0f)) return;
    const float len = std::hypot(body7[2], body7[3]);
    if (len < 1e-4f) return;
    const float axisX = body7[2] / len;
    const float axisY = body7[3] / len;
    const float band = (bandOverride > 0.0f) ? bandOverride : (0.3f * body7[4]);
    const float width = body7[5];
    const float sideX = -axisY;
    const float sideY = axisX;
    const float s = (face41[22] - body7[0]) * sideX + (face41[23] / aspect - body7[1] / aspect) * sideY;
    const float t = detail::clampf((std::fabs(s) - 1.2f * width) / (1.6f * std::max(width, 1e-4f)), 0.0f, 1.0f);
    const float keep = 1.0f - t * t * (3.0f - 2.0f * t);
    const float lift = band * neck * keep;
    const float dx = -axisX * lift;
    const float dy = -axisY * lift * aspect;
    constexpr int kCentres[] = {0, 2, 4, 6, 8, 10, 12, 14, 16, 19, 22, 28, 32, 36};
    for (int i : kCentres) {
        out41[i] += dx;
        out41[i + 1] += dy;
    }
}

void NeckLift::applyLandmarks(
    const float* landmarks, int coordCount,
    float faceCenterX, float faceCenterY,
    const float* body7, float neck, float aspect,
    float* outLandmarks, float bandOverride) {
    if (!landmarks || !body7 || !outLandmarks || coordCount < FaceMeshFrame::kCoordCount) return;
    if (outLandmarks != landmarks) {
        std::memcpy(outLandmarks, landmarks, sizeof(float) * FaceMeshFrame::kCoordCount);
    }
    if (!(neck > 0.0f) || !(aspect > 0.0f)) return;
    const float len = std::hypot(body7[2], body7[3]);
    if (len < 1e-4f) return;
    const float axisX = body7[2] / len;
    const float axisY = body7[3] / len;
    const float band = (bandOverride > 0.0f) ? bandOverride : (0.3f * body7[4]);
    const float width = body7[5];
    const float sideX = -axisY;
    const float sideY = axisX;
    const float s = (faceCenterX - body7[0]) * sideX + (faceCenterY / aspect - body7[1] / aspect) * sideY;
    const float t = detail::clampf((std::fabs(s) - 1.2f * width) / (1.6f * std::max(width, 1e-4f)), 0.0f, 1.0f);
    const float keep = 1.0f - t * t * (3.0f - 2.0f * t);
    const float lift = band * neck * keep;
    const float dx = -axisX * lift;
    const float dy = -axisY * lift * aspect;
    for (int i = 0; i < FaceMeshFrame::kLandmarkCount; ++i) {
        outLandmarks[i * 2] += dx;
        outLandmarks[i * 2 + 1] += dy;
    }
}

}  // namespace livebeauty::math
