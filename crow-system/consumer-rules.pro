# Keep rules for crow-system Android manifest components (populated as S2-S5 land).
-keep class crow.system.CrowNotificationReceiver { <init>(); }
-keep class crow.system.CrowJobService { *; }
-keep class crow.system.CrowAlarmReceiver { <init>(); }
-keep class crow.system.CrowForegroundService { *; }
-keep class crow.system.CrowNotificationListenerService { *; }
-keep class crow.system.CrowVoiceInteractionService { *; }
-keep class crow.system.CrowVoiceInteractionSessionService { *; }
-keep class crow.system.CrowVoiceInteractionSession { *; }
-keep class crow.system.CrowRecognitionService { *; }
-keep class crow.system.CrowAuthActivity { <init>(); }
# Referenced only inside `sdkInt == 28` guard; removed from newer compile/runtime stubs.
-dontwarn android.hardware.fingerprint.FingerprintManager
