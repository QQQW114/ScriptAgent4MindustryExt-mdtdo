@file:Depends("coreMindustry/contentsTweaker", "读取当前已加载CP")
@file:Depends("coreMindustry/menu", "CP管理菜单")
@file:Depends("wayzer/reGrief/worldResyncCoordinator", "世界重同步串行协调")
@file:Depends("wayzer/map/externalCpHotReload", "服务器CP快速加载")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.map

import arc.util.serialization.Jval
import coreLibrary.lib.PermissionApi
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.actionRow
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.groupHeading
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.world.blocks.defense.turrets.ContinuousTurret
import mindustry.world.blocks.defense.turrets.ItemTurret
import mindustry.world.blocks.defense.turrets.LiquidTurret
import mindustry.world.blocks.defense.turrets.PowerTurret
import mindustry.world.blocks.defense.turrets.Turret
import wayzer.user.TrustLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

name = "世界处理器与CP管理"

private val trustLevel = contextScript<TrustLevel>()
private val contentsTweaker = contextScript<coreMindustry.ContentsTweaker>()
private val worldResync = contextScript<wayzer.reGrief.WorldResyncCoordinator>()
private val externalCp = contextScript<ExternalCpHotReload>()
private val cpNameRegex = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
private var cpAdminContentBaseline: Any? = null

private fun ensureCpAdminContentBaseline(): Any {
    cpAdminContentBaseline?.let { return it }
    return with(contentsTweaker) { captureContentStateSnapshotAny("CP管理脚本启用基线") }
        .also {
            cpAdminContentBaseline = it
            logger.info("CP管理已记录内容基线")
        }
}

private data class LoadedCpInfo(
    val index: Int,
    val name: String?,
    val patchName: String?,
    val jsonName: String?,
    val raw: String,
    val error: Boolean,
    val warnings: List<String>,
)

private fun loadedCpPatches(): List<LoadedCpInfo> {
    val infos = mutableListOf<LoadedCpInfo>()
    var index = 0
    for (patch in with(contentsTweaker) { loadedPatchInfos() }) {
        index++
        val raw = patch.patch
        val patchName = patch.name
        val jsonName = cpNameRegex.find(raw)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
        val name = listOfNotNull(patchName, jsonName)
            .distinct()
            .joinToString(" / ")
            .ifBlank { null }
        infos += LoadedCpInfo(
            index = index,
            name = name,
            patchName = patchName,
            jsonName = jsonName,
            raw = raw,
            error = patch.error,
            warnings = patch.warnings,
        )
    }
    return infos
}

private fun cpPreview(patch: String, limit: Int = 90): String =
    patch.replace('\n', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(limit)

private fun loadedDataAssets() = with(contentsTweaker) { loadedDataAssetInfos() }

private fun dataAssetTypeName(type: String): String = when (type.lowercase()) {
    "patch" -> "属性Patch"
    "content" -> "内容定义"
    "bundle" -> "语言包"
    "image" -> "贴图"
    "sound" -> "音效"
    "music" -> "音乐"
    else -> type
}

private fun dataAssetSummaryText(): String {
    val assets = loadedDataAssets()
    if (assets.isEmpty()) return "[yellow]当前没有可列出的v159 Data Assets（或当前端未提供allAssets接口）。"
    val counts = assets.groupingBy { it.type }.eachCount().toSortedMap()
    return "[cyan]v159 Data Assets：[white]${assets.size} 个  " +
            counts.entries.joinToString("  ") { (type, count) -> "[gray]${dataAssetTypeName(type)}:[white]$count" }
}

private fun dataAssetListText(): String {
    val assets = loadedDataAssets()
    if (assets.isEmpty()) return dataAssetSummaryText()
    return buildString {
        appendLine(dataAssetSummaryText())
        assets.forEach { asset ->
            val status = when {
                asset.error -> "[red]失败"
                asset.warnings.isNotEmpty() -> "[yellow]警告${asset.warnings.size}"
                else -> "[green]正常"
            }
            val contentType = asset.contentType?.let { "/$it" }.orEmpty()
            appendLine("[gray]${asset.index}. [gold]${dataAssetTypeName(asset.type)}$contentType [white]${asset.fullPath.ifBlank { asset.name }} [gray]($status[gray])")
        }
        appendLine("[gray]使用 /cp dp <编号> 查看单项详情；Patch卸载仍使用 /cp unload <Patch编号>，两套编号互不混用。")
    }.trimEnd()
}

private fun dataAssetDetailText(index: Int): String {
    val asset = loadedDataAssets().getOrNull(index - 1)
        ?: return "[red]没有编号为 [white]$index[red] 的v159 Data Asset。"
    val warnings = if (asset.warnings.isEmpty()) "[green]无" else
        asset.warnings.take(12).joinToString("\n") { "[yellow]- [white]$it" } +
                if (asset.warnings.size > 12) "\n[gray]... 还有 ${asset.warnings.size - 12} 条" else ""
    return buildString {
        appendLine("[cyan]Data Asset详情 #[white]${asset.index}")
        appendLine("[cyan]类型：[white]${dataAssetTypeName(asset.type)}${asset.contentType?.let { " / $it" }.orEmpty()}")
        appendLine("[cyan]路径：[white]${asset.fullPath.ifBlank { asset.path }}")
        appendLine("[cyan]名称：[white]${asset.name.ifBlank { "未知" }}")
        asset.loadedContent?.let { appendLine("[cyan]已加载内容：[white]$it") }
        asset.cached?.let { appendLine("[cyan]缓存状态：[white]${if (it) "已缓存" else "未缓存"}") }
        asset.hash?.let { appendLine("[cyan]SHA-256缓存标识：[gray]$it") }
        appendLine("[cyan]错误状态：[white]${if (asset.error) "[red]失败" else "[green]正常"}")
        appendLine("[cyan]警告：\n$warnings")
        asset.preview?.let { appendLine("[cyan]内容预览：\n[gray]$it") }
    }.trimEnd()
}

private fun knownCpTagNames(): List<String> =
    with(contentsTweaker) { patchList }.filter { it.isNotBlank() }

private fun currentAppliedPatchStrings(): List<String> = with(contentsTweaker) { currentPatchStrings() }

private fun normalizeCpPatch(patch: String): String? = runCatching {
    val raw = patch
        .replace("+=", "+")
        .replace("#", "arg")
        .replace(Regex("""(:)([\u4e00-\u9fa5][^,\}\]]*)""")) { m ->
            val sep = m.groupValues[1]
            val text = m.groupValues[2].trim()
            "$sep\"$text\""
        }
        .replace(Regex("(?<=\\{|,|\\s)([a-zA-Z0-9_-]+):"), "\"$1\":")
        .replace(Regex(":\\s*([a-zA-Z_-]+)(?=\\s*[},])")) { m ->
            ":\"${m.groupValues[1]}\""
        }
    Jval.read(raw).toString(Jval.Jformat.plain)
}.getOrNull()

private fun turretHasNoValidAmmoType(turret: Turret): Boolean = when (turret) {
    is ItemTurret -> turret.ammoTypes.entries().none { it.value != null }
    is LiquidTurret -> turret.ammoTypes.entries().none { it.value != null }
    is PowerTurret -> turret.shootType == null
    is ContinuousTurret -> turret.shootType == null
    else -> false
}

private fun sanitizeInvalidTurretAmmo(build: Turret.TurretBuild): Boolean {
    val turret = build.block as? Turret
    var changed = false
    var total = 0

    if (!build.ammo.isEmpty) {
        var i = build.ammo.size - 1
        while (i >= 0) {
            val entry = build.ammo.get(i)
            val bullet = runCatching { entry.type() }.getOrNull()
            if (entry.amount <= 0 || bullet == null) {
                build.ammo.remove(i)
                changed = true
            } else {
                total += entry.amount.coerceAtLeast(0)
            }
            i--
        }
    }

    if (changed) build.totalAmmo = total.coerceAtMost(turret?.maxAmmo ?: total)

    val unsafeNullAmmo = runCatching { build.hasAmmo() && build.peekAmmo() == null }.getOrDefault(false)
    val noValidAmmoType = turret?.let(::turretHasNoValidAmmoType) ?: false
    if (unsafeNullAmmo || noValidAmmoType) {
        runCatching { build.tile.setNet(Blocks.air) }
            .onFailure { logger.warning("CP管理炮塔弹药保护：移除异常炮塔失败 ${build.block.name}: ${it.message}") }
        return true
    }

    return changed
}

private fun sanitizeInvalidTurretAmmo(reason: String = ""): Int {
    var fixed = 0
    Groups.build.toList().forEach { build ->
        val turret = build as? Turret.TurretBuild ?: return@forEach
        if (sanitizeInvalidTurretAmmo(turret)) fixed++
    }
    if (fixed > 0) {
        logger.warning("CP管理炮塔弹药保护：清理 $fixed 个无效弹药炮塔${if (reason.isBlank()) "" else " ($reason)"}")
    }
    return fixed
}

private fun applyCpPatches(patches: List<String>, reason: String) {
    cpAdminContentBaseline?.let { baseline ->
        with(contentsTweaker) { restoreContentStateSnapshotAny(baseline, "CP管理重放前恢复:$reason") }
    }
    with(contentsTweaker) { applyPatchStrings(patches) }
    sanitizeInvalidTurretAmmo(reason)
}

private suspend fun sendWorldDataCompat(player: mindustry.gen.Player) {
    with(worldResync) { resyncWorldAndAssets(player, "CP管理变更") }
}

private fun syncWorldAfterCpChange(reason: String) {
    val players = Groups.player.toList().filter { it.con != null && !it.isLocal }
    if (players.isEmpty()) return
    launch(Dispatchers.game) {
        players.forEachIndexed { index, p ->
            if (index > 0) delay(350L)
            runCatching {
                if (p.con != null) {
                    sendWorldDataCompat(p)
                }
            }.onFailure {
                logger.warning("CP管理同步玩家 ${p.plainName()} 失败($reason): ${it.message}")
            }
        }
    }
}

private data class CpActionResult(
    val success: Boolean,
    val message: String,
)

private fun removeCpFromTweakerRuntime(rawPatch: String) {
    with(contentsTweaker) {
        val keep = contentPatches.toList().filterNot { it == rawPatch }
        contentPatches.clear()
        keep.forEach { contentPatches.add(it) }
    }
}

private fun disableCpTags(info: LoadedCpInfo): List<String> {
    val candidates = setOfNotNull(info.patchName, info.jsonName, info.name).filter { it.isNotBlank() }.toSet()
    val removed = mutableListOf<String>()
    val currentPatchList = with(contentsTweaker) { patchList }
    val keep = currentPatchList.filter { name ->
        val tagPatch = state.map.tags.get("CT@$name")
        val normalized = tagPatch?.let { patch -> normalizeCpPatch(patch) }
        val matched = name in candidates || normalized == info.raw
        if (matched) {
            removed += name
            state.map.tags.remove("CT@$name")
        }
        !matched
    }
    with(contentsTweaker) { patchList = keep }
    return removed
}

private fun unloadCp(info: LoadedCpInfo, disableTags: Boolean, operator: String?): CpActionResult {
    val current = currentAppliedPatchStrings()
    if (info.index !in 1..current.size || current.getOrNull(info.index - 1) != info.raw) {
        return CpActionResult(false, "CP列表已变化，请刷新菜单后重试。")
    }

    val previousRuntime = with(contentsTweaker) { contentPatches.toList() }
    val previousPatchList = with(contentsTweaker) { patchList }
    val previousTags = previousPatchList.associateWith { state.map.tags.get("CT@$it") }
    val remaining = current.filterIndexed { i, _ -> i != info.index - 1 }
    return runCatching {
        removeCpFromTweakerRuntime(info.raw)
        val removedNames = if (disableTags) disableCpTags(info) else emptyList()
        applyCpPatches(remaining, "管理员${if (disableTags) "禁用" else "临时卸载"}CP")
        syncWorldAfterCpChange("管理员${if (disableTags) "禁用" else "临时卸载"}CP")
        val nameText = info.name ?: "CP#${info.index}"
        logger.info("管理员 ${operator ?: "未知"} ${if (disableTags) "禁用并卸载" else "临时卸载"} CP: $nameText")
        val tagText = if (removedNames.isNotEmpty()) "，已移除记录：${removedNames.joinToString("、")}" else ""
        CpActionResult(true, "[green]已${if (disableTags) "禁用并卸载" else "临时卸载"}：[white]$nameText$tagText\n[gray]已分批同步世界数据；若客户端仍显示异常，可手动 /sync 或重进。")
    }.getOrElse {
        runCatching {
            with(contentsTweaker) {
                contentPatches.clear()
                previousRuntime.forEach { patch -> contentPatches.add(patch) }
                patchList = previousPatchList
            }
            previousTags.forEach { (name, patch) ->
                if (patch == null) state.map.tags.remove("CT@$name") else state.map.tags.put("CT@$name", patch)
            }
            applyCpPatches(current, "管理员CP操作失败回滚")
        }.onFailure { rollback ->
            logger.warning("CP管理回滚失败: ${rollback.message}")
        }
        CpActionResult(false, "[red]操作失败：[white]${it.message ?: it.javaClass.simpleName}")
    }
}

private fun cpListText(): String {
    val patches = loadedCpPatches()
    val tagNames = knownCpTagNames()
    return buildString {
        appendLine(dataAssetSummaryText())
        appendLine("[cyan]属性Patch视图：[white]${patches.size} 个")
        if (tagNames.isNotEmpty()) {
            appendLine("[gray]地图/ContentsTweaker记录名：[white]${tagNames.joinToString("、")}")
        }
        if (patches.isEmpty()) {
            appendLine("[yellow]当前没有已加载属性Patch。")
        } else {
            patches.forEach { info ->
                val nameText = info.name ?: "CP#${info.index}"
                val status = when {
                    info.error -> "[red]失败"
                    info.warnings.isNotEmpty() -> "[yellow]警告${info.warnings.size}"
                    else -> "[green]正常"
                }
                appendLine("[gray]${info.index}. [gold]$nameText[gray] [$status[gray]] - ${cpPreview(info.raw)}")
            }
        }
        appendLine("[gray]/cp dp 查看完整v159资产；/cp files 查看服务器CP；/cp load <文件名|编号> 可不经投票快速加载。")
    }.trimEnd()
}

private fun cpDetailText(index: Int): String {
    val info = loadedCpPatches().getOrNull(index - 1)
        ?: return "[red]没有编号为 [white]$index[red] 的已加载CP/数据包。"
    val nameText = info.name ?: "CP#${info.index}"
    val status = when {
        info.error -> "[red]失败"
        info.warnings.isNotEmpty() -> "[yellow]有警告"
        else -> "[green]正常"
    }
    val warnings = if (info.warnings.isEmpty()) {
        "[green]无"
    } else {
        info.warnings.take(8).joinToString("\n") { "[yellow]- [white]$it" } +
                if (info.warnings.size > 8) "\n[gray]... 还有 ${info.warnings.size - 8} 条警告" else ""
    }
    return """
        |[cyan]CP详情 #[white]${info.index}
        |[cyan]名称：[gold]$nameText
        |[cyan]状态：[white]$status
        |[cyan]警告：
        |$warnings
        |[cyan]内容预览：
        |[gray]${cpPreview(info.raw, 1200)}
    """.trimMargin()
}

private fun paginateSnippet(raw: String, page: Int, chunkSize: Int = 600): Triple<String, Int, Int> {
    val clean = raw.replace("\r", "")
    if (clean.isEmpty()) return Triple("", 1, 1)
    val totalPages = ((clean.length + chunkSize - 1) / chunkSize).coerceAtLeast(1)
    val safePage = page.coerceIn(1, totalPages)
    val start = (safePage - 1) * chunkSize
    val end = (start + chunkSize).coerceAtMost(clean.length)
    return Triple(clean.substring(start, end), safePage, totalPages)
}

private suspend fun openCpConfirmMenu(player: Player, info: LoadedCpInfo, disableTags: Boolean): Boolean {
    val nameText = MenuV4Theme.stripColorMarkup(info.name ?: "CP#${info.index}")
    val previewSafe = MenuV4Theme.stripColorMarkup(cpPreview(info.raw, 200)).replace("[", "[[")
    val actionLabel = if (disableTags) "禁用并卸载" else "临时卸载"
    val hintText = if (disableTags) {
        "[red]确认后会从当前已应用CP与地图CP记录中移除。"
    } else {
        "[yellow]确认后仅从当前已应用CP中移除。"
    }
    val message = buildString {
        appendLine("[yellow]目标：[white]$nameText")
        appendLine("[lightgray]编号：#${info.index}")
        appendLine("[lightgray]预览：$previewSafe")
        appendLine()
        append(hintText)
    }
    val confirmed = MenuV4.confirm(
        player = player,
        title = "确认${actionLabel}CP",
        message = message,
        confirmText = MenuV4Theme.tint(if (disableTags) MenuV4Theme.DANGER else MenuV4Theme.WARNING, "确认执行"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
        confirmIcon = if (disableTags) "trash" else "ok",
    )
    if (!confirmed) return false
    val result = unloadCp(info, disableTags, player.name)
    player.sendMessage(result.message)
    return result.success
}

private suspend fun openCpDetailMenu(player: Player, index: Int, fromList: Boolean = false) {
    val initialInfo = loadedCpPatches().getOrNull(index - 1)
    if (initialInfo == null) {
        player.sendMessage("[red]没有编号为 [white]$index[red] 的已加载CP/数据包。")
        if (!fromList) openCpPatchListMenu(player)
        return
    }
    MenuV4.openModal(
        player = player,
        title = "CP详情 #${initialInfo.index}",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        var codePage by state(1)
        ui {
            val selfModal = this@openModal
            val info = loadedCpPatches().getOrNull(index - 1) ?: initialInfo
            val nameText = info.name ?: "CP#${info.index}"
            val (codeSlice, safeCodePage, totalCodePages) = paginateSnippet(info.raw, codePage)
            codePage = safeCodePage

            val tempUnloadAct = action("wp_cp_unload_temp") {
                val ok = openCpConfirmMenu(player, info, disableTags = false)
                if (ok && !selfModal.isClosed) selfModal.close()
            }
            val disableUnloadAct = action("wp_cp_unload_disable") {
                val ok = openCpConfirmMenu(player, info, disableTags = true)
                if (ok && !selfModal.isClosed) selfModal.close()
            }
            val refreshAct = action("wp_cp_detail_refresh") {
                selfModal.refresh()
            }
            val toListAct = action("wp_cp_detail_list") {
                selfModal.close()
                openCpPatchListMenu(player)
            }
            val codePrevAct = action("wp_cp_code_prev") {
                if (safeCodePage > 1) {
                    codePage = safeCodePage - 1
                    selfModal.refresh()
                }
            }
            val codeNextAct = action("wp_cp_code_next") {
                if (safeCodePage < totalCodePages) {
                    codePage = safeCodePage + 1
                    selfModal.refresh()
                }
            }

            responsiveModal(desktopWidth = 560f, compactWidth = 424f) {
                table(cell = { growX(); padBottom(4f) }) {
                    monoLabel("#${info.index}", color = MenuV4Theme.TEXT_MUTED, cell = { padRight(8f) })
                    label("[gold]$nameText", align = "left", wrap = true, cell = { growX() })
                    when {
                        info.error -> pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "失败"),
                            bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                            accentBarColor = MenuV4Theme.DANGER,
                            cell = { padLeft(6f) },
                        )
                        info.warnings.isNotEmpty() -> pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.WARNING, "警告 ${info.warnings.size}"),
                            bgColor = MenuV4Theme.PILL_ACCENT_BG,
                            accentBarColor = MenuV4Theme.WARNING,
                            cell = { padLeft(6f) },
                        )
                        else -> pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "正常"),
                            bgColor = MenuV4Theme.PILL_INFO_BG,
                            accentBarColor = MenuV4Theme.SUCCESS,
                            cell = { padLeft(6f) },
                        )
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                if (info.warnings.isNotEmpty()) {
                    row()
                    label("[cyan]警告（${info.warnings.size}）：", align = "left", cell = { growX(); padBottom(2f) })
                    row()
                    val warningText = buildString {
                        info.warnings.take(6).forEachIndexed { wIdx, w ->
                            if (wIdx > 0) append('\n')
                            append("- ").append(w.take(140))
                        }
                        if (info.warnings.size > 6) {
                            append("\n... 还有 ${info.warnings.size - 6} 条警告")
                        }
                    }
                    monoLabel(
                        text = warningText,
                        color = MenuV4Theme.WARNING,
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(6f) },
                    )
                }
                row()
                label(
                    "[cyan]内容预览（第 $safeCodePage / $totalCodePages 页）：",
                    align = "left",
                    cell = { growX(); padBottom(3f) },
                )
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(6f) }) {
                    monoLabel(
                        text = codeSlice.ifEmpty { "(空)" },
                        color = MenuV4Theme.TEXT_SECONDARY,
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                if (totalCodePages > 1) {
                    row()
                    table(cell = { growX(); padBottom(6f) }) {
                        defaults { height(36f); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = "上一段",
                            icon = "left",
                            iconSize = 18f,
                            iconGap = 6f,
                            style = "flatBordert",
                            disabled = safeCodePage <= 1,
                            action = codePrevAct,
                        )
                        iconTextButton(
                            text = "下一段",
                            icon = "right",
                            iconRight = true,
                            iconSize = 18f,
                            iconGap = 6f,
                            style = "flatBordert",
                            disabled = safeCodePage >= totalCodePages,
                            action = codeNextAct,
                        )
                    }
                }
                row()
                table(cell = { growX(); padTop(2f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.WARNING, "临时卸载"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.WARNING,
                        style = "flatBordert",
                        action = tempUnloadAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "禁用并卸载"),
                        icon = "trash",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.DANGER,
                        style = "flatBordert",
                        action = disableUnloadAct,
                    )
                }
                row()
                table(cell = { growX(); padTop(2f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                    iconTextButton(
                        text = "刷新详情",
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        style = "flatBordert",
                        action = refreshAct,
                    )
                    if (!fromList) {
                        iconTextButton(
                            text = "Patch列表",
                            icon = "list",
                            iconSize = 18f,
                            iconGap = 6f,
                            style = "flatBordert",
                            action = toListAct,
                        )
                    }
                }
            }
        }
    }
}

private suspend fun openCpPatchListMenu(player: Player) {
    MenuV4.open(
        player = player,
        title = "属性Patch列表",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var curPage by state(1)
        ui {
            val selfMenu = this@open
            val patches = loadedCpPatches()
            val tagNames = knownCpTagNames()
            val pageSize = 8
            val totalPages = ((patches.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            val safePage = curPage.coerceIn(1, totalPages)
            curPage = safePage
            val startIdx = (safePage - 1) * pageSize
            val pageItems = patches.drop(startIdx).take(pageSize)

            val refreshAct = action("wp_patch_refresh") { selfMenu.refresh() }
            val toRootAct = action("wp_patch_root") {
                selfMenu.close()
                openCpRootMenu(player)
            }
            val itemActions = pageItems.mapIndexed { idx, info ->
                action("wp_patch_item_$idx") {
                    openCpDetailMenu(player, info.index, fromList = true)
                    if (!selfMenu.isClosed) selfMenu.refresh()
                }
            }
            val prevAct = action("wp_patch_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfMenu.refresh()
                }
            }
            val nextAct = action("wp_patch_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfMenu.refresh()
                }
            }

            table(cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("世界处理器管理")
                    row()
                }
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                    table(align = "left", cell = { growX() }) {
                        label(dataAssetSummaryText(), align = "left", wrap = true, cell = { growX(); padBottom(2f) })
                        row()
                        val tagText = if (tagNames.isEmpty()) "无" else tagNames.joinToString("、")
                        label(
                            "[cyan]当前属性Patch：[white]${patches.size} 个  [lightgray]|  [cyan]记录名：[white]$tagText",
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(2f) },
                        )
                        row()
                        label(
                            "[yellow]临时卸载[lightgray]：仅移出当前已应用CP；[red]禁用并卸载[lightgray]：同时移除当前地图CP记录。",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    table(align = "right", cell = { padLeft(8f); align("top") }) {
                        iconTextButton(
                            text = "刷新",
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 5f,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = refreshAct,
                            cell = { height(36f) },
                        )
                        if (MenuNav.peek(player) == null) {
                            row()
                            iconTextButton(
                                text = "CP总览",
                                icon = "left",
                                iconSize = 18f,
                                iconGap = 5f,
                                style = "flatBordert",
                                padV = 4f,
                                padH = 10f,
                                action = toRootAct,
                                cell = { height(36f); padTop(4f) },
                            )
                        }
                    }
                }
                row()
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        if (pageItems.isEmpty()) {
                            emptyState(
                                message = "[yellow]当前没有已加载属性Patch\n[lightgray]可通过 /cp load 快速加载服务器CP",
                                icon = "infoCircle",
                                actionText = if (MenuNav.peek(player) == null) "返回CP总览" else "刷新列表",
                                onAction = if (MenuNav.peek(player) == null) toRootAct else refreshAct,
                            )
                        } else {
                            pageItems.forEachIndexed { idx, info ->
                                if (idx > 0) row()
                                val nameText = info.name ?: "CP#${info.index}"
                                val snippet = cpPreview(info.raw, if (colWidth < 600f) 56 else 96)
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 10f,
                                    action = itemActions[idx],
                                    cell = { growX() },
                                ) {
                                    table(cell = { growX() }) {
                                        monoLabel("#${info.index}", color = MenuV4Theme.TEXT_MUTED, cell = { padRight(8f) })
                                        label("[gold]$nameText", align = "left", wrap = true, cell = { growX() })
                                        when {
                                            info.error -> pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.DANGER, "失败"),
                                                bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                                accentBarColor = MenuV4Theme.DANGER,
                                                cell = { padLeft(6f) },
                                            )
                                            info.warnings.isNotEmpty() -> pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.WARNING, "警告 ${info.warnings.size}"),
                                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                accentBarColor = MenuV4Theme.WARNING,
                                                cell = { padLeft(6f) },
                                            )
                                            else -> pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "正常"),
                                                bgColor = MenuV4Theme.PILL_INFO_BG,
                                                accentBarColor = MenuV4Theme.SUCCESS,
                                                cell = { padLeft(6f) },
                                            )
                                        }
                                    }
                                    row()
                                    monoLabel(
                                        text = snippet.ifEmpty { "(无预览内容)" },
                                        color = MenuV4Theme.TEXT_SECONDARY,
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(4f) },
                                    )
                                }
                            }
                        }
                    }
                }
                row()
                pagerBar(
                    page = safePage,
                    totalPages = totalPages,
                    onPrev = prevAct,
                    onNext = nextAct,
                    extraText = "共 ${patches.size} 个",
                    cell = { growX(); padTop(4f) },
                )
            }
        }
    }
}

private suspend fun openDataAssetDetailMenu(player: Player, index: Int, fromList: Boolean = false) {
    val initialAsset = loadedDataAssets().getOrNull(index - 1)
    if (initialAsset == null) {
        player.sendMessage("[red]没有编号为 [white]$index[red] 的v159 Data Asset。")
        if (!fromList) openDataAssetListMenu(player)
        return
    }
    MenuV4.openModal(
        player = player,
        title = "Data Asset #${initialAsset.index}",
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        var previewPage by state(1)
        ui {
            val selfModal = this@openModal
            val asset = loadedDataAssets().getOrNull(index - 1) ?: initialAsset
            val typeLabel = "${dataAssetTypeName(asset.type)}${asset.contentType?.let { " / $it" }.orEmpty()}"
            val rawPreview = asset.preview.orEmpty()
            val (previewSlice, safePreviewPage, totalPreviewPages) = paginateSnippet(rawPreview, previewPage)
            previewPage = safePreviewPage

            val refreshAct = action("wp_dp_detail_refresh") { selfModal.refresh() }
            val toListAct = action("wp_dp_detail_list") {
                selfModal.close()
                openDataAssetListMenu(player)
            }
            val previewPrevAct = action("wp_dp_preview_prev") {
                if (safePreviewPage > 1) {
                    previewPage = safePreviewPage - 1
                    selfModal.refresh()
                }
            }
            val previewNextAct = action("wp_dp_preview_next") {
                if (safePreviewPage < totalPreviewPages) {
                    previewPage = safePreviewPage + 1
                    selfModal.refresh()
                }
            }

            responsiveModal(desktopWidth = 560f, compactWidth = 424f) {
                table(cell = { growX(); padBottom(4f) }) {
                    monoLabel("#${asset.index}", color = MenuV4Theme.TEXT_MUTED, cell = { padRight(8f) })
                    label("[gold]$typeLabel", align = "left", wrap = true, cell = { growX() })
                    when {
                        asset.error -> pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "失败"),
                            bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                            accentBarColor = MenuV4Theme.DANGER,
                            cell = { padLeft(6f) },
                        )
                        asset.warnings.isNotEmpty() -> pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.WARNING, "警告 ${asset.warnings.size}"),
                            bgColor = MenuV4Theme.PILL_ACCENT_BG,
                            accentBarColor = MenuV4Theme.WARNING,
                            cell = { padLeft(6f) },
                        )
                        else -> pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "正常"),
                            bgColor = MenuV4Theme.PILL_INFO_BG,
                            accentBarColor = MenuV4Theme.SUCCESS,
                            cell = { padLeft(6f) },
                        )
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(6f) }) {
                    val metaText = buildString {
                        appendLine("路径: ${asset.fullPath.ifBlank { asset.path }}")
                        appendLine("名称: ${asset.name.ifBlank { "未知" }}")
                        asset.loadedContent?.let { appendLine("已加载内容: $it") }
                        asset.cached?.let { appendLine("缓存状态: ${if (it) "已缓存" else "未缓存"}") }
                        asset.hash?.let { append("SHA-256: $it") }
                    }.trimEnd()
                    monoLabel(metaText, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX() })
                }
                if (asset.warnings.isNotEmpty()) {
                    row()
                    label("[cyan]警告（${asset.warnings.size}）：", align = "left", cell = { growX(); padBottom(2f) })
                    row()
                    val warningText = buildString {
                        asset.warnings.take(6).forEachIndexed { wIdx, w ->
                            if (wIdx > 0) append('\n')
                            append("- ").append(w.take(140))
                        }
                        if (asset.warnings.size > 6) {
                            append("\n... 还有 ${asset.warnings.size - 6} 条")
                        }
                    }
                    monoLabel(warningText, color = MenuV4Theme.WARNING, align = "left", wrap = true, cell = { growX(); padBottom(6f) })
                }
                if (rawPreview.isNotBlank()) {
                    row()
                    label(
                        "[cyan]内容预览（第 $safePreviewPage / $totalPreviewPages 页）：",
                        align = "left",
                        cell = { growX(); padBottom(3f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padBottom(6f) }) {
                        monoLabel(previewSlice, color = MenuV4Theme.TEXT_SECONDARY, align = "left", wrap = true, cell = { growX() })
                    }
                    if (totalPreviewPages > 1) {
                        row()
                        table(cell = { growX(); padBottom(6f) }) {
                            defaults { height(36f); pad(3f); uniformX(); growX() }
                            iconTextButton(
                                text = "上一段",
                                icon = "left",
                                iconSize = 18f,
                                iconGap = 6f,
                                style = "flatBordert",
                                disabled = safePreviewPage <= 1,
                                action = previewPrevAct,
                            )
                            iconTextButton(
                                text = "下一段",
                                icon = "right",
                                iconRight = true,
                                iconSize = 18f,
                                iconGap = 6f,
                                style = "flatBordert",
                                disabled = safePreviewPage >= totalPreviewPages,
                                action = previewNextAct,
                            )
                        }
                    }
                }
                row()
                table(cell = { growX(); padTop(2f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                    iconTextButton(
                        text = "刷新详情",
                        icon = "refresh",
                        iconSize = 18f,
                        iconGap = 6f,
                        style = "flatBordert",
                        action = refreshAct,
                    )
                    if (!fromList) {
                        iconTextButton(
                            text = "DP列表",
                            icon = "list",
                            iconSize = 18f,
                            iconGap = 6f,
                            style = "flatBordert",
                            action = toListAct,
                        )
                    }
                }
            }
        }
    }
}

private suspend fun openDataAssetListMenu(player: Player) {
    MenuV4.open(
        player = player,
        title = "v159 Data Assets",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var curPage by state(1)
        ui {
            val selfMenu = this@open
            val assets = loadedDataAssets()
            val pageSize = 8
            val totalPages = ((assets.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            val safePage = curPage.coerceIn(1, totalPages)
            curPage = safePage
            val startIdx = (safePage - 1) * pageSize
            val pageItems = assets.drop(startIdx).take(pageSize)

            val refreshAct = action("wp_dp_refresh") { selfMenu.refresh() }
            val toRootAct = action("wp_dp_root") {
                selfMenu.close()
                openCpRootMenu(player)
            }
            val itemActions = pageItems.mapIndexed { idx, item ->
                action("wp_dp_item_$idx") {
                    openDataAssetDetailMenu(player, item.index, fromList = true)
                }
            }
            val prevAct = action("wp_dp_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfMenu.refresh()
                }
            }
            val nextAct = action("wp_dp_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfMenu.refresh()
                }
            }

            table(cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("世界处理器管理")
                    row()
                }
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                    table(align = "left", cell = { growX() }) {
                        label(dataAssetSummaryText(), align = "left", wrap = true, cell = { growX(); padBottom(2f) })
                        row()
                        label(
                            "[lightgray]包含Patch、内容、语言包、贴图、音效与音乐；/cp unload 仅操作属性Patch。",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    table(align = "right", cell = { padLeft(8f); align("top") }) {
                        iconTextButton(
                            text = "刷新",
                            icon = "refresh",
                            iconSize = 18f,
                            iconGap = 5f,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = refreshAct,
                            cell = { height(36f) },
                        )
                        if (MenuNav.peek(player) == null) {
                            row()
                            iconTextButton(
                                text = "CP总览",
                                icon = "left",
                                iconSize = 18f,
                                iconGap = 5f,
                                style = "flatBordert",
                                padV = 4f,
                                padH = 10f,
                                action = toRootAct,
                                cell = { height(36f); padTop(4f) },
                            )
                        }
                    }
                }
                row()
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        if (pageItems.isEmpty()) {
                            emptyState(
                                message = dataAssetSummaryText(),
                                icon = "infoCircle",
                                actionText = if (MenuNav.peek(player) == null) "返回CP总览" else "刷新列表",
                                onAction = if (MenuNav.peek(player) == null) toRootAct else refreshAct,
                            )
                        } else {
                            pageItems.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                val typeLabel = "${dataAssetTypeName(item.type)}${item.contentType?.let { " / $it" }.orEmpty()}"
                                val pathLabel = item.fullPath.ifBlank { item.name }.take(if (colWidth < 600f) 44 else 84)
                                buttonTable(
                                    style = "flatBordert",
                                    margin = 10f,
                                    action = itemActions[idx],
                                    cell = { growX() },
                                ) {
                                    table(cell = { growX() }) {
                                        monoLabel("#${item.index}", color = MenuV4Theme.TEXT_MUTED, cell = { padRight(8f) })
                                        label("[gold]$typeLabel", align = "left", wrap = true, cell = { growX() })
                                        when {
                                            item.error -> pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.DANGER, "失败"),
                                                bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                                accentBarColor = MenuV4Theme.DANGER,
                                                cell = { padLeft(6f) },
                                            )
                                            item.warnings.isNotEmpty() -> pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.WARNING, "警告 ${item.warnings.size}"),
                                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                                accentBarColor = MenuV4Theme.WARNING,
                                                cell = { padLeft(6f) },
                                            )
                                            else -> pillTag(
                                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "正常"),
                                                bgColor = MenuV4Theme.PILL_INFO_BG,
                                                accentBarColor = MenuV4Theme.SUCCESS,
                                                cell = { padLeft(6f) },
                                            )
                                        }
                                    }
                                    row()
                                    monoLabel(
                                        text = pathLabel.ifEmpty { "(未命名)" },
                                        color = MenuV4Theme.TEXT_SECONDARY,
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(4f) },
                                    )
                                }
                            }
                        }
                    }
                }
                row()
                pagerBar(
                    page = safePage,
                    totalPages = totalPages,
                    onPrev = prevAct,
                    onNext = nextAct,
                    extraText = "共 ${assets.size} 项",
                    cell = { growX(); padTop(4f) },
                )
            }
        }
    }
}

private suspend fun openCpRootMenu(player: Player) {
    MenuV4.open(
        player = player,
        title = "CP/数据包管理",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        ui {
            val selfMenu = this@open
            val patches = loadedCpPatches()
            val assets = loadedDataAssets()
            val tagNames = knownCpTagNames()
            val wpDisabled = state.rules.disableWorldProcessors
            val wpEditAllowed = state.rules.allowEditWorldProcessors

            val patchesAct = action("wp_root_patches") {
                MenuNav.push(player, "返回CP总览") { openCpRootMenu(player) }
                selfMenu.close()
                openCpPatchListMenu(player)
            }
            val dpAct = action("wp_root_dp") {
                MenuNav.push(player, "返回CP总览") { openCpRootMenu(player) }
                selfMenu.close()
                openDataAssetListMenu(player)
            }
            val serverCpAct = action("wp_root_server_cp") {
                selfMenu.close()
                with(externalCp) { openServerCpManagementMenu(player) }
            }
            val refreshAct = action("wp_root_refresh") {
                selfMenu.refresh()
            }

            table(cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("世界处理器管理")
                    row()
                }
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX(); padBottom(8f) }) {
                            table(cell = { growX(); padBottom(4f) }) {
                                label("[gold]CP / 数据包与世界处理器状态", align = "left", cell = { growX() })
                                if (wpDisabled) {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "世处已关闭"),
                                        bgColor = MenuV4Theme.SURFACE_ALERT_BG,
                                        accentBarColor = MenuV4Theme.DANGER,
                                        cell = { padLeft(6f) },
                                    )
                                } else {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "世处已开启"),
                                        bgColor = MenuV4Theme.PILL_INFO_BG,
                                        accentBarColor = MenuV4Theme.SUCCESS,
                                        cell = { padLeft(6f) },
                                    )
                                }
                                if (wpEditAllowed) {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.WARNING, "全员可编"),
                                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                        accentBarColor = MenuV4Theme.WARNING,
                                        cell = { padLeft(6f) },
                                    )
                                } else {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "编辑锁定"),
                                        bgColor = MenuV4Theme.PILL_MUTED_BG,
                                        accentBarColor = MenuV4Theme.TEXT_MUTED,
                                        cell = { padLeft(6f) },
                                    )
                                }
                            }
                            row()
                            divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                            row()
                            label(dataAssetSummaryText(), align = "left", wrap = true, cell = { growX(); padBottom(3f) })
                            row()
                            val tagSummary = if (tagNames.isEmpty()) "无" else tagNames.joinToString("、")
                            label(
                                "[cyan]属性Patch视图：[white]${patches.size} 个  [lightgray]|  [cyan]记录：[white]$tagSummary",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(4f) },
                            )
                            row()
                            label(
                                "[lightgray]服务器CP快捷加载复用外部CP系统的v159校验、失败回滚与串行世界重同步，不经过投票。",
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                        row()
                        groupHeading("管理模块", padTop = 4f, padBottom = 4f)
                        row()
                        if (colWidth >= 600f) {
                            table(cell = { growX() }) {
                                defaults { height(56f); pad(4f); uniformX(); growX() }
                                buttonTable(style = "flatBordert", margin = 10f, action = patchesAct) {
                                    table(align = "left", cell = { growX() }) {
                                        label("[gold]属性Patch列表", align = "left", cell = { growX() })
                                        row()
                                        label("[lightgray]${patches.size} 个 / 可卸载或禁用", align = "left", cell = { growX(); padTop(2f) })
                                    }
                                }
                                buttonTable(style = "flatBordert", margin = 10f, action = dpAct) {
                                    table(align = "left", cell = { growX() }) {
                                        label("[gold]v159 DP资产列表", align = "left", cell = { growX() })
                                        row()
                                        label("[lightgray]完整 allAssets（${assets.size} 项）", align = "left", cell = { growX(); padTop(2f) })
                                    }
                                }
                                row()
                                buttonTable(style = "flatBordert", margin = 10f, action = serverCpAct) {
                                    table(align = "left", cell = { growX() }) {
                                        label("[green]服务器内置CP", align = "left", cell = { growX() })
                                        row()
                                        label("[lightgray]管理员快速热加载", align = "left", cell = { growX(); padTop(2f) })
                                    }
                                }
                                buttonTable(style = "flatBordert", margin = 10f, action = refreshAct) {
                                    table(align = "left", cell = { growX() }) {
                                        label("刷新当前状态", align = "left", cell = { growX() })
                                        row()
                                        label("[lightgray]重新读取已加载CP与资产", align = "left", cell = { growX(); padTop(2f) })
                                    }
                                }
                            }
                        } else {
                            table(cell = { growX() }) {
                                actionRow(
                                    title = "属性Patch列表",
                                    subtitle = "${patches.size} 个 / 可卸载或禁用",
                                    icon = "list",
                                    iconColor = MenuV4Theme.ACCENT,
                                    action = patchesAct,
                                )
                                row()
                                actionRow(
                                    title = "v159 DP资产列表",
                                    subtitle = "完整 allAssets（${assets.size} 项）",
                                    icon = "book",
                                    iconColor = MenuV4Theme.INFO,
                                    action = dpAct,
                                )
                                row()
                                actionRow(
                                    title = "服务器内置CP",
                                    subtitle = "管理员快速热加载",
                                    icon = "download",
                                    iconColor = MenuV4Theme.SUCCESS,
                                    action = serverCpAct,
                                )
                                row()
                                actionRow(
                                    title = "刷新当前状态",
                                    subtitle = "重新读取已加载CP与资产",
                                    icon = "refresh",
                                    iconColor = MenuV4Theme.TEXT_SECONDARY,
                                    action = refreshAct,
                                    cell = { growX(); padBottom(0f) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun worldProcessorStatus(): String =
    if (state.rules.disableWorldProcessors) "[red]已关闭" else "[green]已开启"

private fun worldProcessorEditStatus(): String =
    if (state.rules.allowEditWorldProcessors) "[yellow]允许所有玩家编辑" else "[green]仅编辑器/地图测试环境可编辑"

/**
 * 世界处理器编辑权限防护（用户反馈：不满4级的玩家也能编辑世界处理器）。
 *
 * 定位结果：
 * - 原生限制层：LogicBlock 的编辑门槛只有两个——(1) 服务器侧 tileConfig 按队伍校验
 *   （tile.interactable(player.team())），无任何“信任等级/管理员”校验；(2) privileged
 *   世界处理器还需要 accessible()（编辑器/测试图/allowEditWorldProcessors 全局规则）。
 *   vanilla 规则本身没有“管理员才能编辑”的概念，allowEditWorldProcessors 一旦为真，
 *   所有玩家（同队伍）都能编辑世界处理器，这是上游刻意为之的全局开关（见 /worldprocessor status 提示）。
 * - 权限链路：/worldprocessor /worldprocessorquiet /cp 均为 wayzer.admin.worldProcessor（@admin），
 *   菜单/帮助快速跳转通过 RootCommands.handleInput -> Commands.Root.handle，先执行 Permission
 *   attr 再执行 body，不存在越权路径。
 * - 因此服务端能做的防护：地图加载时若规则被作者/存档设定为 allowEditWorldProcessors=true，
 *   立即自动锁定（可配置），并把原值与处置记录到状态/日志，防止“全服可编辑世界处理器”。
 * - 边界：开启后（/worldprocessor edit on）仍按原生语义允许所有玩家编辑；此开关是管理员显式授权。
 */
private val worldProcessorEditAutoLock by config.key(true, "换图时若地图规则允许所有玩家编辑世界处理器，自动锁定为关闭")
private var worldProcessorLoadedEditValue: Boolean? = null

private fun applyWorldProcessorEditAutoLock(source: String) {
    val loaded = state.rules.allowEditWorldProcessors
    worldProcessorLoadedEditValue = loaded
    if (!worldProcessorEditAutoLock || !loaded) return
    state.rules.allowEditWorldProcessors = false
    Call.setRules(state.rules)
    logger.warning(
        "[世界处理器编辑] $source 检测到地图规则 allowEditWorldProcessors=true（原值=允许所有玩家编辑），" +
                "已自动锁定为关闭；如需开启请由4级/admin使用 /worldprocessor edit on（开启后所有玩家可编辑）。"
    )
    Groups.player.forEach { p ->
        if (with(trustLevel) { isSeniorAdminOrHigher(p) }) {
            p.sendMessage(
                "[yellow][世界处理器编辑] 当前地图规则允许所有玩家编辑世界处理器，系统已自动关闭该权限。" +
                        "[gray]如确需开放请使用 /worldprocessor edit on（注意：开启后所有玩家均可编辑）。"
            )
        }
    }
}

listen<EventType.WorldLoadEvent> { applyWorldProcessorEditAutoLock("WorldLoad") }

private fun setWorldProcessorEnabled(enabled: Boolean, operator: String?, announce: Boolean = true): String {
    val disabled = !enabled
    val changed = state.rules.disableWorldProcessors != disabled
    state.rules.disableWorldProcessors = disabled
    Call.setRules(state.rules)
    val message = if (enabled) {
        "[green]世界处理器已被管理员开启"
    } else {
        "[red]世界处理器已被管理员关闭"
    }
    if (announce) broadcast(message.with())
    else operator?.let { logger.info("世界处理器静默${if (enabled) "开启" else "关闭"} by $it") }
    if (!changed) {
        operator?.let { logger.info("世界处理器状态未变化: enabled=$enabled by $it") }
    }
    return message
}

private fun setWorldProcessorEditAllowed(allowed: Boolean, operator: String?, announce: Boolean = true): String {
    val changed = state.rules.allowEditWorldProcessors != allowed
    state.rules.allowEditWorldProcessors = allowed
    Call.setRules(state.rules)
    val message = if (allowed) {
        "[yellow]世界处理器编辑已被管理员开启：所有玩家现在都可以编辑世界处理器。"
    } else {
        "[green]世界处理器编辑已被管理员关闭。"
    }
    if (announce) broadcast(message.with())
    else operator?.let { logger.info("世界处理器编辑静默${if (allowed) "开启" else "关闭"} by $it") }
    if (!changed) {
        operator?.let { logger.info("世界处理器编辑状态未变化: allow=$allowed by $it") }
    }
    return message
}

command("cp", "管理指令：列出当前已经加载的CP/数据包") {
    usage = "[menu|patches|dp [编号]|files|load <服务器CP文件名/编号>|编号|unload <Patch编号>|disable <Patch编号>]"
    aliases = listOf("contentpatch", "内容包", "数据包")
    permission = "wayzer.admin.worldProcessor"
    body {
        val p = player
        when (arg.getOrNull(0)?.lowercase()) {
            null, "menu", "菜单" -> {
                if (p != null) openCpRootMenu(p) else reply(cpListText().asPlaceHoldString())
            }
            "list", "status", "状态", "总览" -> reply(cpListText().asPlaceHoldString())
            "patches", "patch", "属性", "补丁" -> {
                if (p != null) openCpPatchListMenu(p) else reply(cpListText().asPlaceHoldString())
            }
            "dp", "data", "assets", "asset", "数据资产", "资产" -> {
                val index = arg.getOrNull(1)?.toIntOrNull()
                if (p != null) {
                    if (index == null) openDataAssetListMenu(p) else openDataAssetDetailMenu(p, index)
                } else {
                    reply((if (index == null) dataAssetListText() else dataAssetDetailText(index)).asPlaceHoldString())
                }
            }
            "files", "file", "server", "服务器cp", "内置cp" -> {
                if (p != null && arg[0].lowercase() in setOf("server", "服务器cp", "内置cp")) {
                    with(externalCp) { openServerCpManagementMenu(p) }
                } else {
                    reply(with(externalCp) { serverCpFileListText() }.asPlaceHoldString())
                }
            }
            "load", "reload", "加载", "重载", "快速加载" -> {
                val target = arg.getOrNull(1)
                    ?: returnReply("[red]请输入服务器CP文件名或编号，例如：[white]/cp load 1".with())
                val result = with(externalCp) { loadServerCp(target, p?.name ?: "控制台") }
                reply(result.asPlaceHoldString())
            }
            "unload", "卸载", "临时卸载" -> {
                val index = arg.getOrNull(1)?.toIntOrNull() ?: returnReply("[red]请输入要临时卸载的CP编号。".with())
                val info = loadedCpPatches().getOrNull(index - 1) ?: returnReply("[red]没有编号为 [white]$index[red] 的已加载CP/数据包。".with())
                val result = unloadCp(info, disableTags = false, operator = p?.name ?: "控制台")
                reply(result.message.asPlaceHoldString())
            }
            "disable", "禁用", "remove", "移除" -> {
                val index = arg.getOrNull(1)?.toIntOrNull() ?: returnReply("[red]请输入要禁用并卸载的CP编号。".with())
                val info = loadedCpPatches().getOrNull(index - 1) ?: returnReply("[red]没有编号为 [white]$index[red] 的已加载CP/数据包。".with())
                val result = unloadCp(info, disableTags = true, operator = p?.name ?: "控制台")
                reply(result.message.asPlaceHoldString())
            }
            else -> {
                val index = arg.getOrNull(0)?.toIntOrNull()
                if (index == null) replyUsage() else {
                    if (p != null) openCpDetailMenu(p, index) else reply(cpDetailText(index).asPlaceHoldString())
                }
            }
        }
    }
}

command("worldprocessor", "管理指令：控制世界处理器并查看CP") {
    aliases = listOf("wp", "世界处理器")
    usage = "<status|on|off|edit on|edit off|cp>"
    permission = "wayzer.admin.worldProcessor"
    body {
        when (arg.getOrNull(0)?.lowercase()) {
            null, "status", "状态" -> reply(
                """
                    |[cyan]世界处理器运行状态：[white]{status}
                    |[cyan]世界处理器编辑权限：[white]{editStatus}
                    |[gray]自动锁定：[white]{autoLock}[gray]（换图时若地图规则开放编辑会自动关闭；原值=[white]{loadedValue}[gray]）
                    |[gray]提示：原版规则 allowEditWorldProcessors 是全局开关，开启后不是只允许管理员，而是允许所有玩家编辑世界处理器。
                """.trimMargin().with(
                    "status" to worldProcessorStatus(),
                    "editStatus" to worldProcessorEditStatus(),
                    "autoLock" to if (worldProcessorEditAutoLock) "开启" else "关闭",
                    "loadedValue" to (worldProcessorLoadedEditValue?.let { if (it) "允许所有玩家编辑" else "仅编辑器/测试环境" } ?: "未知"),
                )
            )
            "on", "enable", "open", "开启", "启用", "开" -> setWorldProcessorEnabled(true, player?.name ?: "控制台")
            "off", "disable", "close", "关闭", "禁用", "关" -> setWorldProcessorEnabled(false, player?.name ?: "控制台")
            "edit", "编辑" -> when (arg.getOrNull(1)?.lowercase()) {
                "on", "enable", "open", "开启", "启用", "开", "allow" -> setWorldProcessorEditAllowed(true, player?.name ?: "控制台")
                "off", "disable", "close", "关闭", "禁用", "关", "deny" -> setWorldProcessorEditAllowed(false, player?.name ?: "控制台")
                null, "status", "状态" -> reply("[cyan]世界处理器编辑权限：[white]{editStatus}".with("editStatus" to worldProcessorEditStatus()))
                else -> replyUsage()
            }
            "cp", "cps", "list", "列表", "数据包" -> {
                val index = arg.getOrNull(1)?.toIntOrNull()
                reply((if (index == null) cpListText() else cpDetailText(index)).asPlaceHoldString())
            }
            else -> replyUsage()
        }
    }
}

command("worldprocessorquiet", "管理指令：静默控制世界处理器，不全局播报") {
    aliases = listOf("wpq", "静默世处", "静默世界处理器")
    usage = "<status|on|off|edit on|edit off>"
    permission = "wayzer.admin.worldProcessor"
    body {
        val operator = player?.name ?: "控制台"
        when (arg.getOrNull(0)?.lowercase()) {
            null, "status", "状态" -> reply(
                """
                    |[cyan]世界处理器运行状态：[white]{status}
                    |[cyan]世界处理器编辑权限：[white]{editStatus}
                    |[gray]此指令修改状态时仅回复操作者/控制台，不会全局播报。
                """.trimMargin().with("status" to worldProcessorStatus(), "editStatus" to worldProcessorEditStatus())
            )
            "on", "enable", "open", "开启", "启用", "开" -> reply(setWorldProcessorEnabled(true, operator, announce = false).with())
            "off", "disable", "close", "关闭", "禁用", "关" -> reply(setWorldProcessorEnabled(false, operator, announce = false).with())
            "edit", "编辑" -> when (arg.getOrNull(1)?.lowercase()) {
                "on", "enable", "open", "开启", "启用", "开", "allow" -> reply(setWorldProcessorEditAllowed(true, operator, announce = false).with())
                "off", "disable", "close", "关闭", "禁用", "关", "deny" -> reply(setWorldProcessorEditAllowed(false, operator, announce = false).with())
                null, "status", "状态" -> reply("[cyan]世界处理器编辑权限：[white]{editStatus}".with("editStatus" to worldProcessorEditStatus()))
                else -> replyUsage()
            }
            else -> replyUsage()
        }
    }
}

onEnable {
    ensureCpAdminContentBaseline()
}

PermissionApi.registerDefault("wayzer.admin.worldProcessor", group = "@admin")
