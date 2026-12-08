# WebRTC 官方 SDK 自带 consumer keep 规则；kotlinx-serialization 插件也会
# 自动注入其 keep 规则。这里仅补齐序列化模型与 WebRTC 回调的兜底规则。
-keepclassmembers class com.remotehelp.app.protocol.** { *; }
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
