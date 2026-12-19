# Keep Android framework entry points & custom XML views for R8 release shrinking
-keep class com.local.lanmirror.MainActivity { *; }
-keep class com.local.lanmirror.host.HostActivity { *; }
-keep class com.local.lanmirror.host.ScreenShareService { *; }
-keep class com.local.lanmirror.viewer.ViewerActivity { *; }
-keep class com.local.lanmirror.viewer.AspectTextureView { *; }
-keep class com.local.lanmirror.viewer.TouchIndicatorView { *; }
-keep class com.local.lanmirror.input.RemoteControlAccessibilityService { *; }
-keep class com.local.lanmirror.input.InputBridgeProvider { *; }
