#include "livebeauty/math/multi_face_tracker.h"

#include <algorithm>
#include <cmath>

namespace livebeauty::math {

void MultiFaceTracker::setAspect(float aspect) {
    aspect_ = aspect;
    for (auto& tl : timelines_) tl.setAspect(aspect);
}

void MultiFaceTracker::reset() {
    for (int i = 0; i < kMaxFaces; ++i) {
        timelines_[i].reset();
        hasLastCenter_[i] = false;
        lastCx_[i] = 0.5f;
        lastCy_[i] = 0.5f;
        lastFw_[i] = 0.0f;
    }
    hasPendingJump_ = false;
    pendingJumpCx_ = 0.5f;
    pendingJumpCy_ = 0.5f;
    pendingJumpFw_ = 0.0f;
    pendingJumpStreak_ = 0;
    pendingJumpLastTsMs_ = kTimeInvalid;
}

void MultiFaceTracker::submitAllMiss(int64_t sampleTsMs) {
    for (auto& tl : timelines_) tl.addMiss(sampleTsMs);
}

bool MultiFaceTracker::promoteSecondaryIfPrimaryEmpty() {
    const bool s0 = hasLastCenter_[0] && timelines_[0].latest() != kTimeInvalid;
    const bool s1 = hasLastCenter_[1] && timelines_[1].latest() != kTimeInvalid;
    if (s0 || !s1) return false;
    std::swap(timelines_[0], timelines_[1]);
    std::swap(lastCx_[0], lastCx_[1]);
    std::swap(lastCy_[0], lastCy_[1]);
    std::swap(lastFw_[0], lastFw_[1]);
    std::swap(hasLastCenter_[0], hasLastCenter_[1]);
    timelines_[0].bumpRunId();
    ++promotionCount_;
    return true;
}

void MultiFaceTracker::update(int64_t nowMs, int64_t sampleClockMs) {
    for (int i = 0; i < kMaxFaces; ++i) {
        timelines_[i].update(nowMs, sampleClockMs);
        if (timelines_[i].latest() == kTimeInvalid) {
            hasLastCenter_[i] = false;
        }
    }
    promoteSecondaryIfPrimaryEmpty();
}

int MultiFaceTracker::activeFaceCount() const {
    int n = 0;
    for (int i = 0; i < kMaxFaces; ++i) {
        if (timelines_[i].presence() > 1e-4f && timelines_[i].latest() != kTimeInvalid) {
            ++n;
        }
    }
    return n;
}

bool MultiFaceTracker::parseOne(
    const RawFaceInput& raw, float aspect, ParsedFace& out, double maxYawRatio) const {
    if (!raw.mpXy || raw.pointCount < 468) return false;
    if (!FaceMeshFrame::fromMediaPipe(raw.mpXy, raw.pointCount, aspect, out.mesh, maxYawRatio)) return false;
    if (!FaceMeshFrame::faceGeometryFromMediaPipe(raw.mpXy, raw.pointCount, aspect, out.state41.data())) {
        if (!FaceMeshFrame::fillGeometryState(
                out.mesh.landmarks.data(), FaceMeshFrame::kCoordCount,
                out.mesh.axisX(), out.mesh.axisY(), aspect, 0.0f, out.state41.data())) {
            return false;
        }
    }
    out.cx = out.mesh.centerX();
    out.cy = out.mesh.centerY();
    out.fw = out.mesh.faceWidth();
    out.valid = true;
    return true;
}

float MultiFaceTracker::distSq(float x0, float y0, float x1, float y1, float aspect) {
    const float dx = x0 - x1;
    const float dy = (y0 - y1) / std::max(aspect, 0.01f);
    return dx * dx + dy * dy;
}

int MultiFaceTracker::submitFaces(
    int64_t sampleTsMs, const RawFaceInput* faces, int faceCount,
    int frameWidth, int frameHeight, int64_t /*receivedMs*/,
    float* outPrimaryCenterX, float* outPrimaryCenterY, float* outPrimaryFaceWidth,
    int maxFaces) {
    if (frameWidth <= 0 || frameHeight <= 0) return 0;
    const int effectiveMaxFaces = std::clamp(maxFaces, 1, kMaxFaces);
    const float aspect = static_cast<float>(frameWidth) / static_cast<float>(frameHeight);
    if (std::fabs(aspect - aspect_) > 1e-5f) setAspect(aspect);

    // v3.9.8/v3.9.9 (shape-9): Yaw rejection hysteresis tied strictly to active in-window slot association
    // (sampleTsMs - latest <= kMaxGapMs, miss < 80ms, s < effectiveMaxFaces, and unified withinGate).
    const auto isSlotActivelyTracked = [&](int s) -> bool {
        if (s < 0 || s >= effectiveMaxFaces || !hasLastCenter_[s]) return false;
        const int64_t lastTs = timelines_[s].latest();
        if (lastTs == kTimeInvalid || sampleTsMs < lastTs) return false;
        if ((sampleTsMs - lastTs) > FaceTimeline::kMaxGapMs) return false;
        const int64_t missTs = timelines_[s].missSince();
        if (missTs != kTimeInvalid && (sampleTsMs - missTs) >= 80) return false;
        return true;
    };
    const auto withinGate = [&](int slotIdx, const ParsedFace& p) -> bool {
        const float refFw = std::max(std::max(lastFw_[slotIdx], p.fw), 0.08f);
        const int64_t lastTs = timelines_[slotIdx].latest();
        const float dtMissSec = (lastTs != kTimeInvalid && sampleTsMs > lastTs)
            ? std::min(static_cast<float>(sampleTsMs - lastTs) * 0.001f, 0.50f)
            : 0.0f;
        const float maxD = (0.80f + 3.0f * dtMissSec) * refFw;
        return distSq(p.cx, p.cy, lastCx_[slotIdx], lastCy_[slotIdx], aspect) <= maxD * maxD;
    };
    const bool anySlotActive = isSlotActivelyTracked(0) || isSlotActivelyTracked(1);
    const double parseMaxYaw = anySlotActive ? FaceMeshFrame::kMaxYawKeepRatio : FaceMeshFrame::kMaxYawRatio;

    const int nRaw = (faces && faceCount > 0) ? std::min(faceCount, effectiveMaxFaces) : 0;
    std::array<ParsedFace, kMaxFaces> parsed{};
    int validCount = 0;
    for (int i = 0; i < nRaw; ++i) {
        ParsedFace cand{};
        if (!parseOne(faces[i], aspect, cand, parseMaxYaw)) continue;
        if (std::fabs(cand.mesh.signedYaw()) > FaceMeshFrame::kMaxYawRatio) {
            // Pre-filter hysteresis-zone yaw (0.72..0.78) against active in-window slots within effectiveMaxFaces;
            // final per-slot validation runs again after slot assignment so a steep-yaw stranger cannot enter an empty slot.
            bool nearActive = false;
            for (int s = 0; s < effectiveMaxFaces; ++s) {
                if (isSlotActivelyTracked(s) && withinGate(s, cand)) {
                    nearActive = true;
                    break;
                }
            }
            if (!nearActive) continue;
        }
        parsed[validCount++] = cand;
    }

    if (validCount == 0) {
        submitAllMiss(sampleTsMs);
        return 0;
    }

    // Pre-assignment duplicate-face NMS: suppress overlapping detections of the same physical face
    // so a double-box detector glitch never splits into slot 0 + slot 1 and steals primary tracking.
    if (validCount == 2) {
        const float dist = std::sqrt(distSq(parsed[0].cx, parsed[0].cy, parsed[1].cx, parsed[1].cy, aspect));
        if (dist < 0.45f * std::min(parsed[0].fw, parsed[1].fw)) {
            const bool s0 = hasLastCenter_[0] && timelines_[0].latest() != kTimeInvalid;
            int keep = (parsed[0].fw >= parsed[1].fw) ? 0 : 1;
            if (s0) {
                const float d0 = distSq(parsed[0].cx, parsed[0].cy, lastCx_[0], lastCy_[0], aspect);
                const float d1 = distSq(parsed[1].cx, parsed[1].cy, lastCx_[0], lastCy_[0], aspect);
                keep = (d0 <= d1) ? 0 : 1;
            }
            if (keep == 1) parsed[0] = parsed[1];
            validCount = 1;
        }
    }

    // Slot assignment: assign[slotIdx] = parsedIdx (-1 means miss for that slot)
    int assign[kMaxFaces] = {-1, -1};
    if (validCount == 1) {
        const bool s0 = hasLastCenter_[0] && timelines_[0].latest() != kTimeInvalid;
        const bool s1 = hasLastCenter_[1] && timelines_[1].latest() != kTimeInvalid;
        if (effectiveMaxFaces < 2) {
            // v3.9.7 (tracking-k1 P1): Second line of defense in single-face mode — if slot 0 is active and
            // a lone face appears outside the relaxed gate (e.g., background poster on ROI fallback), require
            // >= 3 consecutive spatially consistent frames before rewriting slot 0 (never route to unrendered slot 1).
            if (!s0 || withinGate(0, parsed[0])) {
                assign[0] = 0;
                hasPendingJump_ = false;
                pendingJumpStreak_ = 0;
                pendingJumpLastTsMs_ = kTimeInvalid;
            } else {
                const float candRefFw = std::max(std::max(pendingJumpFw_, parsed[0].fw), 0.08f);
                const float consistentD = 0.45f * candRefFw;
                const bool consistent = hasPendingJump_ &&
                    pendingJumpLastTsMs_ != kTimeInvalid &&
                    sampleTsMs > pendingJumpLastTsMs_ &&
                    (sampleTsMs - pendingJumpLastTsMs_) <= 150 &&
                    distSq(parsed[0].cx, parsed[0].cy, pendingJumpCx_, pendingJumpCy_, aspect) <=
                        consistentD * consistentD;
                if (consistent) {
                    ++pendingJumpStreak_;
                } else {
                    pendingJumpStreak_ = 1;
                    hasPendingJump_ = true;
                }
                pendingJumpCx_ = parsed[0].cx;
                pendingJumpCy_ = parsed[0].cy;
                pendingJumpFw_ = parsed[0].fw;
                pendingJumpLastTsMs_ = sampleTsMs;
                if (pendingJumpStreak_ >= 3) {
                    assign[0] = 0;
                    hasPendingJump_ = false;
                    pendingJumpStreak_ = 0;
                    pendingJumpLastTsMs_ = kTimeInvalid;
                }
            }
        } else {
            hasPendingJump_ = false;
            pendingJumpStreak_ = 0;
            pendingJumpLastTsMs_ = kTimeInvalid;
            if (s0 && s1) {
                const float d0 = distSq(parsed[0].cx, parsed[0].cy, lastCx_[0], lastCy_[0], aspect);
                const float d1 = distSq(parsed[0].cx, parsed[0].cy, lastCx_[1], lastCy_[1], aspect);
                const int best = (d0 <= d1) ? 0 : 1;
                assign[best] = 0;
            } else if (s1 && !s0) {
                if (withinGate(1, parsed[0])) {
                    // Primary slot 0 is empty and only slot 1's face remains: promote slot 1 -> slot 0.
                    promoteSecondaryIfPrimaryEmpty();
                    assign[0] = 0;
                } else {
                    // Far-away face while slot 1 is still active: keep slot 1 intact, spawn new face in slot 0.
                    assign[0] = 0;
                }
            } else if (s0 && !s1 && !withinGate(0, parsed[0])) {
                // Far-away single face while slot 0 is still active (temporarily occluded): route to slot 1
                // so slot 0's temporal anchor & filter state are not hijacked!
                assign[1] = 0;
            } else {
                assign[0] = 0;
            }
        }
    } else {
        // validCount == 2: exact minimum-cost 2x2 assignment to prevent ID swaps on crossing
        const bool s0 = hasLastCenter_[0] && timelines_[0].latest() != kTimeInvalid;
        const bool s1 = hasLastCenter_[1] && timelines_[1].latest() != kTimeInvalid;
        if (s0 || s1) {
            const float c00 = s0 ? distSq(parsed[0].cx, parsed[0].cy, lastCx_[0], lastCy_[0], aspect) : 0.0f;
            const float c11 = s1 ? distSq(parsed[1].cx, parsed[1].cy, lastCx_[1], lastCy_[1], aspect) : 0.0f;
            const float c01 = s1 ? distSq(parsed[0].cx, parsed[0].cy, lastCx_[1], lastCy_[1], aspect) : 0.0f;
            const float c10 = s0 ? distSq(parsed[1].cx, parsed[1].cy, lastCx_[0], lastCy_[0], aspect) : 0.0f;
            if ((c00 + c11) <= (c01 + c10)) {
                assign[0] = 0;
                assign[1] = 1;
            } else {
                assign[0] = 1;
                assign[1] = 0;
            }
        } else {
            // Fresh dual-face entry: sort by larger faceWidth -> slot 0 (primary), smaller -> slot 1
            if (parsed[0].fw >= parsed[1].fw) {
                assign[0] = 0;
                assign[1] = 1;
            } else {
                assign[0] = 1;
                assign[1] = 0;
            }
        }
    }

    // Post-assignment per-slot hysteresis check: steep yaw (0.72..0.78) is ONLY valid when continuing that exact
    // actively-tracked slot within its spatial gate (never spawning into an empty/expired slot).
    for (int s = 0; s < kMaxFaces; ++s) {
        if (assign[s] >= 0) {
            const auto& p = parsed[assign[s]];
            if (std::fabs(p.mesh.signedYaw()) > FaceMeshFrame::kMaxYawRatio &&
                (!isSlotActivelyTracked(s) || !withinGate(s, p))) {
                assign[s] = -1;
            }
        }
    }
    // v3.9.11 (#13): Count actually-assigned slots (covers both steep-yaw rejection and single-face jump hysteresis)
    // so rejected lone candidates return 0 instead of falsely reporting 1 accepted face.
    const int assignedCount = (assign[0] >= 0 ? 1 : 0) + (assign[1] >= 0 ? 1 : 0);
    if (assignedCount == 0) {
        submitAllMiss(sampleTsMs);
        return 0;
    }

    for (int s = 0; s < kMaxFaces; ++s) {
        if (assign[s] >= 0) {
            const auto& p = parsed[assign[s]];
            timelines_[s].add(sampleTsMs, p.state41.data(), &p.mesh);
            lastCx_[s] = p.cx;
            lastCy_[s] = p.cy;
            lastFw_[s] = p.fw;
            hasLastCenter_[s] = true;
            if (s == 0) {
                if (outPrimaryCenterX) *outPrimaryCenterX = p.cx;
                if (outPrimaryCenterY) *outPrimaryCenterY = p.cy;
                if (outPrimaryFaceWidth) *outPrimaryFaceWidth = p.fw;
            }
        } else {
            timelines_[s].addMiss(sampleTsMs);
        }
    }
    return assignedCount;
}

}  // namespace livebeauty::math
