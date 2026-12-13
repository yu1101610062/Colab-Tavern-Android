plugins { id("com.android.application") }

val signer = System.getenv("TAVERN_KEYSTORE")
android {
    namespace = "io.github.colabtavern.android"
    compileSdk = 37
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "io.github.colabtavern.android"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-alpha"
    }
    signingConfigs {
        if (!signer.isNullOrBlank()) create("personal") {
            storeFile = file(signer)
            storePassword = System.getenv("TAVERN_PASSWORD")
            keyAlias = System.getenv("TAVERN_ALIAS") ?: "tavern"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("personal")
            ndk { abiFilters += "arm64-v8a" }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.excludes += setOf("META-INF/DEPENDENCIES","META-INF/INDEX.LIST")
    sourceSets["main"].assets.directories.add(layout.buildDirectory.dir("generated/runtimeAssets").get().asFile.path)
}
val runtimeAssets = tasks.register<Sync>("runtimeAssets") {
    from(rootProject.file("runtime")) { include("*.py","*.json","*.js"); into("runtime") }
    from(rootProject.file("LICENSE"))
    from(rootProject.file("THIRD_PARTY_NOTICES.md"))
    from(rootProject.file(".sdk/nsh/LICENSE-APACHE"))
    into(layout.buildDirectory.dir("generated/runtimeAssets"))
}
val uiAssets = tasks.register<Exec>("uiAssets") {
    val dest = layout.buildDirectory.dir("generated/uiAssets/nsh").get().asFile
    inputs.files(rootProject.fileTree("ui"){ exclude(".nsh/**") }, rootProject.fileTree("tavern"))
    outputs.dir(dest)
    val exe = if (System.getProperty("os.name").startsWith("Windows")) "nsh.exe" else "nsh"
    val cli = rootProject.file(".sdk/nsh/bin/$exe")
    workingDir(rootDir)
    commandLine(if (cli.isFile) cli.absolutePath else exe, "build", "ui", "--release", "--out", dest.absolutePath)
}
android.sourceSets["main"].assets.directories.add(layout.buildDirectory.dir("generated/uiAssets").get().asFile.path)
tasks.named("preBuild") { dependsOn(runtimeAssets, uiAssets) }

dependencies {
    implementation(files("../.sdk/nsh-embed-android/nsh.aar"))
    implementation("com.google.android.gms:play-services-auth:22.0.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.work:work-runtime-ktx:2.11.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.yaml:snakeyaml:2.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
