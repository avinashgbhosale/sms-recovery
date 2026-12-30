// Patched versions of build-tool libraries that the Android Gradle plugin and lint pull in at
// older, vulnerable versions. None of these are packaged into the app; scripts/check-dependencies.py
// checks the whole set.
val patched = mapOf(
    "org.jetbrains.kotlin:kotlin-gradle-plugin" to "2.4.21",
    "com.google.guava:guava" to "33.7.2-jre",
    "org.apache.commons:commons-lang3" to "3.18.0",
    "org.apache.httpcomponents:httpclient" to "4.5.14",
    "org.bitbucket.b_c:jose4j" to "0.9.6",
    "org.bouncycastle:bcprov-jdk18on" to "1.85",
    "org.bouncycastle:bcpkix-jdk18on" to "1.85",
    "org.bouncycastle:bcutil-jdk18on" to "1.85",
    "org.jdom:jdom2" to "2.0.6.1",
)

buildscript {
    dependencies {
        constraints {
            classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
            classpath("com.google.guava:guava:33.7.2-jre")
            classpath("org.apache.commons:commons-lang3:3.18.0")
            classpath("org.apache.httpcomponents:httpclient:4.5.14")
            classpath("org.bitbucket.b_c:jose4j:0.9.6")
            classpath("org.bouncycastle:bcprov-jdk18on:1.85")
            classpath("org.bouncycastle:bcpkix-jdk18on:1.85")
            classpath("org.bouncycastle:bcutil-jdk18on:1.85")
            classpath("org.jdom:jdom2:2.0.6.1")
        }
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}

allprojects {
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            patched["${requested.group}:${requested.name}"]?.let { useVersion(it) }
        }
    }
}
