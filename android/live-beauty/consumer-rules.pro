# Bebebus Live Beauty SDK JNI 入口保留规则（v3.10.2 #25）：
# 仅对 JNI 原生符号类 NativeBeautyBridge 与反射运行时使用 -keep；
# 纯 Kotlin/Java 公共类由 R8 按宿主实际引用可达性自动保留或裁剪，避免在仅消费 JNI/模型的宿主中强制保活整套未用管线。
-keep class io.bebebus.livebeauty.NativeBeautyBridge { *; }

# MediaPipe 0.10.35 JNI 按类名/成员访问 Graph/Packet 及生成的任务类型；
# Graph 静态初始化的 Flogger 依赖调用栈形态，禁止对这些库内联/改名。
# 仅约束美颜引擎及其反射运行时，不关闭宿主 App 的全局 R8 优化。
-keep class com.google.mediapipe.** { *; }
-keep class com.google.common.flogger.** { *; }
-keep class com.google.protobuf.** { *; }
-keepattributes InnerClasses,EnclosingMethod,Signature

# 固定 0.10.35 构件未附带的编译期注解与可选分析/模板 Proto；
# FaceLandmarker / PoseLandmarker / ImageSegmenter 不调用这些 API。
-dontwarn com.google.auto.value.extension.memoized.Memoized
-dontwarn com.google.mediapipe.proto.CalculatorProfileProto$CalculatorProfile
-dontwarn com.google.mediapipe.proto.GraphTemplateProto$CalculatorGraphTemplate

# ONNX Runtime Android JNI 入口（用于 6 分类语义解析与 MODNet 回退抠图）不可被 R8 改名或裁剪。
-keep class ai.onnxruntime.** { *; }
