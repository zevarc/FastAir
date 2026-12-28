import java.io.File
import java.text.SimpleDateFormat
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
}

/**
 * Release signing.
 *
 * CI injects FASTAIR_* environment variables from GitHub Secrets.
 * Local release builds can use an ignored keystore.properties next to the
 * project root (storeFile/storePassword/keyAlias/keyPassword).
 * Debug builds never require signing credentials.
 */
data class JksSigning(
    val storeFile: File,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
)

val requestedTasks = gradle.startParameter.taskNames.map { it.substringAfterLast(':').lowercase() }
val releaseRequested = requestedTasks.any { t ->
    t.contains("release") ||
        (t.startsWith("assemble") && !t.contains("debug")) ||
        (t.startsWith("bundle") && !t.contains("debug")) ||
        (t.startsWith("install") && !t.contains("debug")) ||
        (t.startsWith("publish") && !t.contains("debug")) ||
        t == "build"
}

fun resolveKeystoreFile(path: String?): File {
    val raw = path?.takeIf { it.isNotBlank() } ?: "fastair.jks"
    val file = File(raw)
    return if (file.isAbsolute) file else rootProject.file(raw)
}

fun loadSigningFromEnv(): JksSigning? {
    val file = System.getenv("FASTAIR_KEYSTORE_FILE")
    val storePassword = System.getenv("FASTAIR_KEYSTORE_PASSWORD")
    val alias = System.getenv("FASTAIR_KEY_ALIAS")
    val keyPassword = System.getenv("FASTAIR_KEY_PASSWORD")
    if (listOf(file, storePassword, alias, keyPassword).all { it.isNullOrBlank() }) return null
    if (storePassword.isNullOrBlank()) {
        throw GradleException("Incomplete FASTAIR_* signing environment variables (missing FASTAIR_KEYSTORE_PASSWORD)")
    }
    return JksSigning(
        resolveKeystoreFile(file),
        storePassword,
        alias?.takeIf { it.isNotBlank() } ?: "fastair",
        keyPassword?.takeIf { it.isNotBlank() } ?: storePassword,
    )
}

fun loadSigningFromProperties(): JksSigning? {
    val propsFile = rootProject.file("keystore.properties")
    if (!propsFile.isFile) return null
    val props = Properties().apply {
        propsFile.inputStream().use { load(it) }
    }
    val storePassword = props.getProperty("storePassword")?.takeIf { it.isNotBlank() } ?: return null
    return JksSigning(
        resolveKeystoreFile(props.getProperty("storeFile")),
        storePassword,
        props.getProperty("keyAlias")?.takeIf { it.isNotBlank() } ?: "fastair",
        props.getProperty("keyPassword")?.takeIf { it.isNotBlank() } ?: storePassword,
    )
}

val releaseSigning: JksSigning? = if (!releaseRequested) null else {
    loadSigningFromEnv() ?: loadSigningFromProperties()
}.also { signing ->
    if (signing != null && !signing.storeFile.isFile) {
        throw GradleException("Keystore file not found: ${signing.storeFile}")
    }
}

gradle.taskGraph.whenReady {
    val needsReleaseSigning = allTasks.any { task ->
        task.name.contains("Release") && (
            task.name.startsWith("assemble") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("package")
            )
    }
    if (needsReleaseSigning && releaseSigning == null) {
        throw GradleException("Release build requested without signing credentials")
    }
}

android {
    compileSdk = 37
    defaultConfig {
        applicationId = "com.mob.lee.fastair"
        minSdk = 24
        targetSdk = 37
        versionCode = 12
        versionName = "1.7.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        resourceConfigurations += listOf("zh-rCN", "pt-rBR", "ru-rRU")
    }

    signingConfigs {
        releaseSigning?.let { signing ->
            create("release") {
                storeFile = signing.storeFile
                storePassword = signing.storePassword
                keyAlias = signing.keyAlias
                keyPassword = signing.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            releaseSigning?.let { signingConfig = signingConfigs.getByName("release") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/**/LICENSE*",
                "META-INF/**/NOTICE*",
                "META-INF/*.version",
                "META-INF/version-control-info.textproto",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "kotlin/**"
            )
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    namespace = "com.mob.lee.fastair"
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            val name = "${variant.applicationId.get()}_${output.versionName.get()}_${
                SimpleDateFormat("yyyy_MM_dd_HH_mm").format(System.currentTimeMillis())
            }.apk"
            output.outputFileName.set(name)
        }
    }
}

tasks.register<Delete>("clearAssets") {
    val assetsDir = file("src/main/assets")
    delete(
        fileTree(assetsDir).matching {
            exclude("about.html", "help.html")
        },
        file("$assetsDir/app")
    )
}

tasks.register<Exec>("frontEnd") {
    dependsOn("clearAssets")
    workingDir("$rootDir/FastSvelte")
    val npm = if (System.getProperty("os.name").lowercase().contains("windows")) "npm.cmd" else "npm"
    commandLine(npm, "run", "build")
}

tasks.register<Copy>("toAssets") {
    val assetsDir = file("src/main/assets")
    dependsOn("frontEnd")
    from("$rootDir/FastSvelte/build")
    into(assetsDir)
    doLast {
        File(assetsDir, "_app").renameTo(File(assetsDir, "app"))
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.viewpager2)

    ksp(libs.androidx.room.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.truth)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.room.testing)
}
