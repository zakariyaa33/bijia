import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val builtinPreview = providers.gradleProperty("builtinPreview").isPresent

// Keep the large model out of debug unit tests. Release builds must never
// silently ship just a Git LFS pointer or one half of the vision model.
abstract class BundleLocalModel : DefaultTask() {
    @get:InputFile abstract val catalog: RegularFileProperty
    @get:InputDirectory abstract val models: DirectoryProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction
    fun bundle() {
        val pattern = Regex("""gguf\(\s*MINICPM_1B\s*,\s*"([\w.+-]+\.gguf)"\s*,\s*([0-9_]+)L\s*,\s*"([a-f0-9]{64})"\s*\)""")
        val files = pattern.findAll(catalog.get().asFile.readText()).map { it.destructured }.toList()
        check(files.size == 2 && files[0].component1() != files[1].component1()) { "Invalid 1B model catalog" }
        val dest = assets.dir("bundled").get().asFile
        dest.mkdirs()
        for ((name, size, expected) in files) {
            val source = models.file(name).get().asFile
            check(source.isFile && source.length() == size.replace("_", "").toLong()) {
                "Missing or incomplete models/default/$name. Run prepare-models.ps1 first."
            }
            val digest = MessageDigest.getInstance("SHA-256")
            source.inputStream().use { input ->
                dest.resolve(name).outputStream().use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == expected) {
                "SHA-256 mismatch for $name"
            }
        }
    }
}

val bundleLocalModel = tasks.register<BundleLocalModel>("bundleLocalModel") {
    catalog.set(layout.projectDirectory.file("src/main/java/cn/bijia/app/offline/ModelCatalog.kt"))
    models.set(rootProject.layout.projectDirectory.dir("models/default"))
}
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    variant.sources.assets!!.addGeneratedSourceDirectory(bundleLocalModel, BundleLocalModel::assets)
}

android {
    namespace = "cn.bijia.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "26.2.11394342"

    defaultConfig {
        applicationId = "cn.bijia.app"
        minSdk = 30
        targetSdk = 35
        versionCode = 11
        versionName = "0.4.4"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild.cmake {
            arguments += "-DANDROID_STL=c++_static"
            targets += "bijia_vision"
        }
    }

    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }
    androidResources { noCompress += "gguf" }
    buildFeatures { compose = true; aidl = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    if (builtinPreview) sourceSets["debug"].res.srcDir("src/preview/res")
    buildTypes {
        debug {
            if (builtinPreview) {
                applicationIdSuffix = ".preview"
                versionNameSuffix = "-builtin"
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Keep the Android runtime on Gradle's dependency graph, out of the app and
// test classpaths. This lets the local UI tests run with --offline.
val robolectricRuntime by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val prepareTestRuntime by tasks.registering(Sync::class) {
    from(robolectricRuntime)
    into(layout.buildDirectory.dir("test-android-sdk"))
}
// Robolectric ships the JDK build of Conscrypt. The Android JNI library can
// only run on the phone and must not shadow that provider in host-side tests.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}
tasks.withType<Test>().configureEach {
    dependsOn(prepareTestRuntime)
    maxHeapSize = "2g"
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("test-android-sdk").get().asFile.absolutePath)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.15.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    robolectricRuntime("org.robolectric:android-all-instrumented:15-robolectric-12650502-i7")
}
