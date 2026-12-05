#import "FLTFaceGeometry.h"
/// MediaPipe 人脸关键点跟踪：后台单任务、40 ms 节流（最高约 25 Hz）；reset 与尺寸/启用状态变化都会使代际号 +1。
@interface FLTFaceLandmarkTracker : NSObject <FLTFaceTracking>
/// 模型加载或推理失败时在后台队列调用，本实例至多一次，与代际号和启用状态无关（与 Android 一致）；
/// 之后本实例不再提交推理、只返回 nil 几何（规格 1.3：本次预览内不重试）。
@property(atomic, copy) void (^onFailure)(void);
/// 拷贝最近一帧 468/478 点归一化坐标（y 向下，x0,y0,...），供 Metal C++17 引擎复用同一路 MediaPipe 推理结果。
/// 返回拷贝的点数（0 表示当前无人脸或结果已过期）。
- (int)copyLatestRawLandmarks:(float *)outXy
                    maxPoints:(int)maxPoints
                        width:(int *)outWidth
                       height:(int *)outHeight
                  timestampMs:(int64_t *)outTsMs;
/// v3.9: 拷贝最近一帧最多 2 张人脸（主脸 + 可选副脸）468/478 点归一化坐标，供双人同框美颜对齐。返回有效人脸数（0..2）。
- (int)copyLatestMultiFaceLandmarks:(float *)outFace0
                        face0Points:(int *)outPts0
                              face1:(float *)outFace1
                        face1Points:(int *)outPts1
                          maxPoints:(int)maxPoints
                              width:(int *)outWidth
                             height:(int *)outHeight
                        timestampMs:(int64_t *)outTsMs;
/// 读取最近一次已完成的 MediaPipe 推理时间戳与是否命中人脸（避免在推理在途期间每帧误发 faceMiss）。
- (BOOL)latestCompletedTimestampMs:(int64_t *)outTsMs hasFace:(BOOL *)outHasFace;
/// 根据实测推理耗时 EMA 推荐的 FrameDelayRing 延后帧数（1..3）。
- (int)recommendedFrameDelayFrames;
/// v3.9.14 (#41): 同步宿主初始/运行期前后台状态，避免后台期间新实例化漏接通知。
- (void)setBackgrounded:(BOOL)backgrounded;
@end
