
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault


-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary { *; }


-dontwarn com.android.org.conscrypt.SSLParametersImpl
-dontwarn org.apache.harmony.xnet.provider.jsse.SSLParametersImpl
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn sun.security.x509.**
-keep class org.whispersystems.curve25519.JavaCurve25519Provider { <init>(); }
-dontwarn org.whispersystems.curve25519.**
