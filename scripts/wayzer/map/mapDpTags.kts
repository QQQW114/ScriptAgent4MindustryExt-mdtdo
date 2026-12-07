@file:Depends("coreMindustry", "事件监听")
@file:Depends("wayzer/maps", "地图标签与加载事件")
@file:Depends("wayzer/map/externalCpHotReload", "外部DP加载/卸载")

package wayzer.map

import arc.struct.StringMap
import wayzer.MapChangeEvent
import wayzer.MapLoadFinishedEvent
import wayzer.MapRegistry

/**
 * 地图 DP 标签：
 * - `[@dp=文件名.zip]` 或 `[@dp=文件名1.zip,文件名2.zip]`：本局自动加载指定外部DP；
 * - `[@nodp]` / `[@dp=none]` / `[@dp=off]`：本局禁止所有DP。
 * 标签写在“地图简介”里，由 wayzer/maps 的 applyDescriptionTags 转成 rules.tags。
 * 本脚本在 MapChangeEvent 预置策略，在 MapLoadFinishedEvent 以最终 rules.tags 刷新策略并执行加载/卸载；
 * 回档（SaveProvider）若存档已随 patches 段载入目标 DP，则直接接管登记，避免二次重载清掉存档内的 DP 实体。
 * 进入地图后 /externalcp、投票、菜单的加载也会被 externalCpHotReload 的策略检查拦截。
 */
name = "地图DP标签"

private val externalCp = contextScript<ExternalCpHotReload>()

private data class MapDpPolicy(
    val blockAll: Boolean,
    val allowedTargets: List<String>?,
    val source: String,
)

private var pendingBlockAll = false
private var pendingAllowedTargets: List<String>? = null
private var pendingSource = ""

private fun parseAllowedTargets(raw: String?): List<String>? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value.equals("true", ignoreCase = true)) return null
    if (
        value.equals("off", ignoreCase = true) ||
        value.equals("none", ignoreCase = true) ||
        value.equals("false", ignoreCase = true) ||
        value == "0"
    ) {
        return emptyList()
    }
    return value.split(',', '|', ';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinctBy { it.lowercase() }
}

private fun hasTag(tags: StringMap, name: String): Boolean =
    tags.keys().any { it.equals(name, ignoreCase = true) }

private fun tagValue(tags: StringMap, name: String): String? =
    tags.entries().firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private fun resolvePolicy(tags: StringMap): MapDpPolicy {
    val noDp = hasTag(tags, "@nodp") || hasTag(tags, "@noDP") || hasTag(tags, "@dpnone")
    val dpRaw = tagValue(tags, "@dp")
    val dpAllowed = parseAllowedTargets(dpRaw)

    val blockAll = noDp || (dpAllowed != null && dpAllowed.isEmpty())
    val allowedTargets = if (blockAll) null else dpAllowed
    val source = when {
        noDp -> "地图标签 @nodp"
        blockAll -> "地图标签 @dp=$dpRaw"
        dpAllowed != null -> "地图标签 @dp"
        else -> ""
    }
    return MapDpPolicy(blockAll, allowedTargets, source)
}

listenTo<MapChangeEvent> {
    val policy = resolvePolicy(rules.tags)
    pendingBlockAll = policy.blockAll
    pendingAllowedTargets = policy.allowedTargets
    pendingSource = policy.source
    with(externalCp) { setMapDpPolicy(policy.blockAll, policy.allowedTargets, policy.source) }
}

listenTo<MapLoadFinishedEvent> {
    // 以最终 rules.tags 为准刷新策略（回档时 SaveIO.load 在 readDataPatches 后才完整解析 rules）。
    val policy = resolvePolicy(rules.tags)
    pendingBlockAll = policy.blockAll
    pendingAllowedTargets = policy.allowedTargets
    pendingSource = policy.source
    with(externalCp) { setMapDpPolicy(policy.blockAll, policy.allowedTargets, policy.source) }

    if (policy.blockAll) {
        runCatching {
            val message = with(externalCp) { unloadAllServerCpsForMapTag("地图标签 @nodp") }
            logger.info("地图标签禁止DP：${message.replace(Regex("\\[[^\\]]*]"), "")}")
        }.onFailure {
            logger.warning("地图标签 @nodp 卸载DP失败: ${it.message}")
        }
        return@listenTo
    }

    val targets = policy.allowedTargets ?: return@listenTo
    if (targets.isEmpty()) return@listenTo

    if (info.provider == MapRegistry.SaveProvider) {
        val missingTargets = mutableListOf<String>()
        targets.forEach { target ->
            val (adopted, message) = runCatching {
                with(externalCp) { adoptServerCpIfLoadedInWorld(target, "地图标签 @dp (存档恢复)") }
            }.getOrElse { error ->
                logger.warning("地图标签从存档接管DP异常 target=$target: ${error.stackTraceToString()}")
                false to ""
            }
            if (adopted) {
                val clean = message.replace(Regex("\\[[^\\]]*]"), "")
                logger.info("地图标签从存档接管DP成功 target=$target: $clean")
            } else {
                missingTargets += target
            }
        }
        missingTargets.forEach { target ->
            runCatching {
                val result = with(externalCp) { loadServerCp(target, "地图标签 @dp (回档补载)") }
                val clean = result.replace(Regex("\\[[^\\]]*]"), "")
                if (result.contains("[red]")) logger.warning("地图标签回档补载DP失败 target=$target: $clean")
                else logger.info("地图标签回档补载DP成功 target=$target: $clean")
            }.onFailure {
                logger.warning("地图标签回档补载DP异常 target=$target: ${it.stackTraceToString()}")
            }
        }
        return@listenTo
    }

    // 先撤掉当前已加载的DP，保证本局只保留地图标签指定的集合。
    runCatching {
        with(externalCp) { unloadAllServerCpsForMapTag("地图标签 @dp 清理旧DP") }
    }.onFailure {
        logger.warning("地图标签 @dp 清理旧DP失败: ${it.message}")
    }
    targets.forEach { target ->
        runCatching {
            val result = with(externalCp) { loadServerCp(target, "地图标签 @dp") }
            val clean = result.replace(Regex("\\[[^\\]]*]"), "")
            if (result.contains("[red]")) logger.warning("地图标签加载DP失败 target=$target: $clean")
            else logger.info("地图标签加载DP成功 target=$target: $clean")
        }.onFailure {
            logger.warning("地图标签加载DP异常 target=$target: ${it.stackTraceToString()}")
        }
    }
}

onEnable {
    logger.info("地图DP标签已启用：支持 [@dp=文件名.zip,文件名2.zip] 与 [@nodp]")
}

onDisable {
    pendingBlockAll = false
    pendingAllowedTargets = null
    pendingSource = ""
}
