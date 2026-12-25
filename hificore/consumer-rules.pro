# reflection in ReflectionAudioEffect
-keep class org.nift4.audiofxfwd.OnParameterChangeListenerAdapter { *; }
-dontwarn android.media.audiofx.AudioEffect$OnParameterChangeListener

# reflection in AudioSystemHiddenApi
-keep class org.nift4.audiofxfwd.VolumeGroupCallbackAdapter { *; }
-dontwarn android.media.AudioManager$VolumeGroupCallback
-keep class org.nift4.audiosysfwd.AudioVolumeGroupCallbackAdapter { *; }
-dontwarn android.media.AudioSystem
-dontwarn android.media.INativeAudioVolumeGroupCallback
-dontwarn android.media.INativeAudioVolumeGroupCallback$Stub
-dontwarn android.media.audio.common.AudioVolumeGroupChangeEvent

# JNI looks up AmpdacNative methods by name. R8 cannot see those calls.
-keep class org.nift4.gramophone.hificore.AmpdacNative {
    native <methods>;
}

# JNI looks up LogSink.line by name. R8 cannot see that call and otherwise
# removes the method, so release builds crash in Application.onCreate.
-keep interface org.nift4.gramophone.hificore.AmpdacNative$LogSink {
    void line(java.lang.String);
}
-keepclassmembers class * implements org.nift4.gramophone.hificore.AmpdacNative$LogSink {
    void line(java.lang.String);
}

# JNI
-keep class com.jwoolston.libusb.TransferCallback {
    public void onTransferComplete(com.jwoolston.libusb.AsyncTransfer, int);
    public void onTransferFailed(com.jwoolston.libusb.AsyncTransfer, com.jwoolston.libusb.LibusbError, int);
}
-keep class com.jwoolston.libusb.AsyncTransfer {
    long getNativeObject();
    public com.jwoolston.libusb.TransferCallback getCallback();
}
-keep class com.jwoolston.libusb.LibusbError {
    public static com.jwoolston.libusb.LibusbError fromNative(int);
}