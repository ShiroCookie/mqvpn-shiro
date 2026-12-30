# The source is public: names stay, so stack traces are readable and nothing that goes
# by name (JNI, state names in the event log) can break. Only unused code goes.
-dontobfuscate

# Called from the Wi-Fi login pages' scripts (PortalService, PortalActivity)
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
