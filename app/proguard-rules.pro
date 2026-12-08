# Preserve the SkyWay SDK APIs and reflection-based implementations.
-keep class com.ntt.skyway.** { *; }

# Preserve Firebase/JSON model names, constructors, and fields used by serialization.
-keep class com.ht.walkie.ChatMessage { *; }
-keep class com.ht.walkie.RoomParticipant { *; }
-keep class com.ht.walkie.WorkerTokenResult { *; }

# Remove verbose/debug/info logging calls and their argument evaluation in release bytecode.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Google Credential Manager & Google ID
-keep class androidx.credentials.** { *; }
-keep class com.google.android.libraries.identity.googleid.** { *; }
