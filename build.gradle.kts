plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.10" apply false
}

// ./gradlew dist (gradlew.bat dist on Windows): builds the debug and release APKs and copies them to dist/. Compile only; it runs no tests.
tasks.register<Copy>("dist") {
    group = "distribution"
    description = "Builds the debug and release APKs and copies them to dist/"
    dependsOn(":app:assembleDebug", ":app:assembleRelease")
    val apks = layout.projectDirectory.dir("app/build/outputs/apk")
    from(apks.file("debug/app-debug.apk")) { rename { "RTSPmic-debug.apk" } }
    from(apks.dir("release")) { include("app-release*.apk"); rename { "RTSPmic-release.apk" } }
    into(layout.projectDirectory.dir("dist"))
}
