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
import arc.util.Scaling
import arc.util.pooling.Pools
import arc.util.serialization.Jval
import cf.wayzer.placehold.PlaceHoldApi.with
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.broadcast
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.game
import coreMindustry.lib.hasPermission
import coreMindustry.lib.kpiTile
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.searchBar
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
import mindustry.game.Rules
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
import wayzer.lib.PlayerData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.Modifier
import java.time.LocalDate
import java.util.Locale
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
fun godMenuAllowed(player: Player): Boolean = with(trustLevel) { isSeniorAdminOrHigher(player) }

fun levelError(player: Player, required: String): String? =
    if (levelOrder(player) >= requiredOrder(required)) null else "需要至少资历 ${required} 级才能使用该技能"

data class SkillCastContext(
    val uid: String,
    val team: Team,
    val rulesRef: Rules,
)

fun captureSkillCastContext(player: Player): SkillCastContext = SkillCastContext(
    uid = PlayerData[player].id,
    team = player.team(),
    rulesRef = Vars.state.rules,
)

/**
 * 扣除技能使用消耗并返回实扣 MDC：
 * - 返回 -1：MDC 不足，未扣费；
 * - 返回 0：免消耗（cost <= 0 或本局免费赞助买单）；
 * - 返回 > 0：实际扣除的 MDC 数额。
 */
suspend fun spendSkillCostAmount(player: Player, cost: Int, code: String): Int {
    if (cost <= 0) return 0
    SkillCostManager.freeCostSponsor()?.let { sponsor ->
        player.sendMessage("[yellow]本局技能消费由 [white]$sponsor[yellow] 买单，本次免除 [white]$cost MDC")
        return 0
    }
    return if (with(trustPoint) { spendTrustPoints(PlayerData[player].id, cost, "Skill:$code") }) cost else -1
}

suspend fun spendSkillCost(player: Player, cost: Int, code: String): Boolean =
    spendSkillCostAmount(player, cost, code) >= 0

suspend fun refundSkillCost(playerUid: String, amount: Int, code: String) {
    if (amount <= 0) return
    withContext(Dispatchers.IO) {
        with(trustPoint) { addCurrentTrustPoints(playerUid, amount, "Skill:$code.refund") }
    }
}

fun postSpendStateError(
    player: Player,
    ctx: SkillCastContext,
    requirePlaying: Boolean = true,
    requireAliveUnit: Boolean = true,
    requireSameTeam: Boolean = true,
): String? {
    if (requirePlaying && (!Vars.state.isPlaying || Vars.state.rules !== ctx.rulesRef)) {
        return "对局已切换或结束"
    }
    if (!Groups.player.contains(player) || player.con == null || PlayerData[player].id != ctx.uid) {
        return "玩家已离线或登录态变更"
    }
    if (requireSameTeam && player.team() != ctx.team) {
        return "所在队伍已变更"
    }
    if (requireAliveUnit) {
        val unit = player.unit()
        if (player.dead() || unit == null || !unit.isValid || unit.dead) {
            return "单位已死亡"
        }
    }
    return null
}

/**
 * 异步扣费挂起返回后复核状态；若期间状态已失效，自动退还实扣 MDC 并提示原因。
 */
suspend fun abortSkillSpendIfInvalid(
    player: Player,
    ctx: SkillCastContext,
    paidAmount: Int,
    code: String,
    requirePlaying: Boolean = true,
    requireAliveUnit: Boolean = true,
    requireSameTeam: Boolean = true,
    extraError: (() -> String?)? = null,
): String? {
    val reason = postSpendStateError(
        player = player,
        ctx = ctx,
        requirePlaying = requirePlaying,
        requireAliveUnit = requireAliveUnit,
        requireSameTeam = requireSameTeam,
    ) ?: extraError?.invoke() ?: return null
    if (paidAmount > 0) {
        refundSkillCost(ctx.uid, paidAmount, code)
    }
    val suffix = if (paidAmount > 0) "已退还 $paidAmount MDC，未进冷却。" else "未扣除 MDC，未进冷却。"
    if (Groups.player.contains(player) && player.con != null) {
        player.sendMessage("[yellow]技能释放中止（$reason）：$suffix")
    }
    return reason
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
        SkillMenuCategory.Buzzard -> true
        SkillMenuCategory.Eagle -> true
        SkillMenuCategory.Orbital -> true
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
private val SKILL_TAB_BUZZARD = 6
private val SKILL_TAB_EAGLE = 7
private val SKILL_TAB_ORBITAL = 8
private val SKILL_CENTER_PAGE_SIZE = 8
private val SKILL_PILL_SUCCESS_BG = "#163322e0"
private val SKILL_PILL_WARNING_BG = "#332814e0"
private val SKILL_PILL_DANGER_BG = "#381c1ce0"
private val SKILL_COST_REGEX = Regex("(?:消耗|使用)\\s*(\\d+)\\s*MDC")
private val SKILL_COOLDOWN_SEC_REGEX = Regex("冷却\\s*(\\d+)\\s*秒")

fun skillMenuNameColor(category: SkillMenuCategory): String = when (category) {
    SkillMenuCategory.Common -> "[cyan]"
    SkillMenuCategory.Level2 -> "[green]"
    SkillMenuCategory.Level3 -> "[purple]"
    SkillMenuCategory.Buzzard -> "[orange]"
    SkillMenuCategory.Eagle -> "[yellow]"
    SkillMenuCategory.Orbital -> "[red]"
    SkillMenuCategory.Shop -> "[cyan]"
    SkillMenuCategory.Admin -> "[gold]"
}

val readableSkillCategories = setOf(
    SkillMenuCategory.Common,
    SkillMenuCategory.Level2,
    SkillMenuCategory.Level3,
    SkillMenuCategory.Buzzard,
    SkillMenuCategory.Eagle,
    SkillMenuCategory.Orbital,
    SkillMenuCategory.Shop,
)

fun skillCategoryMenuTitle(category: SkillMenuCategory): String =
    if (category in readableSkillCategories) {
        "${skillMenuNameColor(category)}${category.displayName}[]"
    } else category.displayName

private fun skillCenterRestrictionHint(): String {
    val flags = mutableListOf<String>()
    if (Vars.state.rules.pvp) flags += "PVP限制"
    if (Vars.state.rules.tags.getBool("@noSkills")) flags += "@noSkills"
    if (Vars.state.rules.tags.getBool("@pureNoLevel3Skills")) flags += "纯净模式"
    return if (flags.isEmpty()) "正常开放" else flags.joinToString(" · ")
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

private val skillCooldownLastUsedField: java.lang.reflect.Field? by lazy {
    runCatching {
        SkillCooldown::class.java.getDeclaredField("lastUsed").apply { isAccessible = true }
    }.getOrNull()
}

private data class SkillCardSnapshot(
    val entry: SkillMenuEntry,
    val effectText: String,
    val ruleText: String,
    val costMdc: Int,
    val cooldownSec: Int,
    val onceUsed: Boolean,
    val disabledReason: String?,
    val unaffordable: Boolean,
) {
    val isLockedOrDisabled: Boolean get() = disabledReason != null || unaffordable
    val isOnCooldown: Boolean get() = cooldownSec > 0 || onceUsed
    val isReady: Boolean get() = !isLockedOrDisabled && !isOnCooldown
}

private data class BuzzardUsage(val code: String, val count: Int)
private val buzzardUsage = java.util.concurrent.ConcurrentHashMap<String, BuzzardUsage>()

fun buzzardLimit(code: String): Int = when (code) {
    "buzzardnapalm" -> 3
    "buzzardhellbomb" -> 3
    "buzzard500kg" -> 3
    "buzzard200kg", "buzzardpursuit" -> 4
    "buzzardstrafe", "buzzardgas" -> 5
    else -> error("未知秃鹫技能 $code")
}

fun buzzardDisplayName(code: String): String = when (code) {
    "buzzardnapalm" -> "秃鹫凝固汽油弹"
    "buzzardhellbomb" -> "秃鹫空投地狱火"
    "buzzard500kg" -> "秃鹫500KG轰炸"
    "buzzard200kg" -> "秃鹫200KG轰炸"
    "buzzardstrafe" -> "秃鹫重火力扫射"
    "buzzardpursuit" -> "秃鹫追踪导弹打击"
    "buzzardgas" -> "秃鹫毒气轰炸"
    else -> code
}

private fun buzzardCard(code: String, target: String, effect: String, cost: Int, cooldown: Int = 60) =
    SkillMenuEntry(code, buzzardDisplayName(code), SkillMenuCategory.Buzzard,
        "需资历3级，每局限选一种秃鹫，限${buzzardLimit(code)}次。左键20格内指定$target，圈外或 /n 取消。" +
            "$effect，会误伤友军单位；消耗$cost MDC，冷却${cooldown}秒", "/skill $code")

fun buzzardBlockReason(uid: String, code: String): String? {
    val used = buzzardUsage[uid] ?: return null
    val name = buzzardDisplayName(used.code)
    return when {
        used.code != code -> "本局已选择$name，换图后可改选"
        used.count >= buzzardLimit(code) -> "本局$name 已用完 ${used.count} 次"
        else -> null
    }
}

fun recordBuzzardUse(uid: String, code: String): Int =
    buzzardUsage.compute(uid) { _, prev ->
        BuzzardUsage(code, (prev?.count ?: 0) + 1)
    }?.count ?: 1

// 飞鹰与轨道按账号共享本局选择。技能代码为唯一键，别名和重复呼叫不占新名额。
// 两类指令都应在选点后持有同一结算锁，付款校验通过后才记录选择，finally 释放。
val supportLimit = 4
val orbitalLaserCode = "orbitallaser"
val orbitalLaserLimit = 3
private val orbitalLaserUses = java.util.concurrent.ConcurrentHashMap<String, Int>()
fun laserRemaining(uid: String): Int = (orbitalLaserLimit - (orbitalLaserUses[uid] ?: 0)).coerceAtLeast(0)
private val supportChoices = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()
private val supportSettling = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
val flyByCode = "eagleflyby"
val confettiCode = "orbitalconfetti"
val flyByCapacity = 4
val flyByRearmSeconds = 150
private val freeSlotCodes = setOf("eaglestrafingstorm", "eaglegasstorm", "eagleairstrikestorm", flyByCode, confettiCode)
private val flyByUses = java.util.concurrent.ConcurrentHashMap<String, Int>()
private val flyByRearmUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

fun refreshFlyBy(uid: String) {
    flyByRearmUntil.remove(uid)
    flyByUses.remove(uid)
}

fun supportBlockReason(uid: String, code: String): String? {
    if (code == flyByCode) {
        val remaining = (flyByRearmUntil[uid] ?: 0L) - System.currentTimeMillis()
        if (remaining > 0L) return "飞鹰掠过重新武装中，还剩${(remaining + 999L) / 1000L}秒"
    }
    if (code in freeSlotCodes) return null
    if (code == orbitalLaserCode && laserRemaining(uid) == 0) return "本局轨道激光炮次数已用尽"
    val chosen = supportChoices[uid] ?: return null
    return if (chosen.size >= supportLimit && code !in chosen) "飞鹰与轨道已选满 ${supportLimit} 种，换图后可改选" else null
}

fun beginSupportUse(uid: String): Boolean = supportSettling.add(uid)
fun endSupportUse(uid: String) { supportSettling.remove(uid) }

fun recordSupportUse(uid: String, code: String): Int? {
    if (code == flyByCode) {
        if (flyByUses.merge(uid, 1, Int::plus) == flyByCapacity) {
            flyByUses.remove(uid)
            flyByRearmUntil[uid] = System.currentTimeMillis() + flyByRearmSeconds * 1000L
        }
    }
    if (code in freeSlotCodes) return null
    if (code == orbitalLaserCode) orbitalLaserUses.merge(uid, 1, Int::plus)
    val chosen = supportChoices[uid].orEmpty()
    if (code in chosen) return null
    val next = chosen + code
    supportChoices[uid] = next
    return next.size
}

listen<EventType.WorldLoadEvent> {
    buzzardUsage.clear()
    supportChoices.clear()
    orbitalLaserUses.clear()
    flyByUses.clear()
    flyByRearmUntil.clear()
}

private fun inspectSkillCard(entry: SkillMenuEntry, player: Player, now: Long): SkillCardSnapshot {
    val cleanDesc = if (entry.category == SkillMenuCategory.Admin) {
        entry.description.removePrefix("管理员技能：").trim()
    } else entry.description
    val parts = cleanDesc.split("；", limit = 2)
    val effectText = parts.getOrNull(0)?.trim().orEmpty().ifBlank { cleanDesc }
    val ruleText = parts.getOrNull(1)?.trim().orEmpty()
    val costMdc = SKILL_COST_REGEX.find(ruleText)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    val subCmdName = if (entry.command.startsWith("/skill ", ignoreCase = true)) {
        entry.command.removePrefix("/skill ").trim().substringBefore(' ').lowercase()
    } else ""
    val cmdInfo = if (subCmdName.isNotEmpty()) SkillCommands.getSub(subCmdName) else null
    val attrs = cmdInfo?.attrs.orEmpty()

    var cooldownSec = 0
    var onceUsed = false
    val cdAttr = attrs.filterIsInstance<SkillCooldown>().firstOrNull()
    if (cdAttr != null) {
        val lastUsedMap = runCatching { skillCooldownLastUsedField?.get(cdAttr) as? Map<*, *> }.getOrNull()
        val usedAt = (lastUsedMap?.get(player.uuid()) as? Number)?.toLong()
        if (usedAt != null) {
            if (cdAttr.coolDown < 0) {
                onceUsed = true
            } else {
                val remaining = usedAt + cdAttr.coolDown - now
                if (remaining > 0L) {
                    cooldownSec = ((remaining + 999L) / 1000L).toInt().coerceAtLeast(1)
                }
            }
        }
    }

    val isPvpActive = Vars.state.rules.pvp
    val isNoSkillsActive = Vars.state.rules.tags.getBool("@noSkills")
    val isPureActive = Vars.state.rules.tags.getBool("@pureNoLevel3Skills")
    val disabledReason = when {
        (entry.category == SkillMenuCategory.Buzzard || entry.category == SkillMenuCategory.Eagle || entry.category == SkillMenuCategory.Orbital) && levelOrder(player) < requiredOrder("3") -> "需资历3级"
        isPvpActive && attrs.any { it === SkillNoPvp } -> "PVP禁用"
        isNoSkillsActive && attrs.any { it === SkillPrecheck } -> "@noSkills禁用"
        isPureActive && attrs.any { it === SkillPrecheckLevel3 } -> "纯净模式禁用"
        isPvpActive && ("PVP禁用" in ruleText || "PVP与noskill禁用" in ruleText || "noskill禁用 / PVP禁用" in ruleText) &&
            entry.category != SkillMenuCategory.Admin -> "PVP禁用"
        isNoSkillsActive && ("noskill禁用" in ruleText || "PVP与noskill禁用" in ruleText) &&
            entry.category != SkillMenuCategory.Admin && entry.category != SkillMenuCategory.Level3 &&
            entry.category != SkillMenuCategory.Buzzard && entry.category != SkillMenuCategory.Eagle && entry.category != SkillMenuCategory.Orbital -> "@noSkills禁用"
        entry.category == SkillMenuCategory.Buzzard ->
            buzzardBlockReason(PlayerData[player].id, entry.code)
        entry.category == SkillMenuCategory.Eagle || entry.category == SkillMenuCategory.Orbital ->
            supportBlockReason(PlayerData[player].id, entry.code)
        else -> null
    }
    val unaffordable = costMdc > 0 && !canAffordSkillCost(player, costMdc)
    return SkillCardSnapshot(
        entry = entry,
        effectText = effectText,
        ruleText = ruleText,
        costMdc = costMdc,
        cooldownSec = cooldownSec,
        onceUsed = onceUsed,
        disabledReason = disabledReason,
        unaffordable = unaffordable,
    )
}

private fun baseSkillRuleTag(ruleText: String): String? = when {
    "一局一次" in ruleText -> "一局一次"
    "每天一次" in ruleText -> "每日1次"
    "无冷却" in ruleText -> "无冷却"
    else -> SKILL_COOLDOWN_SEC_REGEX.find(ruleText)?.groupValues?.getOrNull(1)?.let { "冷却${it}s" }
}

private fun skillCardAccentColor(tab: Int, snap: SkillCardSnapshot): String = when {
    snap.isLockedOrDisabled -> MenuV4Theme.DIVIDER_SUBTLE
    snap.isOnCooldown -> MenuV4Theme.WARNING
    tab == SKILL_TAB_LEVEL2 -> MenuV4Theme.SUCCESS
    tab == SKILL_TAB_LEVEL3 || tab == SKILL_TAB_PROTOCOL -> MenuV4Theme.EPIC
    tab == SKILL_TAB_BUZZARD -> MenuV4Theme.WARNING
    tab == SKILL_TAB_EAGLE -> MenuV4Theme.ACCENT
    tab == SKILL_TAB_ORBITAL -> MenuV4Theme.DANGER
    tab == SKILL_TAB_ADMIN -> MenuV4Theme.ACCENT
    else -> MenuV4Theme.INFO
}

private fun skillCardIcon(tab: Int, snap: SkillCardSnapshot): Triple<String, String, String?> = when {
    snap.isLockedOrDisabled -> Triple("lockSmall", "lock", MenuV4Theme.TEXT_MUTED)
    snap.isOnCooldown -> Triple(MenuV4Theme.statusSprite("slow"), "refreshSmall", null)
    tab == SKILL_TAB_LEVEL2 -> Triple(MenuV4Theme.statusSprite("shielded"), "okSmall", null)
    tab == SKILL_TAB_LEVEL3 -> Triple(MenuV4Theme.statusSprite("boss"), "starSmall", null)
    tab == SKILL_TAB_BUZZARD -> Triple(MenuV4Theme.unitSprite("quad"), "effectSmall", null)
    tab == SKILL_TAB_EAGLE -> Triple(MenuV4Theme.unitSprite("flare"), "effectSmall", null)
    tab == SKILL_TAB_ORBITAL -> Triple(MenuV4Theme.statusSprite("blasted"), "effectSmall", null)
    tab == SKILL_TAB_PROTOCOL -> Triple(MenuV4Theme.statusSprite("overclock"), "effectSmall", null)
    tab == SKILL_TAB_SHOP -> Triple(MenuV4Theme.itemSprite("surge-alloy"), "boxSmall", null)
    tab == SKILL_TAB_ADMIN -> Triple("adminSmall", "admin", MenuV4Theme.ACCENT)
    else -> Triple(MenuV4Theme.statusSprite("overclock"), "playSmall", null)
}

private fun skillTabHeadingInfo(tab: Int): Triple<String, String, String> = when (tab) {
    SKILL_TAB_LEVEL2 -> Triple("2级技能 · 资历2级开放，点击直接释放", MenuV4Theme.SUCCESS, MenuV4Theme.SUCCESS)
    SKILL_TAB_LEVEL3 -> Triple("3级技能 · 绕过普通 @noSkills（纯净模式禁用）", MenuV4Theme.EPIC, MenuV4Theme.EPIC)
    SKILL_TAB_BUZZARD -> Triple("秃鹫 · 重型空投打击（需资历3级，绕过普通 @noSkills，纯净模式/PVP禁用）", MenuV4Theme.WARNING, MenuV4Theme.WARNING)
    SKILL_TAB_EAGLE -> Triple("飞鹰 · 近距空中支援（需资历3级，绕过普通 @noSkills，纯净模式/PVP禁用）", MenuV4Theme.ACCENT, MenuV4Theme.ACCENT)
    SKILL_TAB_ORBITAL -> Triple("轨道 · 轨道舰队火力", MenuV4Theme.DANGER, MenuV4Theme.DANGER)
    SKILL_TAB_SHOP -> Triple("常规商店技能 · 可在 /skillshop 解锁更多", MenuV4Theme.INFO, MenuV4Theme.INFO)
    SKILL_TAB_PROTOCOL -> Triple("协议技能 · 超越/传说协议经抽奖或商店解锁", MenuV4Theme.EPIC, MenuV4Theme.ACCENT)
    SKILL_TAB_ADMIN -> Triple("管理员技能 · 无视 @noSkills 与 PVP 限制", MenuV4Theme.ACCENT, MenuV4Theme.ACCENT)
    else -> Triple("通用技能 · 全员可用，点击直接释放", MenuV4Theme.INFO, MenuV4Theme.INFO)
}

private fun formatSkillMdc(value: Int): String = String.format(Locale.US, "%,d", value)

private fun UiContainerScope.renderSkillCard(
    tab: Int,
    snap: SkillCardSnapshot,
    freeSponsor: String?,
    compact: Boolean,
    cardAction: MenuV4Action,
) {
    val accentColor = skillCardAccentColor(tab, snap)
    val (iconRegion, iconPlaceholder, iconColor) = skillCardIcon(tab, snap)
    val iconSize = if (MenuV4Theme.isScaledAtlasSprite(iconRegion)) 20f else 18f
    val cardStyle = if (snap.isReady) MenuV4Theme.SURFACE_CARD else "flatBordert"
    val rawName = snap.entry.displayName
    val titleMarkup = when {
        snap.isLockedOrDisabled -> MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, MenuV4Theme.stripColorMarkup(rawName))
        snap.entry.code.startsWith("proto_") -> rawName
        else -> MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, rawName)
    }
    val plainCmd = MenuV4Theme.stripColorMarkup(snap.entry.command)
    val ruleTag = if (!snap.isOnCooldown && snap.disabledReason == null) baseSkillRuleTag(snap.ruleText) else null

    buttonTable(
        style = cardStyle,
        margin = 0f,
        action = cardAction,
        cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
    ) {
        image(
            region = "whiteui",
            width = 4f,
            scaling = Scaling.stretch,
            color = accentColor,
            cell = { width(4f); fillY() },
        )
        stack(cell = { size(34f); padLeft(9f); padRight(9f); padTop(8f); padBottom(8f); align("center") }) {
            image("whiteui", scaling = Scaling.stretch, color = MenuV4Theme.SURFACE_SOCKET, cell = { fill() })
            image(
                region = iconRegion,
                size = iconSize,
                placeholder = iconPlaceholder,
                scaling = Scaling.fit,
                color = iconColor,
                cell = { align("center") },
            )
        }
        table(align = "left", cell = { growX(); padTop(9f); padBottom(9f); padRight(10f); align("left") }) {
            table(align = "left", cell = { growX() }) {
                label(titleMarkup, align = "left", wrap = true, cell = { growX() })
                if (!compact) {
                    monoLabel(
                        text = plainCmd,
                        color = MenuV4Theme.TEXT_MUTED,
                        align = "right",
                        cell = { padLeft(8f); align("right") },
                    )
                }
            }
            if (compact) {
                row()
                monoLabel(
                    text = plainCmd,
                    color = MenuV4Theme.TEXT_MUTED,
                    align = "left",
                    cell = { growX(); padTop(1f) },
                )
            }
            row()
            table(align = "left", cell = { growX(); padTop(3f) }) {
                when {
                    snap.costMdc <= 0 -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.INFO, "0 MDC"),
                        bgColor = MenuV4Theme.PILL_INFO_BG,
                    )
                    freeSponsor != null -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "免除 ${snap.costMdc} MDC"),
                        bgColor = SKILL_PILL_SUCCESS_BG,
                        accentBarColor = MenuV4Theme.SUCCESS,
                    )
                    snap.unaffordable -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "${snap.costMdc} MDC"),
                        bgColor = SKILL_PILL_DANGER_BG,
                        accentBarColor = MenuV4Theme.DANGER,
                    )
                    else -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "${snap.costMdc} MDC"),
                        bgColor = MenuV4Theme.PILL_ACCENT_BG,
                        accentBarColor = MenuV4Theme.ACCENT,
                    )
                }
                when {
                    snap.disabledReason != null -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, snap.disabledReason),
                        bgColor = SKILL_PILL_DANGER_BG,
                        accentBarColor = MenuV4Theme.DANGER,
                        cell = { padRight(0f) },
                    )
                    snap.onceUsed -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.WARNING, "本局已用"),
                        bgColor = SKILL_PILL_WARNING_BG,
                        accentBarColor = MenuV4Theme.WARNING,
                        cell = { padRight(0f) },
                    )
                    snap.cooldownSec > 0 -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.WARNING, "冷却 ${snap.cooldownSec}s"),
                        bgColor = SKILL_PILL_WARNING_BG,
                        accentBarColor = MenuV4Theme.WARNING,
                        cell = { padRight(0f) },
                    )
                    snap.unaffordable -> pillTag(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "MDC不足"),
                        bgColor = MenuV4Theme.PILL_MUTED_BG,
                        cell = { padRight(0f) },
                    )
                    else -> {
                        pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "就绪"),
                            bgColor = SKILL_PILL_SUCCESS_BG,
                            accentBarColor = MenuV4Theme.SUCCESS,
                            cell = { if (ruleTag == null) padRight(0f) else padRight(5f) },
                        )
                        if (ruleTag != null) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, ruleTag),
                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                                cell = { padRight(0f) },
                            )
                        }
                    }
                }
                space(growX = true)
            }
            row()
            label(
                text = MenuV4Theme.tint(
                    if (snap.isLockedOrDisabled) MenuV4Theme.TEXT_MUTED else MenuV4Theme.TEXT_SECONDARY,
                    snap.effectText,
                ),
                align = "left",
                wrap = true,
                cell = { growX(); padTop(3f) },
            )
        }
    }
}

suspend fun openSkillCenterMenu(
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
    val buzzardEntries = SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Buzzard)
    val eagleEntries = SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Eagle)
    val orbitalEntries = SkillMenuRegistry.visibleEntries(player, SkillMenuCategory.Orbital)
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
    val trustCode = with(trustLevel) { getTrustLevelCode(player) }
    val currentMdc = with(trustPoint) { getCachedTrustPoints(PlayerData[player].id) }
    val freeSponsor = SkillCostManager.freeCostSponsor()

    val normalizedInitialTab = when (initialTab) {
        SKILL_TAB_LEVEL2 -> if (canLevel2) SKILL_TAB_LEVEL2 else SKILL_TAB_COMMON
        SKILL_TAB_LEVEL3 -> if (canLevel3) SKILL_TAB_LEVEL3 else SKILL_TAB_COMMON
        SKILL_TAB_BUZZARD -> SKILL_TAB_BUZZARD
        SKILL_TAB_EAGLE -> SKILL_TAB_EAGLE
        SKILL_TAB_ORBITAL -> SKILL_TAB_ORBITAL
        SKILL_TAB_ADMIN -> if (canAdmin) SKILL_TAB_ADMIN else SKILL_TAB_COMMON
        SKILL_TAB_SHOP -> if (regularShopEntries.isEmpty() && protocolEntries.isNotEmpty()) SKILL_TAB_PROTOCOL else SKILL_TAB_SHOP
        SKILL_TAB_PROTOCOL -> SKILL_TAB_PROTOCOL
        else -> SKILL_TAB_COMMON
    }

    MenuV4.open(
        player = player,
        title = "技能中心",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        val selfMenu = this
        var tab by state(normalizedInitialTab)
        var page by state(selectedPage.coerceAtLeast(1))
        var searchQuery by state("")

        fun entriesForTab(targetTab: Int): List<SkillMenuEntry> = when (targetTab) {
            SKILL_TAB_LEVEL2 -> level2Entries
            SKILL_TAB_LEVEL3 -> level3Entries
            SKILL_TAB_BUZZARD -> buzzardEntries
            SKILL_TAB_EAGLE -> eagleEntries
            SKILL_TAB_ORBITAL -> orbitalEntries
            SKILL_TAB_SHOP -> regularShopEntries
            SKILL_TAB_PROTOCOL -> protocolEntries
            SKILL_TAB_ADMIN -> adminEntries
            else -> commonEntries
        }

        fun tabKeyFor(targetTab: Int): String = when (targetTab) {
            SKILL_TAB_LEVEL2 -> "level2"
            SKILL_TAB_LEVEL3 -> "level3"
            SKILL_TAB_BUZZARD -> "buzzard"
            SKILL_TAB_EAGLE -> "eagle"
            SKILL_TAB_ORBITAL -> "orbital"
            SKILL_TAB_SHOP -> "shop"
            SKILL_TAB_PROTOCOL -> "protocol"
            SKILL_TAB_ADMIN -> "admin"
            else -> "common"
        }

        ui {
            val shopJumpAct = action("skill_jump_shop") {
                val snapTab = tab
                val snapPage = page
                MenuNav.push(player, "返回技能中心") {
                    launch(Dispatchers.game) { openSkillCenterMenu(player, snapTab, snapPage) }
                }
                selfMenu.close()
                launch(Dispatchers.game) { RootCommands.handleInput("/skillshop", player, "/") }
            }
            val extraActions = extraEntries.mapIndexed { idx, entry ->
                val btnLabel = skillExtraEntryLabel(entry, compact = true)
                val btnIcon = skillExtraEntryIcon(entry.code)
                val act = action("skill_extra_$idx") {
                    val snapTab = tab
                    val snapPage = page
                    MenuNav.push(player, "返回技能中心") {
                        launch(Dispatchers.game) { openSkillCenterMenu(player, snapTab, snapPage) }
                    }
                    selfMenu.close()
                    if (entry.code == "lottery_hall") {
                        launch(Dispatchers.game) { RootCommands.handleInput("/lottery", player, "/") }
                    } else {
                        launch(Dispatchers.game) { entry.action(player) }
                    }
                }
                Triple(btnLabel, btnIcon, act)
            }
            val searchSubmitAct = action("skill_search_submit") { res ->
                val nextQuery = res.string("skill_search")?.trim().orEmpty()
                if (nextQuery != searchQuery) {
                    searchQuery = nextQuery
                    page = 1
                    selfMenu.refresh()
                } else {
                    selfMenu.updateRegion("skillsBody")
                }
            }
            val searchClearAct = action("skill_search_clear") {
                searchQuery = ""
                page = 1
                selfMenu.refresh()
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                breadcrumbBar(
                    currentTitle = "技能中心",
                    rightContent = {
                        table(align = "right") {
                            defaults { height(34f); padLeft(4f) }
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.INFO, "技能商店"),
                                icon = "box",
                                iconSize = 18f,
                                iconGap = 5f,
                                iconColor = MenuV4Theme.INFO,
                                style = "flatBordert",
                                padV = 3f,
                                padH = 9f,
                                action = shopJumpAct,
                            )
                            extraActions.forEach { (btnLabel, btnIcon, btnAct) ->
                                iconTextButton(
                                    text = btnLabel,
                                    icon = btnIcon,
                                    iconSize = 18f,
                                    iconGap = 5f,
                                    iconColor = MenuV4Theme.ACCENT,
                                    style = "flatBordert",
                                    padV = 3f,
                                    padH = 8f,
                                    action = btnAct,
                                )
                            }
                        }
                    },
                    cell = { growX(); padBottom(4f) },
                )
                row()
                region("skillsHero", align = "top", cell = { growX(); padBottom(5f) }) {
                    val now = System.currentTimeMillis()
                    val activeAll = entriesForTab(tab)
                    val readyCount = activeAll.count { inspectSkillCard(it, player, now).isReady }
                    val tierColor = MenuV4Theme.trustTierColor(trustCode)
                    val modeText = skillCenterRestrictionHint()
                    val hasRestriction = modeText != "正常开放"

                    image("whiteui", height = 3f, scaling = Scaling.stretch, color = MenuV4Theme.INFO, cell = { growX(); height(3f) })
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 6f, cell = { growX() }) {
                        table(cell = { growX() }) {
                            defaults { uniformX(); growX(); pad(2f) }
                            kpiTile(
                                caption = "当前 MDC",
                                valueMarkup = if (freeSponsor != null) {
                                    MenuV4Theme.tint(MenuV4Theme.SUCCESS, "本局免费")
                                } else {
                                    MenuV4Theme.tint(MenuV4Theme.ACCENT, formatSkillMdc(currentMdc))
                                },
                                accentColor = if (freeSponsor != null) MenuV4Theme.SUCCESS else MenuV4Theme.ACCENT,
                                icon = MenuV4Theme.itemSprite("surge-alloy"),
                                iconPlaceholder = "starSmall",
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "信任等级",
                                valueMarkup = "${MenuV4Theme.tint(tierColor, "${trustCode}级")} [gray]·[] ${MenuV4Theme.tint(MenuV4Theme.INFO, "资历${seniorityCode}")}",
                                accentColor = tierColor,
                                margin = 4f,
                            )
                            kpiTile(
                                caption = "当前分类可用",
                                valueMarkup = MenuV4Theme.tint(
                                    if (readyCount > 0) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING,
                                    "$readyCount / ${activeAll.size}",
                                ),
                                accentColor = if (hasRestriction) MenuV4Theme.WARNING else MenuV4Theme.INFO,
                                icon = if (hasRestriction) "warning" else "ok",
                                iconColor = if (hasRestriction) MenuV4Theme.WARNING else MenuV4Theme.SUCCESS,
                                margin = 4f,
                            )
                        }
                        if (freeSponsor != null || hasRestriction) {
                            row()
                            val bannerParts = buildList {
                                if (freeSponsor != null) {
                                    add(MenuV4Theme.tint(MenuV4Theme.SUCCESS, "本局技能消费由 $freeSponsor 买单（免除 MDC）"))
                                }
                                if (hasRestriction) {
                                    add(MenuV4Theme.tint(MenuV4Theme.WARNING, "当前地图限制：$modeText"))
                                }
                            }
                            label(
                                text = bannerParts.joinToString(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "  |  ")),
                                align = "center",
                                wrap = true,
                                cell = { growX(); padTop(3f) },
                            )
                        }
                    }
                }
                row()
                region("skillsTabs", align = "top", cell = { growX(); padBottom(3f) }) {
                    val chips = buildList {
                        add(MenuV4Chip("common", "通用 (${commonEntries.size})"))
                        add(MenuV4Chip("level2", if (canLevel2) "2级 (${level2Entries.size})" else "2级(需资历2)"))
                        add(MenuV4Chip("level3", if (canLevel3) "3级 (${level3Entries.size})" else "3级(需资历3)"))
                        add(MenuV4Chip("buzzard", "秃鹫 (${buzzardEntries.size})"))
                        add(MenuV4Chip("eagle", "飞鹰 (${eagleEntries.size})"))
                        add(MenuV4Chip("orbital", "轨道 (${orbitalEntries.size})"))
                        add(MenuV4Chip("shop", "商店 (${regularShopEntries.size})"))
                        add(MenuV4Chip("protocol", "协议 (${protocolEntries.size})"))
                        if (canAdmin) {
                            add(MenuV4Chip("admin", "管理 (${adminEntries.size})"))
                        }
                    }
                    filterChipBar(
                        chips = chips,
                        selectedKeys = setOf(tabKeyFor(tab)),
                        group = "skillCenterTabs",
                        idPrefix = "skill_tab_",
                        style = "flatTogglet",
                        chipHeight = 36f,
                        onSelect = { key, _ ->
                            when (key) {
                                "level2" -> if (!canLevel2) {
                                    player.sendMessage("[yellow]需要至少资历 2 级才能使用 2 级技能（输入 /seniority 查看进度）。")
                                    selfMenu.updateRegion("skillsTabs")
                                    return@filterChipBar
                                }
                                "level3" -> if (!canLevel3) {
                                    player.sendMessage("[yellow]需要至少资历 3 级才能使用 3 级技能（输入 /seniority 查看进度）。")
                                    selfMenu.updateRegion("skillsTabs")
                                    return@filterChipBar
                                }
                            }
                            val nextTab = when (key) {
                                "level2" -> SKILL_TAB_LEVEL2
                                "level3" -> SKILL_TAB_LEVEL3
                                "buzzard" -> SKILL_TAB_BUZZARD
                                "eagle" -> SKILL_TAB_EAGLE
                                "orbital" -> SKILL_TAB_ORBITAL
                                "shop" -> SKILL_TAB_SHOP
                                "protocol" -> SKILL_TAB_PROTOCOL
                                "admin" -> SKILL_TAB_ADMIN
                                else -> SKILL_TAB_COMMON
                            }
                            if (nextTab != tab) {
                                tab = nextTab
                                page = 1
                                selfMenu.updateRegion("skillsHero")
                                selfMenu.updateRegion("skillsBody")
                            }
                        },
                        cell = { growX() },
                    )
                }
                row()
                searchBar(
                    fieldId = "skill_search",
                    value = searchQuery,
                    hint = "搜索当前分类技能名、指令或效果（回车）...",
                    onSubmit = searchSubmitAct,
                    onClear = searchClearAct,
                    cell = { growX(); padBottom(3f) },
                )
                row()
                divider(color = MenuV4Theme.INFO, height = 2f, padV = 1f)
            }

            row()

            region(
                id = "skillsBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
            ) {
                val now = System.currentTimeMillis()
                val activeList = entriesForTab(tab)
                val q = searchQuery.trim()
                val filtered = if (q.isEmpty()) {
                    activeList
                } else {
                    activeList.filter { entry ->
                        MenuV4Theme.stripColorMarkup(entry.displayName).contains(q, ignoreCase = true) ||
                            entry.code.contains(q, ignoreCase = true) ||
                            entry.command.contains(q, ignoreCase = true) ||
                            MenuV4Theme.stripColorMarkup(entry.description).contains(q, ignoreCase = true)
                    }
                }
                val totalPages = ((filtered.size + SKILL_CENTER_PAGE_SIZE - 1) / SKILL_CENTER_PAGE_SIZE).coerceAtLeast(1)
                val curPage = page.coerceIn(1, totalPages)
                page = curPage
                val startIdx = (curPage - 1) * SKILL_CENTER_PAGE_SIZE
                val endIdx = minOf(startIdx + SKILL_CENTER_PAGE_SIZE, filtered.size)
                val pageItems = if (filtered.isEmpty()) {
                    emptyList()
                } else {
                    filtered.subList(startIdx, endIdx).map { inspectSkillCard(it, player, now) }
                }

                val (headingText, headingAccent, headingTextColor) = skillTabHeadingInfo(tab)
                val rightHint = if (filtered.isEmpty()) {
                    "0 项"
                } else {
                    "显示 ${startIdx + 1}-$endIdx / 共 ${filtered.size} 项"
                }
                accentGroupHeading(
                    text = headingText,
                    accentColor = headingAccent,
                    textColor = headingTextColor,
                    rightHint = rightHint,
                    padTop = 3f,
                    padBottom = 3f,
                )
                row()

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    val emptyClearSearchAct = action("skill_empty_clear_search") {
                        searchQuery = ""
                        page = 1
                        selfMenu.refresh()
                    }
                    val emptyShopAct = action("skill_empty_shop") {
                        val snapTab = tab
                        val snapPage = curPage
                        MenuNav.push(player, "返回技能中心") {
                            launch(Dispatchers.game) { openSkillCenterMenu(player, snapTab, snapPage) }
                        }
                        selfMenu.close()
                        launch(Dispatchers.game) { RootCommands.handleInput("/skillshop", player, "/") }
                    }
                    val emptyLotteryAct = action("skill_empty_lottery") {
                        val snapTab = tab
                        val snapPage = curPage
                        MenuNav.push(player, "返回技能中心") {
                            launch(Dispatchers.game) { openSkillCenterMenu(player, snapTab, snapPage) }
                        }
                        selfMenu.close()
                        launch(Dispatchers.game) { RootCommands.handleInput("/lottery", player, "/") }
                    }
                    val cardActions = pageItems.mapIndexed { idx, snap ->
                        action("skill_item_$idx") {
                            selfMenu.close()
                            launch(Dispatchers.game) { RootCommands.handleInput(snap.entry.command, player, "/") }
                        }
                    }

                    responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
                        val compact = colWidth < 600f
                        if (pageItems.isEmpty()) {
                            when {
                                q.isNotEmpty() -> emptyState(
                                    message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前分类下未找到匹配 \"$q\" 的技能。"),
                                    icon = "zoom",
                                    actionText = "清空搜索",
                                    onAction = emptyClearSearchAct,
                                )
                                tab == SKILL_TAB_PROTOCOL -> {
                                    emptyState(
                                        message = "[yellow]你尚未解锁任何协议技能。\n[lightgray]可通过 [gold]/lottery[] 抽奖获取，或在 [cyan]/skillshop[] 协议分区直购。",
                                        icon = "effect",
                                    )
                                    row()
                                    table(cell = { growX(); padTop(4f) }) {
                                        defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                                        iconTextButton(
                                            text = "[gold]前往抽奖大厅[]",
                                            icon = "effect",
                                            iconSize = 18f,
                                            iconColor = MenuV4Theme.ACCENT,
                                            style = "flatBordert",
                                            action = emptyLotteryAct,
                                        )
                                        iconTextButton(
                                            text = "[cyan]前往技能商店[]",
                                            icon = "box",
                                            iconSize = 18f,
                                            iconColor = MenuV4Theme.INFO,
                                            style = "flatBordert",
                                            action = emptyShopAct,
                                        )
                                    }
                                }
                                tab == SKILL_TAB_SHOP -> {
                                    emptyState(
                                        message = "[yellow]你尚未解锁常规商店技能，可在 [cyan]/skillshop[] 购买。",
                                        icon = "box",
                                    )
                                    row()
                                    table(cell = { growX(); padTop(4f) }) {
                                        defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                                        iconTextButton(
                                            text = "[gold]前往抽奖大厅[]",
                                            icon = "effect",
                                            iconSize = 18f,
                                            iconColor = MenuV4Theme.ACCENT,
                                            style = "flatBordert",
                                            action = emptyLotteryAct,
                                        )
                                        iconTextButton(
                                            text = "[cyan]前往技能商店[]",
                                            icon = "box",
                                            iconSize = 18f,
                                            iconColor = MenuV4Theme.INFO,
                                            style = "flatBordert",
                                            action = emptyShopAct,
                                        )
                                    }
                                }
                                tab == SKILL_TAB_EAGLE -> emptyState(
                                    message = "[yellow]当前暂无可用飞鹰技能。",
                                    icon = "infoCircle",
                                )
                                tab == SKILL_TAB_BUZZARD -> emptyState(
                                    message = "[yellow]当前暂无可用秃鹫技能。",
                                    icon = "infoCircle",
                                )
                                tab == SKILL_TAB_ORBITAL -> emptyState(
                                    message = "[yellow]当前暂无可用轨道技能。",
                                    icon = "infoCircle",
                                )
                                else -> emptyState(
                                    message = "[yellow]当前分类暂无可用技能。",
                                    icon = "infoCircle",
                                )
                            }
                        } else {
                            pageItems.forEachIndexed { idx, snap ->
                                if (idx > 0) row()
                                renderSkillCard(
                                    tab = tab,
                                    snap = snap,
                                    freeSponsor = freeSponsor,
                                    compact = compact,
                                    cardAction = cardActions[idx],
                                )
                            }
                        }
                    }
                }

                if (totalPages > 1) {
                    row()
                    val prevAct = action("skills_page_prev") {
                        if (curPage > 1) {
                            page = curPage - 1
                            selfMenu.updateRegion("skillsBody")
                        }
                    }
                    val nextAct = action("skills_page_next") {
                        if (curPage < totalPages) {
                            page = curPage + 1
                            selfMenu.updateRegion("skillsBody")
                        }
                    }
                    pagerBar(
                        page = curPage,
                        totalPages = totalPages,
                        onPrev = prevAct,
                        onNext = nextAct,
                        extraText = "共 ${filtered.size} 项",
                    )
                }
            }
        }
    }
}

suspend fun openSkillMainMenu(player: Player) {
    openSkillCenterMenu(player, SKILL_TAB_COMMON, 1)
}

suspend fun openShopSkillCategoryMenu(player: Player, selectedPage: Int = 1, initialTab: Int = 0) {
    val targetTab = if (initialTab == 1) SKILL_TAB_PROTOCOL else SKILL_TAB_SHOP
    openSkillCenterMenu(player, targetTab, selectedPage)
}

suspend fun openSkillCategoryMenu(player: Player, category: SkillMenuCategory, selectedPage: Int = 1) {
    val targetTab = when (category) {
        SkillMenuCategory.Common -> SKILL_TAB_COMMON
        SkillMenuCategory.Level2 -> SKILL_TAB_LEVEL2
        SkillMenuCategory.Level3 -> SKILL_TAB_LEVEL3
        SkillMenuCategory.Buzzard -> SKILL_TAB_BUZZARD
        SkillMenuCategory.Eagle -> SKILL_TAB_EAGLE
        SkillMenuCategory.Orbital -> SKILL_TAB_ORBITAL
        SkillMenuCategory.Shop -> SKILL_TAB_SHOP
        SkillMenuCategory.Admin -> SKILL_TAB_ADMIN
    }
    openSkillCenterMenu(player, targetTab, selectedPage)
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
    buzzardUsage.clear()
    supportChoices.clear()
    orbitalLaserUses.clear()
    flyByUses.clear()
    flyByRearmUntil.clear()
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
        SkillMenuEntry("fortune", "查看今日运势", SkillMenuCategory.Level2, "随机查看今日运势，大吉时获得[gold][无不利！][]称号；消耗0 MDC，每天一次，全图/PVP/死亡均可用"),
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
        SkillMenuEntry("gaokao", "参加高考", SkillMenuCategory.Level3, "随机生成0-750高考分数并按分数结算MDC；消耗30 MDC，每天一次，全图/PVP/死亡均可用"),
        SkillMenuEntry("firetruck", "消防车", SkillMenuCategory.Level3, "6秒内每秒从自身向外散射海啸水弹灭火；消耗0 MDC，冷却300秒"),
        SkillMenuEntry("omg", "omg", SkillMenuCategory.Level3, "播放服务器 omg 小音效；消耗23 MDC，无冷却，全图/PVP/死亡均可用"),
        SkillMenuEntry("a", "A！", SkillMenuCategory.Level3, "播放服务器 A！ 小音效；消耗23 MDC，无冷却，全图/PVP/死亡/纯净模式均可用"),
        SkillMenuEntry("standarddefense", "标准预制防线", SkillMenuCategory.Level3, "需6x6空地；按炮台→供电/电池→墙体顺序建造塑钢墙蓝瑟防线；消耗23 MDC，一局一次", "/skill standarddefense"),
        SkillMenuEntry("ozonetank", "臭氧罐罐！", SkillMenuCategory.Level3, "脚下2×2空地放置满载臭氧的强化流体容器；消耗20 MDC，冷却300秒"),
        SkillMenuEntry("missilevolley", "导弹齐射", SkillMenuCategory.Level3, "在自身位置召唤10个 scathe-missile-surge；消耗15 MDC，一局一次，E星三种核心机不可使用", "/skill missileVolley"),
        SkillMenuEntry("supplyitem", "物资补给", SkillMenuCategory.Level3, "选择当前所有物资中的一种，为本队核心添加100个；消耗15 MDC", "/skill supplyitem"),
        SkillMenuEntry("randommaga", "随机maga", SkillMenuCategory.Level3, "召唤一只携带随机有效建筑方块载荷的 mega；仍可突破载荷上限；消耗30 MDC，一局一次", "/skill randommaga"),
        SkillMenuEntry("nuke", "核弹打击", SkillMenuCategory.Level3, "5秒后在光标坐标触发钍反应堆爆炸；消耗60 MDC，一局一次"),
        buzzardCard("buzzardnapalm", "首弹", "11秒后沿航线投下25枚燃烧弹，每枚形成半径18格、持续12.8秒的火场", 150),
        buzzardCard("buzzardhellbomb", "落点", "10秒后空投地狱火，触地0.8秒后引爆，17格内穿甲伤害10000，25格衰减至零，冲击波45格", 150, 180),
        buzzardCard("buzzard500kg", "首弹", "11秒后沿航线投下6枚500KG炸弹，单枚爆炸半径25格", 300),
        buzzardCard("buzzard200kg", "首弹", "11秒后向前150格交错投下25枚200KG炸弹", 300),
        buzzardCard("buzzardstrafe", "起点", "7秒后双联40毫米机炮向前扫射180格，共150发，每发直击600、爆伤300", 300),
        buzzardCard("buzzardpursuit", "起点", "10秒后12枚母弹分出48枚导弹，追踪附近敌军，未锁定时散射", 300),
        buzzardCard("buzzardgas", "首弹", "11秒后投下12枚毒气弹，毒云持续15秒，离开后毒伤6秒、弱化30秒", 300),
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
    ).forEach { SkillMenuRegistry.register(it) }
}

onDisable {
    buzzardUsage.clear()
    supportChoices.clear()
    orbitalLaserUses.clear()
    listOf(
        "clearself", "kill", "cola", "heal", "copper", "shield", "health", "fullheal", "monomother", "lowwallkiller",
        "summonpoly", "summonunloader", "illuminator", "basicdefense", "extinguish", "disarm", "fortune", "sourcelottery", "coreshard", "corezone", "flying", "landing", "runfaster", "boundmega", "laststand", "rocket",
        "decisivesquad", "anvilsquad", "hammersquad", "blitz", "antiarmor", "pddcut", "disaster", "redlightgreenlight",
        "gaokao", "firetruck", "omg", "a", "standarddefense", "ozonetank", "missilevolley", "supplyitem", "randommaga", "nuke", "buzzardnapalm", "buzzardhellbomb", "buzzard500kg", "buzzard200kg", "buzzardstrafe", "buzzardpursuit", "buzzardgas", "refreshskills", "tietie", "examtime", "godmenu", "source", "ecore", "invincible", "freeskillcost", "doublemdcreward", "killallunits", "infinitefire",
        "wallkillerpro", "daoshengyi", "powersource", "floodon", "floodoff", "lordon", "lordoff", "addnoskill", "removenoskill", "puremodeon", "puremodeoff"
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
    body {
        val sub = arg.firstOrNull()?.lowercase()
        val tab = if (sub in setOf("protocol", "proto", "协议")) 1 else 0
        launch(Dispatchers.game) { openShopSkillCategoryMenu(player!!, 1, tab) }
    }
}

command("protocol", "打开协议技能分类".with(), commands = SkillCommands) {
    aliases = listOf("proto", "协议", "协议技能")
    attr(ClientOnly)
    body { openShopSkillCategoryMenu(player!!, 1, 1) }
}

command("buzzard", "打开秃鹫技能分类".with(), commands = SkillCommands) {
    aliases = listOf("秃鹫", "秃鹫技能")
    attr(ClientOnly)
    body { openSkillCategoryMenu(player!!, SkillMenuCategory.Buzzard) }
}

command("eagle", "打开飞鹰技能分类".with(), commands = SkillCommands) {
    aliases = listOf("飞鹰", "飞鹰技能")
    attr(ClientOnly)
    body { openSkillCategoryMenu(player!!, SkillMenuCategory.Eagle) }
}

command("orbital", "打开轨道技能分类".with(), commands = SkillCommands) {
    aliases = listOf("轨道", "轨道技能")
    attr(ClientOnly)
    body { openSkillCategoryMenu(player!!, SkillMenuCategory.Orbital) }
}

command("admin", "打开管理员技能分类".with(), commands = SkillCommands) {
    aliases = listOf("管理员", "管理", "管理员技能")
    attr(ClientOnly)
    body {
        if (!categoryVisible(player!!, SkillMenuCategory.Admin)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能查看该分类".with())
        openSkillCategoryMenu(player!!, SkillMenuCategory.Admin)
    }
}

command("scale", "客户端自动适配菜单缩放说明".with(), commands = SkillCommands) {
    aliases = listOf("缩放", "比例", "uiscale")
    attr(ClientOnly)
    body {
        returnReply("[yellow]菜单缩放现已交由客户端自动适配，可在客户端设置中调整 UI 缩放比例。".with())
    }
}
