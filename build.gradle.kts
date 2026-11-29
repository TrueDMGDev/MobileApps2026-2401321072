import org.gradle.api.attributes.Bundling

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
}

val ktlint = configurations.create("ktlint") {
    isTransitive = false
    attributes.attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED))
}

dependencies {
    add(ktlint.name, libs.ktlint.cli)
}

tasks.register<JavaExec>("ktlintFormat") {
    group = "formatting"
    description = "Format Kotlin source and Gradle Kotlin scripts."
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    args("--format", "app/src/**/*.kt", "*.gradle.kts", "app/*.gradle.kts")
}

tasks.register<JavaExec>("ktlintCheck") {
    group = "verification"
    description = "Check Kotlin source and Gradle Kotlin script formatting."
    classpath = ktlint
    mainClass.set("com.pinterest.ktlint.Main")
    args("app/src/**/*.kt", "*.gradle.kts", "app/*.gradle.kts")
}
