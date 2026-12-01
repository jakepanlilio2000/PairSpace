plugins {
    // AGP 9.5.0 provides built-in Kotlin support; org.jetbrains.kotlin.android
    // must NOT be applied (it would register a second `kotlin` extension).
    id("com.android.application") version "9.5.0" apply false
}
