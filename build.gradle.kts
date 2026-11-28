plugins {
    id("com.android.application") version "9.5.3" apply false
    // AGP 9 uses its built-in Kotlin support; this pins the Kotlin compiler it uses
    // (GeckoView's dependencies ship Kotlin 2.4 metadata).
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}
