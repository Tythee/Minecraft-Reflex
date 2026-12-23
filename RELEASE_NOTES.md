## 中文更新说明 (v2.1.2)

### 新增与改进
- **新增现代 Forge 全系列支持（MC `1.16.4 – 1.20.1`）**：
  - 补齐 `1.20.1`（覆盖 `1.20 – 1.20.1`）、`1.19.4`、`1.19.2`（覆盖 `1.19 – 1.19.2`）、`1.18.2`（覆盖 `1.18 – 1.18.2`）、`1.17.1` 与 `1.16.5`（覆盖 `1.16.4 – 1.16.5`，Java 8）共 6 个 Forge 目标构建，全版本线覆盖 `1.7.10 – 26.4`。
  - `1.17.1 – 1.20.1` 基于 ModDevGradle `legacyforge`（Mojang 映射编译 + SRG 重映射与 Mixin refmap），`1.16.5` 基于 Unimined（`mojmap -> searge`）。
  - 新增现代 Forge 客户端入口（`ReflexClientModernForge`），完整支持联机 `DisplayTest`（`IGNORESERVERONLY`）及分版本 Mod 列表配置按钮注册（`ConfigScreenHandler` / `ConfigGuiHandler` / `CONFIGGUIFACTORY`），并补齐 `META-INF/mods.toml` 与 `pack.mcmeta`。
  - 在 Fabric / NeoForge / 传统 Forge 打包流程中互斥排除其它加载器元数据与 `pack.mcmeta` 模板，确保产物干净无占位符残留。
- **多版本范围 JAR 命名规范化**：
  - 各兼容组产物统一按 `reflex-<loader>-<modVer>+<mcRange>.jar` 命名（如 `reflex-forge-2.1.2+1.20-1.20.1.jar`、`reflex-fabric-2.1.2+1.21.5-1.21.11.jar`），直接从文件名即可辨识支持的 MC 版本范围；单版本目标保持单版本号。
- **发布工作流与文档同步**：
  - 同步更新 GitHub Actions 发布矩阵（共 35 个发布目标）、`README.md` 与 `STORE_DESCRIPTION.md`。

---

## English Changelog (v2.1.2)

### Additions & Improvements
- **Added Modern Forge Support (MC `1.16.4 – 1.20.1`)**:
  - Adds 6 new Forge targets: `1.20.1` (`1.20 – 1.20.1`), `1.19.4`, `1.19.2` (`1.19 – 1.19.2`), `1.18.2` (`1.18 – 1.18.2`), `1.17.1`, and `1.16.5` (`1.16.4 – 1.16.5`, Java 8), completing Forge/NeoForge/Fabric coverage from `1.7.10` to `26.4`.
  - Uses ModDevGradle `legacyforge` (`mojmap` compilation + SRG reobfuscation and Mixin refmap) for `1.17.1 – 1.20.1`, and Unimined (`mojmap -> searge`) for `1.16.5`.
  - Adds `ReflexClientModernForge` with client-only initialization, multiplayer `DisplayTest` (`IGNORESERVERONLY`), and version-appropriate Mods-menu config screen registration (`ConfigScreenHandler` / `ConfigGuiHandler` / `CONFIGGUIFACTORY`), along with `META-INF/mods.toml` and `pack.mcmeta`.
  - Cross-excludes foreign loader metadata and `pack.mcmeta` templates across Fabric, NeoForge, and Legacy Forge jars to prevent stale placeholders.
- **Multi-Version Range JAR Naming**:
  - All multi-version compatibility group artifacts now follow `reflex-<loader>-<modVer>+<mcRange>.jar` (e.g., `reflex-forge-2.1.2+1.20-1.20.1.jar`, `reflex-fabric-2.1.2+1.21.5-1.21.11.jar`), while single-version targets retain their exact version.
- **Release Workflow & Docs Sync**:
  - Updated GitHub Actions release matrix (35 targets total), `README.md`, and `STORE_DESCRIPTION.md`.
