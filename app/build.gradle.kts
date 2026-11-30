plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    jacoco
}

android {
    namespace = "com.truedmgdev.deckline"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.truedmgdev.deckline"
        minSdk = 24
        targetSdk = 37
        versionCode = 7
        versionName = "0.6.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Human pairing must be invoked explicitly with adb, outside unattended test runs.
        testInstrumentationRunnerArguments["notClass"] =
            "com.truedmgdev.deckline.LanAcceptanceTest"
        testInstrumentationRunnerArguments["notAnnotation"] =
            "com.truedmgdev.deckline.HumanAcceptance"
    }

    sourceSets.getByName("androidTest").assets.srcDir("$projectDir/schemas")

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    packaging.resources {
        // JVM JAR indexes are unused on Android; retain each Netty module's version metadata.
        excludes += "META-INF/INDEX.LIST"
        merges += "META-INF/io.netty.versions.properties"
    }
}

dependencies {
    implementation(libs.netty.http)
    implementation(libs.netty.handler)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.datastore)
    implementation(libs.gson)
    // Room 2.8.5 migration bundles require 1.8.1; AGP's consistent test resolution otherwise
    // selects the older runtime from room-runtime, causing GeneratedSerializer linkage errors.
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.retrofit)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.coroutines.test)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

jacoco {
    toolVersion = "0.8.14"
}

tasks.withType<Test>().configureEach {
    extensions.configure<JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}

tasks.register<JacocoReport>("logicCoverage") {
    dependsOn("testDebugUnitTest")
    executionData(layout.buildDirectory.file("jacoco/testDebugUnitTest.exec"))
    sourceDirectories.setFrom(files("src/main/java"))
    classDirectories.setFrom(
        fileTree(
            layout.buildDirectory.dir(
                "intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"
            )
        ) {
            include(
                "com/truedmgdev/deckline/domain/**",
                "com/truedmgdev/deckline/data/**",
                "com/truedmgdev/deckline/security/**",
                "com/truedmgdev/deckline/ui/*ViewModel*",
                "com/truedmgdev/deckline/ui/settings/*ViewModel*",
                "com/truedmgdev/deckline/ui/devices/*ViewModel*"
            )
            exclude("**/*_Factory*", "**/*_Impl*", "**/Hilt_*", "**/*MembersInjector*")
        }
    )
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}
