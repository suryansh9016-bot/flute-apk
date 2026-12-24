# Lightweight (2026-12-24): R8 minify+shrink ON.
# Play hissa surakshit rakhna pehli shart hai (user: gaana
# bilkul nahi rukna chaiye) — isliye apna code + extraction
# library poora keep, kaat sirf unused library/resource par.
# Media3 / Firebase / OkHttp / coroutines apne consumer
# rules khud laate hain, yahan dobara nahi.

# Apna saara code: WebView bridge (@JavascriptInterface)
# reflection se bulta hai, service/receiver manifest se —
# naam/member badla to bridge chup-chaap tootega.
-keep class com.flute.music.** { *; }

# NewPipeExtractor + Rhino: signature decipher JS reflection
# se chalta hai; shrink/obfuscate hua to extraction marega
# aur gaana iframe par gir jayega.
-keep class org.schabi.newpipe.** { *; }
-keep class org.mozilla.javascript.** { *; }

# Annotations/signatures: Firebase/Media3 reflection ke liye.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Library ke optional hisse jo classpath par nahi hain.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-dontwarn com.google.**
-dontwarn androidx.**
-dontwarn kotlin.**
-dontwarn kotlinx.**
-dontwarn org.jetbrains.**
-dontwarn java.**
-dontwarn javax.**
-dontwarn sun.**
-dontwarn com.android.**
-dontwarn org.apache.**
-dontwarn org.json.**
-dontwarn **
-ignorewarnings
