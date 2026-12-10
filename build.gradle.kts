import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar.Companion.shadowJar

plugins {
    java
    id("com.gradleup.shadow") version "9.4.1"
    id("xyz.jpenilla.run-velocity") version "3.0.2"
}

repositories {
    mavenCentral()

    // PaperMC Maven (https://docs.papermc.io/velocity/dev/creating-your-first-plugin/#setting-up-the-dependency)
    exclusiveContent {
        forRepository {
            maven {
                name = "PaperMC"
                url = uri("https://repo.papermc.io/repository/maven-public/")
            }
        }
        filter {
            includeGroup("com.velocitypowered")
        }
    }

    exclusiveContent {
        forRepository {
            maven {
                name = "Modrinth"
                url = uri("https://api.modrinth.com/maven")
            }
        }
        filter {
            includeGroup("maven.modrinth")
        }
    }
}

val pinnedVelocityVersion = "4.3.1"
val pinnedVelocityBuild = 45

val downloadVelocityBuild = tasks.register<DownloadVelocityBuild>("downloadVelocityBuild") {
    velocityVersion.set(pinnedVelocityVersion)
    velocityBuild.set(pinnedVelocityBuild)
    outputFile.set(layout.buildDirectory.file("velocity/$pinnedVelocityVersion/$pinnedVelocityBuild/velocity.jar"))
}

dependencies {
    // Velocity
    compileOnly("com.velocitypowered:velocity-api:$pinnedVelocityVersion")
    annotationProcessor("com.velocitypowered:velocity-api:$pinnedVelocityVersion")
    compileOnly(files(downloadVelocityBuild.flatMap { it.outputFile }))

    // Ambassador
    compileOnly("maven.modrinth:ambassador:1.4.5") {
        artifact {
            name = "Ambassador-Velocity"
            classifier = "all"
            extension = "jar"
        }
    }

    // bStats
    implementation("org.bstats:bstats-velocity:3.2.1")

    // Additional dependencies
    compileOnly("io.netty:netty-transport:4.2.10.Final")

    // Tests
    testImplementation(platform("org.junit:junit-bom:6.0.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(files(downloadVelocityBuild.flatMap { it.outputFile }))
}

// Velocity 4 ships Java 25 classes; emit Java 21 bytecode so Velocity 3.5 still loads the plugin.
java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
    disableAutoTargetJvm()
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
}

tasks {
    build {
        dependsOn(shadowJar)
    }

    shadowJar {
        // Relocate bundled dependencies to avoid conflicts with other plugins
        // that might shade the same library. Replace with your group ID.
         relocate("org.bstats", project.group.toString() + ".libs.bstats")

        // Strip unnecessary files from the shadow jar
        minimize()

        // Makes this the primary jar instead of adding "-all"
        archiveClassifier.set("")
    }

    runVelocity {
        // Configure the Velocity version for our task.
        // This is the only required configuration besides applying the plugin.
        // Your plugin's jar (or shadowJar if present) will be used automatically.
        velocityVersion(pinnedVelocityVersion)
        build(pinnedVelocityBuild)
    }
}

val templateSource = file("src/main/templates")
val templateDest = layout.buildDirectory.dir("generated/sources/templates")
val generateTemplates = tasks.register<Copy>("generateTemplates") {
    val props = mapOf(
        "name" to project.name,
        "description" to project.description,
        "id" to project.property("id"),
        "version" to project.version,
    )
    inputs.properties(props)

    from(templateSource)
    into(templateDest)
    expand(props)
}

sourceSets.main.configure { java.srcDir(generateTemplates.map { it.outputs }) }

tasks.compileJava {
    dependsOn(generateTemplates)
}

tasks.test {
    useJUnitPlatform()
}
