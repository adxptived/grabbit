# Движок yt-dlp/ffmpeg/aria2c: библиотека распаковывает бинарники и разбирает JSON через Jackson
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.** { *; }
-keep class org.apache.commons.compress.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.compress.**
-dontwarn java.beans.**
-dontwarn org.w3c.dom.bootstrap.**
-dontwarn org.brotli.dec.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.objectweb.asm.**

# Понятные стектрейсы в логах приложения
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# Media3: сессия ищет сервис по имени класса из манифеста — R8 сам сохраняет его, правила не нужны
