# ProGuard rules for br.familia.e
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-keepclassmembers class org.webrtc.CameraCapturer {
    java.lang.Object stateLock;
    org.webrtc.CameraSession currentSession;
    android.os.Handler cameraThreadHandler;
    java.lang.String cameraName;
}
-keepclassmembers class org.webrtc.Camera2Session {
    android.hardware.camera2.CameraDevice cameraDevice;
    android.hardware.camera2.CameraCaptureSession captureSession;
    android.view.Surface surface;
    android.hardware.camera2.CameraCharacteristics cameraCharacteristics;
    org.webrtc.CameraEnumerationAndroid$CaptureFormat captureFormat;
    android.os.Handler cameraThreadHandler;
    java.lang.String cameraId;
    boolean isCameraFrontFacing;
}
-keep class br.familia.e.data.** { *; }
