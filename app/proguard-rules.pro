# 429 起开 R8 + 资源压缩：包体大头是依赖（BouncyCastle、Compose 等），自研协议代码占比小。

# 自研代码整体保留：协议解析、反射（旧接口开热点）、序列化、JNI 回调都在这些包里，
# 裁剪它们收益小、风险大。
-keep class io.github.gcbond.openhc.** { *; }

# 反射/序列化需要的元数据。
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,Exceptions

# 依赖里「编译期有、运行期没有」的可选类，忽略告警。
-dontwarn org.bouncycastle.**
-dontwarn java.lang.invoke.**
-dontwarn jdk.internal.**
