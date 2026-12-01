# R8 / ProGuard rules for the release build (SEC-02).
#
# The app contains no reflection, no serialization framework and no JNI: every class is
# referenced statically, and Android components are kept by the rules AGP generates from the
# merged manifest. No application keep rules are therefore required — the AGP defaults
# (proguard-android-optimize.txt) plus the generated component/View keep rules are sufficient.
#
# Deliberate omissions:
# - no blanket `-keep` rule for app classes (would defeat shrinking; there is no reflective lookup)
# - no `-keep org.json.**` (org.json is framework code on the Android boot classpath)
# - no `-dontwarn` suppressions (there are no third-party dependencies to warn about)
#
# Review this file whenever a library that uses reflection, annotations at runtime or JSON
# binding is added to the app.

# Keep line numbers so release crash reports remain triageable without de-obfuscating by hand.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Nothing else: app classes are obfuscated and shrunk on purpose.
