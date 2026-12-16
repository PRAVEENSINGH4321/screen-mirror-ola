# Keep AccessibilityService, ContentProvider, & Service entry points instantiated by Android framework
-keep class com.local.lanmirror.input.RemoteControlAccessibilityService { *; }
-keep class com.local.lanmirror.input.InputBridgeProvider { *; }
-keep class com.local.lanmirror.host.ScreenShareService { *; }
