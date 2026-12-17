-keep class com.intercom.app.** { *; }
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
