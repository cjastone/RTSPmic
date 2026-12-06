import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: reads keystore.properties (git-ignored) if present, otherwise the release APK is unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Build hash: SHA-256 over every source, resource, asset, test and build script that goes into the project (never keystore.properties
// or local.properties), taken in path order with line endings normalised so a Windows and a Linux checkout agree. Shown in the
// app log, GET /api/status (service.buildHash) and the web page, so two phones can be proven to run the same code.
val buildHash: String = run {
    val root = rootProject.projectDir
    val digest = MessageDigest.getInstance("SHA-256")
    val roots = listOf("app/src", "core/src", "app/build.gradle.kts", "app/proguard-rules.pro", "core/build.gradle.kts",
        "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle/wrapper/gradle-wrapper.properties")
    val files = roots.map { File(root, it) }.flatMap { r -> if (r.isDirectory) r.walkTopDown().filter { it.isFile }.toList() else listOf(r).filter { it.isFile } }
        .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
    for (f in files) {
        digest.update(f.relativeTo(root).invariantSeparatorsPath.toByteArray())
        digest.update(0)
        // Binary files (icons) are hashed as they are; text files have CR removed so CRLF and LF checkouts match.
        val bytes = f.readBytes()
        val isText = f.extension.lowercase() in setOf("kt", "kts", "java", "xml", "html", "js", "css", "json", "md", "pro", "properties", "txt")
        digest.update(if (isText) bytes.filter { it != '\r'.code.toByte() }.toByteArray() else bytes)
        digest.update(0)
    }
    digest.digest().joinToString("") { "%02x".format(it) }.take(12)
}

android {
    namespace = "org.rtspmic.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.rtspmic.remotemic"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("String", "BUILD_HASH", "\"$buildHash\"")
    }

    signingConfigs {
        if (keystoreProps.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        // Identical to release (R8 minification + resource shrinking) but signed with the debug key and with an
        // exported service, so the shrunk code can be exercised on a device through adb. Never distributed.
        create("releaseCheck") {
            initWith(getByName("release"))
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
    }

    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/AL2.0", "META-INF/LGPL2.1")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

dependencies {
    implementation(project(":core"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.2.10")
    testImplementation("org.json:json:20240303")
}
