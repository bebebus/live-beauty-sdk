#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef struct {
    int primaryIndex;
    int secondaryIndex;
    BOOL isDuplicateOverlap;
} FLTFaceAnchorSelection;

/**
 * Pure Objective-C primary/secondary face anchor selector shared by FLTFaceLandmarkTracker
 * and host parity tests (mirrors Android LiveBeautyCppEngine.PrimaryFaceAnchorTracker).
 * - Enforces a 600ms grace window with time-relaxed distance gate `(0.60 + 3*dtMiss)*anchorFw`
 *   (capped at 0.35) to prevent background posters/passersby from hijacking the primary anchor.
 * - Detects MediaPipe numFaces=2 duplicate-face overlaps (`dist < 0.45 * min(fw0, fw1)`) and
 *   suppresses secondaryIndex (-1) so stale ROI duplicates are never copied into rawPts2.
 */
@interface FLTFaceAnchorSelector : NSObject

- (void)reset;
- (void)recordMissAtMs:(int64_t)sampleTsMs;

- (FLTFaceAnchorSelection)selectFromCentersX:(const float *)centersX
                                    centersY:(const float *)centersY
                                      widths:(const float *)widths
                                       count:(int)count
                                   aspectInv:(float)aspectInv
                                  sampleTsMs:(int64_t)sampleTsMs;

/** Dynamic FrameDelayRing frame count (1..3) derived from EMA face landmark inference latency. */
+ (int)recommendedFrameDelayFramesForEmaInferMs:(float)emaInferMs;

/** Hysteresis-stabilized FrameDelayRing frame count (1..3) preventing oscillation around 18ms/48ms (v3.9.9). */
+ (int)recommendedFrameDelayFramesForEmaInferMs:(float)emaInferMs currentDelay:(int)currentDelay;

/** Idle 5s detector reclamation predicate when face tracking is disabled. */
+ (BOOL)shouldReclaimIdleDetectorWithEnabled:(BOOL)enabled
                                 idleSinceMs:(int64_t)idleSinceMs
                                       nowMs:(int64_t)nowMs;

@end

NS_ASSUME_NONNULL_END
