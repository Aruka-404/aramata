# --- 1. XML & SYSTEM (Standar) ---
-dontwarn org.xmlpull.v1.**
-dontwarn org.kxml2.io.**
-keep class org.xmlpull.v1.** { *; }
-keep class javax.xml.** { *; }
-keep class org.w3c.dom.** { *; }

# --- 2. TFLITE & MLKIT (Untuk EyeTrackingCore & FaceDetectionCore) ---
# Mencegah penghapusan class TensorFlow yang dibutuhkan EyeTrackingCore.kt
-keep class org.tensorflow.** { *; }
-keep class java.nio.** { *; }
-dontwarn org.tensorflow.**
-dontwarn java.nio.**

# --- 3. KODE APLIKASI ANDA (PENTING) ---
# Mengamankan SEMUA file codingan Anda (Service, Utils, Core, Config)
# Agar DeviceConfig.kt, CameraSource.kt, dll tidak terhapus/rename.
-keep class com.aruka.aramata.** { *; }

# --- 4. KOTLINX SERIALIZATION (Untuk DataStore/JSON) ---
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keep,allowobfuscation,allowshrinking class kotlinx.serialization.*
-keep interface kotlinx.serialization.** { *; }

# --- 5. CAMERA X & GLIDE ---
-keep class androidx.camera.** { *; }
-keep class com.bumptech.glide.** { *; }
-dontwarn com.bumptech.glide.**

# --- 6. AUTOVALUE / JAVAPOET (Missing javax.lang.model) ---
-dontwarn javax.lang.model.**
-dontwarn autovalue.shaded.**