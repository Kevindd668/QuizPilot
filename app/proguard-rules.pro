# 保留反射用到的类（后续接入 ONNX / Room 时补充）
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# 保持数据类字段名（序列化用）
-keepclassmembers class com.fujiang.answer.** {
    *** Companion;
}
