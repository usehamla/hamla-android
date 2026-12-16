plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.vanniktech.maven.publish")
}

val hamlaVersion = providers.gradleProperty("VERSION_NAME").get()

android {
    namespace = "io.hamla.sdk"
    compileSdk = 35

    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "HAMLA_VERSION", "\"$hamlaVersion\"")
    }
    buildFeatures { buildConfig = true }
    // Robolectric runs the SDK's Android code on the JVM (tests in src/test).
    testOptions { unitTests { isIncludeAndroidResources = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // Readable by apps still on Kotlin 2.0.
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_0)
    }
}

dependencies {
    // api: Hamla.doctor() returns the core's DoctorReport, so apps compile against it.
    api(project(":hamla-core"))
    // The app's own Firebase project issues the push token; Hamla sends with
    // the business's own key. The app adds google-services.json as usual.
    api("com.google.firebase:firebase-messaging:24.1.0")
    implementation("androidx.core:core-ktx:1.13.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

mavenPublishing {
    publishToMavenCentral()
    // The signing key comes from ORG_GRADLE_PROJECT_signingInMemoryKey at release; a local build stays unsigned.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
    coordinates(artifactId = "hamla")
    pom { name.set("Hamla") }
}
