# The core process is started by class name through app_process.
-keep class com.shomer.core.CoreMain { public static void main(java.lang.String[]); }
# BYD framework callbacks are invoked on subclasses of the framework's listener classes.
-keep class * extends android.hardware.bydauto.** { *; }
-dontwarn android.hardware.bydauto.**
-dontwarn android.hardware.IBYDAutoListener
-keep class com.shomer.core.probe.** { *; }
