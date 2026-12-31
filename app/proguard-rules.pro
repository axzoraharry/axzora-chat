# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

-keep class app.axzora.chat.protocol.** { *; }
-keep class app.axzora.chat.crypto.** { *; }
-keep class golib.** { *; }
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.** { *; }

# Keep SecureIdentityStateManager from being obfuscated to prevent reflection issues
-keep class app.axzora.chat.identity.SecureIdentityStateManager {
    private android.content.SharedPreferences prefs;
    *;
}

# Keep all classes and DTOs that use Gson or reflection
-keep class app.axzora.chat.favorites.** { *; }
-keep class app.axzora.chat.nostr.** { *; }
-keep class app.axzora.chat.identity.** { *; }
-keep class app.axzora.chat.p2p.** { *; }
-keep class app.axzora.chat.p2p.P2PTransport$P2PWireMessage { *; }
-keep class app.axzora.chat.geohash.** { *; }
-keep class app.axzora.chat.geohash.OpenStreetMapGeocoderProvider$OsmResponse { *; }
-keep class app.axzora.chat.geohash.OpenStreetMapGeocoderProvider$OsmAddress { *; }
-keep class app.axzora.chat.services.SeenMessageStore$StorePayload { *; }

# Preserve all @SerializedName fields for Gson
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Keep Tor / networking implementations
-keep class app.axzora.chat.net.** { *; }
-keep class app.axzora.chat.net.RealTorProvider { *; }

# Arti (Custom Tor implementation in Rust) ProGuard rules
-keep class info.guardianproject.arti.** { *; }
-keep class org.torproject.arti.** { *; }
-keepnames class org.torproject.arti.**
-dontwarn info.guardianproject.arti.**
-dontwarn org.torproject.arti.**

# Fix for AbstractMethodError on API < 29 where LocationListener methods are abstract
-keepclassmembers class * implements android.location.LocationListener {
    public <methods>;
}
