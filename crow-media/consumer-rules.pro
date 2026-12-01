# Keep Android manifest-instantiated media session service across R8 shrinking.
-keep class crow.media.CrowMediaSessionService { public <init>(); }
