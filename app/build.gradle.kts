plugins { id("com.android.application") }

android {
    namespace = "com.ozan.lyricstv"
    compileSdk = 36
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.ozan.lyricstv"
        minSdk = 26
        targetSdk = 33
        versionCode = (System.getenv("BUILD_NUMBER") ?: "1").toInt()
        versionName = "1.0.$versionCode"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_shared") } }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }

    // One fixed key, so that every version installs over the one before it.
    signingConfigs {
        create("own") {
            storeFile = file("lyricstv.jks")
            storePassword = "lyricstv"
            keyAlias = "lyricstv"
            keyPassword = "lyricstv"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("own")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { prefab = true }
    lint { checkReleaseBuilds = false }
}

tasks.register("applyUxplayPatches") {
    val lib = "$projectDir/src/main/cpp/third_party/UxPlay"
    val dir = file("src/main/cpp/patches/UxPlay")
    doLast {
        fun git(vararg a: String) {
            val p = ProcessBuilder("git", "-C", lib, *a).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "git ${a.joinToString(" ")} failed:\n$out" }
        }
        git("checkout", "--", ".")
        dir.listFiles { f -> f.extension == "patch" }!!.sorted().forEach { git("apply", "--unidiff-zero", it.path) }
    }
}
tasks.configureEach { if (name.startsWith("configureCMake")) dependsOn("applyUxplayPatches") }

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.media:media:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.media3:media3-exoplayer:1.6.1")
    implementation("com.google.oboe:oboe:1.9.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
