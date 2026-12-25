pluginManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/") { name = "FabricMC" }
        maven("https://maven.neoforged.net/releases/") { name = "NeoForged" }
        maven("https://maven.kikugie.dev/releases") { name = "KikuGie Releases" }
        maven("https://maven.kikugie.dev/snapshots") { name = "KikuGie Snapshots" }
        // Unimined: legacy(1.12.2 及更早)的 Forge/Rift 等环境
        maven("https://maven.wagyourtail.xyz/releases") { name = "Wagyourtail Releases" }
    }
}

plugins {
    // Check the latest version on https://stonecutter.kikugie.dev/blog/changes/0.9
    id("dev.kikugie.stonecutter") version "0.9.6"

    // Used for cross-compat for 26.1+ and older versions (https://codeberg.org/KikuGie/loom-back-compat)
    id("dev.kikugie.loom-back-compat") version "0.4.3"

    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

stonecutter {
    create(rootProject) {
        /**
         * Creates version nodes for multiple loaders.
         *
         * This function creates subprojects named `versions/{project}-{loader}`.
         * Each project has a logical [version], which should match the Minecraft version,
         * whereas [project] is the arbitrary name part of the folder.
         *
         * Each project also gets a separate build script depending on the loader,
         * named `build.{loader}.gradle.kts`.
         */
        fun match(project: String, vararg loaders: String, version: String = project) {
            for (loader in loaders) version("$project-$loader", version).buildscript("build.$loader.gradle.kts")
        }

        // See https://stonecutter.kikugie.dev/wiki/start/#choosing-minecraft-versions
        // 一个「兼容组」只建一个代表版本; 组内其它小版本靠 mod.mc_compat 声明覆盖。
        match("1.21.11", "fabric", "neoforge")
        match("1.21.4", "fabric", "neoforge")
        match("1.21.1", "fabric", "neoforge")
        match("26.1.2", "fabric", "neoforge")
        match("26.2", "fabric", "neoforge")
        match("26.3", "fabric", "neoforge")
        match("26.4", "fabric", "neoforge")
        match("26.4.1", "fabric", "neoforge")
        // NeoForge 自 1.20.2 才存在; 1.17.1~1.20.1 的现代 Forge 走 ModDevGradle legacyforge (build.modernforge.gradle.kts)
        match("1.20.6", "fabric", "neoforge")
        match("1.20.1", "fabric")
        version("1.20.1-forge", "1.20.1").buildscript("build.modernforge.gradle.kts")
        match("1.19.4", "fabric")
        version("1.19.4-forge", "1.19.4").buildscript("build.modernforge.gradle.kts")
        version("1.19.2-forge", "1.19.2").buildscript("build.modernforge.gradle.kts")
        match("1.18.2", "fabric")
        version("1.18.2-forge", "1.18.2").buildscript("build.modernforge.gradle.kts")
        match("1.17.1", "fabric")
        version("1.17.1-forge", "1.17.1").buildscript("build.modernforge.gradle.kts")
        // 1.16.5 及更早: 无 NeoForge, 且客户端跑在 Java 8 上; 1.16.5 Forge 同样由 legacy-forge (Unimined) 编译与 remap
        match("1.16.5", "fabric", "forge")
        match("1.15.2", "fabric")
        match("1.14.4", "fabric")
        // 1.13.2 及更早只有 Forge(MCP 映射)。这个节点只生成源码, 编译/打包在 legacy-forge 子构建里
        // (Unimined 与 Loom 的 tiny-remapper 版本互斥, 不能共处一个插件类路径)。
        match("1.12.2", "forge")
        match("1.10.2", "forge")
        match("1.8.9", "forge")
        // 1.7.10 有独立的入口(cpw.mods.fml.*)与 mixin 实现(呈递点、渲染点形参都不同)
        match("1.7.10", "forge")
        match("1.9.4", "forge")
        match("1.11.2", "forge")
        vcsVersion = "26.1.2-fabric"
    }
}

rootProject.name = "reflex"
