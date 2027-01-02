# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in /usr/local/Cellar/android-sdk/24.3.3/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# Add any project specific keep options here:

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Invoked via reflection, when setting js bundle.
-keepclassmembers class com.facebook.react.ReactInstanceManager {
    private final ** mBundleLoader;
    ** mAttachedReactRoots;
}

# The same for the New Architecture without a bridge.
-keepclassmembers class com.facebook.react.runtime.ReactHostImpl {
    ** reactHostDelegate;
    ** mReactHostDelegate;
}
-keepclassmembers class com.facebook.react.defaults.DefaultReactHostDelegate {
    ** jsBundleLoader;
    ** exceptionHandler;
}
-keepclassmembers class com.facebook.react.runtime.BridgelessReactContext {
    ** reactHost;
    ** mReactHost;
}
-keepclassmembers class expo.modules.ExpoReactHostFactory$ExpoReactHostDelegate {
    ** _jsBundleLoader;
}

# This library no longer uses nimbus-jose-jwt. An app that has it from another package may build only with this rule.
-dontwarn com.nimbusds.jose.**
