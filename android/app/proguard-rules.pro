# Shield KZ — правила R8 для release-сборки (2.4.6).
# Стабильность важнее размера: классы приложения не переименовываем и не вырезаем
# (Activity/Service/Receiver из манифеста, BuildConfig с адресами и публичным ключом, JSON-разбор).
-keep class kz.shield.app.** { *; }
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# ZXing (сканер QR): часть классов создаётся по имени.
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-dontwarn com.google.zxing.**
-dontwarn com.journeyapps.**

# org.json, java.security (ECDSA-проверка подписи адреса) — системные, предупреждения не нужны.
-dontwarn org.json.**
-dontwarn javax.annotation.**
-dontwarn org.jetbrains.annotations.**

# 2.5.7: onnxruntime (JNI ищет Java-классы и поля по имени — не переименовывать и не вырезать)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
