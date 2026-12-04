# Release shrinking rules. Debug builds are unminified; these apply to release only.
#
# LiteRT-LM is consumed as a RAW jar via files() (see :service:llm), so none
# of its consumer ProGuard rules ship with it. Everything below compensates
# for that, plus the two runtime deps repeated alongside it (gson,
# kotlin-reflect). If a release APK ever fails on-device while debug works,
# this file is the first suspect — disable minify to bisect.

# The whole runtime stays: the JNI boundary into liblitertlm_jni is not
# enumerated anywhere we can audit, and a stripped native entry reads as a
# model-load failure rather than a shrink failure.
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# kotlin-reflect (a litertlm compile-scope dep) reads Kotlin metadata at
# runtime; without the metadata it silently answers nothing.
-keep class kotlin.Metadata { *; }
-keep class kotlin.reflect.** { *; }

# gson ships only for litertlm's internal use (nothing in main source calls
# it directly), so keep it whole rather than auditing its internals.
-keep class com.google.gson.** { *; }

# The device-admin receiver must survive by name: enrolment addresses it via
# `dpm set-device-owner com.assistant/.AssistantDeviceAdminReceiver`, and a
# renamed class breaks enrolment with no compile-time signal.
-keep class com.assistant.AssistantDeviceAdminReceiver { *; }

-keepattributes Signature, InnerClasses, EnclosingMethod
