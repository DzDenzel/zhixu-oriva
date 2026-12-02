# JNI callback names and native entry names are part of the host bridge contract.
-keep class com.oriva.plugin.QuickJsEngine { *; }
-keepclassmembers class com.oriva.plugin.JsPluginBridge {
    public byte[] postMessageUtf8(byte[]);
}
