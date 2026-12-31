-keep class libv2ray.** { *; }
-keep class go.** { *; }
-keep class com.vray.vpn.security.NativeKeyVault {
    native <methods>;
}

# hev-socks5-tunnel is entered from JNI/native code. R8 cannot infer
# those calls, so class/method renaming can break only release builds.
-keep class hev.htproxy.** { *; }

# Keep native method names and descriptor classes used from JNI.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
