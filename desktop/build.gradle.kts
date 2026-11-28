import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
}

application {
    mainClass.set("ams.substrate.desktop.MainKt")
    applicationName = "substrate"
}

/** Single runnable jar: `java -jar substrate.jar` */
val fatJar by tasks.registering(Jar::class) {
    group = "distribution"
    archiveFileName.set("substrate.jar")
    manifest { attributes["Main-Class"] = "ams.substrate.desktop.MainKt" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/versions/**/module-info.class")
}

/**
 * Native app image with a bundled Java runtime (Substrate.exe on Windows). Run on the target OS:
 *   gradlew :desktop:packageApp            -> desktop/build/package/Substrate/
 *   gradlew :desktop:packageApp -Ptype=msi -> installer (needs WiX on Windows)
 */
tasks.register<Exec>("packageApp") {
    group = "distribution"
    dependsOn(fatJar)
    val type = (project.findProperty("type") as String?) ?: "app-image"
    val out = layout.buildDirectory.dir("package").get().asFile
    val jarDir = layout.buildDirectory.dir("libs").get().asFile
    val javaHome = System.getProperty("java.home")
    val exe = if (System.getProperty("os.name").lowercase().contains("win")) "jpackage.exe" else "jpackage"
    doFirst { out.mkdirs(); File(out, "Substrate").deleteRecursively() }
    val args = mutableListOf(
        "$javaHome/bin/$exe",
        "--type", type,
        "--name", "Substrate",
        "--app-version", "0.1.0",
        "--vendor", "acoustic-matter-substrate",
        "--description", "Offline file and message sharing over sound",
        "--input", jarDir.path,
        "--main-jar", "substrate.jar",
        "--main-class", "ams.substrate.desktop.MainKt",
        "--dest", out.path,
        "--add-modules", "java.desktop,java.logging,jdk.crypto.ec",
        "--java-options", "-Xmx512m",
    )
    if (type != "app-image" && System.getProperty("os.name").lowercase().contains("win")) {
        args += listOf("--win-menu", "--win-shortcut", "--win-per-user-install", "--win-dir-chooser")
    }
    commandLine(args)
}
