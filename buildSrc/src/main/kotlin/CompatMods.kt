import org.gradle.api.Project
import java.io.File

data class CompatModSelection(
    val requestedProfiles: List<String>,
    val resolvedDirs: List<File>,
    val missingProfiles: List<String>,
    val jars: List<File>,
    val projectCompatRoot: File
) {
    val isActive: Boolean get() = requestedProfiles.isNotEmpty()
}

/**
 * 解析 `-Pcompat=...` 指定的外部兼容测试 mod。
 *
 * 目录约定（相对于仓库根目录，位于 gitignore 下的本地目录）：
 *   compat-mods/<projectName>/<profile>/ 下的所有 .jar 文件
 *
 * 用法示例：
 *   -Pcompat=sr                -> 挂载 compat-mods/<projectName>/sr/ 下所有 jar
 *   -Pcompat=sr,iris           -> 同时挂载 sr 与 iris 两个 profile
 *   -Pcompat=all               -> 挂载 compat-mods/<projectName>/ 下所有 jar
 *   -Pcompat=D:/mods/sr-test   -> 直接挂载指定绝对或相对目录/单个 jar
 */
fun Project.resolveCompatMods(): CompatModSelection {
    val raw = (findProperty("compat") as String?)?.trim().orEmpty()
    val compatRoot = rootProject.file("compat-mods").resolve(project.name)
    if (raw.isEmpty()) {
        return CompatModSelection(emptyList(), emptyList(), emptyList(), emptyList(), compatRoot)
    }

    val tokens = raw.split(',', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    val dirs = linkedSetOf<File>()
    val missing = mutableListOf<String>()

    for (token in tokens) {
        if (token.equals("all", ignoreCase = true)) {
            if (compatRoot.isDirectory) {
                dirs.add(compatRoot)
            } else {
                missing.add(token)
            }
            continue
        }
        val direct = File(token)
        val candidate = when {
            direct.isAbsolute && direct.exists() -> direct
            compatRoot.resolve(token).exists() -> compatRoot.resolve(token)
            rootProject.file(token).exists() -> rootProject.file(token)
            else -> null
        }
        if (candidate != null) {
            dirs.add(candidate)
        } else {
            missing.add(token)
        }
    }

    val jars = linkedSetOf<File>()
    for (entry in dirs) {
        if (entry.isFile && entry.extension.equals("jar", ignoreCase = true)) {
            jars.add(entry)
        } else if (entry.isDirectory) {
            entry.walkTopDown()
                .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                .sortedBy { it.absolutePath }
                .forEach { jars.add(it) }
        }
    }

    return CompatModSelection(
        requestedProfiles = tokens,
        resolvedDirs = dirs.toList(),
        missingProfiles = missing,
        jars = jars.toList(),
        projectCompatRoot = compatRoot
    )
}

/**
 * 解析 `-PrunDir=...` 指定的运行目录：
 *   未传           -> 仓库根目录 `run/`（保持原有默认行为）
 *   -PrunDir=auto -> `run-compat/<projectName>/`（按版本+加载器隔离，不污染 26.4 的 run/options.txt 与 run/mods/）
 *   -PrunDir=xxx  -> 自定义相对（仓库根目录）或绝对路径
 */
fun Project.resolveCompatRunDir(): File {
    val custom = (findProperty("runDir") as String?)?.trim().orEmpty()
    if (custom.isEmpty()) {
        return rootProject.file("run")
    }
    if (custom.equals("auto", ignoreCase = true)) {
        return rootProject.file("run-compat").resolve(project.name)
    }
    val f = File(custom)
    return if (f.isAbsolute) f else rootProject.file(custom)
}