@file:Depends("coreMindustry/menu", "技能分类菜单")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/trustPoint", "MDC")
@file:Depends("wayzer/user/playerTitle", "称号")
@file:Depends("wayzer/map/funRuleModes", "临时玩法规则工具")
@file:Depends("coreMindustry/contentsTweaker", "临时内容补丁")
@file:Depends("coreMindustry/utilTextInput", "神权菜单输入")

package wayzer.user.ext

import arc.audio.Sound
import arc.graphics.Color
import arc.math.Interp
import arc.math.Mathf
import arc.math.geom.Point2
import arc.math.geom.Vec2
import arc.struct.Seq
import arc.util.pooling.Pools
import arc.util.serialization.Jval
import cf.wayzer.placehold.PlaceHoldApi.with
import coreMindustry.MenuV3
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuNav
import coreMindustry.lib.RootCommands
import coreMindustry.lib.broadcast
import coreMindustry.lib.game
import coreMindustry.lib.hasPermission
import kotlin.time.Duration.Companion.seconds
import mindustry.Vars
import mindustry.content.Blocks
import mindustry.content.Fx
import mindustry.content.Items
import mindustry.content.Liquids
import mindustry.content.Planets
import mindustry.content.StatusEffects
import mindustry.content.UnitTypes
import mindustry.content.Weathers
import mindustry.ctype.ContentType
import mindustry.ctype.MappableContent
import mindustry.ctype.UnlockableContent
import mindustry.entities.Fires
import mindustry.entities.abilities.Ability
import mindustry.entities.abilities.UnitSpawnAbility
import mindustry.entities.units.StatusEntry
import mindustry.entities.Damage
import mindustry.entities.Effect
import mindustry.entities.bullet.BulletType
import mindustry.entities.bullet.ContinuousBulletType
import mindustry.entities.bullet.LiquidBulletType
import mindustry.game.Team
import mindustry.gen.BlockUnitc
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.type.StatusEffect
import mindustry.type.UnitType
import mindustry.type.Weapon
import mindustry.world.Block
import mindustry.world.blocks.defense.Wall
import mindustry.world.blocks.defense.turrets.ContinuousTurret
import mindustry.world.blocks.defense.turrets.ItemTurret
import mindustry.world.blocks.defense.turrets.PowerTurret
import mindustry.world.blocks.defense.turrets.Turret
import mindustry.world.blocks.defense.turrets.LiquidTurret
import mindustry.world.blocks.environment.StaticWall
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.lang.reflect.Modifier
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.random.Random

val seniorityLevel = contextScript<wayzer.user.SeniorityLevel>()
val trustLevel = contextScript<wayzer.user.TrustLevel>()
val trustPoint = contextScript<wayzer.user.TrustPoint>()
val playerTitle = contextScript<wayzer.user.PlayerTitle>()
val funRules = contextScript<wayzer.map.FunRuleModes>()
val contentsTweaker = contextScript<coreMindustry.ContentsTweaker>()
val textInput = contextScript<coreMindustry.UtilTextInput>()

fun levelOrder(player: Player): Int {
    val uid = PlayerData[player].id
    return with(seniorityLevel) { getSeniorityLevelOrder(uid, player) }
}

fun requiredOrder(code: String): Int = with(seniorityLevel) { seniorityLevelOrder(code) }
// 3++ 是有限插件协管；即使被手动设置为资历4，也不开放管理员技能。
fun skillAdmin(player: Player): Boolean =
    !with(trustLevel) { isPluginAdmin(player) } && with(seniorityLevel) { isSeniorityAdmin(player) }
fun godMenuAllowed(player: Player): Boolean = with(trustLevel) { isTrustAdmin(player) }

fun levelError(player: Player, required: String): String? =
    if (levelOrder(player) >= requiredOrder(required)) null else "需要至少资历 ${required} 级才能使用该技能"

fun spendSkillCost(player: Player, cost: Int, code: String): Boolean {
    if (cost <= 0) return true
    SkillCostManager.freeCostSponsor()?.let { sponsor ->
        player.sendMessage("[yellow]本局技能消费由 [white]$sponsor[yellow] 买单，本次免除 [white]$cost MDC")
        return true
    }
    return with(trustPoint) { spendTrustPoints(PlayerData[player].id, cost, "Skill:$code") }
}

fun canAffordSkillCost(player: Player, cost: Int): Boolean {
    if (cost <= 0) return true
    if (SkillCostManager.freeCostSponsor() != null) return true
    return with(trustPoint) { getCachedTrustPoints(PlayerData[player].id) } >= cost
}

fun categoryVisible(player: Player, category: SkillMenuCategory): Boolean {
    val order = levelOrder(player)
    return when (category) {
        SkillMenuCategory.Common -> true
        SkillMenuCategory.Level2 -> order >= requiredOrder("2")
        SkillMenuCategory.Level3 -> order >= requiredOrder("3")
        SkillMenuCategory.Shop -> true
        SkillMenuCategory.Admin -> skillAdmin(player)
    }
}

private val SKILL_TAB_COMMON = 0
private val SKILL_TAB_LEVEL2 = 1
private val SKILL_TAB_LEVEL3 = 2
private val SKILL_TAB_SHOP = 3
private val SKILL_TAB_PROTOCOL = 4
private val SKILL_TAB_ADMIN = 5
private val SKILL_CENTER_PAGE_SIZE = 4

// 技能中心 UI 比例偏好（不改 .kt，复用 MdtStorage.getSetting/setSetting 异步落盘）
private val SKILL_SCALE_MIN_PCT = 55
private val SKILL_SCALE_MAX_PCT = 130
private val SKILL_SCALE_STEP_PCT = 5
private val SKILL_SCALE_DEFAULT_PCT = 100
private val SKILL_SCALE_CACHE_TTL_MILLIS = 10 * 60_000L
private val SKILL_SCALE_FLUSH_INTERVAL_MILLIS = 15_000L
private val SKILL_SCALE_KEY_PREFIX = "skill.uiScale."

private val skillScaleCache = ConcurrentHashMap<String, Int>()
private val skillScaleTouchedAt = ConcurrentHashMap<String, Long>()
private val skillScaleDirty = ConcurrentHashMap<String, Int>()

@Volatile
private var skillScaleLoopEnabled = false

private fun skillScaleUid(player: Player): String = PlayerData[player].id

private suspend fun skillScalePct(player: Player): Int {
    val uid = skillScaleUid(player)
    val now = System.currentTimeMillis()
    skillScaleTouchedAt[uid] = now
    skillScaleCache[uid]?.let { return it }
    val loaded = runCatching {
        withContext(Dispatchers.IO) { MdtStorage.getSetting(SKILL_SCALE_KEY_PREFIX + uid) }
    }.getOrNull()?.trim()?.toIntOrNull()
        ?.coerceIn(SKILL_SCALE_MIN_PCT, SKILL_SCALE_MAX_PCT)
        ?: SKILL_SCALE_DEFAULT_PCT
    skillScaleCache[uid] = loaded
    return loaded
}

private suspend fun skillUiScale(player: Player): Float =
    MenuV3.defaultScale(player) * (skillScalePct(player) / 100f)

private suspend fun changeSkillScale(player: Player, deltaPct: Int): Int {
    val uid = skillScaleUid(player)
    val next = (skillScalePct(player) + deltaPct).coerceIn(SKILL_SCALE_MIN_PCT, SKILL_SCALE_MAX_PCT)
    skillScaleCache[uid] = next
    skillScaleTouchedAt[uid] = System.currentTimeMillis()
    skillScaleDirty[uid] = next
    return next
}

private fun setSkillScalePct(player: Player, pct: Int): Int {
    val uid = skillScaleUid(player)
    val clamped = pct.coerceIn(SKILL_SCALE_MIN_PCT, SKILL_SCALE_MAX_PCT)
    skillScaleCache[uid] = clamped
    skillScaleTouchedAt[uid] = System.currentTimeMillis()
    skillScaleDirty[uid] = clamped
    return clamped
}

private fun resetSkillScale(player: Player) {
    setSkillScalePct(player, SKILL_SCALE_DEFAULT_PCT)
}

private fun flushSkillScale() {
    skillScaleDirty.entries.toList().forEach { (uid, pct) ->
        val value = if (pct == SKILL_SCALE_DEFAULT_PCT) null else pct.toString()
        runCatching { MdtStorage.setSetting(SKILL_SCALE_KEY_PREFIX + uid, value) }
            .onSuccess { skillScaleDirty.remove(uid, pct) }
            .onFailure { logger.warning("[Skills] UI缩放偏好落库失败($uid): ${it.message}") }
    }
    val deadline = System.currentTimeMillis() - SKILL_SCALE_CACHE_TTL_MILLIS
    skillScaleCache.keys.filter { (skillScaleTouchedAt[it] ?: 0L) < deadline }.forEach {
        skillScaleCache.remove(it)
        skillScaleTouchedAt.remove(it)
    }
}

fun skillMenuNameColor(category: SkillMenuCategory): String = when (category) {
    SkillMenuCategory.Common -> "[cyan]"
    SkillMenuCategory.Level2 -> "[green]"
    SkillMenuCategory.Level3 -> "[purple]"
    SkillMenuCategory.Shop -> "[cyan]"
    SkillMenuCategory.Admin -> "[gold]"
}

val readableSkillCategories = setOf(
    SkillMenuCategory.Common,
    SkillMenuCategory.Level2,
    SkillMenuCategory.Level3,
    SkillMenuCategory.Shop,
)

fun skillCategoryMenuTitle(category: SkillMenuCategory): String =
    if (category in readableSkillCategories) {
        "${skillMenuNameColor(category)}${category.displayName}[]"
    } else category.displayName

private fun compactSkillRule(rule: String): String = rule
    .replace(" MDC", "MDC")
    .replace("使用", "用")
    .replace("冷却", "冷")
    .replace("秒", "s")
    .replace("一局一次", "1局1次")
    .replace("每天一次", "每日1次")
    .replace("noskill禁用 / PVP禁用", "禁noskill/PVP")
    .replace("PVP与noskill禁用", "禁PVP/noskill")
    .replace(" / ", " ")
    .replace("，", " ")
    .trim()

private fun formatSkillCenterV3Option(entry: SkillMenuEntry, singleLine: Boolean = false): String {
    val cleanDesc = if (entry.category == SkillMenuCategory.Admin) {
        entry.description.removePrefix("管理员技能：").trim()
    } else entry.description
    val parts = cleanDesc.split("；", limit = 2)
    val effect = parts.getOrNull(0)?.trim().orEmpty()
    val rule = parts.getOrNull(1)?.trim().orEmpty()
    val titlePart = when {
        entry.code.startsWith("proto_") -> entry.displayName
        else -> "${skillMenuNameColor(entry.category)}${entry.displayName}[]"
    }
    if (singleLine) {
        val shortEffect = if (effect.length > 10) effect.take(10) + "…" else effect
        val compact = compactSkillRule(rule)
        val shortRule = if (compact.length > 14) compact.take(14) + "…" else compact
        return buildString {
            append(titlePart)
            if (shortEffect.isNotBlank()) append(" [lightgray]$shortEffect")
            if (shortRule.isNotBlank()) append(" [gold]($shortRule)")
        }
    }
    return buildString {
        append(titlePart)
        if (effect.isNotBlank() || rule.isNotBlank()) append("\n")
        if (effect.isNotBlank()) {
            val maxEffect = if (rule.isBlank()) 34 else 20
            val shortEffect = if (effect.length > maxEffect) effect.take(maxEffect) + "…" else effect
            append("[lightgray]$shortEffect")
        }
        if (rule.isNotBlank()) {
            val compact = compactSkillRule(rule)
            val shortRule = if (compact.length > 26) compact.take(26) + "…" else compact
            if (effect.isNotBlank()) append("  ")
            append("[gold]($shortRule)")
        }
    }
}

private fun skillCenterRestrictionHint(): String {
    val flags = mutableListOf<String>()
    if (Vars.state.rules.pvp) flags += "[red]PVP模式[]"
    if (Vars.state.rules.tags.getBool("@noSkills")) flags += "[orange]本图@noSkills[]"
    if (Vars.state.rules.tags.getBool("@pureNoLevel3Skills")) flags += "[yellow]纯净模式[]"
    return if (flags.isEmpty()) "[green]正常开放[]" else flags.joinToString("[gray] / ")
}

private fun skillExtraEntryLabel(entry: SkillMainMenuEntry, compact: Boolean = false): String {
    if (compact) {
        return when (entry.code.lowercase()) {
            "lottery_hall" -> "[gold]抽奖[]"
            "hybrid" -> "[pink]杂交[]"
            "godmenu" -> "[gold]神权[]"
            else -> entry.optionText.lineSequence().firstOrNull()?.trim().orEmpty().take(4).ifBlank { entry.code }
        }
    }
    return entry.optionText.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { entry.code }
}

private fun skillExtraEntryIcon(code: String): String = when (code.lowercase()) {
    "lottery_hall" -> "effect"
    "hybrid" -> "units"
    "godmenu" -> "admin"
    else -> "star"
}

suspend fun openSkillCenterMenuV3(
    player: Player,
    initialTab: Int = SKILL_TAB_COMMON,
    selectedPage: Int = 1,
) {
    val commonEntries = SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Common)
    val canLevel2 = categoryVisible(player, SkillMenuCategory.Level2)
    val canLevel3 = categoryVisible(player, SkillMenuCategory.Level3)
    val canAdmin = categoryVisible(player, SkillMenuCategory.Admin)
    val level2Entries = if (canLevel2) SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Level2) else emptyList()
    val level3Entries = if (canLevel3) SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Level3) else emptyList()
    val shopAllEntries = SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Shop)
    val regularShopEntries = shopAllEntries.filter { !it.code.startsWith("proto_") }
    val protocolEntries = shopAllEntries.filter { it.code.startsWith("proto_") }
        .sortedWith(
            compareByDescending<SkillMenuEntry> { if (it.displayName.startsWith("[red]")) 2 else 1 }
                .thenBy { it.code }
        )
    val adminEntries = if (canAdmin) SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Admin) else emptyList()
    val extraEntries = SkillMainMenuRegistry.visibleEntries(player)

    val seniorityCode = with(seniorityLevel) { getSeniorityLevelCode(player) }
    val currentMdc = with(trustPoint) { getCachedTrustPoints(PlayerData[player].id) }
    val freeSponsor = SkillCostManager.freeCostSponsor()

    val normalizedInitialTab = when (initialTab) {
        SKILL_TAB_LEVEL2 -> if (canLevel2) SKILL_TAB_LEVEL2 else SKILL_TAB_COMMON
        SKILL_TAB_LEVEL3 -> if (canLevel3) SKILL_TAB_LEVEL3 else SKILL_TAB_COMMON
        SKILL_TAB_ADMIN -> if (canAdmin) SKILL_TAB_ADMIN else SKILL_TAB_COMMON
        SKILL_TAB_SHOP -> if (regularShopEntries.isEmpty() && protocolEntries.isNotEmpty()) SKILL_TAB_PROTOCOL else SKILL_TAB_SHOP
        SKILL_TAB_PROTOCOL -> SKILL_TAB_PROTOCOL
        else -> SKILL_TAB_COMMON
    }

    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 620f
        optionHeight = 46f
        cellPad = 3f
        val scalePct = skillScalePct(player)
        val effScale = skillUiScale(player)
        uiScale = effScale
        val compactMode = effScale < 0.88f || player.con.mobile

        var tab by stateKey(normalizedInitialTab, keyPrefix = "skillCenterTab")
        var page by stateKey(selectedPage.coerceAtLeast(1), keyPrefix = "skillCenterPage")

        val activeList = when (tab) {
            SKILL_TAB_LEVEL2 -> level2Entries
            SKILL_TAB_LEVEL3 -> level3Entries
            SKILL_TAB_SHOP -> regularShopEntries
            SKILL_TAB_PROTOCOL -> protocolEntries
            SKILL_TAB_ADMIN -> adminEntries
            else -> commonEntries
        }
        val perPage = if (player.con.mobile) 3 else SKILL_CENTER_PAGE_SIZE
        val totalPages = ((activeList.size + perPage - 1) / perPage).coerceAtLeast(1)
        val curPage = page.coerceIn(1, totalPages)
        page = curPage
        val pageItems = activeList.drop((curPage - 1) * perPage).take(perPage)

        title = "技能中心"

        // 第一行 Tab：通用 / 2级 / 3级（经典阶梯技能合并同页切换）
        column(3) {
            option(if (tab == SKILL_TAB_COMMON) "[cyan]▶ 通用 (${commonEntries.size})[]" else "[lightgray]通用 (${commonEntries.size})") {
                if (tab != SKILL_TAB_COMMON) {
                    tab = SKILL_TAB_COMMON
                    page = 1
                }
                refresh()
            }
            val l2Label = when {
                !canLevel2 -> "[gray]2级 (需资历2)"
                tab == SKILL_TAB_LEVEL2 -> "[green]▶ 2级 (${level2Entries.size})[]"
                else -> "[lightgray]2级 (${level2Entries.size})"
            }
            option(l2Label) {
                if (!canLevel2) {
                    player.sendMessage("[yellow]需要至少资历 2 级才能使用 2 级技能（输入 /seniority 查看进度）。")
                } else {
                    if (tab != SKILL_TAB_LEVEL2) {
                        tab = SKILL_TAB_LEVEL2
                        page = 1
                    }
                    refresh()
                }
            }
            val l3Label = when {
                !canLevel3 -> "[gray]3级 (需资历3)"
                tab == SKILL_TAB_LEVEL3 -> "[purple]▶ 3级 (${level3Entries.size})[]"
                else -> "[lightgray]3级 (${level3Entries.size})"
            }
            option(l3Label) {
                if (!canLevel3) {
                    player.sendMessage("[yellow]需要至少资历 3 级才能使用 3 级技能（输入 /seniority 查看进度）。")
                } else {
                    if (tab != SKILL_TAB_LEVEL3) {
                        tab = SKILL_TAB_LEVEL3
                        page = 1
                    }
                    refresh()
                }
            }
        }

        // 第二行 Tab：商店技能 / 协议技能 /（管理技能）
        column(if (canAdmin) 3 else 2) {
            option(if (tab == SKILL_TAB_SHOP) "[cyan]▶ 商店技能 (${regularShopEntries.size})[]" else "[lightgray]商店技能 (${regularShopEntries.size})") {
                if (tab != SKILL_TAB_SHOP) {
                    tab = SKILL_TAB_SHOP
                    page = 1
                }
                refresh()
            }
            option(if (tab == SKILL_TAB_PROTOCOL) "[gold]▶ 协议技能 (${protocolEntries.size})[]" else "[lightgray]协议技能 (${protocolEntries.size})") {
                if (tab != SKILL_TAB_PROTOCOL) {
                    tab = SKILL_TAB_PROTOCOL
                    page = 1
                }
                refresh()
            }
            if (canAdmin) {
                option(if (tab == SKILL_TAB_ADMIN) "[gold]▶ 管理技能 (${adminEntries.size})[]" else "[lightgray]管理技能 (${adminEntries.size})") {
                    if (tab != SKILL_TAB_ADMIN) {
                        tab = SKILL_TAB_ADMIN
                        page = 1
                    }
                    refresh()
                }
            }
        }

        val barColor = when (tab) {
            SKILL_TAB_LEVEL2 -> "#84f491"
            SKILL_TAB_LEVEL3 -> "#c882ff"
            SKILL_TAB_PROTOCOL, SKILL_TAB_ADMIN -> "#ffd37f"
            else -> "#5ce1e6"
        }
        accentBar(barColor, 3f)

        // 状态与说明卡片
        panel("skillCenterStatus", background = "pane-solid", margin = 6f) {
            val mdcText = if (freeSponsor != null) "[green]本局免费(${freeSponsor}买单)[]" else "[gold]$currentMdc MDC[]"
            val tabTip = when (tab) {
                SKILL_TAB_COMMON -> "[cyan]通用技能[] · 全员可用，直接点击释放"
                SKILL_TAB_LEVEL2 -> "[green]2级技能[] · 资历2级开放，直接点击释放"
                SKILL_TAB_LEVEL3 -> "[purple]3级技能[] · 无视普通@noSkills（纯净模式禁用）"
                SKILL_TAB_SHOP -> "[cyan]常规商店技能[] · 可在 /skillshop 解锁更多"
                SKILL_TAB_PROTOCOL -> "[gold]协议技能[] · [red]超越/[gold]传说协议[]经抽奖或商店解锁"
                SKILL_TAB_ADMIN -> "[gold]管理员技能[] · 无视 @noSkills 与 PVP 限制"
                else -> ""
            }
            label(
                "[cyan]资历：[white]${seniorityCode}级  [gray]|  [cyan]余额：$mdcText  [gray]|  [cyan]状态：${skillCenterRestrictionHint()}\n$tabTip",
                align = "center",
                wrap = true,
            )
        }

        // UI 比例调节条（放中上部便于手机横屏直接点到，样式与帖子系统保持一致）
        column(4) {
            option("缩小 −") { changeSkillScale(player, -SKILL_SCALE_STEP_PCT); refresh() }
            option("[lightgray]缩放 ${scalePct}%") { refresh() }
            option("放大 ＋") { changeSkillScale(player, SKILL_SCALE_STEP_PCT); refresh() }
            option("重置") { resetSkillScale(player); refresh() }
        }

        if (activeList.isEmpty()) {
            panel("skillCenterEmpty", background = "pane-solid", margin = 10f) {
                val emptyMsg = when (tab) {
                    SKILL_TAB_PROTOCOL -> "[yellow]你尚未解锁任何协议技能。\n[lightgray]可通过 [gold]/lottery[] 抽奖获取，或在 [cyan]/skillshop[] 协议分区直购。"
                    SKILL_TAB_SHOP -> "[yellow]你尚未解锁常规商店技能，可在 [cyan]/skillshop[] 购买。"
                    else -> "[yellow]当前分类暂无可用技能。"
                }
                label(emptyMsg, align = "center", wrap = true)
            }
            if (tab == SKILL_TAB_SHOP || tab == SKILL_TAB_PROTOCOL) {
                column(2) {
                    option("[gold]前往抽奖大厅", icon = "effect") {
                        MenuNav.push(player, "返回技能中心") {
                            launch(Dispatchers.game) { openSkillCenterMenuV3(player, tab, curPage) }
                        }
                        close()
                        launch(Dispatchers.game) { RootCommands.handleInput("/lottery", player, "/") }
                    }
                    option("[cyan]前往技能商店", icon = "box") {
                        MenuNav.push(player, "返回技能中心") {
                            launch(Dispatchers.game) { openSkillCenterMenuV3(player, tab, curPage) }
                        }
                        close()
                        launch(Dispatchers.game) { RootCommands.handleInput("/skillshop", player, "/") }
                    }
                }
            }
        } else {
            pageItems.forEach { entry ->
                option(formatSkillCenterV3Option(entry, singleLine = compactMode)) {
                    close()
                    launch(Dispatchers.game) { RootCommands.handleInput(entry.command, player, "/") }
                }
            }
            repeat((perPage - pageItems.size).coerceAtLeast(0)) {
                space()
            }

            column(3) {
                option(if (curPage > 1) "[cyan]◀ 上一页" else "[gray]上一页") {
                    if (curPage > 1) {
                        page = curPage - 1
                        refresh()
                    }
                }
                option("[white]第 $curPage / $totalPages 页") {
                    refresh()
                }
                option(if (curPage < totalPages) "[cyan]下一页 ▶" else "[gray]下一页") {
                    if (curPage < totalPages) {
                        page = curPage + 1
                        refresh()
                    }
                }
            }
        }

        // 底部快捷扩展入口（技能商店 + 抽奖/杂交/神权等注册入口）
        val quickButtons = buildList<Triple<String, String?, suspend () -> Unit>> {
            add(Triple(if (compactMode) "[cyan]商店" else "[cyan]技能商店", if (compactMode) null else "box") {
                MenuNav.push(player, "返回技能中心") {
                    launch(Dispatchers.game) { openSkillCenterMenuV3(player, tab, curPage) }
                }
                close()
                launch(Dispatchers.game) { RootCommands.handleInput("/skillshop", player, "/") }
            })
            extraEntries.forEach { entry ->
                add(Triple(skillExtraEntryLabel(entry, compact = compactMode), if (compactMode) null else skillExtraEntryIcon(entry.code)) {
                    MenuNav.push(player, "返回技能中心") {
                        launch(Dispatchers.game) { openSkillCenterMenuV3(player, tab, curPage) }
                    }
                    close()
                    launch(Dispatchers.game) { entry.action(player) }
                })
            }
        }
        if (quickButtons.isNotEmpty()) {
            val cols = quickButtons.size.coerceIn(1, 4)
            column(cols) {
                quickButtons.forEach { (label, icon, act) ->
                    option(label, icon = icon) { act() }
                }
            }
        }

        if (MenuNav.peek(player) != null) {
            option("返回上一页", icon = "left") {
                val navTarget = MenuNav.take(player)
                close()
                navTarget?.let { target ->
                    runCatching { target.action() }.onFailure {
                        logger.warning("[Skills] 返回上一页失败: ${it.message}")
                    }
                }
            }
        }
    }.send().awaitWithTimeout(180.seconds)
}

suspend fun openSkillMainMenu(player: Player) {
    openSkillCenterMenuV3(player, SKILL_TAB_COMMON, 1)
}

suspend fun openShopSkillCategoryMenuV3(player: Player, selectedPage: Int = 1, initialTab: Int = 0) {
    val targetTab = if (initialTab == 1) SKILL_TAB_PROTOCOL else SKILL_TAB_SHOP
    openSkillCenterMenuV3(player, targetTab, selectedPage)
}

suspend fun openSkillCategoryMenu(player: Player, category: SkillMenuCategory, selectedPage: Int = 1) {
    val targetTab = when (category) {
        SkillMenuCategory.Common -> SKILL_TAB_COMMON
        SkillMenuCategory.Level2 -> SKILL_TAB_LEVEL2
        SkillMenuCategory.Level3 -> SKILL_TAB_LEVEL3
        SkillMenuCategory.Shop -> SKILL_TAB_SHOP
        SkillMenuCategory.Admin -> SKILL_TAB_ADMIN
    }
    openSkillCenterMenuV3(player, targetTab, selectedPage)
}

fun registerSkillMenu(
    code: String,
    displayName: String,
    category: SkillMenuCategory,
    description: String,
    command: String = "/skill $code",
    visible: suspend (Player) -> Boolean = { true },
) {
    SkillMenuRegistry.register(SkillMenuEntry(code, displayName, category, description, command, visible))
}

fun unitTypeByName(name: String): UnitType? =
    Vars.content.getByName<UnitType>(ContentType.unit, name)?.takeIf { it.constructor != null }

fun spawnAround(type: UnitType, player: Player, count: Int, radius: Float = 56f, configure: (mindustry.gen.Unit) -> Unit = {}) {
    val center = player.unit() ?: return
    repeat(count) {
        val angle = Random.nextFloat() * 360f
        val distance = Random.nextFloat() * radius
        val x = center.x + arc.math.Mathf.cosDeg(angle) * distance
        val y = center.y + arc.math.Mathf.sinDeg(angle) * distance
        type.create(player.team()).apply {
            set(x, y)
            configure(this)
            add()
        }
    }
}

fun clampedAimTarget(unit: mindustry.gen.Unit, maxDistance: Float): Vec2 {
    val target = Vec2(unit.aimX(), unit.aimY())
    val delta = target.sub(unit.x, unit.y)
    if (delta.len() > maxDistance) delta.setLength(maxDistance)
    return delta.add(unit.x, unit.y)
}

fun spawnBlitzWave(player: Player, count: Int, target: Vec2) {
    val source = player.unit() ?: return
    repeat(count) { index ->
        val angle = index * (360f / count.coerceAtLeast(1)) + Random.nextFloat() * 18f
        val spawnDistance = 10f + Random.nextFloat() * 18f
        val unit = UnitTypes.zenith.create(player.team()).apply {
            set(source.x + Mathf.cosDeg(angle) * spawnDistance, source.y + Mathf.sinDeg(angle) * spawnDistance)
            rotation(angleTo(target.x, target.y))
            addItem(Items.blastCompound, 60)
            apply(StatusEffects.fast, 60f * 5f)
            apply(StatusEffects.overdrive, 60f * 5f)
            apply(StatusEffects.shielded, 60f * 5f)
            add()
        }
        launch(Dispatchers.game) {
            val vec = Vec2()
            repeat(120) {
                if (!unit.isValid || unit.dead) return@launch
                val jitterX = target.x + Random.nextFloat() * 24f - 12f
                val jitterY = target.y + Random.nextFloat() * 24f - 12f
                if (Mathf.dst(unit.x, unit.y, jitterX, jitterY) <= 14f) {
                    unit.kill()
                    return@launch
                }
                vec.set(jitterX - unit.x, jitterY - unit.y).limit(unit.speed() * 3.2f)
                unit.moveAt(vec)
                unit.lookAt(jitterX, jitterY)
                delay(33L)
            }
            if (unit.isValid && !unit.dead) unit.kill()
        }
    }
}

fun setCoreZone(player: Player, range: IntRange) {
    val unit = player.unit() ?: return
    for (x in range) for (y in range) {
        Vars.world.tile(unit.tileX() + x, unit.tileY() + y)?.setFloorNet(Blocks.coreZone)
    }
}

fun setBlockSquare(player: Player, block: mindustry.world.Block, range: IntRange) {
    val unit = player.unit() ?: return
    for (x in range) for (y in range) {
        Vars.world.tile(unit.tileX() + x, unit.tileY() + y)?.setNet(block, player.team(), 0)
    }
}

fun randomWeather() = arrayOf(Weathers.rain, Weathers.snow, Weathers.sandstorm, Weathers.sporestorm, Weathers.fog).random()

fun randomFunUnit(): UnitType = arrayOf(
    UnitTypes.dagger, UnitTypes.mace, UnitTypes.fortress, UnitTypes.nova, UnitTypes.pulsar, UnitTypes.quasar,
    UnitTypes.crawler, UnitTypes.atrax, UnitTypes.spiroct, UnitTypes.poly, UnitTypes.mega, UnitTypes.flare,
    UnitTypes.horizon, UnitTypes.zenith, UnitTypes.antumbra, UnitTypes.elude, UnitTypes.avert, UnitTypes.obviate,
    UnitTypes.stell, UnitTypes.locus, UnitTypes.precept, UnitTypes.merui, UnitTypes.cleroi, UnitTypes.anthicus
).random()

fun placeBlockAtPlayer(player: Player, block: mindustry.world.Block, requireAir: Boolean = false): Boolean {
    val tile = player.unit()?.tileOn() ?: return false
    if (requireAir && tile.block() != Blocks.air) return false
    tile.setNet(block, player.team(), 0)
    return true
}

data class PrefabBlock(
    val dx: Int,
    val dy: Int,
    val block: Block,
    val rotation: Int = 0,
)

/**
 * 出生点保护：检查以脚下为锚点的矩形是否压到地图上的出生点标记（`Blocks.spawn` 覆盖层）。
 *
 * 背景（2026-09-12 用户反馈；2026-09-27 定口径）：
 * - 核心区（3x3/4x4）与预制防线（初级/标准）会往地上铺地板或放方块。`setFloorNet` 会把覆盖层一并清成 air，
 *   于是 `Blocks.spawn` 标记被抹掉，`WaveSpawner` 的 `overlayChange` 监听随即把它从刷怪点里移除；
 *   放方块则是直接占位，敌人即使刷出来也会卡在方块里 —— 两种都会让**敌人刷不出来**。
 * - 旧实现按 `tile.team() == rules.waveTeam` 过滤出生点，但出生点是覆盖层标记、`Tile.team()` 恒为 `derelict`
 *   （`build == null ? Team.derelict : build.team`），永远不相等 → 这套保护实际上从未生效。
 * - 现口径（用户 2026-09-27 选①）：**技能范围碰到任何 `Blocks.spawn` 标记就拒绝**。
 *   不按队伍过滤、也不再用 `rules.dropZoneRadius` 折算半径（那是"出生点保护圈"的语义，拿来判放置范围会误伤正常建造）；
 *   直接读地块覆盖层，等价于 `WaveSpawner.reset()` 收集刷怪点的判据，且不受刷怪点集合刷新时机影响。
 * - PvP 不需要额外豁免：用到本判定的放置类技能基本都带 `SkillNoPvp`（核心区3x3、预制防线）。
 */
fun spawnOverlapError(player: Player, range: IntRange, displayName: String): String? {
    val unit = player.unit() ?: return null
    val anchorX = unit.tileX()
    val anchorY = unit.tileY()
    var hits = 0
    var firstX = 0
    var firstY = 0
    for (x in range) for (y in range) {
        val tile = Vars.world.tile(anchorX + x, anchorY + y) ?: continue
        if (tile.overlay() !== Blocks.spawn) continue
        if (hits == 0) {
            firstX = tile.x.toInt()
            firstY = tile.y.toInt()
        }
        hits++
    }

    if (hits == 0) return null
    val where = if (hits > 1) "($firstX,$firstY) 等 $hits 格" else "($firstX,$firstY)"
    return "[red]$displayName 的放置范围压到了出生点标记 $where，" +
            "会抹掉或占住刷怪点导致敌人刷不出来，已拒绝释放。"
}

fun prefabAreaError(player: Player, range: IntRange, displayName: String): String? {
    val unit = player.unit() ?: return "[red]无法获取当前单位"
    val size = range.last - range.first + 1
    var outOfWorld = 0
    var occupied = 0
    for (x in range) for (y in range) {
        val tile = Vars.world.tile(unit.tileX() + x, unit.tileY() + y)
        if (tile == null) {
            outOfWorld++
        } else if (tile.block() != Blocks.air) {
            occupied++
        }
    }
    return when {
        outOfWorld > 0 -> "[red]$displayName 需要以脚下为锚点的 ${size}x${size} 空地，范围超出地图边界 ${outOfWorld} 格，无法释放。"
        occupied > 0 -> "[red]$displayName 需要以脚下为锚点的 ${size}x${size} 空地，范围内已有 ${occupied} 个方块，无法释放。"
        else -> null
    }
}

suspend fun placePrefabStage(
    team: Team,
    anchorX: Int,
    anchorY: Int,
    blocks: List<PrefabBlock>,
    delayMillis: Long = 120L,
) {
    blocks.forEach { entry ->
        val tile = Vars.world.tile(anchorX + entry.dx, anchorY + entry.dy) ?: return@forEach
        if (tile.block() != Blocks.air) return@forEach
        tile.setNet(entry.block, team, entry.rotation)
        Call.effect(Fx.placeBlock, tile.worldx(), tile.worldy(), entry.block.size.toFloat(), entry.block.mapColor)
        delay(delayMillis)
    }
}

suspend fun buildBasicPrefabDefense(player: Player) {
    val unit = player.unit() ?: return
    val team = player.team()
    val anchorX = unit.tileX()
    val anchorY = unit.tileY()
    placePrefabStage(team, anchorX, anchorY, listOf(PrefabBlock(0, 0, Blocks.arc)))
    placePrefabStage(
        team,
        anchorX,
        anchorY,
        listOf(
            PrefabBlock(1, 0, Blocks.solarPanel),
            PrefabBlock(0, 1, Blocks.solarPanel),
            PrefabBlock(1, 1, Blocks.battery),
        )
    )
    val walls = mutableListOf<PrefabBlock>()
    for (x in -1..2) for (y in -1..2) {
        if (x in 0..1 && y in 0..1) continue
        walls += PrefabBlock(x, y, Blocks.copperWall)
    }
    placePrefabStage(team, anchorX, anchorY, walls)
}

suspend fun buildStandardPrefabDefense(player: Player) {
    val unit = player.unit() ?: return
    val team = player.team()
    // 蓝瑟是 2x2 方块，setNet 需要以左下坐标作为锚点；这里直接使用玩家脚下格作为蓝瑟左下角。
    val anchorX = unit.tileX()
    val anchorY = unit.tileY()
    placePrefabStage(team, anchorX, anchorY, listOf(PrefabBlock(0, 0, Blocks.lancer)))

    val powerBlocks = mutableListOf<PrefabBlock>()
    for (x in -1..2) for (y in -1..2) {
        if (x in 0..1 && y in 0..1) continue
        powerBlocks += PrefabBlock(x, y, if (y == -1 && x in 0..1) Blocks.battery else Blocks.solarPanel)
    }
    placePrefabStage(team, anchorX, anchorY, powerBlocks)

    val walls = mutableListOf<PrefabBlock>()
    for (x in -2..3) for (y in -2..3) {
        if (x != -2 && x != 3 && y != -2 && y != 3) continue
        walls += PrefabBlock(x, y, Blocks.plastaniumWall)
    }
    placePrefabStage(team, anchorX, anchorY, walls)
}

fun smashWalls(player: Player, range: IntRange): Int {
    val unit = player.unit() ?: return 0
    var removed = 0
    for (x in range) for (y in range) {
        val tile = Vars.world.tile(unit.tileX() + x, unit.tileY() + y) ?: continue
        val block = tile.block()
        if (block is Wall || block is StaticWall) {
            tile.setNet(Blocks.air)
            removed++
        }
    }
    return removed
}

fun damageAllUnits(percent: Float) {
    Groups.unit.toList().forEach { unit ->
        if (unit.isValid && !unit.dead) unit.damage((unit.health * percent).coerceAtLeast(1f))
    }
}

val extinguishColor = Color.valueOf("80f8ff")
val tietieColor = Color.valueOf("ff77cc")
val nukeColor = Color.valueOf("d8b4ff")
val skillHealColor = Color.valueOf("84f491")
val extinguishWaterBullet by lazy {
    // 优先使用原版海啸(tsunami)水弹，确保客户端同步与 LiquidBulletType 原版灭火逻辑一致。
    (Blocks.tsunami as? LiquidTurret)?.ammoTypes?.get(Liquids.water) ?: LiquidBulletType(Liquids.water).apply {
        damage = 0.2f
        speed = 4f
        lifetime = 49f
        drag = 0.001f
        knockback = 1.7f
        puddleSize = 8f
        orbSize = 4f
        ammoMultiplier = 0.4f
        collidesTeam = false
        status = StatusEffects.wet
        statusDuration = 60f * 4f
    }
}

fun emitTsunamiWaterScatter(player: Player, bulletCount: Int = 72) {
    val unit = player.unit() ?: return
    val bullet = extinguishWaterBullet
    val base = Random.nextFloat() * 360f
    val step = 360f / bulletCount.coerceAtLeast(1)
    repeat(bulletCount.coerceAtLeast(1)) { index ->
        val angle = base + index * step + Random.nextFloat() * 4f - 2f
        bullet.createNet(player.team(), unit.x, unit.y, angle, bullet.damage, 1f, 1f)
    }
}


data class ExamResult(
    val uid: String,
    val name: String,
    val score: Int,
    val reward: Int,
)

fun gaokaoReward(score: Int): Int = (score / 10.0).roundToInt().coerceAtLeast(0)

fun resolveOnlinePlayer(text: String): Player? {
    val fixed = text.trim()
    if (fixed.isBlank()) return null
    if (fixed.startsWith("#")) {
        fixed.substring(1).toIntOrNull()?.let { id -> Groups.player.getByID(id)?.let { return it } }
    }
    PlayerData.findByShortId(fixed)?.player?.let { return it }
    val plain = fixed.replace(" ", "")
    return Groups.player.find {
        it.uuid() == fixed ||
                PlayerData[it].id == fixed ||
                PlayerData[it].shortId.equals(fixed, ignoreCase = true) ||
                it.name.replace(" ", "") == plain ||
                it.plainName().replace(" ", "") == plain
    }
}

private val statusFieldCache = mutableMapOf<Class<*>, java.lang.reflect.Field?>()

@Suppress("UNCHECKED_CAST")
fun statusEntries(unit: mindustry.gen.Unit): Seq<StatusEntry> {
    val field = statusFieldCache.getOrPut(unit.javaClass) {
        generateSequence(unit.javaClass as Class<*>?) { it.superclass }
            .mapNotNull { clazz -> runCatching { clazz.getDeclaredField("statuses") }.getOrNull() }
            .firstOrNull()
            ?.apply { isAccessible = true }
    } ?: error("当前单位类型 ${unit.javaClass.name} 没有 statuses 字段，无法直接叠加状态")
    return field.get(unit) as Seq<StatusEntry>
}

fun applyStackedStatus(unit: mindustry.gen.Unit, effect: StatusEffect, duration: Float, stacks: Int = 1): Int {
    if (effect == StatusEffects.none || effect == StatusEffects.dynamic || unit.isImmune(effect)) return 0
    var applied = 0
    repeat(stacks.coerceAtLeast(1)) {
        val entry = Pools.obtain(StatusEntry::class.java, ::StatusEntry)
        entry.damageTime = 0f
        entry.set(effect, duration)
        statusEntries(unit).add(entry)
        effect.applied(unit, duration, false)
        applied++
    }
    return applied
}

fun clearNearbyFires(player: Player, radiusTiles: Int = 10): Int {
    val unit = player.unit() ?: return 0
    val radius = radiusTiles * 8f
    val centerX = unit.tileX()
    val centerY = unit.tileY()
    var removed = 0

    // 2026-09-12：**移除对火焰实体/`Groups.all` 的引用**。
    // 160 起原版移除了 `Groups.fire` 分组（火焰改为按 tile 存储），替代写法是遍历 `Groups.all` 筛 `Fire`——
    // 那是"每次释放都全量扫实体"，实体多时开销随总数线性增长，属于明确要避免的热路径全量遍历。
    // 因此这里只保留**按 tile 定位**的清理（局部 2×2 半径范围内的格，与实体总数无关，
    // 且原版 `Fires.has/get/extinguish/remove` 在 160 仍存在）。
    for (x in centerX - radiusTiles..centerX + radiusTiles) {
        for (y in centerY - radiusTiles..centerY + radiusTiles) {
            if (Mathf.dst(x.toFloat(), y.toFloat(), centerX.toFloat(), centerY.toFloat()) > radiusTiles + 0.5f) continue
            val tile = Vars.world.tile(x, y) ?: continue
            if (!Fires.has(tile.x.toInt(), tile.y.toInt())) continue
            Fires.extinguish(tile, 1f)
            Fires.remove(tile)
            removed++
            Call.effect(Fx.fireRemove, tile.worldx(), tile.worldy(), 0f, extinguishColor)
        }
    }

    emitTsunamiWaterScatter(player)
    Call.effect(Fx.pointShockwave, unit.x, unit.y, radius, extinguishColor)
    return removed
}





listen<EventType.ResetEvent> {
    SkillCommands.allCooldown.forEach { it.reset() }
    SkillCostManager.disableFreeCost()
    Vars.state.rules.tags.remove("@doubleMdcReward")
}

onEnable {
    listOf(
        SkillMenuEntry("clearself", "紫砂", SkillMenuCategory.Common, "杀死自己；消耗0 MDC，冷却120秒", "/skill clearSelf"),
        SkillMenuEntry("kill", "自爆", SkillMenuCategory.Common, "杀死自己，并伤害周围敌方单位/建筑；消耗0 MDC，冷却120秒"),
        SkillMenuEntry("cola", "紫薇", SkillMenuCategory.Common, "以10%最大生命换取超频/护盾/加速；消耗0 MDC，冷却120秒"),
        SkillMenuEntry("heal", "自疗", SkillMenuCategory.Common, "治疗当前附身单位；消耗0 MDC，冷却120秒"),
        SkillMenuEntry("copper", "生锈的铜", SkillMenuCategory.Common, "给当前队伍核心添加114铜；消耗0 MDC，冷却120秒"),
        SkillMenuEntry("summonpoly", "召唤poly", SkillMenuCategory.Common, "召唤一只建造机 poly；消耗0 MDC，冷却120秒", "/skill summonpoly"),
        SkillMenuEntry("summonunloader", "召唤装卸器", SkillMenuCategory.Common, "在脚下空地放置 duct-unloader；消耗0 MDC，冷却300秒", "/skill summonunloader"),
        SkillMenuEntry("illuminator", "照明器", SkillMenuCategory.Common, "在脚下空地放置 illuminator；消耗0 MDC，冷却120秒"),
        SkillMenuEntry("basicdefense", "初级预制防线", SkillMenuCategory.Common, "需4x4空地；按炮台→供电/电池→墙体顺序建造铜墙电弧防线；消耗0 MDC，一局一次", "/skill basicdefense"),
        SkillMenuEntry("extinguish", "灭火", SkillMenuCategory.Common, "从自身向外散射原版海啸水弹，并直接清理周围10格火焰兜底；消耗0 MDC，冷却120秒"),
        SkillMenuEntry("disarm", "缴械", SkillMenuCategory.Common, "给当前单位添加5分钟缴械效果；消耗0 MDC，冷却300秒"),
        SkillMenuEntry("shield", "护盾", SkillMenuCategory.Level2, "获得等于最大血量的护盾；消耗2 MDC，冷却120秒"),
        SkillMenuEntry("health", "范围治愈", SkillMenuCategory.Level2, "治疗周围友方单位与建筑20%最大生命；消耗2 MDC，冷却120秒"),
        SkillMenuEntry("fullheal", "完全痊愈", SkillMenuCategory.Level2, "完全治愈当前附身单位；消耗5 MDC，冷却120秒", "/skill fullheal"),
        SkillMenuEntry("fortune", "查看今日运势", SkillMenuCategory.Level2, "随机查看今日运势，大吉时获得[gold][无不利！][]称号；消耗0 MDC，每天一次"),
        SkillMenuEntry("monomother", "递归mono", SkillMenuCategory.Level2, "召唤可短时间生成 mono 的递归 mono；消耗2 MDC，冷却300秒", "/skill monoMother"),
        SkillMenuEntry("lowwallkiller", "墙壁粉碎者", SkillMenuCategory.Level2, "粉碎脚下一格墙壁/天然墙；消耗0 MDC，冷却120秒", "/skill lowwallKiller"),
        SkillMenuEntry("sourcelottery", "欧皇物品源", SkillMenuCategory.Level2, "脚下空地抽取方块，1%为物品源，否则分类器；消耗2 MDC，冷却120秒", "/skill sourcelottery"),
        SkillMenuEntry("coreshard", "小伙子,来点读品？", SkillMenuCategory.Level2, "在脚下放置一个处理器；消耗2 MDC，冷却120秒"),
        SkillMenuEntry("corezone", "核心区", SkillMenuCategory.Level2, "生成3x3核心区地板；消耗2 MDC，冷却120秒", "/skill coreZone"),
        SkillMenuEntry("flying", "飞起", SkillMenuCategory.Level2, "让当前单位切换为飞行状态；消耗2 MDC，冷却120秒"),
        SkillMenuEntry("landing", "坠机", SkillMenuCategory.Level2, "让当前单位切换为降落/地面状态；消耗10 MDC，冷却120秒"),
        SkillMenuEntry("runfaster", "你跑不过我你信不信", SkillMenuCategory.Level2, "为当前单位实际叠加3层 fast；消耗20 MDC，120秒后当前单位猝死"),
        SkillMenuEntry("boundmega", "绑定mega", SkillMenuCategory.Level2, "召唤专属 mega 并强制自己附身，其他玩家无法附身；消耗5 MDC，一局一次", "/skill boundmega"),
        SkillMenuEntry("laststand", "拼死一搏", SkillMenuCategory.Level2, "当前单位获得最大血量护盾与5层超频，20秒后死亡；消耗5 MDC，冷却300秒", "/skill laststand"),
        SkillMenuEntry("rocket", "空对地导弹", SkillMenuCategory.Level2, "将玩家附身单位切换为 scathe-missile-phase；消耗2 MDC，无冷却"),
        SkillMenuEntry("decisivesquad", "决胜中队", SkillMenuCategory.Level2, "召唤携带爆炸混合物的决胜中队；消耗6 MDC，冷却120秒", "/skill decisiveSquad"),
        SkillMenuEntry("anvilsquad", "铁砧小队", SkillMenuCategory.Level2, "呼叫不可附身雷霆(quad)运输机抵达后投放铁砧小队；死亡/40秒超时则取消且不返还MDC；消耗6 MDC，冷却120秒", "/skill anvilSquad"),
        SkillMenuEntry("hammersquad", "铁锤小队", SkillMenuCategory.Level2, "呼叫不可附身雷霆(quad)运输机抵达后投放铁锤小队；死亡/40秒超时则取消且不返还MDC；消耗6 MDC，冷却120秒", "/skill hammerSquad"),
        SkillMenuEntry("randompermbuff", "随机永久效果", SkillMenuCategory.Level2, "当前附身单位随机获得一个永久效果：70% 为增益（加速/超频/超速/护盾/Boss/潮湿），30% 为负面（减速/削弱/焦油/腐蚀/冰冻，不含缴械与定身）；消耗10 MDC，冷却120秒，PVP与noskill禁用", "/skill randompermbuff"),
        SkillMenuEntry("blitz", "骇人空袭", SkillMenuCategory.Level3, "在玩家位置快速召唤三波自爆空军冲向光标附近；消耗15 MDC，一局一次"),
        SkillMenuEntry("antiarmor", "反装甲炮击", SkillMenuCategory.Level3, "在鼠标位置标记20格炮击区，30秒内锁定区域敌方单位并每1.5秒造成10%最大生命+800伤害；消耗23 MDC，冷却300秒"),
        SkillMenuEntry("pddcut", "拼夕夕砍一刀", SkillMenuCategory.Level3, "使全场单位当前血量减少90%；消耗15 MDC，一局一次", "/skill pddCut"),
        SkillMenuEntry("disaster", "天灾", SkillMenuCategory.Level3, "触发随机天气并持续削减全场单位血量；消耗15 MDC，一局一次"),
        SkillMenuEntry("redlightgreenlight", "123木头人", SkillMenuCategory.Level3, "停止全场单位并随机击杀10个单位；消耗15 MDC，一局一次", "/skill redLightGreenLight"),
        SkillMenuEntry("gaokao", "参加高考", SkillMenuCategory.Level3, "随机生成0-750高考分数并按分数结算MDC；消耗30 MDC，每天一次"),
        SkillMenuEntry("firetruck", "消防车", SkillMenuCategory.Level3, "6秒内每秒从自身向外散射海啸水弹灭火；消耗0 MDC，冷却300秒"),
        SkillMenuEntry("omg", "omg", SkillMenuCategory.Level3, "播放服务器 omg 小音效；消耗23 MDC，无冷却"),
        SkillMenuEntry("standarddefense", "标准预制防线", SkillMenuCategory.Level3, "需6x6空地；按炮台→供电/电池→墙体顺序建造塑钢墙蓝瑟防线；消耗23 MDC，一局一次", "/skill standarddefense"),
        SkillMenuEntry("missilevolley", "导弹齐射", SkillMenuCategory.Level3, "在自身位置召唤10个 scathe-missile-surge；消耗15 MDC，一局一次，E星三种核心机不可使用", "/skill missileVolley"),
        SkillMenuEntry("supplyitem", "物资补给", SkillMenuCategory.Level3, "选择当前所有物资中的一种，为本队核心添加100个；消耗15 MDC", "/skill supplyitem"),
        SkillMenuEntry("randommaga", "随机maga", SkillMenuCategory.Level3, "召唤一只携带随机有效建筑方块载荷的 mega；仍可突破载荷上限；消耗30 MDC，一局一次", "/skill randommaga"),
        SkillMenuEntry("nuke", "核弹打击", SkillMenuCategory.Level3, "5秒后在光标坐标触发钍反应堆爆炸；消耗60 MDC，一局一次"),
        SkillMenuEntry("refreshskills", "刷新技能", SkillMenuCategory.Level3, "清除自己当前所有技能冷却；消耗150 MDC，冷却300秒", "/skill refreshskills"),
        SkillMenuEntry("tietie", "贴贴", SkillMenuCategory.Level3, "向目标发送贴贴请求，接受后双方贴贴并生成随机单位；消耗150 MDC，无冷却"),
        SkillMenuEntry("examtime", "考试时间！", SkillMenuCategory.Admin, "管理员技能：全员依次生成高考成绩，仅前三获得MDC奖励", "/skill examtime"),
        SkillMenuEntry("source", "物品源", SkillMenuCategory.Admin, "管理员技能：放置3x3物品源"),
        SkillMenuEntry("ecore", "E星核心", SkillMenuCategory.Admin, "管理员技能：放置3x3核心"),
        SkillMenuEntry("invincible", "无敌", SkillMenuCategory.Admin, "管理员技能：给予强力状态"),
        SkillMenuEntry("freeskillcost", "全场技能买单", SkillMenuCategory.Admin, "管理员技能：本局技能使用不消耗MDC", "/skill freeSkillCost"),
        SkillMenuEntry("doublemdcreward", "本局结算MDC翻倍", SkillMenuCategory.Admin, "管理员技能：本局贡献结算获得MDC翻倍", "/skill doublemdcreward"),
        SkillMenuEntry("killallunits", "击杀所有单位", SkillMenuCategory.Admin, "管理员技能：清空当前所有单位", "/skill killallunits"),
        SkillMenuEntry("infinitefire", "无限火力promax", SkillMenuCategory.Admin, "管理员技能：为当前地图开启120秒无限火力promax", "/skill infinitefire"),
        SkillMenuEntry("wallkillerpro", "墙体粉碎者pro", SkillMenuCategory.Admin, "管理员技能：破开周围5x5墙壁/天然墙", "/skill wallkillerpro"),
        SkillMenuEntry("daoshengyi", "道生一....", SkillMenuCategory.Admin, "管理员技能：每秒召唤mono，持续20秒", "/skill daoshengyi"),
        SkillMenuEntry("powersource", "现在的发电量是1m！电力，轻而易举啊", SkillMenuCategory.Admin, "管理员技能：脚下召唤 power-source", "/skill powersource"),
        SkillMenuEntry("floodon", "开启洪水脚本", SkillMenuCategory.Admin, "管理员技能：尝试启用 @flood 地图脚本", "/skill floodon"),
        SkillMenuEntry("floodoff", "关闭洪水脚本", SkillMenuCategory.Admin, "管理员技能：尝试关闭 @flood 地图脚本", "/skill floodoff"),
        SkillMenuEntry("lordon", "开启Lord脚本", SkillMenuCategory.Admin, "管理员技能：尝试加载 mapScript/14668", "/skill lordon"),
        SkillMenuEntry("lordoff", "关闭Lord脚本", SkillMenuCategory.Admin, "管理员技能：尝试关闭 mapScript/14668", "/skill lordoff"),
        SkillMenuEntry("addnoskill", "开启noskill限制", SkillMenuCategory.Admin, "管理员技能：为当前地图添加 @noSkills 标签", "/skill addnoskill"),
        SkillMenuEntry("removenoskill", "解除noskill限制", SkillMenuCategory.Admin, "管理员技能：移除当前地图 @noSkills 标签", "/skill removenoskill"),
        SkillMenuEntry("puremodeon", "开启本局纯净模式", SkillMenuCategory.Admin, "管理员技能：立即禁用当前局普通技能与3级技能", "/skill puremodeon"),
        SkillMenuEntry("puremodeoff", "关闭本局纯净模式", SkillMenuCategory.Admin, "管理员技能：关闭当前局纯净模式并保留地图原有技能限制", "/skill puremodeoff"),
        SkillMenuEntry("guestchatbanon", "开启游客速发言封禁", SkillMenuCategory.Admin, "管理员技能：开启游客进服速发言IP封禁（游客进服5秒内发言即封IP并踢出同IP在线玩家）", "/guestchatban on"),
        SkillMenuEntry("guestchatbanoff", "关闭游客速发言封禁", SkillMenuCategory.Admin, "管理员技能：关闭游客进服速发言IP封禁；关闭后不再拦截或封禁任何聊天", "/guestchatban off"),
        SkillMenuEntry("guestchattime", "游客监控时间(1~180秒)", SkillMenuCategory.Admin, "管理员技能：调整游客进服速发言监控窗口，改完立即生效；总监控时长固定300秒", "/guestchatban window"),
    ).forEach { SkillMenuRegistry.register(it) }
    skillScaleLoopEnabled = true
    launch(Dispatchers.IO) {
        delay(5_000)
        while (skillScaleLoopEnabled) {
            delay(SKILL_SCALE_FLUSH_INTERVAL_MILLIS)
            runCatching { flushSkillScale() }.onFailure {
                logger.warning("[Skills] UI缩放偏好定时落库异常: ${it.message}")
            }
        }
    }
}

onDisable {
    skillScaleLoopEnabled = false
    runCatching { flushSkillScale() }
    listOf(
        "clearself", "kill", "cola", "heal", "copper", "shield", "health", "fullheal", "monomother", "lowwallkiller",
        "summonpoly", "summonunloader", "illuminator", "basicdefense", "extinguish", "disarm", "fortune", "sourcelottery", "coreshard", "corezone", "flying", "landing", "runfaster", "boundmega", "laststand", "rocket",
        "decisivesquad", "anvilsquad", "hammersquad", "blitz", "antiarmor", "pddcut", "disaster", "redlightgreenlight",
        "gaokao", "firetruck", "omg", "standarddefense", "missilevolley", "supplyitem", "randommaga", "nuke", "refreshskills", "tietie", "examtime", "godmenu", "source", "ecore", "invincible", "freeskillcost", "doublemdcreward", "killallunits", "infinitefire",
        "wallkillerpro", "daoshengyi", "powersource", "floodon", "floodoff", "lordon", "lordoff", "addnoskill", "removenoskill", "puremodeon", "puremodeoff",
        "guestchatbanon", "guestchatbanoff", "guestchattime"
    ).forEach { SkillMenuRegistry.unregister(it) }
}

command("skill", "技能菜单") {
    aliases = listOf("技能", "skills")
    attr(ClientOnly)
    body {
        if (arg.isEmpty()) openSkillMainMenu(player!!)
        else SkillCommands.handle()
    }
}

command("common", "打开通用技能分类".with(), commands = SkillCommands) {
    aliases = listOf("通用", "通用技能")
    attr(ClientOnly)
    body { openSkillCategoryMenu(player!!, SkillMenuCategory.Common) }
}

command("level2", "打开2级技能分类".with(), commands = SkillCommands) {
    aliases = listOf("2", "二级", "2级", "2级技能")
    attr(ClientOnly)
    body {
        if (!categoryVisible(player!!, SkillMenuCategory.Level2)) returnReply("[red]需要至少资历 2 级才能查看该分类".with())
        openSkillCategoryMenu(player!!, SkillMenuCategory.Level2)
    }
}

command("level3", "打开3级技能分类".with(), commands = SkillCommands) {
    aliases = listOf("3", "三级", "3级", "3级技能")
    attr(ClientOnly)
    body {
        if (!categoryVisible(player!!, SkillMenuCategory.Level3)) returnReply("[red]需要至少资历 3 级才能查看该分类".with())
        openSkillCategoryMenu(player!!, SkillMenuCategory.Level3)
    }
}

command("shop", "打开特殊/商店技能分类".with(), commands = SkillCommands) {
    aliases = listOf("special", "store", "特殊", "商店", "特殊技能", "商店技能")
    attr(ClientOnly)
    body { openSkillCategoryMenu(player!!, SkillMenuCategory.Shop) }
}

command("admin", "打开管理员技能分类".with(), commands = SkillCommands) {
    aliases = listOf("管理员", "管理", "管理员技能")
    attr(ClientOnly)
    body {
        if (!categoryVisible(player!!, SkillMenuCategory.Admin)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能查看该分类".with())
        openSkillCategoryMenu(player!!, SkillMenuCategory.Admin)
    }
}

command("scale", "调整技能页面UI缩放比例（55-130 或 reset）".with(), commands = SkillCommands) {
    usage = "[55-130|reset]"
    aliases = listOf("缩放", "比例", "uiscale")
    attr(ClientOnly)
    body {
        val p = player!!
        val raw = arg.firstOrNull()?.trim()?.lowercase()
        if (raw.isNullOrBlank()) {
            val cur = skillScalePct(p)
            returnReply("[cyan]当前技能页面缩放：[white]${cur}%[gray]（可用 /skill scale 55~130 或 /skill scale reset 调整）".with())
        }
        if (raw == "reset" || raw == "重置" || raw == "default") {
            resetSkillScale(p)
            p.sendMessage("[green]已重置技能页面缩放为 [white]${SKILL_SCALE_DEFAULT_PCT}%[green]。")
            openSkillMainMenu(p)
            return@body
        }
        val pct = raw.removeSuffix("%").toIntOrNull()
            ?: returnReply("[red]请输入 $SKILL_SCALE_MIN_PCT~$SKILL_SCALE_MAX_PCT 之间的整数，或 reset。".with())
        val clamped = setSkillScalePct(p, pct)
        p.sendMessage("[green]已将技能页面缩放调整为 [white]${clamped}%[green]。")
        openSkillMainMenu(p)
    }
}
