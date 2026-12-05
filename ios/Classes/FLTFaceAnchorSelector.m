#import "FLTFaceAnchorSelector.h"
#import <math.h>

static const int64_t kFLTAnchorGraceMs = 600;
static const float kFLTAnchorMaxJumpDist = 0.35f;
static const int64_t kFLTIdleDetectorReclaimMs = 5000;

@implementation FLTFaceAnchorSelector {
    BOOL _hasAnchor;
    float _anchorCx;
    float _anchorCy;
    float _anchorFw;
    int64_t _anchorLastMatchMs;
}

- (instancetype)init {
    self = [super init];
    if (self) {
        [self reset];
    }
    return self;
}

- (void)reset {
    _hasAnchor = NO;
    _anchorCx = 0.5f;
    _anchorCy = 0.5f;
    _anchorFw = 0.25f;
    _anchorLastMatchMs = INT64_MIN;
}

- (void)recordMissAtMs:(int64_t)sampleTsMs {
    if (_hasAnchor && (_anchorLastMatchMs == INT64_MIN || sampleTsMs - _anchorLastMatchMs > kFLTAnchorGraceMs)) {
        _hasAnchor = NO;
        _anchorLastMatchMs = INT64_MIN;
    }
}

- (FLTFaceAnchorSelection)selectFromCentersX:(const float *)centersX
                                    centersY:(const float *)centersY
                                      widths:(const float *)widths
                                       count:(int)count
                                   aspectInv:(float)aspectInv
                                  sampleTsMs:(int64_t)sampleTsMs {
    FLTFaceAnchorSelection out = {-1, -1, NO};
    if (!centersX || !centersY || !widths || count <= 0) {
        [self recordMissAtMs:sampleTsMs];
        return out;
    }
    const float safeAspectInv = (isfinite(aspectInv) && aspectInv > 0.05f) ? aspectInv : 1.0f;
    const BOOL inAnchorGrace = _hasAnchor && _anchorLastMatchMs != INT64_MIN &&
                               (sampleTsMs - _anchorLastMatchMs) <= kFLTAnchorGraceMs;
    float dtMissSec = 0.0f;
    if (_anchorLastMatchMs != INT64_MIN && sampleTsMs > _anchorLastMatchMs) {
        int64_t dt = sampleTsMs - _anchorLastMatchMs;
        if (dt > kFLTAnchorGraceMs) dt = kFLTAnchorGraceMs;
        dtMissSec = (float)dt * 0.001f;
    }
    const float refFw = fmaxf(_anchorFw, 0.08f);
    const float relMaxDist = fminf((0.60f + 3.0f * dtMissSec) * refFw, kFLTAnchorMaxJumpDist);
    const float maxAnchorDist = inAnchorGrace ? relMaxDist : INFINITY;

    int picked = -1;
    BOOL isDup = NO;

    if (count == 1) {
        if (_hasAnchor && isfinite(maxAnchorDist) && widths[0] > 0.01f) {
            const float dist = hypotf(centersX[0] - _anchorCx, (centersY[0] - _anchorCy) * safeAspectInv);
            if (dist > maxAnchorDist) {
                return out;
            }
        }
        picked = 0;
    } else {
        if (widths[0] > 0.01f && widths[1] > 0.01f) {
            const float overlapDist = hypotf(centersX[1] - centersX[0],
                                             (centersY[1] - centersY[0]) * safeAspectInv);
            if (overlapDist < 0.45f * fminf(widths[0], widths[1])) {
                isDup = YES;
                if (_hasAnchor && isfinite(maxAnchorDist)) {
                    const float dist = hypotf(centersX[1] - _anchorCx,
                                              (centersY[1] - _anchorCy) * safeAspectInv);
                    if (dist > maxAnchorDist) {
                        out.isDuplicateOverlap = YES;
                        return out;
                    }
                }
                picked = 1;
            }
        }
        if (!isDup) {
            if (_hasAnchor) {
                int bestIdx = -1;
                float bestScore = INFINITY;
                float bestDist = INFINITY;
                for (int i = 0; i < count; ++i) {
                    if (widths[i] <= 0.01f) continue;
                    const float dist = hypotf(centersX[i] - _anchorCx,
                                              (centersY[i] - _anchorCy) * safeAspectInv);
                    if (isfinite(maxAnchorDist)) {
                        if (dist < bestDist) {
                            bestDist = dist;
                            bestIdx = i;
                        }
                    } else {
                        const float normD = dist / refFw;
                        const float score = normD * normD - 0.5f * logf(fmaxf(widths[i] / refFw, 0.1f));
                        if (score < bestScore) {
                            bestScore = score;
                            bestDist = dist;
                            bestIdx = i;
                        }
                    }
                }
                if (bestIdx >= 0 && bestDist <= maxAnchorDist) {
                    picked = bestIdx;
                } else if (isfinite(maxAnchorDist)) {
                    return out;
                } else {
                    picked = 0;
                }
            } else {
                int largestIdx = 0;
                for (int i = 1; i < count; ++i) {
                    if (widths[i] > widths[largestIdx]) {
                        largestIdx = i;
                    }
                }
                picked = largestIdx;
            }
        }
    }

    if (picked >= 0 && widths[picked] > 0.01f) {
        _anchorCx = centersX[picked];
        _anchorCy = centersY[picked];
        _anchorFw = widths[picked];
        _hasAnchor = YES;
        _anchorLastMatchMs = sampleTsMs;
    }

    out.primaryIndex = picked;
    out.isDuplicateOverlap = isDup;
    if (picked >= 0 && !isDup && count >= 2) {
        int secIdx = (picked == 0) ? 1 : 0;
        if (widths[secIdx] > 0.01f) {
            out.secondaryIndex = secIdx;
        }
    }
    return out;
}

+ (int)recommendedFrameDelayFramesForEmaInferMs:(float)emaInferMs {
    return [self recommendedFrameDelayFramesForEmaInferMs:emaInferMs currentDelay:0];
}

+ (int)recommendedFrameDelayFramesForEmaInferMs:(float)emaInferMs currentDelay:(int)currentDelay {
    if (!isfinite(emaInferMs) || emaInferMs <= 0.0f) return 1;
    // Hysteresis bands around 18ms ([15, 21]) and 48ms ([43, 53]) prevent per-frame delay oscillation.
    if (currentDelay == 1) {
        if (emaInferMs >= 53.0f) return 3;
        if (emaInferMs >= 21.0f) return 2;
        return 1;
    }
    if (currentDelay == 2) {
        if (emaInferMs < 15.0f) return 1;
        if (emaInferMs >= 53.0f) return 3;
        return 2;
    }
    if (currentDelay == 3) {
        if (emaInferMs < 15.0f) return 1;
        if (emaInferMs < 43.0f) return 2;
        return 3;
    }
    if (emaInferMs < 18.0f) return 1;
    if (emaInferMs < 48.0f) return 2;
    return 3;
}

+ (BOOL)shouldReclaimIdleDetectorWithEnabled:(BOOL)enabled
                                 idleSinceMs:(int64_t)idleSinceMs
                                       nowMs:(int64_t)nowMs {
    if (enabled || idleSinceMs == INT64_MIN) return NO;
    return (nowMs - idleSinceMs) >= kFLTIdleDetectorReclaimMs;
}

@end
