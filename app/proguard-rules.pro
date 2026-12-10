# Keep line numbers for crash diagnostics
-keepattributes SourceFile,LineNumberTable

# WebRTC (JNI callbacks & CameraCapturer / Camera2Session reflection in WebRtcManager)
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
