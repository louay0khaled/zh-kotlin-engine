# R8 rules for the ZH Kotlin engine test build.
#
# Shrinking + optimization are ON (build.gradle.kts), but names stay
# readable: the in-app crash trap (CrashTrap.kt) reports stack traces to
# the owner, and obfuscated names would make those reports useless.
# Obfuscation adds no speed — shrinking is what trims the DEX.
-dontobfuscate

# Keep source lines so crash reports point at the real code.
-keepattributes SourceFile,LineNumberTable

# The app and engine use no reflection (verified by grep: no
# Class.forName / declared-member lookups), so the default Android
# rules cover the entry points (activities in the manifest, view
# constructors). Nothing else needs pinning.
