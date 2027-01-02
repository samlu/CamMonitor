# Keep line numbers for crash diagnostics
-keepattributes SourceFile,LineNumberTable

# WebRTC (JNI callbacks)
-keep class org.webrtc.** { *; }

# HiveMQ MQTT Client + Netty + JCTools + RxJava2 reflection targets
# Netty reflects on method names (ResourceLeakDetector.addExclusions, ChannelHandlerMask @Skip),
# Unsafe field offsets, Atomic*FieldUpdaters, and NioSocketChannel constructors.
-keep class io.netty.** { *; }
-keep class org.jctools.** { *; }
-keep class com.hivemq.client.** { *; }
-keepclassmembers class io.reactivex.** {
    volatile <fields>;
}

# Optional Netty / HiveMQ desktop & native transport references not bundled on Android
-dontwarn io.netty.**
-dontwarn org.jctools.**
-dontwarn com.hivemq.client.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn sun.misc.Unsafe

# WorkManager reflection constructor for background release checks
-keep class com.a0soft.gphone.camonitor.worker.ReleaseCheckWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# MediaPipe Tasks Vision 0.10.35 (AAR omits consumer proguard.txt)
-keep class com.google.mediapipe.framework.** { *; }
-keep class com.google.mediapipe.gpu.** { *; }
-keep class com.google.mediapipe.tasks.core.** { *; }
-dontwarn com.google.mediapipe.proto.CalculatorProfileProto$CalculatorProfile
-dontwarn com.google.mediapipe.proto.GraphTemplateProto$CalculatorGraphTemplate

# Google Flogger (used by MediaPipe Graph.<clinit> via FluentLogger.forEnclosingClass + Class.forName DefaultPlatform)
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.common.flogger.**

# Protobuf-javalite reflection targets (MediaPipe graph & detector option protos)
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
    public static *** newBuilder();
    public static *** getDefaultInstance();
    public static *** parseFrom(...);
}
