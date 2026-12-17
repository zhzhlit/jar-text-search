plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.10.2"
}

group = "io.github.zhzhlit"
version = "1.0.1"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localIdeaPath = providers.gradleProperty("localIdeaPath")
            .orElse("/Applications/IntelliJ IDEA.app")
            .get()
        if (file(localIdeaPath).exists()) {
            local(localIdeaPath)
        } else {
            intellijIdeaCommunity("2024.2.5")
        }
        bundledPlugin("com.intellij.java")
    }
}

intellijPlatform {
    pluginConfiguration {
        id = "io.github.zhzhlit.jartextsearch"
        name = "Jar Text Search"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "242"
            untilBuild = provider { null }
        }
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
    buildSearchableOptions = false
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    val jbrHome = file("/Applications/IntelliJ IDEA.app/Contents/jbr/Contents/Home")
    if (jbrHome.exists()) {
        options.isFork = true
        options.forkOptions.javaHome = jbrHome
    }
}
