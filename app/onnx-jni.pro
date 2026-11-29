# ONNX calls Java constructors, fields and helpers by their original JNI names.
# Native callers are invisible to R8; keepnames/native-method-only rules are insufficient.
# In particular, TensorInfo(long[], String[], int) is needed by convertToTensorInfo.
# Apply to release and the rescue build inheriting release. Do not allow optimization
# or shrinking here: either can change JNI descriptors even when class names survive.
# https://onnxruntime.ai/docs/build/android.html#note-proguard-rules-for-r8-minimization-android-app-builds-to-work
-keep class ai.onnxruntime.** { *; }

# sherpa-onnx JNI resolves configuration/result classes and fields by name.
# The upstream 2.0.2 AAR has an empty proguard.txt; preserve its JNI contract.
-keep class com.k2fsa.sherpa.onnx.** { *; }
