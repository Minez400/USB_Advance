# USB Advance App-level ProGuard & R8 Optimization Rules
# Core JNI, storage models, and libsu rules are inherited automatically from :core/consumer-rules.pro.

# Coroutines and reflection attributes
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
