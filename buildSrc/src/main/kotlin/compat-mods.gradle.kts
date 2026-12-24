import java.io.File

/**
 * 为多版本开发期实机兼容测试提供按版本+加载器隔离的外部 Mod 挂载能力（`-Pcompat=...` / `-PrunDir=...`）。
 *
 * 仅在显式传入 `-Pcompat=...` 时挂载到开发期运行时配置，绝不污染正式编译与打包产物：
 *   - Fabric (Loom):          modLocalRuntime（<26.1 自动 Intermediary->Mojang 重映射，26.1+ 直挂）
 *   - Modern Forge (MDG):     modRuntimeOnly（SRG->Mojang 自动重映射）
 *   - NeoForge (MDG):         runtimeOnly（供 FML 开发态发现并加载）
 */
val compatSelection = resolveCompatMods()
val compatRunDir = resolveCompatRunDir()

val compatTargetConfig: String? = when {
    configurations.findByName("modLocalRuntime") != null -> "modLocalRuntime"
    configurations.findByName("modRuntimeOnly") != null -> "modRuntimeOnly"
    configurations.findByName("runtimeClasspath") != null -> {
        val cfgName = "compatLocalRuntime"
        val cfg = configurations.findByName(cfgName) ?: configurations.create(cfgName) {
            isCanBeConsumed = false
            isCanBeResolved = false
        }
        configurations.named("runtimeClasspath") { extendsFrom(cfg) }
        cfgName
    }
    else -> null
}

if (compatSelection.jars.isNotEmpty() && compatTargetConfig != null) {
    if (compatTargetConfig == "modRuntimeOnly") {
        // ModDevGradle LegacyForge 的 modRuntimeOnly 重映射管线不接受裸 file collection，
        // 需通过 flatDir 仓库 + 模块坐标注册才能触发 SRG -> Mojang 自动重映射。
        val flatDirs = compatSelection.jars.mapNotNull { it.parentFile }.distinct()
        repositories.flatDir {
            name = "CompatModsFlatDir"
            dirs(flatDirs)
        }
        compatSelection.jars.forEach { jar ->
            dependencies.add(compatTargetConfig, "compat.local:${jar.nameWithoutExtension}:0")
        }
    } else {
        dependencies.add(compatTargetConfig, files(compatSelection.jars))
    }
}

tasks.configureEach {
    if (name == "runClient" || name == "runClientRenderDoc") {
        doFirst {
            if (!compatRunDir.exists()) {
                compatRunDir.mkdirs()
            }
            if (compatSelection.isActive) {
                if (compatSelection.missingProfiles.isNotEmpty()) {
                    logger.warn(
                        "[compat-mods] {} 未找到 profile: {}（请将 jar 放到 {} 下对应子目录）",
                        project.name,
                        compatSelection.missingProfiles.joinToString(", "),
                        compatSelection.projectCompatRoot.absolutePath
                    )
                }
                if (compatSelection.jars.isEmpty()) {
                    logger.warn(
                        "[compat-mods] {} 已指定 -Pcompat={} 但未发现任何 .jar 文件（目录: {}）",
                        project.name,
                        compatSelection.requestedProfiles.joinToString(","),
                        compatSelection.projectCompatRoot.absolutePath
                    )
                } else {
                    logger.lifecycle(
                        "[compat-mods] {} 通过 {} 挂载 {} 个外部 mod (profiles={}):",
                        project.name,
                        compatTargetConfig,
                        compatSelection.jars.size,
                        compatSelection.requestedProfiles.joinToString(",")
                    )
                    compatSelection.jars.forEach { jar ->
                        logger.lifecycle("  + {}", jar.name)
                    }
                }
                val runModsDir = File(compatRunDir, "mods")
                val existingRunMods = runModsDir.listFiles { f ->
                    f.isFile && f.extension.equals("jar", ignoreCase = true)
                }?.sortedBy { it.name }.orEmpty()
                if (existingRunMods.isNotEmpty()) {
                    logger.lifecycle(
                        "[compat-mods] 注意: 运行目录 {} 下的 mods/ 还存在 {} 个 jar（也会被一起加载；跨版本测试建议加 -PrunDir=auto 或清空 run/mods）: {}",
                        compatRunDir.name,
                        existingRunMods.size,
                        existingRunMods.joinToString(", ") { it.name }
                    )
                }
            }
        }
    }
}

tasks.register("compatMods") {
    group = "verification"
    description = "Lists local compat-mods profiles and jars configured for this target."
    doLast {
        val root = compatSelection.projectCompatRoot
        logger.lifecycle("=== Compat Mods for :{} ===", project.name)
        logger.lifecycle("目录: {}", root.absolutePath)
        logger.lifecycle("挂载配置: {}", compatTargetConfig ?: "(unsupported)")
        logger.lifecycle("运行目录: {}", compatRunDir.absolutePath)
        if (!root.isDirectory) {
            logger.lifecycle("状态: 尚未创建目录，可新建子目录（如 sr/、iris/）并放入对应版本的 .jar")
        } else {
            val profiles = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
            val looseJars = root.listFiles()?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                ?.sortedBy { it.name }.orEmpty()
            if (profiles.isEmpty() && looseJars.isEmpty()) {
                logger.lifecycle("状态: 目录为空")
            } else {
                profiles.forEach { dir ->
                    val jars = dir.walkTopDown()
                        .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                        .sortedBy { it.name }
                        .toList()
                    logger.lifecycle(
                        "  [{}] ({} 个 jar){}",
                        dir.name,
                        jars.size,
                        if (jars.isEmpty()) "" else ": " + jars.joinToString(", ") { it.name }
                    )
                }
                if (looseJars.isNotEmpty()) {
                    logger.lifecycle(
                        "  [(root)] ({} 个 jar): {}",
                        looseJars.size,
                        looseJars.joinToString(", ") { it.name }
                    )
                }
            }
        }
        if (compatSelection.isActive) {
            logger.lifecycle(
                "本次 -Pcompat={} 已解析 {} 个 jar: {}",
                compatSelection.requestedProfiles.joinToString(","),
                compatSelection.jars.size,
                if (compatSelection.jars.isEmpty()) "(无)" else compatSelection.jars.joinToString(", ") { it.name }
            )
        }
        logger.lifecycle("示例: ./gradlew :{}:runClient -Pcompat=sr", project.name)
        logger.lifecycle("隔离运行目录: ./gradlew :{}:runClient -Pcompat=sr -PrunDir=auto", project.name)
    }
}