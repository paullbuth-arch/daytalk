# DayTalk ProGuard / R8 rules
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
