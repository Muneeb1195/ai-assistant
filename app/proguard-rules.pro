# Release shrinking rules for universal LiteRT-LM 0.19.1, ML Kit GenAI (AICore),
# kotlinx.serialization, and Android manifest receivers.

# LiteRT-LM JNI boundary into liblitertlm_jni.so
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ML Kit GenAI Prompt API (AICore / Gemini Nano)
-keep class com.google.mlkit.genai.** { *; }
-keep class com.google.android.gms.internal.mlkit_genai_prompt.** { *; }

# kotlin-reflect & gson used internally by LiteRT-LM
-keep class kotlin.Metadata { *; }
-keep class kotlin.reflect.** { *; }
-keep class com.google.gson.** { *; }

# Manifest-referenced receivers must survive by exact name
-keep class com.assistant.AssistantDeviceAdminReceiver { *; }
-keep class com.assistant.tools.ReminderReceiver { *; }

# kotlinx.serialization generated companions & serializers
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keep,includedescriptorclasses class com.assistant.**$$serializer { *; }
-keepclassmembers class com.assistant.** {
    *** Companion;
}
-keepclasseswithmembers class com.assistant.** {
    kotlinx.serialization.KSerializer serializer(...);
}
