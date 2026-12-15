plugins {
    id("com.android.library") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    // Signs and uploads to Maven Central (central.sonatype.com): ./gradlew publishToMavenCentral
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
}
