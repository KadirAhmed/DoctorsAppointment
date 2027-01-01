# Keep Ktor CIO coroutines and runtime classes intact if minification is enabled later
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-keep class io.ktor.** { *; }
