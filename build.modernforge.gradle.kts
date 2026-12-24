plugins {
    id("net.neoforged.moddev.legacyforge") version "2.0.150"
    id("neoforge-mutex")
    id("tools-regression")
    id("compat-mods")
}

val mcRange: String = (findProperty("mod.mc_range") as String?) ?: sc.current.version
version = "${property("mod.version")}+$mcRange"
base.archivesName = "${property("mod.id") as String}-forge"

val requiredJava = JavaVersion.VERSION_17

repositories {
    maven("https://maven.minecraftforge.net/")
    maven("https://maven.shedaniel.me/") { name = "Shedaniel" }
}

dependencies {
    modImplementation("me.shedaniel.cloth:cloth-config-forge:${property("deps.cloth_config")}")
    annotationProcessor("org.spongepowered:mixin:0.8.5:processor")
}

legacyForge {
    version = "${sc.current.version}-${property("deps.forge")}"

    mods {
        register("reflex") {
            sourceSet(sourceSets.main.get())
        }
    }

    runs {
        register("client") {
            gameDirectory = resolveCompatRunDir()
            client()
        }
    }
}

mixin {
    add(sourceSets.main.get(), "reflex-forge.refmap.json")
    config("reflex.mixins.json")
}

java {
    withSourcesJar()
    targetCompatibility = requiredJava
    sourceCompatibility = requiredJava

    toolchain {
        vendor = JvmVendorSpec.ADOPTIUM
        languageVersion = JavaLanguageVersion.of(requiredJava.majorVersion)
    }
}

tasks {
    processResources {
        fun MutableMap<String, String>.register(key: String, property: String) {
            val value = project.property(property) as String
            inputs.property(key, value)
            set(key, value)
        }

        val props = buildMap {
            register("id", "mod.id")
            register("name", "mod.name")
            register("version", "mod.version")
            register("minecraft", "mod.mc_compat")
            register("loader_range", "deps.forge_loader_range")
            register("forge_range", "deps.forge_range")
        }

        val packFormat = when {
            sc.current.parsed >= "1.20" -> "15"
            sc.current.parsed >= "1.19.4" -> "13"
            sc.current.parsed >= "1.19" -> "9"
            sc.current.parsed >= "1.18" -> "8"
            else -> "7"
        }
        inputs.property("pack_format", packFormat)

        filesMatching("META-INF/mods.toml") { expand(props) }
        filesMatching("pack.mcmeta") { expand(mapOf("pack_format" to packFormat)) }

        val mixinJava = "JAVA_${requiredJava.majorVersion}"
        val clientMixins = """["MinecraftClientMixin","DebugOverlayMixin","RenderSystemMixin"]"""
        inputs.property("mixins_client", clientMixins)
        inputs.property("mixin_java", mixinJava)
        filesMatching("*.mixins.json") {
            expand(
                mapOf(
                    "java" to mixinJava,
                    "mixins_client" to clientMixins
                )
            )
            // Forge Mixin 运行时读取 reflex.mixins.json 中的 refmap 字段将 Mojang 名映射到 SRG
            filter { line ->
                if (line.trim() == "\"minVersion\": \"0.8\",") {
                    line + "\n  \"refmap\": \"reflex-forge.refmap.json\","
                } else {
                    line
                }
            }
        }

        exclude("fabric.mod.json")
        exclude("META-INF/neoforge.mods.toml")
        exclude("mcmod.info")
    }

    named<Jar>("jar") {
        manifest.attributes(
            mapOf(
                "MixinConfigs" to "reflex.mixins.json"
            )
        )
    }

    named("createMinecraftArtifacts") {
        dependsOn("stonecutterGenerate")
    }

    register<Copy>("buildAndCollect") {
        group = "build"
        description = "Builds the reobfuscated Forge mod jar and copies it to build/libs/{mod version}/"

        val reobfJarTask = named<Jar>("reobfJar")
        dependsOn(reobfJarTask, named("sourcesJar"))
        inputs.property("version", project.property("mod.version"))
        from(reobfJarTask.flatMap { it.archiveFile }, named<Jar>("sourcesJar").flatMap { it.archiveFile })
        into(rootProject.layout.buildDirectory.file("libs/${project.property("mod.version")}"))
    }
}