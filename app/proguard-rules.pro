# Preserve only WebView @JavascriptInterface annotated bridge methods
-keepattributes *Annotation*
-keepclassmembers class com.tnyfishy.sk.service.StreakService$StreakJsInterface {
    @android.webkit.JavascriptInterface <methods>;
}
-keepclassmembers class com.tnyfishy.sk.engine.TikTokChatScanner$ScannerJsInterface {
    @android.webkit.JavascriptInterface <methods>;
}

# R8 Full Mode: Room & WorkManager instantiate generated DB / Workers via reflection
-keep class * extends androidx.room.RoomDatabase {
    public <init>();
}
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * implements androidx.startup.Initializer {
    public <init>();
}
