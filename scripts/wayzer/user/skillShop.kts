@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/shopList", "商店列表入口")
@file:Depends("wayzer/user/shopCore", "通用商店核心")
@file:Depends("wayzer/user/ext/skills", "技能系统")
@file:Depends("wayzer/user/trustPoint", "MDC")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("wayzer/ext/playerRecognition", "认可数据")
@file:Depends("coreMindustry/menu", "技能商店菜单")
@file:Depends("wayzer/map/funRuleModes", "临时玩法规则工具")
@file:Depends("wayzer/ext/playerRandomForm", "随机形态")

package wayzer.user.ext

import arc.graphics.Color
import arc.math.Mathf
import arc.math.geom.Vec2
import arc.util.Scaling
import cf.wayzer.placehold.PlaceHoldApi.with
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import coreLibrary.lib.CommandContext
import coreLibrary.lib.CommandHandler
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.actionRow
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.game
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import wayzer.user.ShopList.ShopTabContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.ai.types.MissileAI
import mindustry.content.Blocks
import mindustry.content.Fx
import mindustry.content.Items
import mindustry.content.Planets
import mindustry.content.StatusEffects
import mindustry.content.UnitTypes
import mindustry.content.Weathers
import mindustry.ctype.ContentType
import mindustry.entities.Units
import mindustry.game.EventType
import mindustry.game.Gamemode
import mindustry.game.MapObjectives
import mindustry.game.Team
import mindustry.gen.Building
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.gen.UnitControlCallPacket
import mindustry.gen.Unit as MindustryUnit
import mindustry.graphics.Layer
import mindustry.logic.LMarkerControl
import mindustry.type.UnitType
import mindustry.world.Block
import mindustry.world.blocks.defense.Wall
import mindustry.world.blocks.environment.StaticWall
import mindustry.world.blocks.storage.CoreBlock
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

private object SkillShopConfig {
    const val SHOP_CODE = "skill"
    const val FACE_DOCTOR_PENDING_KEY = "skillShop.facephd.pendingBets"
    const val PER_PAGE = 6
    const val SUB_TAB_KEY = "subTab"
    const val PAGE_KEY = "page"
    const val SNAPSHOT_KEY = "snapshot"
}

enum class ProtocolTier(val code: String, val label: String, val colorTag: String) {
    NONE("none", "常规", "[cyan]"),
    LEGENDARY("legendary", "传说协议", "[gold]"),
    TRANSCENDENT("transcendent", "超越协议", "[red]"),
}

data class ProtocolSkillInfo(
    val code: String,
    val displayName: String,
    val plainName: String,
    val tier: String,
    val colorTag: String,
    val description: String,
    val useCost: Int,
    val buyPrice: Int,
    val ruleText: String,
)

private data class SkillShopDefinition(
    val id: String,
    val code: String,
    val displayName: String,
    val description: String,
    val buyPrice: Int,
    val useCost: Int,
    val requiredLevelCode: String = "1",
    val requiredRecognitions: Int = 0,
    val cooldownMillis: Int? = null,
    val oncePerGame: Boolean = false,
    val ignoreNoSkills: Boolean = false,
    val pvpDisabled: Boolean = true,
    val allowDead: Boolean = false,
    val protocolTier: ProtocolTier = ProtocolTier.NONE,
    val retired: Boolean = false,
)

private val shopList = contextScript<wayzer.user.ShopList>()
private val shopCore = contextScript<wayzer.user.ShopCore>()
private val trustPoint = contextScript<wayzer.user.TrustPoint>()
private val seniorityLevel = contextScript<wayzer.user.SeniorityLevel>()
private val recognition = contextScript<wayzer.ext.PlayerRecognition>()
private val funRules = contextScript<wayzer.map.FunRuleModes>()
private val randomForm = contextScript<wayzer.ext.PlayerRandomForm>()
private val skillsCore = contextScript<wayzer.user.ext.Skills>()

private val skillDefinitions = listOf(
    SkillShopDefinition("1", "radar", "雷达", "开雾300秒", buyPrice = 60, useCost = 4, cooldownMillis = 600_000),
    SkillShopDefinition("2", "fluid", "随机液体", "生成随机2x2液体", buyPrice = 60, useCost = 4, cooldownMillis = 300_000),
    SkillShopDefinition("3", "randomore", "随机矿", "生成随机2x2矿物", buyPrice = 60, useCost = 4, cooldownMillis = 300_000),
    SkillShopDefinition("4", "wallkiller", "粉碎墙壁", "粉碎3x3墙壁/天然墙", buyPrice = 100, useCost = 4, cooldownMillis = 300_000),
    SkillShopDefinition("5", "corezone4", "核心区", "召唤4x4核心区", buyPrice = 120, useCost = 6, cooldownMillis = 1_200_000),
    SkillShopDefinition("6", "betray", "叛变", "随机策反5个非本队单位", buyPrice = 120, useCost = 10, cooldownMillis = 300_000),
    SkillShopDefinition("7", "banme", "BAN自己5分钟", "踢出自己5分钟并获得5 MDC", buyPrice = 1, useCost = 0, ignoreNoSkills = true, pvpDisabled = false, allowDead = true),
    SkillShopDefinition("8", "reptile", "爬爬盲盒", "随机召唤T1-T4爬爬", buyPrice = 60, useCost = 2, cooldownMillis = 200_000),
    SkillShopDefinition("9", "teleportation", "传送", "传送10个随机单位到自己位置", buyPrice = 60, useCost = 4, cooldownMillis = 300_000),
    // 10+ 为后续新增商品；保留原1-9避免覆盖已有购买数据。
    SkillShopDefinition("10", "rain", "唤雨", "让当前地图下雨60秒", buyPrice = 10, useCost = 0, cooldownMillis = 240_000, ignoreNoSkills = true, pvpDisabled = false),
    SkillShopDefinition("11", "kickmebutoct", "踢自己送oct", "踢出自己并为本队召唤oct", buyPrice = 60, useCost = 10, oncePerGame = true),
    SkillShopDefinition("12", "imcute", "我很可爱", "为自己添加2 MDC", buyPrice = 1, useCost = 0, oncePerGame = true, ignoreNoSkills = true, pvpDisabled = false, allowDead = true),
    SkillShopDefinition("13", "lottery", "趣味抽奖", "随机获得1/2/5/10/99 MDC（概率：47.6%/23.8%/14.3%/12.4%/1.9%）", buyPrice = 20, useCost = 5, oncePerGame = true, ignoreNoSkills = true, pvpDisabled = false, allowDead = true),
    SkillShopDefinition("14", "randomunit", "随机单位", "从所有可召唤单位中抽一个", buyPrice = 60, useCost = 10, oncePerGame = true),
    SkillShopDefinition("15", "ultirandom", "[purple]终极随机", "谁知道会出现什么呢？", buyPrice = 200, useCost = 66, cooldownMillis = 20_000),
    SkillShopDefinition("16", "missilestorm", "导弹风暴", "5秒内持续召唤随机创伤导弹", buyPrice = 100, useCost = 20, cooldownMillis = 300_000),
    SkillShopDefinition("17", "fishonlyyou", "此生只属鱼你", "召唤一只只属于你的飞行 risso 鱼鱼，会试图跟随你（释放消耗2 MDC）", buyPrice = 10, useCost = 2, requiredLevelCode = "2"),
    SkillShopDefinition("18", "missileburst", "导弹连射", "从当前单位朝向连续发射40个合金创伤分裂小导弹", buyPrice = 100, useCost = 10),
    SkillShopDefinition("19", "facephd", "[gray]已下线互动技能[]", "因社区合规与反变相交易规定已下线停用", buyPrice = 200, useCost = 0, oncePerGame = true, ignoreNoSkills = true, pvpDisabled = false, allowDead = true, retired = true),
    // 20-30 为抽奖互通协议技能（传说 5 项 + 超越 6 项，商店高价直购，抽奖可免费抽中）
    SkillShopDefinition("20", "proto_full_battery", "[gold]能源满充协议", "充满当前队伍所有电池储备", buyPrice = 5000, useCost = 45, requiredLevelCode = "2", oncePerGame = true, protocolTier = ProtocolTier.LEGENDARY),
    SkillShopDefinition("21", "proto_overdrive600", "[gold]过充超速协议", "脚下己方建筑获得600%效率120秒", buyPrice = 5000, useCost = 25, requiredLevelCode = "2", cooldownMillis = 500_000, protocolTier = ProtocolTier.LEGENDARY),
    SkillShopDefinition("22", "proto_last_breath", "[gold]最后一息协议", "为己方核心张开120秒绝对无敌保护罩", buyPrice = 8000, useCost = 60, requiredLevelCode = "2", oncePerGame = true, protocolTier = ProtocolTier.LEGENDARY),
    SkillShopDefinition("23", "proto_fireworks", "[gold]烟花庆祝协议", "绽放绚丽零伤害烟花（全图/观战可用）", buyPrice = 1500, useCost = 50, requiredLevelCode = "2", cooldownMillis = 500_000, ignoreNoSkills = true, pvpDisabled = false, allowDead = true, protocolTier = ProtocolTier.LEGENDARY),
    SkillShopDefinition("24", "proto_res_supply", "[gold]资源补充协议", "为当前队伍核心添加1500铜与1500铍", buyPrice = 5000, useCost = 60, requiredLevelCode = "2", cooldownMillis = 500_000, protocolTier = ProtocolTier.LEGENDARY),
    SkillShopDefinition("25", "proto_turtle", "[red]王八协议", "当前队伍建筑血量提升50%持续120秒", buyPrice = 8888, useCost = 100, requiredLevelCode = "2", cooldownMillis = 1_000_000, protocolTier = ProtocolTier.TRANSCENDENT),
    SkillShopDefinition("26", "proto_hunter", "[red]猎击协议", "召唤巨型反装甲炮击区持续300秒", buyPrice = 10888, useCost = 100, requiredLevelCode = "2", cooldownMillis = 600_000, protocolTier = ProtocolTier.TRANSCENDENT),
    SkillShopDefinition("27", "proto_medic_all", "[red]救护协议", "回复当前队伍所有存活单位全部血量", buyPrice = 16888, useCost = 138, requiredLevelCode = "2", oncePerGame = true, protocolTier = ProtocolTier.TRANSCENDENT),
    SkillShopDefinition("28", "proto_portal", "[red]传送协议", "设起点后开火设终点,180秒直径10格传送", buyPrice = 16888, useCost = 98, requiredLevelCode = "2", cooldownMillis = 600_000, protocolTier = ProtocolTier.TRANSCENDENT),
    SkillShopDefinition("29", "proto_repair_all", "[red]修复协议", "回复当前队伍所有建筑全部血量", buyPrice = 16888, useCost = 168, requiredLevelCode = "2", cooldownMillis = 600_000, protocolTier = ProtocolTier.TRANSCENDENT),
    SkillShopDefinition("30", "proto_reinforce", "[red]支援协议", "10秒内刷30台单位(必出1T5+2T4),120秒撤离", buyPrice = 18888, useCost = 188, requiredLevelCode = "2", cooldownMillis = 600_000, protocolTier = ProtocolTier.TRANSCENDENT),
)

private val skillByCode = skillDefinitions.associateBy { it.code }

fun allProtocolSkills(tier: String? = null): List<ProtocolSkillInfo> = skillDefinitions.asSequence()
    .filter { it.protocolTier != ProtocolTier.NONE }
    .filter { tier == null || it.protocolTier.code.equals(tier, ignoreCase = true) }
    .map { def ->
        ProtocolSkillInfo(
            code = def.code,
            displayName = def.displayName,
            plainName = arc.util.Strings.stripColors(def.displayName),
            tier = def.protocolTier.code,
            colorTag = def.protocolTier.colorTag,
            description = def.description,
            useCost = def.useCost,
            buyPrice = def.buyPrice,
            ruleText = useLimitText(def),
        )
    }
    .toList()

fun isProtocolSkillOwned(playerUid: String, code: String): Boolean =
    code in loadOwnedSkillCodesCached(playerUid, forceRefresh = false)

fun unownedProtocolSkills(playerUid: String, tier: String): List<ProtocolSkillInfo> {
    val owned = loadOwnedSkillCodesCached(playerUid, forceRefresh = true)
    return allProtocolSkills(tier).filter { it.code !in owned }
}

fun grantProtocolSkillFromLottery(playerUid: String, code: String): Boolean {
    val def = skillByCode[code] ?: return false
    if (def.protocolTier == ProtocolTier.NONE) return false
    val changed = MdtStorage.grantPlayerSkill(playerUid, def.code, "lottery:${def.code}")
    invalidateOwnedSkillCache(playerUid)
    return changed
}

private suspend fun <T> db(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private val SKILL_OWNED_CACHE_TTL_MILLIS = 60_000L

private data class OwnedSkillCacheEntry(
    val codes: Set<String>,
    val loadedAt: Long,
)

private val ownedSkillCache: Cache<String, OwnedSkillCacheEntry> = CacheBuilder.newBuilder()
    .maximumSize(2048)
    .build()

private fun invalidateOwnedSkillCache(playerUid: String) {
    ownedSkillCache.invalidate(playerUid)
}

private fun loadOwnedSkillCodesCached(playerUid: String, forceRefresh: Boolean = false): Set<String> {
    if (!MdtStorage.isPersistentAccountUid(playerUid)) return emptySet()
    val now = System.currentTimeMillis()
    val cached = ownedSkillCache.getIfPresent(playerUid)
    if (!forceRefresh && cached != null && now - cached.loadedAt <= SKILL_OWNED_CACHE_TTL_MILLIS) {
        return cached.codes
    }
    if (Thread.currentThread().name == "HeadlessApplication") {
        launch(Dispatchers.IO) {
            val codes = runCatching { MdtStorage.playerOwnedSkillCodes(playerUid) }.getOrNull() ?: return@launch
            ownedSkillCache.put(playerUid, OwnedSkillCacheEntry(codes, System.currentTimeMillis()))
        }
        return cached?.codes ?: emptySet()
    }
    val codes = MdtStorage.playerOwnedSkillCodes(playerUid)
    ownedSkillCache.put(playerUid, OwnedSkillCacheEntry(codes, now))
    return codes
}

private fun uid(player: Player): String = PlayerData[player].id

private fun sortedSkillItems(): List<SkillShopDefinition> = skillDefinitions.sortedWith(
    compareBy<SkillShopDefinition> { it.id.toIntOrNull() ?: Int.MAX_VALUE }.thenBy { it.id }
)

private fun useLimitText(def: SkillShopDefinition): String {
    val parts = mutableListOf<String>()
    parts += "使用${def.useCost.coerceAtLeast(0)} MDC"
    if (def.oncePerGame) parts += "一局一次"
    def.cooldownMillis?.let { parts += "冷却${it / 1000}秒" }
    if (!def.ignoreNoSkills) parts += "noskill禁用"
    if (def.pvpDisabled) parts += "PVP禁用"
    if (def.ignoreNoSkills && !def.pvpDisabled) {
        parts += if (def.allowDead) "全图/死亡可用" else "noskill/PVP可用"
    }
    return parts.joinToString(" / ")
}

private fun compactShopName(def: SkillShopDefinition): String = when (def.code) {
    "corezone4" -> "核心区4x4"
    "teleportation" -> "传送10单位"
    "fishonlyyou" -> "此生只属鱼你"
    else -> def.displayName
}

private fun compactShopDescription(def: SkillShopDefinition): String = when (def.code) {
    "radar" -> "开雾300秒"
    "fluid" -> "随机2x2液体"
    "randomore" -> "随机2x2矿物"
    "wallkiller" -> "粉碎3x3墙壁/天然墙"
    "corezone4" -> "召唤4x4核心区"
    "betray" -> "策反5个非本队单位"
    "banme" -> "自BAN5分钟得5MDC"
    "reptile" -> "随机T1-T4爬爬"
    "teleportation" -> "拉10个随机单位"
    "rain" -> "当前地图下雨60秒"
    "kickmebutoct" -> "自踢并召唤oct"
    "imcute" -> "给自己+2MDC"
    "lottery" -> "随机抽MDC(概率已公示)"
    "randomunit" -> "抽取一个随机单位"
    "ultirandom" -> "随机触发强力效果"
    "missilestorm" -> "5秒随机导弹风暴"
    "fishonlyyou" -> "召唤专属跟随鱼鱼"
    "missileburst" -> "朝向连射40发小导弹"
    "facephd" -> "已合规下线停用"
    "proto_full_battery" -> "充满本队全部电池储备"
    "proto_overdrive600" -> "脚下建筑600%效率120s"
    "proto_last_breath" -> "核心120秒无敌保护罩"
    "proto_fireworks" -> "绽放绚丽零伤害烟花"
    "proto_res_supply" -> "核心+1500铜与1500铍"
    "proto_turtle" -> "本队建筑血量+50% 120s"
    "proto_hunter" -> "巨型反装甲炮击区300s"
    "proto_medic_all" -> "回复本队全单位满血"
    "proto_portal" -> "180s直径10格传送门"
    "proto_repair_all" -> "回复本队全建筑满血"
    "proto_reinforce" -> "10s空投30单位(1T5+2T4)"
    else -> def.description.take(16)
}

private fun compactShopRule(def: SkillShopDefinition): String {
    val parts = mutableListOf("购${def.buyPrice}", "用${def.useCost}")
    def.cooldownMillis?.let { parts += "冷${it / 1000}s" }
    if (def.oncePerGame) parts += "1局"
    parts += "资${def.requiredLevelCode}"
    if (def.requiredRecognitions > 0) parts += "${def.requiredRecognitions}认"
    return parts.joinToString(" ")
}

private suspend fun useRequirementError(player: Player, def: SkillShopDefinition): String? {
    val playerUid = uid(player)
    return db {
        if (def.code !in loadOwnedSkillCodesCached(playerUid)) return@db "你还没有购买该技能，可在 /skillshop 购买"

        if (!with(seniorityLevel) { hasSeniorityLevel(player, def.requiredLevelCode) }) {
            return@db "资历等级不足：需要资历 ${def.requiredLevelCode}级"
        }

        if (def.requiredRecognitions > 0) {
            val receivedRecognitions = with(recognition) { playerReceivedRecognitions(playerUid) }
            if (receivedRecognitions < def.requiredRecognitions) {
                return@db "被认可数不足：需要 ${def.requiredRecognitions}，当前 ${receivedRecognitions}"
            }
        }
        null
    }
}

private suspend fun storeSkillVisible(player: Player, def: SkillShopDefinition): Boolean =
    useRequirementError(player, def) == null

private suspend fun spendUseCost(player: Player, def: SkillShopDefinition): Boolean {
    val cost = def.useCost.coerceAtLeast(0)
    if (cost <= 0) return true
    SkillCostManager.freeCostSponsor()?.let { sponsor ->
        player.sendMessage("[yellow]本局技能消费由 [white]$sponsor[yellow] 买单，本次免除 [white]$cost MDC")
        return true
    }
    val playerUid = uid(player)
    return db { with(trustPoint) { spendTrustPoints(playerUid, cost, "Skill:${def.code}") } }
}

private suspend fun prepareUseError(player: Player, def: SkillShopDefinition): String? {
    useRequirementError(player, def)?.let { return it }
    if (!spendUseCost(player, def)) return "MDC不足：使用该技能需要 ${def.useCost} MDC"
    return null
}

private class ShopSkillPrecheck(private val def: SkillShopDefinition) : CommandHandler {
    private val mapDisabled get() =
        Vars.state.rules.tags.getBool("@noSkills") ||
            (def.protocolTier != ProtocolTier.NONE && Vars.state.rules.tags.getBool("@pure"))

    override suspend fun CommandContext.handle() {
        val player = player ?: returnReply("[red]该技能只能由游戏内玩家使用".with())
        if (!def.allowDead) {
            val unit = player.unit()
            if (player.dead() || unit == null || unit.dead) returnReply("[red]死亡状态无法使用技能".with())
        }
        if (!def.ignoreNoSkills && mapDisabled) returnReply("[red]当前地图禁用技能".with())
        if (def.pvpDisabled && Vars.state.rules.pvp) returnReply("[red]当前技能PVP模式禁用".with())
    }
}

private val skillPurchasesInProgress = ConcurrentHashMap.newKeySet<Pair<String, String>>()

private suspend fun buySkill(player: Player, def: SkillShopDefinition): Boolean {
    if (def.retired) {
        player.sendMessage("[yellow]该技能因社区合规要求已下线停用，不可购买。")
        return false
    }
    if (!PlayerData[player].authed) {
        player.sendMessage("[yellow]未登录游客无法购买技能，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。")
        return false
    }
    val playerUid = uid(player)
    val purchase = playerUid to def.code
    if (!skillPurchasesInProgress.add(purchase)) return false
    try {
        val requirementError = db {
            if (def.code in loadOwnedSkillCodesCached(playerUid)) {
                return@db "[yellow]你已经拥有该技能，无需重复购买"
            }

            val currentPoints = with(trustPoint) { getTrustPoints(playerUid) }
            if (currentPoints < def.buyPrice) {
                return@db "[red]无法购买：MDC不足：需要 ${def.buyPrice}，当前 $currentPoints"
            }
            if (!with(seniorityLevel) { hasSeniorityLevel(player, def.requiredLevelCode) }) {
                return@db "[red]无法购买：资历等级不足：需要资历 ${def.requiredLevelCode}级"
            }
            if (def.requiredRecognitions > 0) {
                val receivedRecognitions = with(recognition) { playerReceivedRecognitions(playerUid) }
                if (receivedRecognitions < def.requiredRecognitions) {
                    return@db "[red]无法购买：被认可数不足：需要 ${def.requiredRecognitions}，当前 $receivedRecognitions"
                }
            }
            null
        }
        if (requirementError != null) {
            player.sendMessage(requirementError)
            return false
        }

        if (uid(player) != playerUid) return false
        val changed = db {
            if (!with(shopCore) { completeShopPurchase(player, SkillShopConfig.SHOP_CODE, def.id, def.displayName, def.buyPrice) }) {
                return@db null
            }
            MdtStorage.grantPlayerSkill(playerUid, def.code, "skillShop:${def.id}").also {
                invalidateOwnedSkillCache(playerUid)
            }
        } ?: return false
        if (changed) {
            player.sendMessage("[green]已解锁技能：[white]${def.displayName}[]，可在 [gold]/skill[] -> [gold]特殊/商店技能[] 中使用")
        } else {
            player.sendMessage("[yellow]购买已完成，但技能已存在；如有疑问请联系管理员")
        }
        return true
    } finally {
        skillPurchasesInProgress.remove(purchase)
    }
}

private data class SkillShopTabSnapshot(
    val subTab: Int,
    val page: Int,
    val totalPages: Int,
    val regularCount: Int,
    val protocolCount: Int,
    val authed: Boolean,
    val balance: Int,
    val ownedSkills: Set<String>,
    val levelSatisfied: Map<String, Boolean>,
    val receivedRecognitions: Int,
    val pageItems: List<SkillShopDefinition>,
)

private fun skillLockReason(
    def: SkillShopDefinition,
    authed: Boolean,
    balance: Int,
    levelOk: Boolean,
    receivedRecognitions: Int,
): String? = when {
    !authed -> "未登录游客请先 /login 或 /register"
    !levelOk -> "需要资历 ${def.requiredLevelCode} 级"
    def.requiredRecognitions > 0 && receivedRecognitions < def.requiredRecognitions ->
        "需要被认可 ${def.requiredRecognitions} 次（当前 $receivedRecognitions）"
    balance < def.buyPrice -> "MDC不足（需要 ${def.buyPrice}，当前 $balance）"
    else -> null
}

private fun skillShortLockTag(
    def: SkillShopDefinition,
    authed: Boolean,
    balance: Int,
    levelOk: Boolean,
    receivedRecognitions: Int,
): String? = when {
    !authed -> "需登录"
    !levelOk -> "需资历${def.requiredLevelCode}级"
    def.requiredRecognitions > 0 && receivedRecognitions < def.requiredRecognitions -> "需${def.requiredRecognitions}认可"
    balance < def.buyPrice -> "MDC不足"
    else -> null
}

private suspend fun prepareSkillShopTab(ctx: ShopTabContext) {
    val playerUid = uid(ctx.player)
    val rawSubTab = ctx.tabState[SkillShopConfig.SUB_TAB_KEY]
    val subTab = when (rawSubTab) {
        is Number -> rawSubTab.toInt()
        is String -> if (rawSubTab.equals("protocol", ignoreCase = true) || rawSubTab == "1") 1 else 0
        else -> 0
    }.coerceIn(0, 1)
    ctx.tabState[SkillShopConfig.SUB_TAB_KEY] = subTab

    val rawPage = (ctx.tabState[SkillShopConfig.PAGE_KEY] as? Number)?.toInt() ?: 1
    val regularItems = sortedSkillItems().filter { !it.retired && it.protocolTier == ProtocolTier.NONE }
    val protocolItems = sortedSkillItems()
        .filter { !it.retired && it.protocolTier != ProtocolTier.NONE }
        .sortedWith(
            compareByDescending<SkillShopDefinition> { it.protocolTier.ordinal }
                .thenBy { it.id.toIntOrNull() ?: Int.MAX_VALUE }
        )
    val activeList = if (subTab == 1) protocolItems else regularItems
    val totalPages = ((activeList.size + SkillShopConfig.PER_PAGE - 1) / SkillShopConfig.PER_PAGE).coerceAtLeast(1)
    val curPage = rawPage.coerceIn(1, totalPages)
    ctx.tabState[SkillShopConfig.PAGE_KEY] = curPage
    val pageItems = activeList.drop((curPage - 1) * SkillShopConfig.PER_PAGE).take(SkillShopConfig.PER_PAGE)

    val distinctLevels = skillDefinitions.map { it.requiredLevelCode }.distinct()
    val hasRecRequirement = skillDefinitions.any { it.requiredRecognitions > 0 }

    val snapshot = db {
        val ownedSkills = loadOwnedSkillCodesCached(playerUid, forceRefresh = true)
        val levelSatisfied = distinctLevels.associateWith { lvl ->
            with(seniorityLevel) { hasSeniorityLevel(ctx.player, lvl) }
        }
        val receivedRecognitions = if (ctx.walletAuthed && hasRecRequirement) {
            with(recognition) { playerReceivedRecognitions(playerUid) }
        } else {
            0
        }
        SkillShopTabSnapshot(
            subTab = subTab,
            page = curPage,
            totalPages = totalPages,
            regularCount = regularItems.size,
            protocolCount = protocolItems.size,
            authed = ctx.walletAuthed,
            balance = ctx.walletPoints,
            ownedSkills = ownedSkills,
            levelSatisfied = levelSatisfied,
            receivedRecognitions = receivedRecognitions,
            pageItems = pageItems,
        )
    }
    ctx.tabState[SkillShopConfig.SNAPSHOT_KEY] = snapshot
}

private fun UiContainerScope.renderSkillShopCard(
    item: SkillShopDefinition,
    snapshot: SkillShopTabSnapshot,
    compact: Boolean,
    cardAction: MenuV4Action,
) {
    val owned = item.code in snapshot.ownedSkills
    val levelOk = snapshot.levelSatisfied[item.requiredLevelCode] ?: false
    val recOk = snapshot.receivedRecognitions >= item.requiredRecognitions
    val purchasable = !owned && snapshot.authed && levelOk && recOk && snapshot.balance >= item.buyPrice
    val isProtocolOrSpecial = item.protocolTier != ProtocolTier.NONE || item.code == "ultirandom" || item.code == "facephd"
    val stripeColor = when {
        owned -> MenuV4Theme.SUCCESS
        !purchasable -> MenuV4Theme.DIVIDER_SUBTLE
        isProtocolOrSpecial -> MenuV4Theme.EPIC
        else -> MenuV4Theme.INFO
    }
    val lockTag = if (owned) {
        null
    } else {
        skillShortLockTag(item, snapshot.authed, snapshot.balance, levelOk, snapshot.receivedRecognitions)
    }
    val plainOrColoredName = compactShopName(item)
    val titleMarkup = when {
        owned || purchasable -> if (plainOrColoredName.startsWith("[")) {
            "$plainOrColoredName[]"
        } else {
            MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, plainOrColoredName)
        }
        else -> MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, MenuV4Theme.stripColorMarkup(plainOrColoredName))
    }

    val limitPart = buildString {
        append("用").append(item.useCost)
        item.cooldownMillis?.let { append(" 冷").append(it / 1000).append("s") }
        if (item.oncePerGame) append(" 1局1次")
        if (item.requiredLevelCode != "1") append(" 资历").append(item.requiredLevelCode).append("级")
        if (item.requiredRecognitions > 0) append(" ").append(item.requiredRecognitions).append("认可")
        if (!item.ignoreNoSkills) append(" 禁noskill/PVP") else if (!item.pvpDisabled) append(" 全图可用")
    }
    val descColor = if (owned || purchasable) MenuV4Theme.TEXT_SECONDARY else MenuV4Theme.TEXT_MUTED
    val compactLockPrefix = if (compact && !owned && lockTag != null) {
        "${MenuV4Theme.tint(MenuV4Theme.WARNING, lockTag)}${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, " · ")}"
    } else {
        ""
    }
    val descLine = "$compactLockPrefix${MenuV4Theme.tint(descColor, compactShopDescription(item))}  ${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "($limitPart)")}"

    buttonTable(
        style = if (purchasable) MenuV4Theme.SURFACE_CARD else "flatBordert",
        margin = 0f,
        action = cardAction,
        cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
    ) {
        image(
            region = "whiteui",
            width = 4f,
            scaling = Scaling.stretch,
            color = stripeColor,
            cell = { width(4f); fillY() },
        )
        table(align = "left", cell = { growX(); pad(9f, 10f); align("left") }) {
            table(align = "left", cell = { growX() }) {
                label(titleMarkup, align = "left", wrap = true, cell = { growX() })
                table(align = "right", cell = { padLeft(6f); align("right") }) {
                    if (!compact && item.protocolTier != ProtocolTier.NONE) {
                        val tierColor = if (item.protocolTier == ProtocolTier.TRANSCENDENT) MenuV4Theme.DANGER else MenuV4Theme.ACCENT
                        val tierBg = if (item.protocolTier == ProtocolTier.TRANSCENDENT) MenuV4Theme.SURFACE_ALERT_BG else MenuV4Theme.PILL_ACCENT_BG
                        pillTag(
                            text = MenuV4Theme.tint(tierColor, item.protocolTier.label),
                            bgColor = tierBg,
                            accentBarColor = tierColor,
                        )
                    }
                    if (owned) {
                        pillTag(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已拥有"),
                            bgColor = "#162e1fdd",
                            accentBarColor = MenuV4Theme.SUCCESS,
                            cell = { padRight(0f) },
                        )
                    } else {
                        if (!compact && purchasable) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "可购买"),
                                bgColor = "#162e1fdd",
                            )
                        } else if (!compact && lockTag != null) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.WARNING, lockTag),
                                bgColor = MenuV4Theme.PILL_MUTED_BG,
                            )
                        }
                        pillTag(
                            text = MenuV4Theme.tint(
                                if (purchasable) MenuV4Theme.ACCENT else MenuV4Theme.TEXT_MUTED,
                                "${item.buyPrice} MDC",
                            ),
                            bgColor = if (purchasable) MenuV4Theme.PILL_ACCENT_BG else MenuV4Theme.PILL_MUTED_BG,
                            accentBarColor = if (purchasable) MenuV4Theme.ACCENT else null,
                            cell = { padRight(0f) },
                        )
                    }
                }
            }
            row()
            label(
                text = descLine,
                align = "left",
                wrap = true,
                cell = { growX(); padTop(3f) },
            )
        }
    }
}

private data class SkillDetailSnapshot(
    val owned: Boolean,
    val authed: Boolean,
    val balance: Int,
    val levelOk: Boolean,
    val receivedRecs: Int,
)

private suspend fun openSkillDetailModal(ctx: ShopTabContext, def: SkillShopDefinition) {
    val player = ctx.player
    val playerUid = uid(player)
    MenuV4.openModal(
        player = player,
        title = MenuV4Theme.stripColorMarkup(def.displayName).ifBlank { "技能详情" },
        timeout = 120.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val detailMenu = this
        val snap = db {
            val owned = def.code in loadOwnedSkillCodesCached(playerUid, forceRefresh = true)
            val authed = PlayerData[player].authed && playerUid.startsWith("account:")
            val balance = if (authed) with(trustPoint) { getTrustPoints(playerUid) } else 0
            val levelOk = with(seniorityLevel) { hasSeniorityLevel(player, def.requiredLevelCode) }
            val receivedRecs = if (authed && def.requiredRecognitions > 0) {
                with(recognition) { playerReceivedRecognitions(playerUid) }
            } else {
                0
            }
            SkillDetailSnapshot(owned, authed, balance, levelOk, receivedRecs)
        }
        val owned = snap.owned
        val authed = snap.authed
        val balance = snap.balance
        val levelOk = snap.levelOk
        val receivedRecs = snap.receivedRecs
        val lockReason = if (owned) null else skillLockReason(def, authed, balance, levelOk, receivedRecs)
        val canBuy = !owned && lockReason == null
        val isProtocolOrSpecial = def.protocolTier != ProtocolTier.NONE || def.code == "ultirandom" || def.code == "facephd"
        val accentColor = when {
            owned -> MenuV4Theme.SUCCESS
            !canBuy -> MenuV4Theme.DIVIDER_SUBTLE
            isProtocolOrSpecial -> MenuV4Theme.EPIC
            else -> MenuV4Theme.INFO
        }

        ui {
            val buyAct = action("sshop_det_buy_${def.code}") {
                val purchased = buySkill(player, def)
                detailMenu.close()
                if (purchased) {
                    MenuV4Toast.info(player, "[green]已解锁技能：${MenuV4Theme.stripColorMarkup(def.displayName)}[]")
                }
                if (!ctx.menu.isClosed) {
                    ctx.refreshAll()
                }
            }
            val closeAct = action("sshop_det_close_${def.code}") {
                detailMenu.close()
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                table(align = "left", cell = { growX() }) {
                    val heading = if (def.displayName.startsWith("[")) {
                        "${def.displayName}[]"
                    } else {
                        MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, def.displayName)
                    }
                    label(heading, align = "left", wrap = true, cell = { growX() })
                    table(align = "right", cell = { padLeft(8f); align("right") }) {
                        if (def.protocolTier != ProtocolTier.NONE) {
                            val tierColor = if (def.protocolTier == ProtocolTier.TRANSCENDENT) MenuV4Theme.DANGER else MenuV4Theme.ACCENT
                            val tierBg = if (def.protocolTier == ProtocolTier.TRANSCENDENT) MenuV4Theme.SURFACE_ALERT_BG else MenuV4Theme.PILL_ACCENT_BG
                            pillTag(
                                text = MenuV4Theme.tint(tierColor, def.protocolTier.label),
                                bgColor = tierBg,
                                accentBarColor = tierColor,
                            )
                        }
                        if (owned) {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已拥有"),
                                bgColor = "#162e1fdd",
                                accentBarColor = MenuV4Theme.SUCCESS,
                                cell = { padRight(0f) },
                            )
                        } else {
                            pillTag(
                                text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "${def.buyPrice} MDC"),
                                bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                accentBarColor = MenuV4Theme.ACCENT,
                                cell = { padRight(0f) },
                            )
                        }
                    }
                }
                row()
                monoLabel(
                    text = "/skill ${def.code}",
                    color = MenuV4Theme.INFO,
                    align = "left",
                    cell = { growX(); padTop(3f) },
                )
                row()
                divider(color = accentColor, height = 2f, padV = 6f)
                row()
                table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "left", cell = { growX(); padBottom(8f) }) {
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "技能效果"), align = "left", cell = { growX() })
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_PRIMARY, def.description),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(2f); padBottom(6f) },
                    )
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "使用规则"), align = "left", cell = { growX() })
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, useLimitText(def)),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(2f); padBottom(6f) },
                    )
                    row()
                    label(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "购买条件"), align = "left", cell = { growX() })
                    row()
                    val reqLines = buildList {
                        val priceTag = if (balance >= def.buyPrice) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING
                        add("价格：${MenuV4Theme.tint(MenuV4Theme.ACCENT, "${def.buyPrice} MDC")} ${MenuV4Theme.tint(priceTag, "(当前余额 $balance)")}")
                        val lvlTag = if (levelOk) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING
                        val lvlState = if (levelOk) "已满足" else "未满足"
                        add("资历：需要 ${def.requiredLevelCode} 级 ${MenuV4Theme.tint(lvlTag, "($lvlState)")}")
                        if (def.requiredRecognitions > 0) {
                            val recTag = if (receivedRecs >= def.requiredRecognitions) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING
                            add("认可：需要 ${def.requiredRecognitions} 次 ${MenuV4Theme.tint(recTag, "(当前 $receivedRecs)")}")
                        }
                        if (def.protocolTier != ProtocolTier.NONE) {
                            add(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "提示：协议技能亦可在 /lottery 免费抽中"))
                        }
                    }
                    label(
                        reqLines.joinToString("\n"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(2f) },
                    )
                }
                if (owned) {
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.SUCCESS, "你已拥有该技能，可通过 /skill 或 /skill ${def.code} 释放。"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(6f) },
                    )
                } else if (lockReason != null) {
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.WARNING, "暂不可购买：$lockReason"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(6f) },
                    )
                }
                row()
                table(cell = { growX(); padTop(2f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    if (!owned) {
                        button(
                            text = if (canBuy) {
                                MenuV4Theme.tint(MenuV4Theme.SUCCESS, "购买 (${def.buyPrice} MDC)")
                            } else {
                                MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "无法购买")
                            },
                            icon = "okSmall",
                            placeholder = "ok",
                            style = "flatBordert",
                            disabled = !canBuy,
                            action = buyAct,
                        )
                        button(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                            icon = "cancelSmall",
                            placeholder = "cancel",
                            style = "flatBordert",
                            action = closeAct,
                        )
                    } else {
                        button(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "返回"),
                            icon = "leftSmall",
                            placeholder = "left",
                            style = "flatBordert",
                            action = closeAct,
                        )
                    }
                }
            }
        }
    }
}

private fun UiContainerScope.renderSkillShopTab(ctx: ShopTabContext) {
    val snapshot = ctx.tabState[SkillShopConfig.SNAPSHOT_KEY] as? SkillShopTabSnapshot
    if (snapshot == null) {
        val reloadAct = action("sshop_reload") { ctx.refreshTab() }
        pane(style = "smallPane", align = "top", cell = { grow() }) {
            responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) {
                emptyState(
                    message = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "技能商店数据尚未加载"),
                    icon = "refresh",
                    actionText = "重新加载",
                    onAction = reloadAct,
                )
            }
        }
        return
    }

    val prevAct = action("sshop_prev") {
        if (snapshot.page > 1) {
            ctx.tabState[SkillShopConfig.PAGE_KEY] = snapshot.page - 1
            ctx.refreshTab()
        }
    }
    val nextAct = action("sshop_next") {
        if (snapshot.page < snapshot.totalPages) {
            ctx.tabState[SkillShopConfig.PAGE_KEY] = snapshot.page + 1
            ctx.refreshTab()
        }
    }
    val itemActions = snapshot.pageItems.associate { item ->
        item.code to action("sshop_item_${item.code}") {
            openSkillDetailModal(ctx, item)
        }
    }

    filterChipBar(
        chips = listOf(
            MenuV4Chip("0", "常规商店技能 (${snapshot.regularCount})", "play"),
            MenuV4Chip("1", "协议技能 (${snapshot.protocolCount})", "star"),
        ),
        selectedKeys = setOf(snapshot.subTab.toString()),
        group = "sshop_subtabs",
        idPrefix = "sshop_subtab_",
        chipHeight = 36f,
        onSelect = { key, _ ->
            val nextTab = key.toIntOrNull()?.coerceIn(0, 1) ?: 0
            if (nextTab != snapshot.subTab) {
                ctx.tabState[SkillShopConfig.SUB_TAB_KEY] = nextTab
                ctx.tabState[SkillShopConfig.PAGE_KEY] = 1
                ctx.refreshTab()
            }
        },
        cell = { growX(); padBottom(2f) },
    )
    row()
    val tipText = if (snapshot.subTab == 1) {
        "[#b388ff]协议技能[]可在 [gold]/lottery[] 免费抽中（需资历2级），也可高价直购。"
    } else {
        "点击技能卡片查看详情并购买；已拥有技能不重复扣费，释放可在 [gold]/skill[] 使用。"
    }
    label(
        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, tipText),
        align = "left",
        wrap = true,
        cell = { growX(); padBottom(4f); padLeft(2f) },
    )
    row()
    pane(style = "smallPane", align = "top", cell = { grow() }) {
        responsiveListColumn(desktopWidth = 780f, mediumWidth = null, compactWidth = 420f, desktopBp = 820) { colWidth ->
            val compact = colWidth < 500f
            if (snapshot.pageItems.isEmpty()) {
                emptyState(
                    message = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "当前分类暂无可售技能"),
                    icon = "box",
                )
            } else {
                snapshot.pageItems.forEach { item ->
                    renderSkillShopCard(item, snapshot, compact, itemActions.getValue(item.code))
                    row()
                }
            }
        }
    }
    if (snapshot.totalPages > 1) {
        row()
        pagerBar(
            page = snapshot.page,
            totalPages = snapshot.totalPages,
            onPrev = prevAct,
            onNext = nextAct,
            extraText = "每页 ${SkillShopConfig.PER_PAGE} 项",
            cell = { growX(); padTop(4f) },
        )
    }
}

private suspend fun openSkillShop(player: Player, initialTab: Int = 0) {
    with(shopList) {
        openShopHub(
            player,
            initialTab = SkillShopConfig.SHOP_CODE,
            initialState = mapOf(
                SkillShopConfig.SUB_TAB_KEY to initialTab.coerceIn(0, 1),
                SkillShopConfig.PAGE_KEY to 1,
            ),
        )
    }
}

private fun spawnAround(type: UnitType, player: Player, count: Int, radius: Float = 56f, configure: (MindustryUnit) -> kotlin.Unit = {}) {
    val center = player.unit() ?: return
    repeat(count) {
        val angle = Random.nextFloat() * 360f
        val distance = Random.nextFloat() * radius
        val x = center.x + Mathf.cosDeg(angle) * distance
        val y = center.y + Mathf.sinDeg(angle) * distance
        type.create(player.team()).apply {
            set(x, y)
            configure(this)
            add()
        }
    }
}

/**
 * 铺一片地板的结果，用于向玩家自证「新铺了几格 / 原本就是 / 越界几格 / 失败原因」。
 *
 * 背景（2026-09-27 用户反馈「用了核心区4x4 却看不到核心区」）：
 * 范围内如果本来就已经是目标地板，`Tile.setFloor` 会直接 return，客户端不会显示任何变化；
 * 这跟「一格都没铺上」是两回事，必须在聊天里区分开，否则只能靠猜。
 */
private class FloorSquareReport(
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val placed: Int,
    val already: Int,
    val outOfWorld: Int,
    val failure: String?,
) {
    fun text(displayName: String): String {
        val sb = StringBuilder("($x1,$y1)-($x2,$y2) 新铺 $placed 格")
        if (already > 0) sb.append("，原本已是$displayName $already 格")
        if (outOfWorld > 0) sb.append("，越界 $outOfWorld 格")
        failure?.let { sb.append("，[red]失败：$it") }
        return sb.toString()
    }
}

private fun setFloorSquare(player: Player, block: Block, xRange: IntRange, yRange: IntRange = xRange): FloorSquareReport? {
    val unit = player.unit() ?: return null
    val x1 = unit.tileX() + xRange.first
    val y1 = unit.tileY() + yRange.first
    val x2 = unit.tileX() + xRange.last
    val y2 = unit.tileY() + yRange.last
    var placed = 0
    var already = 0
    var outOfWorld = 0
    var failure: String? = null
    for (x in xRange) for (y in yRange) {
        val tile = Vars.world.tile(unit.tileX() + x, unit.tileY() + y)
        if (tile == null) {
            outOfWorld++
            continue
        }
        if (tile.floor() === block) {
            already++
            continue
        }
        // 单格失败不再连带整条技能：先记下原因，继续铺剩下的格子。
        val error = runCatching { tile.setFloorNet(block) }.exceptionOrNull()
        if (error != null) {
            if (failure == null) failure = error.toString()
            continue
        }
        placed++
        Call.effect(Fx.placeBlock, tile.worldx(), tile.worldy(), block.size.toFloat(), block.mapColor)
    }
    return FloorSquareReport(x1, y1, x2, y2, placed, already, outOfWorld, failure)
}

/**
 * 出生点保护：放置类商店技能（核心区4x4 等）会往地上铺地板/方块，
 * 盖在敌方出生点上会占位导致敌人刷不出来（2026-09-12 用户反馈）。
 * 复用核心技能库的判定，保持与技能系统同一口径。
 *
 * ⚠️ 这里必须写成 `skillsCore.spawnOverlapError(...)`：写成 `with(skillsCore) { spawnOverlapError(...) }`
 * 时 Kotlin 会优先解析到本文件自己的同名函数（隐式接收者优先级低于当前作用域），
 * 于是无限递归 → `StackOverflowError`（2026-09-27 用户实测：4x4 技能"无任何反应"的根因）。
 */
private fun spawnOverlapError(player: Player, range: IntRange, displayName: String): String? =
    skillsCore.spawnOverlapError(player, range, displayName)

private fun setOreSquare(player: Player, block: Block, xRange: IntRange, yRange: IntRange = xRange) {
    val unit = player.unit() ?: return
    for (x in xRange) for (y in yRange) {
        Vars.world.tile(unit.tileX() + x, unit.tileY() + y)?.setOverlayNet(block)
    }
}

private fun randomLiquidFloor(): Block = arrayOf(Blocks.tar, Blocks.slag, Blocks.arkyciteFloor, Blocks.cryofluid, Blocks.water).random()
private fun randomOre(): Block = arrayOf(
    Blocks.oreCopper,
    Blocks.oreLead,
    Blocks.oreScrap,
    Blocks.oreCoal,
    Blocks.oreTitanium,
    Blocks.oreThorium,
    Blocks.oreBeryllium,
    Blocks.oreTungsten,
).random()

private fun randomSummonableUnit(): UnitType? =
    Vars.content.units()
        .filter { !it.hidden && !it.internal && it.constructor != null && it.health > 0f }
        .randomOrNull()

private val missileStormUnitNames = listOf(
    "scathe-missile",
    "scathe-missile-phase",
    "scathe-missile-surge",
    "scathe-missile-surge-split",
)

private fun unitTypeByName(name: String): UnitType? =
    Vars.content.getByName<UnitType>(ContentType.unit, name)?.takeIf { it.constructor != null }

private fun availableMissileStormUnits(): List<UnitType> =
    missileStormUnitNames.mapNotNull(::unitTypeByName)

private val faceDoctorWagers = listOf(2, 10, 25, 50, 200, 500)

private enum class FaceDoctorBetKind {
    PvpTeam,
    GameSuccess,
    GameFailure;

    companion object {
        fun parse(value: String?): FaceDoctorBetKind? =
            values().firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

private data class FaceDoctorBet(
    val casterUid: String,
    val casterName: String,
    val targetUid: String,
    val targetName: String,
    val wager: Int,
    val fee: Int,
    val kind: FaceDoctorBetKind,
    val team: Team?,
)

private val faceDoctorUsedThisGame = ConcurrentHashMap.newKeySet<String>()
private val faceDoctorPendingBets = ConcurrentHashMap<String, FaceDoctorBet>()
private val faceDoctorLock = Mutex()
private var faceDoctorRoundId = 0

private fun faceDoctorFee(wager: Int): Int = ((wager.coerceAtLeast(1) + 9) / 10).coerceAtLeast(1)
private fun faceDoctorPot(wager: Int): Int = wager.coerceAtLeast(0) * 2

private fun teamDisplay(team: Team): String = "${team.coloredName()}[gray](id:${team.id})[]"
private fun bettableTeam(team: Team): Boolean = team != Team.derelict && team.id != 255

private fun activePvpBetTeams(): List<Team> {
    val teams = linkedSetOf<Team>()
    Team.all.forEach { team ->
        if (bettableTeam(team) && team.active()) teams += team
    }
    Groups.player.forEach { player ->
        val team = player.team()
        if (bettableTeam(team)) teams += team
    }
    return teams.distinctBy { it.id }.sortedBy { it.id }
}

private fun faceDoctorBetText(kind: FaceDoctorBetKind, team: Team? = null): String = when (kind) {
    FaceDoctorBetKind.PvpTeam -> team?.let { "此局游戏 ${teamDisplay(it)} 将赢得胜利" } ?: "PVP胜利队伍未选择"
    FaceDoctorBetKind.GameSuccess -> "本局正常完成/玩家方胜利"
    FaceDoctorBetKind.GameFailure -> "本局失败或中途换图"
}

private fun faceDoctorGamblingBlockedReason(): String? {
    val mode = Vars.state.rules.mode()
    return when {
        Vars.state.rules.editor || mode == Gamemode.editor -> "编辑器模式不允许面对面读博。"
        mode == Gamemode.sandbox -> "沙盒模式不允许面对面读博。"
        else -> null
    }
}

private fun faceDoctorPlayerSideWon(winner: Team): Boolean {
    val rules = Vars.state.rules
    val waveTeam = rules.waveTeam
    val defaultTeam = rules.defaultTeam
    return when {
        waveTeam != defaultTeam && winner == waveTeam -> false
        winner == defaultTeam -> true
        !rules.pvp && winner != Team.derelict -> true
        else -> false
    }
}

private fun faceDoctorRefund(bet: FaceDoctorBet, reason: String) {
    with(trustPoint) {
        addCurrentTrustPoints(bet.casterUid, bet.wager + bet.fee, "面对面读博退款")
        addCurrentTrustPoints(bet.targetUid, bet.wager, "面对面读博退款")
    }
    logger.info("面对面读博已退款(reason=$reason): ${bet.casterUid} vs ${bet.targetUid}, wager=${bet.wager}, fee=${bet.fee}")
}

private fun serializeFaceDoctorBet(bet: FaceDoctorBet): String =
    listOf(
        bet.casterUid,
        bet.targetUid,
        bet.wager.toString(),
        bet.fee.toString(),
        (bet.team?.id ?: -1).toString(),
        bet.kind.name,
    ).joinToString("|")

private fun deserializeFaceDoctorBet(line: String): FaceDoctorBet? {
    val parts = line.split('|')
    if (parts.size < 5) return null
    val wager = parts[2].toIntOrNull() ?: return null
    val fee = parts[3].toIntOrNull() ?: return null
    val teamId = parts[4].toIntOrNull() ?: -1
    val team = Team.all.getOrNull(teamId)
    val kind = FaceDoctorBetKind.parse(parts.getOrNull(5)) ?: if (team != null) {
        FaceDoctorBetKind.PvpTeam
    } else {
        FaceDoctorBetKind.GameSuccess
    }
    return FaceDoctorBet(
        casterUid = parts[0],
        casterName = parts[0],
        targetUid = parts[1],
        targetName = parts[1],
        wager = wager,
        fee = fee,
        kind = kind,
        team = team,
    )
}

private fun persistFaceDoctorPendingBets() {
    val text = faceDoctorPendingBets.values.joinToString("\n", transform = ::serializeFaceDoctorBet).ifBlank { null }
    MdtStorage.setSetting(SkillShopConfig.FACE_DOCTOR_PENDING_KEY, text)
}

private fun refundStoredFaceDoctorBets(reason: String) {
    val text = MdtStorage.getSetting(SkillShopConfig.FACE_DOCTOR_PENDING_KEY).orEmpty()
    if (text.isBlank()) return
    val bets = text.lineSequence().mapNotNull(::deserializeFaceDoctorBet).toList()
    MdtStorage.setSetting(SkillShopConfig.FACE_DOCTOR_PENDING_KEY, null)
    bets.forEach { faceDoctorRefund(it, reason) }
    if (bets.isNotEmpty()) {
        logger.warning("已退回遗留面对面读博下注 $reason，共 ${bets.size} 条")
    }
}

private suspend fun completeFaceDoctorBets(complete: (FaceDoctorBet) -> Unit): Int = faceDoctorLock.withLock {
    withContext(NonCancellable + Dispatchers.IO) {
        val bets = faceDoctorPendingBets.entries.toList()
        if (bets.isNotEmpty()) {
            bets.forEach { (casterUuid, bet) ->
                complete(bet)
                faceDoctorPendingBets.remove(casterUuid)
            }
            persistFaceDoctorPendingBets()
        }
        bets.size
    }
}

private suspend fun refundPendingFaceDoctorBets(reason: String) {
    val refunded = completeFaceDoctorBets { faceDoctorRefund(it, reason) }
    if (refunded > 0) {
        broadcast("[yellow]未结算的面对面读博已因 [white]$reason[yellow] 取消并退回下注。".with(), quite = true)
    }
}

private suspend fun settleOrRefundInterruptedFaceDoctorBets(reason: String) {
    var settled = 0
    var refunded = 0
    completeFaceDoctorBets { bet ->
        when (bet.kind) {
            FaceDoctorBetKind.PvpTeam -> {
                refunded++
                faceDoctorRefund(bet, reason)
            }

            FaceDoctorBetKind.GameSuccess,
            FaceDoctorBetKind.GameFailure -> {
                settled++
                settleFaceDoctorBet(
                    bet,
                    casterWon = bet.kind == FaceDoctorBetKind.GameFailure,
                    reason = "$reason：视为本局失败/换图"
                )
            }
        }
    }
    if (settled > 0) {
        broadcast("[yellow]面对面读博：因 [white]$reason[yellow]，非PVP赌局按失败/换图结算。".with(), quite = true)
    }
    if (refunded > 0) {
        broadcast("[yellow]未结算的PVP面对面读博已因 [white]$reason[yellow] 取消并退回下注。".with(), quite = true)
    }
}

private fun settleFaceDoctorBet(bet: FaceDoctorBet, casterWon: Boolean, reason: String) {
    val pot = faceDoctorPot(bet.wager)
    val winnerUid = if (casterWon) bet.casterUid else bet.targetUid
    val winnerName = if (casterWon) bet.casterName else bet.targetName
    val loserName = if (casterWon) bet.targetName else bet.casterName
    with(trustPoint) { addCurrentTrustPoints(winnerUid, pot, "面对面读博奖金") }
    broadcast(
        "[gold]面对面读博结算[white]：$winnerName[white] 赢走了 $loserName[white] 的下注，获得赌池 [gold]$pot MDC[white]！[gray]（$reason）".with(),
        quite = true
    )
}

private suspend fun settlePendingFaceDoctorBets(winner: Team, playerWon: Boolean, winnerDisplay: String) {
    completeFaceDoctorBets { bet ->
        when (bet.kind) {
            FaceDoctorBetKind.PvpTeam -> {
                val team = bet.team
                if (team == null) {
                    faceDoctorRefund(bet, "PVP赌局缺少目标队伍")
                } else {
                    settleFaceDoctorBet(bet, casterWon = team == winner, reason = "胜利队伍：$winnerDisplay")
                }
            }

            FaceDoctorBetKind.GameSuccess,
            FaceDoctorBetKind.GameFailure -> {
                val casterWon = if (bet.kind == FaceDoctorBetKind.GameSuccess) playerWon else !playerWon
                val result = if (playerWon) "本局正常完成/玩家方胜利" else "本局失败"
                settleFaceDoctorBet(bet, casterWon, "$result；胜利队伍：$winnerDisplay")
            }
        }
    }
}

private suspend fun askFaceDoctorAccept(caster: Player, target: Player, wager: Int, kind: FaceDoctorBetKind, team: Team?): Boolean? {
    val fee = faceDoctorFee(wager)
    val pot = faceDoctorPot(wager)
    val msg = buildString {
        appendLine("[gold]${caster.plainName()}[white] 想要和你发起面对面读博。")
        appendLine("[cyan]他赌：[white]${faceDoctorBetText(kind, team)}")
        appendLine("[cyan]双方赌注：[gold]各 $wager MDC")
        appendLine("[cyan]你接受后会先暂扣：[gold]$wager MDC")
        appendLine("[cyan]对方发起手续费：[gold]$fee MDC[gray]（仅发起者额外支付）")
        append("[green]胜者将拿走双方赌注之和：[gold]$pot MDC[green]；手续费不进入奖池。")
    }
    return MenuV4.confirm(
        player = target,
        title = "面对面读博请求",
        message = msg,
        confirmText = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "接受下注"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.DANGER, "拒绝"),
        confirmIcon = "ok",
        timeout = 30.seconds,
    )
}

private suspend fun tryStartFaceDoctorBet(caster: Player, target: Player, wager: Int, kind: FaceDoctorBetKind, team: Team?) {
    val roundId = faceDoctorRoundId
    val casterUuid = caster.uuid()
    val def = skillByCode.getValue("facephd")
    useRequirementError(caster, def)?.let {
        caster.sendMessage("[red]无法使用技能：$it")
        return
    }
    faceDoctorGamblingBlockedReason()?.let {
        caster.sendMessage("[red]$it")
        return
    }
    if (kind == FaceDoctorBetKind.PvpTeam && team == null) {
        caster.sendMessage("[red]PVP面对面读博必须选择目标胜利队伍。")
        return
    }
    if (Vars.state.rules.pvp != (kind == FaceDoctorBetKind.PvpTeam)) {
        caster.sendMessage("[yellow]当前地图模式已变化，请重新打开面对面读博菜单选择赌局。")
        return
    }
    if (faceDoctorUsedThisGame.contains(casterUuid)) {
        caster.sendMessage("[red]面对面读博每局只能成功发起一次。")
        return
    }
    if (target === caster || PlayerData[target].id == PlayerData[caster].id) {
        caster.sendMessage("[yellow]你不能和自己面对面读博。")
        return
    }
    if (!PlayerData[caster].authed) {
        caster.sendMessage("[yellow]未登录游客无法发起面对面读博，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册。")
        return
    }
    if (!PlayerData[target].authed) {
        caster.sendMessage("[yellow]目标玩家尚未登录账号，无法对其发起面对面读博。")
        return
    }
    val fee = faceDoctorFee(wager)
    val casterCost = wager + fee
    val casterUid = PlayerData[caster].id
    val targetUid = PlayerData[target].id
    val (casterPoints, targetPoints) = db {
        with(trustPoint) { getTrustPoints(casterUid) to getTrustPoints(targetUid) }
    }
    if (casterPoints < casterCost) {
        caster.sendMessage("[red]MDC不足：你需要下注 $wager MDC 并支付手续费 $fee MDC，共 $casterCost MDC；当前 $casterPoints。")
        return
    }
    if (targetPoints < wager) {
        caster.sendMessage("[yellow]目标玩家MDC不足，无法接受 $wager MDC 赌注。")
        target.sendMessage("[yellow]${caster.plainName()} 试图向你发起面对面读博，但你当前MDC不足以支付 $wager MDC 赌注。")
        return
    }

    broadcast("[gold]{caster.name}[white]向[gold]{target.name}[white]发起了面对面读博请求！".with("caster" to caster, "target" to target), quite = true)
    val accepted = askFaceDoctorAccept(caster, target, wager, kind, team)
    if (accepted != true) {
        caster.sendMessage("[yellow]面对面读博已取消：目标拒绝或超时。")
        target.sendMessage("[yellow]你已拒绝/超时未接受面对面读博。")
        return
    }
    faceDoctorGamblingBlockedReason()?.let {
        caster.sendMessage("[yellow]面对面读博取消：$it")
        target.sendMessage("[yellow]面对面读博取消：$it")
        return
    }
    if (roundId != faceDoctorRoundId || Vars.state.rules.pvp != (kind == FaceDoctorBetKind.PvpTeam)) {
        caster.sendMessage("[yellow]面对面读博取消：地图模式已变化，请重新发起。")
        target.sendMessage("[yellow]面对面读博取消：地图模式已变化。")
        return
    }
    if (!PlayerData[caster].authed || !PlayerData[target].authed ||
        PlayerData[caster].id != casterUid || PlayerData[target].id != targetUid
    ) {
        caster.sendMessage("[yellow]面对面读博取消：双方账号登录状态已变化。")
        target.sendMessage("[yellow]面对面读博取消：双方账号登录状态已变化。")
        return
    }

    val bet = FaceDoctorBet(
        casterUid = casterUid,
        casterName = caster.name,
        targetUid = targetUid,
        targetName = target.name,
        wager = wager,
        fee = fee,
        kind = kind,
        team = team,
    )
    faceDoctorLock.withLock {
        if (roundId != faceDoctorRoundId) {
            caster.sendMessage("[yellow]面对面读博取消：地图模式已变化，请重新发起。")
            return
        }
        if (casterUuid in faceDoctorUsedThisGame) {
            caster.sendMessage("[red]面对面读博每局只能成功发起一次。")
            return
        }
        withContext(NonCancellable) {
            val failure = db {
                with(trustPoint) {
                    when {
                        getTrustPoints(casterUid) < casterCost ->
                            "[red]MDC不足：下注前余额发生变化，已取消。" to "[yellow]面对面读博取消：对方余额不足。"
                        getTrustPoints(targetUid) < wager ->
                            "[yellow]面对面读博取消：目标MDC不足，无法支付赌注。" to
                                "[red]MDC不足，无法支付赌注：你需要 $wager MDC 才能接受下注。"
                        !spendTrustPoints(casterUid, casterCost, "Skill:facephd") ->
                            "[red]扣除下注/手续费失败，已取消。" to null
                        !spendTrustPoints(targetUid, wager, "Skill:facephd") -> {
                            addCurrentTrustPoints(casterUid, casterCost, "面对面读博退款")
                            "[yellow]目标扣除下注失败，已退回你的下注与手续费。" to
                                "[red]MDC不足或扣除下注失败，无法支付赌注，面对面读博已取消。"
                        }
                        else -> {
                            faceDoctorPendingBets[casterUuid] = bet
                            persistFaceDoctorPendingBets()
                            null
                        }
                    }
                }
            }
            if (failure == null) {
                if (roundId == faceDoctorRoundId) faceDoctorUsedThisGame.add(casterUuid)
            } else {
                caster.sendMessage(failure.first)
                failure.second?.let { target.sendMessage(it) }
            }
            failure
        }?.let { return }
    }
    broadcast(
        "[gold]${bet.casterName}[white]和[gold]${bet.targetName}[white]发起了面对面赌博！双方各下注[gold]${wager} MDC[white]。如果 [cyan]${faceDoctorBetText(kind, team)}[white]，则[gold]${bet.casterName}[white]将获得赌池[gold]${faceDoctorPot(wager)} MDC[white]！".with(),
        quite = true
    )
}

private suspend fun openFaceDoctorTargetMenu(caster: Player, wager: Int, kind: FaceDoctorBetKind, team: Team?) {
    val targets = Groups.player.toList()
        .filter { it !== caster && PlayerData[it].authed && PlayerData[it].id != PlayerData[caster].id }
        .sortedBy { it.plainName() }
    if (targets.isEmpty()) {
        caster.sendMessage("[yellow]当前没有可进行面对面读博的在线目标。")
        return
    }
    MenuV4.openModal(
        player = caster,
        title = "选择面对面读博对象",
        timeout = 60.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        var curPage by state(1)
        val perPage = 6
        val totalPages = ((targets.size + perPage - 1) / perPage).coerceAtLeast(1)
        val safePage = curPage.coerceIn(1, totalPages)
        curPage = safePage
        val pageTargets = targets.drop((safePage - 1) * perPage).take(perPage)

        ui {
            val backAct = action("sshop_fd_target_back") {
                selfModal.close()
                openFaceDoctorTeamMenu(caster, wager)
            }
            val prevAct = action("sshop_fd_target_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("sshop_fd_target_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfModal.refresh()
                }
            }
            val targetActs = pageTargets.associate { target ->
                target.id() to action("sshop_fd_target_${target.id()}") {
                    selfModal.close()
                    tryStartFaceDoctorBet(caster, target, wager, kind, team)
                }
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                table(align = "left", cell = { growX(); padBottom(6f) }) {
                    button(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回"),
                        icon = "leftSmall",
                        placeholder = "left",
                        style = "flatBordert",
                        action = backAct,
                        cell = { height(36f); minWidth(90f); padRight(8f) },
                    )
                    label(
                        text = "[cyan]赌注：[gold]$wager MDC  [lightgray]|  [white]${faceDoctorBetText(kind, team)}",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                row()
                pageTargets.forEach { target ->
                    val data = PlayerData[target]
                    actionRow(
                        title = "${target.name} [gray](${data.shortId})[]",
                        subtitle = "赌注 $wager MDC · 点击后发送请求",
                        icon = "players",
                        iconColor = MenuV4Theme.INFO,
                        action = targetActs.getValue(target.id()),
                    )
                    row()
                }
                if (totalPages > 1) {
                    pagerBar(
                        page = safePage,
                        totalPages = totalPages,
                        onPrev = prevAct,
                        onNext = nextAct,
                    )
                }
            }
        }
    }
}

private suspend fun openFaceDoctorTeamMenu(caster: Player, wager: Int) {
    faceDoctorGamblingBlockedReason()?.let {
        caster.sendMessage("[red]$it")
        return
    }
    if (!Vars.state.rules.pvp) {
        MenuV4.openModal(
            player = caster,
            title = "选择读博结果",
            timeout = 60.seconds,
            layer = MenuV4Layer.MODAL,
        ) {
            val selfModal = this
            ui {
                val winAct = action("sshop_fd_nonpvp_win") {
                    selfModal.close()
                    openFaceDoctorTargetMenu(caster, wager, FaceDoctorBetKind.GameSuccess, null)
                }
                val loseAct = action("sshop_fd_nonpvp_lose") {
                    selfModal.close()
                    openFaceDoctorTargetMenu(caster, wager, FaceDoctorBetKind.GameFailure, null)
                }
                val backAct = action("sshop_fd_nonpvp_back") {
                    selfModal.close()
                    openFaceDoctorWagerMenu(caster)
                }

                responsiveModal(
                    desktopWidth = MenuV4Theme.WIDTH_MODAL,
                    compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                    margin = 14f,
                ) {
                    table(align = "left", cell = { growX(); padBottom(6f) }) {
                        button(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回"),
                            icon = "leftSmall",
                            placeholder = "left",
                            style = "flatBordert",
                            action = backAct,
                            cell = { height(36f); minWidth(90f); padRight(8f) },
                        )
                        label(
                            text = "[cyan]非PVP地图赌本局最终结果（赌注 [gold]$wager MDC[cyan]）",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                    row()
                    actionRow(
                        title = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "赌本局正常完成"),
                        subtitle = "玩家方胜利时发起者赢得赌池",
                        icon = "ok",
                        iconColor = MenuV4Theme.SUCCESS,
                        trailing = MenuV4Theme.tint(MenuV4Theme.ACCENT, "${faceDoctorPot(wager)} MDC"),
                        action = winAct,
                    )
                    row()
                    actionRow(
                        title = MenuV4Theme.tint(MenuV4Theme.DANGER, "赌本局失败/换图"),
                        subtitle = "失败、投降或中途换图时发起者赢得赌池",
                        icon = "warning",
                        iconColor = MenuV4Theme.DANGER,
                        trailing = MenuV4Theme.tint(MenuV4Theme.ACCENT, "${faceDoctorPot(wager)} MDC"),
                        action = loseAct,
                    )
                }
            }
        }
        return
    }
    val teams = activePvpBetTeams()
    if (teams.isEmpty()) {
        caster.sendMessage("[yellow]当前PVP没有可选择的已有队伍。")
        return
    }
    MenuV4.openModal(
        player = caster,
        title = "选择读博胜利队伍",
        timeout = 60.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        var curPage by state(1)
        val perPage = 6
        val totalPages = ((teams.size + perPage - 1) / perPage).coerceAtLeast(1)
        val safePage = curPage.coerceIn(1, totalPages)
        curPage = safePage
        val pageTeams = teams.drop((safePage - 1) * perPage).take(perPage)

        ui {
            val backAct = action("sshop_fd_team_back") {
                selfModal.close()
                openFaceDoctorWagerMenu(caster)
            }
            val prevAct = action("sshop_fd_team_prev") {
                if (safePage > 1) {
                    curPage = safePage - 1
                    selfModal.refresh()
                }
            }
            val nextAct = action("sshop_fd_team_next") {
                if (safePage < totalPages) {
                    curPage = safePage + 1
                    selfModal.refresh()
                }
            }
            val teamActs = pageTeams.associate { t ->
                t.id to action("sshop_fd_team_${t.id}") {
                    selfModal.close()
                    openFaceDoctorTargetMenu(caster, wager, FaceDoctorBetKind.PvpTeam, t)
                }
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                table(align = "left", cell = { growX(); padBottom(6f) }) {
                    button(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回"),
                        icon = "leftSmall",
                        placeholder = "left",
                        style = "flatBordert",
                        action = backAct,
                        cell = { height(36f); minWidth(90f); padRight(8f) },
                    )
                    label(
                        text = "[cyan]选择你认为会赢得本局PVP的队伍（赌注 [gold]$wager MDC[cyan]）",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                row()
                pageTeams.forEach { t ->
                    actionRow(
                        title = "[white]${teamDisplay(t)}",
                        subtitle = "赌此队赢得本局PVP",
                        icon = "players",
                        iconColor = MenuV4Theme.INFO,
                        action = teamActs.getValue(t.id),
                    )
                    row()
                }
                if (totalPages > 1) {
                    pagerBar(
                        page = safePage,
                        totalPages = totalPages,
                        onPrev = prevAct,
                        onNext = nextAct,
                    )
                }
            }
        }
    }
}

private suspend fun openFaceDoctorWagerMenu(caster: Player) {
    val def = skillByCode.getValue("facephd")
    useRequirementError(caster, def)?.let {
        caster.sendMessage("[red]无法使用技能：$it")
        return
    }
    if (faceDoctorUsedThisGame.contains(caster.uuid())) {
        caster.sendMessage("[red]面对面读博每局只能成功发起一次。")
        return
    }
    faceDoctorGamblingBlockedReason()?.let {
        caster.sendMessage("[red]$it")
        return
    }
    MenuV4.openModal(
        player = caster,
        title = "对面对面读博",
        timeout = 60.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        val selfModal = this
        ui {
            val wagerActs = faceDoctorWagers.associateWith { wager ->
                action("sshop_fd_wager_$wager") {
                    selfModal.close()
                    openFaceDoctorTeamMenu(caster, wager)
                }
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                margin = 14f,
            ) {
                table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, align = "left", cell = { growX(); padBottom(8f) }) {
                    label(
                        text = buildString {
                            appendLine("[cyan]选择赌注档位。")
                            appendLine(MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "发起者额外支付赌注10%的手续费（至少1 MDC）；双方下注会暂扣，胜者获得双方下注之和。"))
                            append(MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "PVP地图需选择你赌赢的队伍；非PVP地图需选择本局正常完成或失败/换图。"))
                        },
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                faceDoctorWagers.forEach { wager ->
                    val fee = faceDoctorFee(wager)
                    actionRow(
                        title = MenuV4Theme.tint(MenuV4Theme.ACCENT, "$wager MDC"),
                        subtitle = "手续费 $fee MDC · 胜者获得 ${faceDoctorPot(wager)} MDC",
                        icon = "star",
                        iconColor = MenuV4Theme.ACCENT,
                        trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "选择"),
                        action = wagerActs.getValue(wager),
                    )
                    row()
                }
            }
        }
    }
}

private fun spawnMissileBurstOnce(player: Player, missileType: UnitType, index: Int): Boolean {
    if (player.dead()) return false
    val source = player.unit()?.takeIf { it.isValid && !it.dead } ?: return false
    val rot = source.rotation
    val side = ((index % 5) - 2) * 3.5f
    val front = source.type.hitSize / 2f + 8f
    val x = source.x + Mathf.cosDeg(rot) * front + Mathf.cosDeg(rot + 90f) * side
    val y = source.y + Mathf.sinDeg(rot) * front + Mathf.sinDeg(rot + 90f) * side
    missileType.create(player.team()).apply {
        set(x, y)
        rotation(rot + (Random.nextFloat() * 6f - 3f))
        speedMultiplier(2f)
        add()
    }
    return true
}

private val EXCLUSIVE_FISH_FOLLOW_INTERVAL_MILLIS = 500L
private val EXCLUSIVE_FISH_KEEP_DISTANCE = 44f
private val EXCLUSIVE_FISH_STEP = 40f
private val EXCLUSIVE_FISH_TELEPORT_DISTANCE = 800f

private val exclusiveFishOwners = ConcurrentHashMap<Int, String>()
private val ownerExclusiveFish = ConcurrentHashMap<String, Int>()

private fun findUnitById(id: Int): MindustryUnit? =
    Groups.unit.toList().firstOrNull { it.id() == id }

private fun exclusiveFishOf(ownerUuid: String): MindustryUnit? =
    ownerExclusiveFish[ownerUuid]?.let(::findUnitById)?.takeIf { it.isValid && !it.dead }

private fun clearExclusiveFish(unitId: Int) {
    val owner = exclusiveFishOwners.remove(unitId) ?: return
    if (ownerExclusiveFish[owner] == unitId) ownerExclusiveFish.remove(owner)
}

private fun killExclusiveFish(ownerUuid: String) {
    val unitId = ownerExclusiveFish.remove(ownerUuid) ?: return
    exclusiveFishOwners.remove(unitId)
    findUnitById(unitId)?.takeIf { it.isValid && !it.dead }?.kill()
}

private fun summonExclusiveFish(player: Player): MindustryUnit {
    val center = player.unit()
    val angle = Random.nextFloat() * 360f
    val x = (center?.x ?: player.x) + Mathf.cosDeg(angle) * 28f
    val y = (center?.y ?: player.y) + Mathf.sinDeg(angle) * 28f
    val fish = UnitTypes.risso.create(player.team()).apply {
        set(x, y)
        elevation = 1f
        rotation(center?.rotation ?: 0f)
        add()
    }
    exclusiveFishOwners[fish.id()] = player.uuid()
    ownerExclusiveFish[player.uuid()] = fish.id()
    return fish
}

private fun updateExclusiveFishFollowers() {
    exclusiveFishOwners.toList().forEach { (unitId, ownerUuid) ->
        val fish = findUnitById(unitId)
        if (fish == null || !fish.isValid || fish.dead) {
            clearExclusiveFish(unitId)
            return@forEach
        }
        val owner = Groups.player.toList().firstOrNull { it.uuid() == ownerUuid }
        if (owner == null) {
            clearExclusiveFish(unitId)
            fish.kill()
            return@forEach
        }
        val target = owner.unit()
        if (owner.dead() || target == null || target.dead || target == fish) {
            fish.elevation = 1f
            return@forEach
        }

        if (fish.team() != owner.team()) fish.team(owner.team())
        fish.elevation = 1f
        val dx = target.x - fish.x
        val dy = target.y - fish.y
        val dst2 = dx * dx + dy * dy
        val keep2 = EXCLUSIVE_FISH_KEEP_DISTANCE * EXCLUSIVE_FISH_KEEP_DISTANCE
        if (dst2 > EXCLUSIVE_FISH_TELEPORT_DISTANCE * EXCLUSIVE_FISH_TELEPORT_DISTANCE) {
            fish.set(target.x + Random.nextFloat() * 32f - 16f, target.y + Random.nextFloat() * 32f - 16f)
            fish.snapInterpolation()
        } else if (dst2 > keep2) {
            val dst = sqrt(dst2.toDouble()).toFloat().coerceAtLeast(0.001f)
            val step = minOf(EXCLUSIVE_FISH_STEP, dst - EXCLUSIVE_FISH_KEEP_DISTANCE)
            fish.set(fish.x + dx / dst * step, fish.y + dy / dst * step)
            fish.rotation(fish.angleTo(target.x, target.y))
        }
    }
}

private fun replaceLogicDisplaysWithSolarPanels(): Int {
    val targets = setOf(Blocks.logicDisplay, Blocks.largeLogicDisplay, Blocks.tileLogicDisplay)
    val handled = mutableSetOf<Int>()
    var count = 0
    for (x in 0 until Vars.world.width()) {
        for (y in 0 until Vars.world.height()) {
            val tile = Vars.world.tile(x, y) ?: continue
            val build = tile.build
            val block = build?.block ?: tile.block()
            if (block !in targets) continue
            val anchor = build?.tile ?: tile
            val key = build?.pos() ?: anchor.pos()
            if (!handled.add(key)) continue
            anchor.setNet(Blocks.solarPanel, build?.team ?: Vars.state.rules.defaultTeam, 0)
            count++
        }
    }
    return count
}

private fun clearHiddenBuildItemsCompat(rules: Any): Int {
    val field = runCatching { rules.javaClass.getField("hiddenBuildItems") }.getOrNull() ?: return 0
    val value = field.get(rules) ?: return 0
    val size = runCatching { value.javaClass.getField("size").getInt(value) }
        .getOrElse { (value as? Collection<*>)?.size ?: 0 }
    runCatching { value.javaClass.methods.firstOrNull { it.name == "clear" && it.parameterCount == 0 }?.invoke(value) }
    return size
}

private fun openAllTechLimitsByUltimate(): String {
    val rules = Vars.state.rules
    val bannedBlocks = rules.bannedBlocks.size
    val bannedUnits = rules.bannedUnits.size
    val hiddenItems = clearHiddenBuildItemsCompat(rules)
    val researchedBefore = rules.researched.size
    rules.bannedBlocks.clear()
    rules.bannedUnits.clear()
    rules.blockWhitelist = false
    rules.unitWhitelist = false
    rules.hideBannedBlocks = false
    rules.schematicsAllowed = true
    rules.planet = Planets.sun
    Vars.content.blocks().forEach { rules.researched.add(it) }
    Vars.content.units().forEach { rules.researched.add(it) }
    Vars.content.items().forEach { rules.researched.add(it) }
    Vars.content.liquids().forEach { rules.researched.add(it) }
    Call.setRules(rules)
    val researchedAdded = (rules.researched.size - researchedBefore).coerceAtLeast(0)
    return "清理禁用方块 $bannedBlocks 个、禁用单位 $bannedUnits 个、隐藏建造物品 $hiddenItems 个，新增已研究内容 $researchedAdded 个"
}

private fun ultimateTeamCandidates(current: Team): List<Team> {
    val teams = linkedSetOf<Team>()
    fun addTeam(team: Team?) {
        if (team != null && team != current && team != Team.derelict && team.id != 255) teams += team
    }
    addTeam(Vars.state.rules.waveTeam)
    addTeam(Vars.state.rules.defaultTeam)
    Vars.state.teams.getActive().forEach { addTeam(it.team) }
    Groups.player.forEach { addTeam(it.team()) }
    Groups.unit.forEach { if (it.isValid && !it.dead) addTeam(it.team) }
    Groups.build.forEach { addTeam(it.team) }
    Team.baseTeams.forEach { addTeam(it) }
    return teams.distinctBy { it.id }.sortedBy { it.id }
}

private fun switchPlayerToRandomTeam(player: Player): Team? {
    val current = player.team()
    val target = ultimateTeamCandidates(current).randomOrNull() ?: return null
    player.team(target)
    player.unit()?.takeIf { it.isValid && !it.dead }?.team(target)
    return target
}

private fun lotteryReward(): Int {
    // 按需求文档中的权重执行；总权重为105，实际概率会按权重归一化。
    val roll = Random.nextInt(105)
    return when (roll) {
        in 0 until 50 -> 1
        in 50 until 75 -> 2
        in 75 until 90 -> 5
        in 90 until 103 -> 10
        else -> 99
    }
}

// =========================================================================
// 协议技能运行时引擎（独立 Marker ID 区间 860_000..899_999，换图/卸载全量清理）
// =========================================================================

private val protoMarkerIdCounter = AtomicInteger(860_000)
private val protoLabelIdCounter = AtomicInteger(890_000)
private val activeProtoMarkerIds = ConcurrentHashMap.newKeySet<Int>()
private val activeProtoLabelIds = ConcurrentHashMap.newKeySet<Int>()

private val protoGold = Color.valueOf("ffd37f")
private val protoCrimson = Color.valueOf("ff4d5a")
private val protoCyan = Color.valueOf("5ce1e6")
private val protoPurple = Color.valueOf("c084fc")
private val protoGreen = Color.valueOf("84f491")
private val protoFireworkPalette = listOf(
    Color.valueOf("ffd37f"),
    Color.valueOf("ff5e7e"),
    Color.valueOf("5ce1e6"),
    Color.valueOf("c084fc"),
    Color.valueOf("84f491"),
    Color.valueOf("ff9f5a"),
)

private fun allocProtoMarkerId(): Int {
    val id = protoMarkerIdCounter.getAndIncrement()
    if (id > 889_000) protoMarkerIdCounter.compareAndSet(id + 1, 860_000)
    return id
}

private fun allocProtoLabelId(): Int {
    val id = protoLabelIdCounter.getAndIncrement()
    if (id > 899_000) protoLabelIdCounter.compareAndSet(id + 1, 890_000)
    return id
}

private fun protoCreateShape(
    x: Float,
    y: Float,
    radius: Float,
    sides: Int,
    stroke: Float,
    color: Color,
    drawLayer: Float = Layer.effect - 1f,
    fill: Boolean = false,
    rotation: Float = 0f,
    startAngle: Float = 0f,
    endAngle: Float = 360f,
): Int {
    val id = allocProtoMarkerId()
    val marker = MapObjectives.ShapeMarker(x, y, radius, rotation).apply {
        this.sides = sides
        this.stroke = stroke
        this.color = color.cpy()
        this.fill = fill
        this.outline = false
        this.startAngle = startAngle
        this.endAngle = endAngle
        this.world = 1
        this.minimap = -1
        this.light = -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    activeProtoMarkerIds.add(id)
    Call.createMarker(id, marker)
    return id
}

private fun protoCreateLight(x: Float, y: Float, tileRadius: Float, color: Color): Int {
    val id = allocProtoMarkerId()
    val marker = MapObjectives.LightMarker(x.toInt(), y.toInt(), tileRadius, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = -1
        this.light = 1
        this.autoscale = false
    }
    activeProtoMarkerIds.add(id)
    Call.createMarker(id, marker)
    return id
}

private fun protoCreateLine(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    stroke: Float,
    color1: Color,
    color2: Color = color1,
    drawLayer: Float = Layer.effect,
    withLight: Boolean = true,
): Int {
    val id = allocProtoMarkerId()
    val marker = MapObjectives.LineMarker(x1, y1, x2, y2, stroke).apply {
        this.color1 = color1.cpy()
        this.color2 = color2.cpy()
        this.outline = false
        this.world = 1
        this.minimap = -1
        this.light = if (withLight) 1 else -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    activeProtoMarkerIds.add(id)
    Call.createMarker(id, marker)
    return id
}

private fun protoCreateMinimapPulse(x: Float, y: Float, tileRadius: Float, stroke: Float, color: Color): Int {
    val id = allocProtoMarkerId()
    val marker = MapObjectives.PointMarker(x.toInt(), y.toInt(), tileRadius, stroke, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = 1
        this.light = -1
        this.autoscale = false
    }
    activeProtoMarkerIds.add(id)
    Call.createMarker(id, marker)
    return id
}

private fun protoRemoveMarker(id: Int) {
    if (id < 0) return
    activeProtoMarkerIds.remove(id)
    runCatching { Call.removeMarker(id) }
}

private fun protoRemoveLabel(id: Int) {
    if (id < 0) return
    activeProtoLabelIds.remove(id)
    runCatching {
        Call.labelReliable(null as String?, id, 0f, 0f, 0f)
        Call.removeWorldLabel(id)
    }
}

private data class Overdrive600Entry(
    val building: Building,
    val frameMarkerId: Int,
    val arcMarkerId: Int,
    val startAt: Long,
    val expireAt: Long,
    var lastArcRatio: Float = 1f,
)

private data class CoreShieldEntry(
    val core: CoreBlock.CoreBuild,
    val team: Team,
    val radius: Float,
    val shieldMarkerId: Int,
    val arcMarkerId: Int,
    val lightMarkerId: Int,
    val startAt: Long,
    val expireAt: Long,
    var minProtectedHealth: Float,
    var lastArcRatio: Float = 1f,
)

private data class TurtleTeamEntry(
    val team: Team,
    val token: Int,
    val expireAt: Long,
)

private data class PortalEntry(
    val ownerUuid: String,
    val team: Team,
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val radius: Float,
    val startOuterId: Int,
    val startInnerId: Int,
    val startLightId: Int,
    val endOuterId: Int,
    val endInnerId: Int,
    val endLightId: Int,
    val linkLineId: Int,
    val startLabelId: Int,
    val endLabelId: Int,
    val expireAt: Long,
    var angle: Float = 0f,
    var lastLabelAt: Long = 0L,
)

private data class ReinforceUnitEntry(
    val unit: MindustryUnit,
    val expireAt: Long,
)

private val activeOverdriveBlocks = ConcurrentHashMap<Int, Overdrive600Entry>()
private val activeCoreShields = ConcurrentHashMap<Int, CoreShieldEntry>()
private val activeCoreShieldTeams = ConcurrentHashMap<Int, Long>()
private val activeTurtleTeams = ConcurrentHashMap<Int, TurtleTeamEntry>()
private val activeHunterTeams = ConcurrentHashMap<Int, Int>()
private val activePortals = ConcurrentHashMap<String, PortalEntry>()
private val unitPortalCooldowns = ConcurrentHashMap<Int, Long>()
private val activeReinforceUnits = ConcurrentHashMap<Int, ReinforceUnitEntry>()
private val protoSessionEpoch = AtomicInteger(0)
private val turtleTokenCounter = AtomicInteger(1)
private val hunterTokenCounter = AtomicInteger(1)

private fun destroyOverdriveEntry(entry: Overdrive600Entry) {
    protoRemoveMarker(entry.frameMarkerId)
    protoRemoveMarker(entry.arcMarkerId)
}

private fun destroyCoreShieldEntry(entry: CoreShieldEntry) {
    protoRemoveMarker(entry.shieldMarkerId)
    protoRemoveMarker(entry.arcMarkerId)
    protoRemoveMarker(entry.lightMarkerId)
}

private fun destroyPortalEntry(entry: PortalEntry) {
    protoRemoveMarker(entry.startOuterId)
    protoRemoveMarker(entry.startInnerId)
    protoRemoveMarker(entry.startLightId)
    protoRemoveMarker(entry.endOuterId)
    protoRemoveMarker(entry.endInnerId)
    protoRemoveMarker(entry.endLightId)
    protoRemoveMarker(entry.linkLineId)
    protoRemoveLabel(entry.startLabelId)
    protoRemoveLabel(entry.endLabelId)
}

private fun clearAllProtocolRuntimeState(restoreTurtleRules: Boolean) {
    protoSessionEpoch.incrementAndGet()

    activeOverdriveBlocks.values.toList().forEach(::destroyOverdriveEntry)
    activeOverdriveBlocks.clear()

    activeCoreShields.values.toList().forEach(::destroyCoreShieldEntry)
    activeCoreShields.clear()
    activeCoreShieldTeams.clear()

    val turtles = activeTurtleTeams.values.toList()
    activeTurtleTeams.clear()
    if (restoreTurtleRules && turtles.isNotEmpty() && Vars.state.isGame) {
        turtles.forEach { entry ->
            runCatching {
                val tr = Vars.state.rules.teams[entry.team]
                tr.blockHealthMultiplier = (tr.blockHealthMultiplier / 1.5f).coerceAtLeast(0.01f)
            }
        }
        runCatching { Call.setRules(Vars.state.rules) }
    }

    activeHunterTeams.clear()

    activePortals.values.toList().forEach(::destroyPortalEntry)
    activePortals.clear()
    unitPortalCooldowns.clear()

    activeReinforceUnits.clear()

    val leftoverMarkers = activeProtoMarkerIds.toList()
    activeProtoMarkerIds.clear()
    leftoverMarkers.forEach { runCatching { Call.removeMarker(it) } }

    val leftoverLabels = activeProtoLabelIds.toList()
    activeProtoLabelIds.clear()
    leftoverLabels.forEach { id ->
        runCatching {
            Call.labelReliable(null as String?, id, 0f, 0f, 0f)
            Call.removeWorldLabel(id)
        }
    }
}

private fun safePortalLandingPoint(ex: Float, ey: Float, unit: MindustryUnit): Vec2 {
    val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
    val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
    val clampedX = ex.coerceIn(16f, maxX)
    val clampedY = ey.coerceIn(16f, maxY)
    if (unit.isFlying() || unit.type.flying || unit.type.hovering) {
        return Vec2(clampedX, clampedY)
    }
    val direct = Vars.world.tileWorld(clampedX, clampedY)
    if (direct != null && !direct.solid() && (!direct.floor().isDeep() || unit.type.canBoost)) {
        return Vec2(clampedX, clampedY)
    }
    for (ring in 1..4) {
        val dist = ring * 10f
        for (i in 0 until 12) {
            val ang = i * 30f
            val cx = (clampedX + Mathf.cosDeg(ang) * dist).coerceIn(16f, maxX)
            val cy = (clampedY + Mathf.sinDeg(ang) * dist).coerceIn(16f, maxY)
            val tile = Vars.world.tileWorld(cx, cy) ?: continue
            if (!tile.solid() && (!tile.floor().isDeep() || unit.type.canBoost)) {
                return Vec2(cx, cy)
            }
        }
    }
    return Vec2(clampedX, clampedY)
}

private fun tickProtocolRuntime() {
    if (!Vars.state.isPlaying) return
    val now = System.currentTimeMillis()

    // 1. 最后一息协议：复刻原版 BaseShield 拦弹、推敌与核心无敌保护
    if (activeCoreShields.isNotEmpty()) {
        val iter = activeCoreShields.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            val core = entry.core
            if (!core.isValid || core.dead || now >= entry.expireAt) {
                iter.remove()
                destroyCoreShieldEntry(entry)
                if (core.isValid && !core.dead) {
                    Call.effect(Fx.shieldBreak, core.x, core.y, entry.radius, entry.team.color)
                    Call.soundAt(Sounds.shieldBreak, core.x, core.y, 0.9f, 1.0f)
                }
                if (activeCoreShields.values.none { it.team == entry.team }) {
                    activeCoreShieldTeams.remove(entry.team.id)
                }
                continue
            }
            if (core.health > entry.minProtectedHealth) {
                entry.minProtectedHealth = core.health
            } else if (core.health < entry.minProtectedHealth) {
                core.health = entry.minProtectedHealth
                core.healthChanged()
            }
            val cx = core.x
            val cy = core.y
            val rad = entry.radius
            Groups.bullet.intersect(cx - rad, cy - rad, rad * 2f, rad * 2f, arc.func.Cons<mindustry.gen.Bullet> { bullet ->
                if (bullet.team != entry.team && bullet.type.absorbable && bullet.within(cx, cy, rad)) {
                    bullet.absorb()
                }
            })
            Units.nearbyEnemies(entry.team, cx, cy, rad + 10f) { enemy ->
                if (!enemy.isValid || enemy.dead) return@nearbyEnemies
                val overlap = (enemy.hitSize / 2f + rad) - enemy.dst(cx, cy)
                if (overlap > 0f) {
                    if (overlap > enemy.hitSize * 1.5f) {
                        enemy.kill()
                    } else {
                        enemy.vel.setZero()
                        val push = Vec2(enemy.x - cx, enemy.y - cy)
                        if (push.len2() < 0.001f) push.set(1f, 0f)
                        push.setLength(overlap + 0.01f)
                        enemy.move(push)
                        if (Mathf.chance(0.25)) {
                            Call.effect(Fx.circleColorSpark, enemy.x, enemy.y, 0f, entry.team.color)
                        }
                    }
                }
            }
            val ratio = ((entry.expireAt - now).coerceAtLeast(0L).toFloat() / (entry.expireAt - entry.startAt).coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
            if (kotlin.math.abs(ratio - entry.lastArcRatio) >= 0.02f) {
                entry.lastArcRatio = ratio
                Call.updateMarker(entry.arcMarkerId, LMarkerControl.arc, 90.0, (90f + (ratio * 360f).coerceAtLeast(4f)).toDouble(), Double.NaN)
            }
        }
    }

    // 2. 过充超速协议建筑边框与倒计时弧
    if (activeOverdriveBlocks.isNotEmpty()) {
        val iter = activeOverdriveBlocks.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            val b = entry.building
            if (!b.isValid || b.dead || now >= entry.expireAt) {
                iter.remove()
                destroyOverdriveEntry(entry)
                continue
            }
            val ratio = ((entry.expireAt - now).coerceAtLeast(0L).toFloat() / (entry.expireAt - entry.startAt).coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
            if (kotlin.math.abs(ratio - entry.lastArcRatio) >= 0.02f) {
                entry.lastArcRatio = ratio
                Call.updateMarker(entry.arcMarkerId, LMarkerControl.arc, 90.0, (90f + (ratio * 360f).coerceAtLeast(4f)).toDouble(), Double.NaN)
            }
        }
    }

    // 3. 传送协议：旋转特效 + 直径10格友方单位传送
    if (activePortals.isNotEmpty()) {
        val iter = activePortals.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (now >= entry.expireAt) {
                iter.remove()
                destroyPortalEntry(entry)
                Call.effect(Fx.teleportOut, entry.startX, entry.startY, 0f, protoCyan)
                Call.effect(Fx.teleportOut, entry.endX, entry.endY, 0f, protoGold)
                continue
            }
            entry.angle = (entry.angle + 3.2f) % 360f
            Call.updateMarker(entry.startOuterId, LMarkerControl.rotation, entry.angle.toDouble(), Double.NaN, Double.NaN)
            Call.updateMarker(entry.startInnerId, LMarkerControl.rotation, ((360f - entry.angle * 1.4f) % 360f).toDouble(), Double.NaN, Double.NaN)
            Call.updateMarker(entry.endOuterId, LMarkerControl.rotation, entry.angle.toDouble(), Double.NaN, Double.NaN)
            Call.updateMarker(entry.endInnerId, LMarkerControl.rotation, ((360f - entry.angle * 1.4f) % 360f).toDouble(), Double.NaN, Double.NaN)

            if (now - entry.lastLabelAt >= 1_000L) {
                entry.lastLabelAt = now
                val remain = ceil((entry.expireAt - now) / 1000.0).toInt().coerceAtLeast(1)
                Call.label("[cyan]◈ 传送起点 (${remain}s)", entry.startLabelId, 1.5f, entry.startX, entry.startY + entry.radius + 10f)
                Call.label("[gold]✦ 传送终点 (${remain}s)", entry.endLabelId, 1.5f, entry.endX, entry.endY + entry.radius + 10f)
            }

            Units.nearby(entry.team, entry.startX, entry.startY, entry.radius) { unit ->
                if (!unit.isValid || unit.dead) return@nearby
                if (unit.controller() is MissileAI) return@nearby
                val nextAllowed = unitPortalCooldowns[unit.id] ?: 0L
                if (now < nextAllowed) return@nearby
                unitPortalCooldowns[unit.id] = now + 2_500L

                val land = safePortalLandingPoint(entry.endX, entry.endY, unit)
                Call.effect(Fx.teleportOut, unit.x, unit.y, 0f, protoCyan)
                unit.set(land.x, land.y)
                unit.snapInterpolation()
                if (unit.isPlayer()) {
                    unit.getPlayer()?.con?.let { con ->
                        Call.setPosition(con, land.x, land.y)
                    }
                }
                Call.effect(Fx.teleportActivate, land.x, land.y, 0f, protoGold)
                Call.effect(Fx.dynamicSpikes, land.x, land.y, 26f, protoGold)
            }
        }
        val cdIter = unitPortalCooldowns.entries.iterator()
        while (cdIter.hasNext()) {
            if (now >= cdIter.next().value) cdIter.remove()
        }
    }

    // 4. 支援协议限时撤离
    if (activeReinforceUnits.isNotEmpty()) {
        val iter = activeReinforceUnits.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            val u = entry.unit
            if (!u.isValid || u.dead) {
                iter.remove()
                continue
            }
            if (now >= entry.expireAt) {
                iter.remove()
                Call.effect(Fx.unitDespawn, u.x, u.y, u.rotation, protoCrimson, u)
                Call.effect(Fx.dynamicSpikes, u.x, u.y, 38f, protoGold)
                Call.unitDespawn(u)
            }
        }
    }
}

private val protoReinforceT2 = listOf(
    UnitTypes.mace, UnitTypes.atrax, UnitTypes.pulsar, UnitTypes.horizon, UnitTypes.poly,
    UnitTypes.minke, UnitTypes.oxynoe, UnitTypes.locus, UnitTypes.cleroi, UnitTypes.avert
)
private val protoReinforceT3 = listOf(
    UnitTypes.fortress, UnitTypes.spiroct, UnitTypes.quasar, UnitTypes.zenith, UnitTypes.mega,
    UnitTypes.bryde, UnitTypes.cyerce, UnitTypes.precept, UnitTypes.anthicus, UnitTypes.obviate
)
private val protoReinforceT4 = listOf(
    UnitTypes.scepter, UnitTypes.arkyid, UnitTypes.vela, UnitTypes.antumbra, UnitTypes.quad,
    UnitTypes.sei, UnitTypes.aegires, UnitTypes.vanquish, UnitTypes.tecta, UnitTypes.quell
)
private val protoReinforceT5 = listOf(
    UnitTypes.reign, UnitTypes.corvus, UnitTypes.toxopid, UnitTypes.eclipse, UnitTypes.oct,
    UnitTypes.omura, UnitTypes.navanax, UnitTypes.conquer, UnitTypes.collaris, UnitTypes.disrupt
)

private fun legalReinforceUnits(team: Team, candidates: List<UnitType>): List<UnitType> =
    candidates.filter { it.supportsEnv(Vars.state.rules.env) && !it.isBanned() && Units.canCreate(team, it) }

private fun spawnProtoReinforceUnit(team: Team, type: UnitType, ax: Float, ay: Float, isBoss: Boolean) {
    val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
    val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
    var sx = ax.coerceIn(16f, maxX)
    var sy = ay.coerceIn(16f, maxY)
    if (type.flying) {
        val ang = Random.nextFloat() * 360f
        val dist = 16f + Random.nextFloat() * 36f
        sx = (ax + Mathf.cosDeg(ang) * dist).coerceIn(16f, maxX)
        sy = (ay + Mathf.sinDeg(ang) * dist).coerceIn(16f, maxY)
    } else {
        for (attempt in 0 until 14) {
            val ang = attempt * 26f + Random.nextFloat() * 14f
            val dist = 20f + (attempt % 4) * 14f
            val cx = (ax + Mathf.cosDeg(ang) * dist).coerceIn(16f, maxX)
            val cy = (ay + Mathf.sinDeg(ang) * dist).coerceIn(16f, maxY)
            val tile = Vars.world.tileWorld(cx, cy) ?: continue
            if (!tile.solid() && (!tile.floor().isDeep() || type.canBoost || type.hovering)) {
                sx = cx
                sy = cy
                break
            }
        }
    }
    val spawned = type.create(team).apply {
        set(sx, sy)
        rotation(Random.nextFloat() * 360f)
        add()
    }
    Call.spawnEffect(sx, sy, spawned.rotation, type)
    if (isBoss) {
        Call.effect(Fx.scatheExplosion, sx, sy, 0f, protoCrimson)
        Call.effect(Fx.dynamicSpikes, sx, sy, 68f, protoGold)
        Call.soundAt(Sounds.unitCreateBig, sx, sy, 1.0f, 0.9f)
        Call.label("[red]★ 支援主力 · ${type.localizedName} (120s撤离)", 3.5f, sx, sy + type.hitSize * 0.65f + 16f)
    } else {
        Call.effect(Fx.dynamicSpikes, sx, sy, 28f, protoCyan)
    }
    activeReinforceUnits[spawned.id] = ReinforceUnitEntry(
        unit = spawned,
        expireAt = System.currentTimeMillis() + 120_000L,
    )
}

onEnable {
    launch(Dispatchers.IO) {
        delay(5_000)
        faceDoctorLock.withLock {
            if (faceDoctorPendingBets.isEmpty()) {
                runCatching { refundStoredFaceDoctorBets("（服务端/脚本重启遗留）") }
                    .onFailure { logger.warning("检查遗留面对面读博下注失败：${it.message}") }
            }
        }
    }
    with(shopList) {
        registerShopTab(
            code = SkillShopConfig.SHOP_CODE,
            name = "技能商店",
            description = "使用MDC购买特殊/商店技能与协议技能",
            command = "/skillshop",
            icon = "play",
            accentColor = MenuV4Theme.INFO,
            order = 10,
            prepare = { ctx -> prepareSkillShopTab(ctx) },
            render = { ctx -> renderSkillShopTab(ctx) },
        )
    }
    skillDefinitions.filterNot { it.retired }.forEach { def ->
        SkillMenuRegistry.register(
            SkillMenuEntry(
                code = def.code,
                displayName = def.displayName,
                category = SkillMenuCategory.Shop,
                description = "${def.description}；${useLimitText(def)}",
                command = "/skill ${def.code}",
                visible = { storeSkillVisible(it, def) },
            )
        )
    }
    launch(Dispatchers.game) {
        while (isActive) {
            delay(EXCLUSIVE_FISH_FOLLOW_INTERVAL_MILLIS)
            updateExclusiveFishFollowers()
        }
    }
    launch(Dispatchers.game) {
        while (isActive) {
            runCatching { tickProtocolRuntime() }
            delay(60L)
        }
    }
}

listen<EventType.BuildDamageEvent> { event ->
    val b = event.build ?: return@listen
    val entry = activeCoreShields[b.id] ?: return@listen
    if (System.currentTimeMillis() < entry.expireAt && b.isValid && !b.dead) {
        if (b.health < entry.minProtectedHealth) {
            b.health = entry.minProtectedHealth
            b.healthChanged()
        }
    }
}

listen<EventType.PlayerJoin> {
    val playerUid = uid(it.player)
    launch(Dispatchers.IO) { loadOwnedSkillCodesCached(playerUid, forceRefresh = true) }
}

listen<EventType.PlayerLeave> {
    killExclusiveFish(it.player.uuid())
    invalidateOwnedSkillCache(uid(it.player))
}

listen<EventType.UnitDestroyEvent> {
    clearExclusiveFish(it.unit.id())
    activeReinforceUnits.remove(it.unit.id())
}

listen<EventType.WorldLoadEvent> {
    faceDoctorRoundId++
    faceDoctorUsedThisGame.clear()
    launch(Dispatchers.game) { settleOrRefundInterruptedFaceDoctorBets("换图") }
    exclusiveFishOwners.clear()
    ownerExclusiveFish.clear()
    clearAllProtocolRuntimeState(restoreTurtleRules = false)
}

listen<EventType.ResetEvent> {
    faceDoctorRoundId++
    faceDoctorUsedThisGame.clear()
    launch(Dispatchers.game) { settleOrRefundInterruptedFaceDoctorBets("重置") }
    exclusiveFishOwners.clear()
    ownerExclusiveFish.clear()
    clearAllProtocolRuntimeState(restoreTurtleRules = false)
}

listen<EventType.GameOverEvent> {
    faceDoctorRoundId++
    val winner = it.winner
    val playerWon = faceDoctorPlayerSideWon(winner)
    val winnerDisplay = teamDisplay(winner)
    launch(Dispatchers.game) { settlePendingFaceDoctorBets(winner, playerWon, winnerDisplay) }
}

listenPacket2Server<UnitControlCallPacket> { con, packet ->
    val unit = packet.unit ?: return@listenPacket2Server true
    val ownerUuid = exclusiveFishOwners[unit.id()] ?: return@listenPacket2Server true
    val controller = con.player ?: return@listenPacket2Server false
    if (controller.uuid() == ownerUuid) {
        true
    } else {
        Call.announce(con, "[cyan]这条鱼鱼此生不属于你，无法附身。")
        false
    }
}

onDisable {
    faceDoctorRoundId++
    refundPendingFaceDoctorBets("脚本卸载")
    faceDoctorUsedThisGame.clear()
    clearAllProtocolRuntimeState(restoreTurtleRules = true)
    with(shopList) { unregisterShop(SkillShopConfig.SHOP_CODE) }
    skillDefinitions.forEach { SkillMenuRegistry.unregister(it.code) }
    exclusiveFishOwners.keys.toList().forEach { id -> findUnitById(id)?.takeIf { it.isValid && !it.dead }?.kill() }
    exclusiveFishOwners.clear()
    ownerExclusiveFish.clear()
}

command("skillshop", "打开技能商店") {
    aliases = listOf("技能商店")
    usage = "[protocol]"
    attr(ClientOnly)
    body {
        val tabArg = arg.getOrNull(0)?.trim()?.lowercase().orEmpty()
        val initialTab = if (tabArg == "protocol" || tabArg == "proto" || tabArg == "协议") 1 else 0
        openSkillShop(player!!, initialTab)
    }
}

/** 雷达开雾令牌：只有最新一次释放负责恢复，避免连续释放互相打架。 */
private var radarFogToken = 0

command("radar", "商店技能：雷达".with(), commands = SkillCommands) {
    aliases = listOf("雷达")
    val def = skillByCode.getValue("radar")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        // 2026-09-12 修复：原实现在 `!rules.fog` 时直接回「当前地图没有战争迷雾可开启」，
        // 但绝大多数地图默认 fog=false，导致这个技能实际上只能看着不能用。
        // 现在改为：无论当前是否开雾都以「开雾 300 秒」结算——记录释放前的 fog 值，到点按原值恢复。
        val previousFog = Vars.state.rules.fog
        // 记录释放时的 Rules 对象身份：换图时 `Vars.state.rules` 会被整体替换成新地图的 Rules
        // （maps.manager.kt 的 `Vars.state.rules = event.rules`），此时 previousFog 属于上一张图，
        // 到点再回写就会错误地关掉/打开新图的战争迷雾并全服广播。用对象身份守卫杜绝跨图污染。
        // 生成器地图路径不替换 Rules 对象，身份不变，恢复逻辑照常生效。
        val rulesRef = Vars.state.rules
        val token = ++radarFogToken
        launch(Dispatchers.game) {
            Vars.state.rules.fog = false
            Call.setRules(Vars.state.rules)
            delay(300_000)
            if (token != radarFogToken) return@launch
            if (Vars.state.rules !== rulesRef) return@launch
            Vars.state.rules.fog = previousFog
            Call.setRules(Vars.state.rules)
        }
        broadcastSkill("雷达")
        if (previousFog) {
            player.sendMessage("[green]雷达已开启：[white]已解除战争迷雾，300 秒后恢复。".with())
        } else {
            player.sendMessage("[green]雷达已开启：[white]本图当前未启用战争迷雾，已保持全图可见 300 秒。".with())
        }
    }
}

command("fluid", "商店技能：随机液体".with(), commands = SkillCommands) {
    aliases = listOf("随机液体")
    val def = skillByCode.getValue("fluid")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        // 出生点保护（2026-09-27 口径①）：2x2 铺地板会把 Blocks.spawn 覆盖层一并清成 air，
        // 也就是直接抹掉刷怪点 —— 和核心区是同一个机制，同样先校验后扣费。
        spawnOverlapError(player, 0..1, "随机液体")?.let { returnReply(it.with()) }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        setFloorSquare(player, randomLiquidFloor(), 0..1)
        broadcastSkill("随机液体")
    }
}

command("randomore", "商店技能：随机矿".with(), commands = SkillCommands) {
    aliases = listOf("随机矿")
    val def = skillByCode.getValue("randomore")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        // 出生点保护（2026-09-27 口径①）：2x2 覆盖层改写会把 Blocks.spawn 标记替换成矿脉，
        // 刷怪点随即被 WaveSpawner 移除 —— 同样先校验后扣费。
        spawnOverlapError(player, 0..1, "随机矿")?.let { returnReply(it.with()) }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        setOreSquare(player, randomOre(), 0..1)
        broadcastSkill("随机矿")
    }
}

command("wallkiller", "商店技能：粉碎墙壁".with(), commands = SkillCommands) {
    aliases = listOf("粉碎墙壁", "强力粉碎者")
    val def = skillByCode.getValue("wallkiller")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val unit = player.unit() ?: returnReply("[red]无法获取当前单位".with())
        var removed = 0
        for (x in -1..1) for (y in -1..1) {
            val tile = Vars.world.tile(unit.tileX() + x, unit.tileY() + y) ?: continue
            val block = tile.block()
            if (block is Wall || block is StaticWall) {
                tile.setNet(Blocks.air)
                removed++
            }
        }
        player.sendMessage("[green]已粉碎墙壁：[white]$removed")
        broadcastSkill("粉碎墙壁")
    }
}

command("corezone4", "商店技能：核心区4x4".with(), commands = SkillCommands) {
    aliases = listOf("核心区4x4", "大核心区")
    val def = skillByCode.getValue("corezone4")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        // 先校验、后扣费（2026-09-27 用户反馈「只扣 MDC」）：范围不合法被拒绝时，不能已经把 MDC 扣掉。
        if (player.unit() == null) returnReply("[red]无法获取当前单位".with())
        spawnOverlapError(player, -1..2, "核心区4x4")?.let { returnReply(it.with()) }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val report = setFloorSquare(player, Blocks.coreZone, -1..2)
            ?: returnReply("[red]无法获取当前单位".with())
        player.sendMessage("[green]核心区4x4 释放完成：[white]${report.text("核心区")}")
        if (report.placed == 0 && report.already > 0) {
            player.sendMessage("[gray]该范围原本就已经是核心区地板，画面不会变化；可以直接尝试放置/升级核心。")
        }
        broadcastSkill("核心区4x4")
    }
}

command("betray", "商店技能：叛变".with(), commands = SkillCommands) {
    aliases = listOf("叛变", "策反")
    val def = skillByCode.getValue("betray")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        val targets = Groups.unit.filter { it.team != player.team() && !it.isPlayer }.toList().shuffled().take(5)
        if (targets.isEmpty()) returnReply("[yellow]当前没有可叛变的单位".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        targets.forEach {
            it.team(player.team())
            it.apply(StatusEffects.overclock, 60f * 5f)
        }
        player.sendMessage("[green]已策反单位：[white]${targets.size}")
        broadcastSkill("叛变")
    }
}

command("banme", "商店技能：BAN自己5分钟".with(), commands = SkillCommands) {
    aliases = listOf("BAN自己5分钟", "ban自己", "自ban")
    val def = skillByCode.getValue("banme")
    attr(ClientOnly)
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val playerUid = uid(player)
        db { with(trustPoint) { addTrustPoints(playerUid, 5, "Skill:banme") } }
        player.sendMessage("[green]+5 MDC[gray]（BAN自己5分钟）")
        broadcastSkill("BAN自己5分钟")
        player.con.kick("[yellow]你使用了 BAN自己5分钟，获得了 5 MDC。", 5 * 60 * 1000L)
    }
}

command("reptile", "商店技能：爬爬盲盒".with(), commands = SkillCommands) {
    aliases = listOf("爬爬盲盒")
    val def = skillByCode.getValue("reptile")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        if (Vars.state.rules.bannedBlocks.contains(Blocks.groundFactory)) returnReply("[red]该地图地面工厂已禁封，禁止召唤爬爬".with())
        val unit = player.unit() ?: returnReply("[red]无法获取当前单位".with())
        if (unit.blockOn() != Blocks.air) returnReply("[red]你只能在空地使用爬爬盲盒".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val roll = Random.nextInt(100)
        val type = when (roll) {
            in 0..29 -> UnitTypes.crawler
            in 30..59 -> UnitTypes.atrax
            in 60..89 -> UnitTypes.spiroct
            else -> UnitTypes.arkyid
        }
        spawnAround(type, player, 1)
        broadcastSkill("爬爬盲盒")
    }
}

command("teleportation", "商店技能：传送".with(), commands = SkillCommands) {
    aliases = listOf("传送")
    val def = skillByCode.getValue("teleportation")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        val center = player.unit() ?: returnReply("[red]无法获取当前单位".with())
        val targets = Groups.unit.filter { it != center }.toList().shuffled().take(10)
        if (targets.isEmpty()) returnReply("[yellow]当前没有可传送的单位".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        targets.forEach {
            it.set(center.x, center.y)
            it.snapInterpolation()
        }
        broadcastSkill("传送")
    }
}

command("rain", "商店技能：唤雨".with(), commands = SkillCommands) {
    aliases = listOf("唤雨")
    val def = skillByCode.getValue("rain")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        Call.createWeather(Weathers.rain, 1f, 60f * 60f, 0f, 0f)
        broadcastSkill("唤雨")
    }
}

command("kickmebutoct", "商店技能：踢自己送oct".with(), commands = SkillCommands) {
    aliases = listOf("踢自己送oct", "踢我给oct")
    val def = skillByCode.getValue("kickmebutoct")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown())
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        spawnAround(UnitTypes.oct, player, 1, 16f)
        broadcastSkill("踢自己送oct")
        player.con.kick("[yellow]你踢出了自己，并为队伍召唤了一只 oct。", 1_000L)
    }
}

command("imcute", "商店技能：我很可爱，请给我钱".with(), commands = SkillCommands) {
    aliases = listOf("我很可爱", "cute")
    val def = skillByCode.getValue("imcute")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown())
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val playerUid = uid(player)
        db { with(trustPoint) { addTrustPoints(playerUid, 2, "Skill:imcute") } }
        player.sendMessage("[green]+2 MDC[gray]（我很可爱，请给我钱）")
        broadcastSkill("我很可爱，请给我钱")
    }
}

command("lottery", "商店技能：抽奖".with(), commands = SkillCommands) {
    aliases = listOf("抽奖")
    val def = skillByCode.getValue("lottery")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown())
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val reward = lotteryReward()
        val playerUid = uid(player)
        db { with(trustPoint) { addTrustPoints(playerUid, reward, "Skill:lottery") } }
        broadcast("[gold]{player.name}[white]抽到了[gold]{reward} MDC[white]！".with("player" to player, "reward" to reward), quite = true)
    }
}

command("randomunit", "商店技能：随机单位".with(), commands = SkillCommands) {
    aliases = listOf("随机单位", "unitlottery")
    val def = skillByCode.getValue("randomunit")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown())
    skillBody {
        val type = randomSummonableUnit() ?: returnReply("[red]当前内容列表中没有可召唤单位".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        spawnAround(type, player, 1, 16f)
        broadcast("[yellow]{player.name}[white]召唤了随机单位：[accent]{unit}[white]！".with(
            "player" to player,
            "unit" to type.localizedName
        ), quite = true)
    }
}

command("missilestorm", "商店技能：导弹风暴".with(), commands = SkillCommands) {
    aliases = listOf("导弹风暴", "missileStorm")
    val def = skillByCode.getValue("missilestorm")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        val missileTypes = availableMissileStormUnits()
        if (missileTypes.isEmpty()) returnReply("[red]未找到可用的创伤导弹单位，无法释放导弹风暴".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        broadcast("[purple]{player.name}[white]释放了[purple]导弹风暴[white]！".with("player" to player), quite = true)
        launch(Dispatchers.game) {
            repeat(10) {
                repeat(5) {
                    spawnAround(missileTypes.random(), player, 1, 96f) { unit ->
                        unit.rotation(Random.nextFloat() * 360f)
                    }
                }
                delay(500L)
            }
        }
    }
}

command("missileburst", "商店技能：导弹连射".with(), commands = SkillCommands) {
    aliases = listOf("导弹连射", "missileBurst", "小导弹连射")
    val def = skillByCode.getValue("missileburst")
    attr(ShopSkillPrecheck(def))
    skillBody {
        val missileType = unitTypeByName("scathe-missile-surge-split")
            ?: returnReply("[red]未找到单位 scathe-missile-surge-split，无法释放导弹连射".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        broadcast("[orange]{player.name}[white]开始[orange]导弹连射[white]！".with("player" to player), quite = true)
        launch(Dispatchers.game) {
            for (i in 0 until 40) {
                if (!spawnMissileBurstOnce(player, missileType, i)) break
                delay(80L)
            }
        }
    }
}

command("facephd", "商店技能：已合规下线".with(), commands = SkillCommands) {
    aliases = listOf("对面对面读博", "面对面读博", "faceDoctor")
    attr(ClientOnly)
    skillBody {
        returnReply("[yellow]该互动对赌玩法因服务器合规与反变相交易规定已永久下线停用。".with())
    }
}

command("fishonlyyou", "商店技能：此生只属鱼你".with(), commands = SkillCommands) {
    aliases = listOf("此生只属鱼你", "鱼鱼", "fishyou")
    val def = skillByCode.getValue("fishonlyyou")
    attr(ShopSkillPrecheck(def))
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        val existing = exclusiveFishOf(player.uuid())
        if (existing != null) {
            val center = player.unit()
            if (center != null && existing.dst(center) > 120f) {
                existing.set(center.x + 24f, center.y)
                existing.elevation = 1f
                existing.snapInterpolation()
            }
            player.sendMessage("[cyan]你的鱼鱼仍然在你身边，其生只属鱼你。")
            return@skillBody
        }

        val fish = summonExclusiveFish(player)
        player.sendMessage("[cyan]你召唤了一只此生只属于你的 risso 鱼鱼。其他玩家无法附身它。")
        broadcast(
            "[cyan]{player.name}[white]召唤了一只[cyan]此生只属鱼ta[white]的鱼鱼！".with("player" to player),
            quite = true
        )
        fish.elevation = 1f
    }
}

command("ultirandom", "商店技能：[purple]终极随机".with(), commands = SkillCommands) {
    aliases = listOf("终极随机", "ultimateRandom")
    val def = skillByCode.getValue("ultirandom")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: -1))
    skillBody {
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        broadcast("[purple]{player.name}[white]释放了[purple]终极随机[white]，即将开始....".with("player" to player), quite = true)
        for (i in 3 downTo 1) {
            broadcast("[purple]$i".with(), quite = true)
            delay(1_000L)
        }

        when (Random.nextInt(14)) {
            0 -> {
                val playerUid = uid(player)
                db { with(trustPoint) { addTrustPoints(playerUid, 100, "Skill:ultirandom") } }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：获得[gold]100 MDC[white]！".with("player" to player), quite = true)
            }
            1 -> {
                val useFlood = Random.nextBoolean()
                val ok = if (useFlood) with(funRules) { setFloodMode(true) } else with(funRules) { setLordOfWarMode(true) }
                val mode = if (useFlood) "洪水" else "Lord of War"
                broadcast(
                    (if (ok) "[purple]{player.name}[white]激活了[purple]终极随机[white]：当前地图尝试启用[accent]{mode}[white]！"
                    else "[purple]{player.name}[white]激活了[purple]终极随机[white]：尝试启用[accent]{mode}[white]失败，请查看日志。")
                        .with("player" to player, "mode" to mode),
                    quite = true
                )
            }
            2 -> {
                val count = with(funRules) { killAllUnits() }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：击杀所有单位，共[accent]{count}[white]个！".with("player" to player, "count" to count), quite = true)
            }
            3 -> {
                val count = with(funRules) { damageAllBuildings(0.99f) }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：所有建筑受到了99%当前血量伤害，共影响[accent]{count}[white]个建筑！".with("player" to player, "count" to count), quite = true)
            }
            4 -> {
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：把自己踢出了服务器！".with("player" to player), quite = true)
                player.con.kick("[purple]终极随机：你被踢出了服务器。", 1_000L)
            }
            5 -> {
                broadcast("[red]服务器即将关闭...".with(), quite = true)
                launch {
                    delay(10_000L)
                    broadcast("[green]骗你的，我怎么可能真关。".with(), quite = true)
                }
            }
            6 -> {
                val count = replaceLogicDisplaysWithSolarPanels()
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：画板清理令！已将[accent]{count}[white]个逻辑显示单元替换为太阳能板！".with("player" to player, "count" to count), quite = true)
            }
            7 -> {
                val result = openAllTechLimitsByUltimate()
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：开放科技！[gray]$result".with("player" to player), quite = true)
            }
            8 -> {
                var waves = 0
                repeat(10) {
                    runCatching {
                        Vars.logic.runWave()
                        waves++
                    }
                }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：立即跳波[accent]{waves}[white]波！".with("player" to player, "waves" to waves), quite = true)
            }
            9 -> {
                val count = Groups.player.toList().count { target ->
                    with(randomForm) { setCatgirlForm(target, announce = false) }
                }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：将所有人变成猫娘！共影响[accent]{count}[white]名玩家。".with("player" to player, "count" to count), quite = true)
            }
            10 -> {
                val changed = with(funRules) { addNoSkillsTag() }
                val result = if (changed) "当前地图已添加 @noSkills 标签" else "当前地图本来就存在 @noSkills 标签"
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：禁用当前地图技能！[gray]$result".with("player" to player), quite = true)
            }
            11 -> {
                val playerUid = uid(player)
                val deducted = db {
                    with(trustPoint) {
                        val current = getTrustPoints(playerUid)
                        val remaining = addCurrentTrustPoints(playerUid, -100, "Skill:ultirandom.penalty")
                        (current - remaining).coerceIn(0, 100)
                    }
                }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：被扣除[red]{deducted} MDC[white]！".with("player" to player, "deducted" to deducted), quite = true)
            }
            12 -> {
                Groups.unit.toList().forEach { unit ->
                    if (unit.isValid && !unit.dead) {
                        unit.apply(StatusEffects.unmoving, 15f * 60f)
                        unit.apply(StatusEffects.disarmed, 15f * 60f)
                    }
                }
                broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：砸哇路多！所有单位静止15秒！".with("player" to player), quite = true)
            }
            13 -> {
                val oldTeam = player.team()
                val newTeam = switchPlayerToRandomTeam(player)
                if (newTeam == null) {
                    broadcast("[purple]{player.name}[white]激活了[purple]终极随机[white]：反客为主失败，场上没有其它有效队伍！".with("player" to player), quite = true)
                } else {
                    broadcast(
                        "[purple]{player.name}[white]激活了[purple]终极随机[white]：反客为主！从 ${oldTeam.coloredName()}[white] 转投 ${newTeam.coloredName()}[white]！".with("player" to player),
                        quite = true
                    )
                }
            }
        }
    }
}

// =========================================================================
// 11 项协议技能指令实现（传说 5 项 + 超越 6 项）
// =========================================================================

// 1. [传说] 能源满充协议：充满当前队伍所有电池储备（无特效，45 MDC，一局一次）
command("proto_full_battery", "传说协议：能源满充协议".with(), commands = SkillCommands) {
    aliases = listOf("能源满充协议", "能源满充", "fullbattery")
    val def = skillByCode.getValue("proto_full_battery")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(-1))
    skillBody {
        val team = player.team()
        val batteries = mutableListOf<Building>()
        var needCharge = 0
        Groups.build.each { b ->
            val cons = b.block.consPower
            if (b.team == team && b.enabled && b.power != null && cons != null && cons.buffered && cons.capacity > 0f) {
                batteries += b
                if (b.power.status < 0.999f) needCharge++
            }
        }
        if (batteries.isEmpty()) {
            returnReply("[yellow]当前队伍没有可充能的电池建筑，未扣除 MDC 或冷却。".with())
        }
        if (needCharge == 0) {
            returnReply("[yellow]当前队伍所有电池储备均已满载，未扣除 MDC 或冷却。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        batteries.forEach { b ->
            b.power.status = 1f
        }
        broadcast(
            "[gold][传说协议] [white]{player.name}[gold] 启动了 [white]能源满充协议[gold]，为本队 [white]{count}[gold] 座电池瞬间充满储备！".with(
                "player" to player,
                "count" to batteries.size,
            ),
            quite = true
        )
    }
}

// 2. [传说] 过充超速协议：脚下己方方块 600% 效率 120 秒（25 MDC，冷却 500s）
command("proto_overdrive600", "传说协议：过充超速协议".with(), commands = SkillCommands) {
    aliases = listOf("过充超速协议", "过充超速", "overdrive600")
    val def = skillByCode.getValue("proto_overdrive600")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 500_000))
    skillBody {
        val u = player.unit() ?: returnReply("[red]当前没有存活单位。".with())
        val targetBlock = u.tileOn()?.build
            ?: returnReply("[yellow]你当前脚下没有建筑方块，无法启动过充超速协议（未扣费/未进冷却）。".with())
        if (targetBlock.team != player.team()) {
            returnReply("[yellow]只能对己方建筑使用过充超速协议（未扣费/未进冷却）。".with())
        }
        if (!targetBlock.block.canOverdrive) {
            returnReply("[yellow]脚下建筑 [white]${targetBlock.block.localizedName}[yellow] 不支持超速倍率（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        targetBlock.applyBoost(6.0f, 60f * 120f)
        syncTile(targetBlock)

        val now = System.currentTimeMillis()
        activeOverdriveBlocks.remove(targetBlock.id)?.let(::destroyOverdriveEntry)
        val halfSize = targetBlock.block.size * 4f + 4f
        val frameId = protoCreateShape(
            x = targetBlock.x,
            y = targetBlock.y,
            radius = halfSize * 1.42f,
            sides = 4,
            stroke = 2.2f,
            color = protoGold,
            drawLayer = Layer.effect - 0.8f,
            rotation = 45f,
        )
        val arcId = protoCreateShape(
            x = targetBlock.x,
            y = targetBlock.y,
            radius = halfSize + 6f,
            sides = 32,
            stroke = 2.4f,
            color = protoGold,
            drawLayer = Layer.effect - 0.5f,
            startAngle = 90f,
            endAngle = 450f,
        )
        activeOverdriveBlocks[targetBlock.id] = Overdrive600Entry(
            building = targetBlock,
            frameMarkerId = frameId,
            arcMarkerId = arcId,
            startAt = now,
            expireAt = now + 120_000L,
        )
        Call.effect(Fx.overdriveWave, targetBlock.x, targetBlock.y, halfSize + 24f, protoGold)
        Call.effect(Fx.dynamicSpikes, targetBlock.x, targetBlock.y, halfSize + 18f, protoGold)
        Call.soundAt(Sounds.acceleratorCharge, targetBlock.x, targetBlock.y, 0.9f, 1.15f)
        Call.label("[gold]⚡ 过充 600% (120s)", 3.5f, targetBlock.x, targetBlock.y + halfSize + 10f)
        broadcast(
            "[gold][传说协议] [white]{player.name}[gold] 对 [white]{block}[gold] 启动了 [white]过充超速协议[gold]（600% 效率，持续 120 秒）！".with(
                "player" to player,
                "block" to targetBlock.block.localizedName,
            ),
            quite = true
        )
    }
}

// 3. [传说] 最后一息协议：核心临时绝对无敌保护罩 120s（方案A：零占地复刻原版 BaseShield，60 MDC，一局一次）
command("proto_last_breath", "传说协议：最后一息协议".with(), commands = SkillCommands) {
    aliases = listOf("最后一息协议", "最后一息", "lastbreath")
    val def = skillByCode.getValue("proto_last_breath")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(-1))
    skillBody {
        val team = player.team()
        val cores = team.cores().toList().filter { it.isValid && !it.dead }
        if (cores.isEmpty()) {
            returnReply("[yellow]当前队伍没有存活的核心，无法激活最后一息协议（未扣费/未进冷却）。".with())
        }
        if (activeCoreShieldTeams.containsKey(team.id)) {
            returnReply("[yellow]当前队伍的核心保护罩已在生效中，无需重复启动（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        val now = System.currentTimeMillis()
        val expireAt = now + 120_000L
        val shieldRadius = 200f
        activeCoreShieldTeams[team.id] = expireAt

        for (core in cores) {
            val shieldId = protoCreateShape(
                x = core.x,
                y = core.y,
                radius = shieldRadius,
                sides = 24,
                stroke = 2f,
                color = team.color.cpy().a(0.95f),
                drawLayer = Layer.shields,
                fill = true,
            )
            val arcId = protoCreateShape(
                x = core.x,
                y = core.y,
                radius = shieldRadius + 4f,
                sides = 48,
                stroke = 2.6f,
                color = protoGold,
                drawLayer = Layer.effect,
                startAngle = 90f,
                endAngle = 450f,
            )
            val lightId = protoCreateLight(core.x, core.y, shieldRadius / 8f + 4f, protoGold.cpy().a(0.6f))
            activeCoreShields[core.id] = CoreShieldEntry(
                core = core,
                team = team,
                radius = shieldRadius,
                shieldMarkerId = shieldId,
                arcMarkerId = arcId,
                lightMarkerId = lightId,
                startAt = now,
                expireAt = expireAt,
                minProtectedHealth = core.health,
            )
            Call.effect(Fx.dynamicSpikes, core.x, core.y, 90f, protoGold)
            Call.effect(Fx.forceShrink, core.x, core.y, shieldRadius, team.color)
            Call.soundAt(Sounds.shieldWave, core.x, core.y, 1.0f, 0.9f)
            Call.label("[gold]★ 最后一息 · 核心绝对无敌护盾 (120s)", 4.0f, core.x, core.y + core.block.size * 4f + 16f)
        }
        broadcast(
            "[gold][传说协议] [white]{player.name}[gold] 激活了 [white]最后一息协议[gold]！己方 [white]{count}[gold] 座核心获得 120 秒绝对无敌基地护盾！".with(
                "player" to player,
                "count" to cores.size,
            ),
            quite = true
        )
    }
}

// 4. [传说] 烟花庆祝协议：零伤害绚丽烟花（50 MDC，冷却 500s，PVP/noskill 不禁用）
command("proto_fireworks", "传说协议：烟花庆祝协议".with(), commands = SkillCommands) {
    aliases = listOf("烟花庆祝协议", "烟花庆祝", "烟花", "fireworks")
    val def = skillByCode.getValue("proto_fireworks")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 500_000))
    skillBody {
        val u = player.unit()
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        val cx = u?.x ?: player.x
        val cy = u?.y ?: player.y
        val epoch = protoSessionEpoch.get()
        broadcast("[gold]{player.name}[gold]正在绽放绚丽烟花！".with("player" to player), quite = true)

        launch(Dispatchers.game) {
            val ringId = protoCreateShape(cx, cy, 46f, 8, 2.2f, protoGold, drawLayer = Layer.effect - 0.5f)
            val lightId = protoCreateLight(cx, cy, 18f, protoGold.cpy().a(0.8f))
            try {
                for (wave in 0 until 14) {
                    if (protoSessionEpoch.get() != epoch || !Vars.state.isPlaying) break
                    val col = protoFireworkPalette[wave % protoFireworkPalette.size]
                    val ang = wave * 47f + Random.nextFloat() * 25f
                    val dist = if (wave % 3 == 0) 12f else 36f + Random.nextFloat() * 68f
                    val fxX = (cx + Mathf.cosDeg(ang) * dist).coerceIn(16f, (Vars.world.unitWidth() - 16f).coerceAtLeast(16f))
                    val fxY = (cy + Mathf.sinDeg(ang) * dist).coerceIn(16f, (Vars.world.unitHeight() - 16f).coerceAtLeast(16f))
                    Call.updateMarker(ringId, LMarkerControl.rotation, ((wave * 24f) % 360f).toDouble(), Double.NaN, Double.NaN)
                    Call.updateMarker(ringId, LMarkerControl.color, col.toDoubleBits(), Double.NaN, Double.NaN)
                    Call.updateMarker(lightId, LMarkerControl.color, col.cpy().a(0.8f).toDoubleBits(), Double.NaN, Double.NaN)
                    Call.effect(Fx.scatheExplosion, fxX, fxY, 0f, col)
                    Call.effect(Fx.dynamicSpikes, fxX, fxY, 34f + (wave % 3) * 16f, col)
                    Call.effect(Fx.circleColorSpark, fxX, fxY, 0f, protoFireworkPalette[(wave + 2) % protoFireworkPalette.size])
                    if (wave % 2 == 0) {
                        Call.effect(Fx.scatheLight, fxX, fxY, 0f, col)
                        Call.soundAt(Sounds.explosionPlasmaSmall, fxX, fxY, 0.55f, 1.15f + (wave % 4) * 0.1f)
                    }
                    delay(460L)
                }
            } finally {
                protoRemoveMarker(ringId)
                protoRemoveMarker(lightId)
            }
        }
    }
}

// 5. [传说] 资源补充协议：队伍核心 +1500 铜 + 1500 铍（60 MDC，冷却 500s）
command("proto_res_supply", "传说协议：资源补充协议".with(), commands = SkillCommands) {
    aliases = listOf("资源补充协议", "资源补充", "ressupply")
    val def = skillByCode.getValue("proto_res_supply")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 500_000))
    skillBody {
        val core = player.team().core()
            ?: returnReply("[yellow]当前队伍没有核心，无法补充资源（未扣费/未进冷却）。".with())
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        val cap = core.storageCapacity
        val addCopper = (cap - core.items.get(Items.copper)).coerceIn(0, 1500)
        val addBeryl = (cap - core.items.get(Items.beryllium)).coerceIn(0, 1500)
        if (addCopper > 0) core.items.add(Items.copper, addCopper)
        if (addBeryl > 0) core.items.add(Items.beryllium, addBeryl)
        Call.effect(Fx.dynamicSpikes, core.x, core.y, 48f, protoGold)
        Call.effect(Fx.scatheLight, core.x, core.y, 0f, protoCyan)
        Call.soundAt(Sounds.unitCreateBig, core.x, core.y, 0.8f, 1.2f)
        Call.label("[gold]+${addCopper}铜 +${addBeryl}铍", 3.0f, core.x, core.y + core.block.size * 4f + 12f)
        broadcast(
            "[gold][传说协议] [white]{player.name}[gold] 启动了 [white]资源补充协议[gold]，为本队核心补充 [white]+{copper} 铜[gold] 与 [white]+{beryl} 铍[gold]！".with(
                "player" to player,
                "copper" to addCopper,
                "beryl" to addBeryl,
            ),
            quite = true
        )
    }
}

// 6. [超越] 王八协议：复用神权菜单队伍建筑血量倍率 +50% 持续 120s（100 MDC，冷却 1000s）
command("proto_turtle", "超越协议：王八协议".with(), commands = SkillCommands) {
    aliases = listOf("王八协议", "王八", "turtle")
    val def = skillByCode.getValue("proto_turtle")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 1_000_000))
    skillBody {
        val team = player.team()
        if (activeTurtleTeams.containsKey(team.id)) {
            returnReply("[yellow]当前队伍的王八协议仍在生效中，不可重复叠加（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        val token = turtleTokenCounter.getAndIncrement()
        val epoch = protoSessionEpoch.get()
        val now = System.currentTimeMillis()
        activeTurtleTeams[team.id] = TurtleTeamEntry(team, token, now + 120_000L)

        val teamRule = Vars.state.rules.teams[team]
        teamRule.blockHealthMultiplier *= 1.5f
        Call.setRules(Vars.state.rules)

        player.unit()?.let { u ->
            Call.effect(Fx.forceShrink, u.x, u.y, 84f, protoCrimson)
            Call.effect(Fx.dynamicSpikes, u.x, u.y, 72f, protoCrimson)
            Call.soundAt(Sounds.shieldWave, u.x, u.y, 1.0f, 0.75f)
        }
        broadcast(
            "[red][超越协议] [white]{player.name}[red] 激活了 [white]王八协议[red]！{team}[red] 建筑血量倍率提升 50%（当前 x{mult}），持续 120 秒！".with(
                "player" to player,
                "team" to team.coloredName(),
                "mult" to "%.2f".format(teamRule.blockHealthMultiplier),
            ),
            quite = true
        )

        launch(Dispatchers.game) {
            delay(120_000L)
            if (protoSessionEpoch.get() != epoch) return@launch
            val cur = activeTurtleTeams[team.id]
            if (cur != null && cur.token == token) {
                activeTurtleTeams.remove(team.id)
                if (Vars.state.isGame) {
                    val tr = Vars.state.rules.teams[team]
                    tr.blockHealthMultiplier = (tr.blockHealthMultiplier / 1.5f).coerceAtLeast(0.01f)
                    Call.setRules(Vars.state.rules)
                    broadcast(
                        "[gray][超越协议] {team}[gray] 的 [white]王八协议[gray] 已到期，建筑血量倍率恢复为 x{mult}。".with(
                            "team" to team.coloredName(),
                            "mult" to "%.2f".format(tr.blockHealthMultiplier),
                        ),
                        quite = true
                    )
                }
            }
        }
    }
}

// 7. [超越] 猎击协议：巨型反装甲炮击区 40 格半径持续 300s（100 MDC，冷却 600s）
command("proto_hunter", "超越协议：猎击协议".with(), commands = SkillCommands) {
    aliases = listOf("猎击协议", "猎击", "hunter")
    val def = skillByCode.getValue("proto_hunter")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 600_000))
    skillBody {
        val team = player.team()
        if (activeHunterTeams.containsKey(team.id)) {
            returnReply("[yellow]当前队伍已有活跃的猎击协议炮击区，待其结束后再释放（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
        val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
        val hx = player.mouseX.coerceIn(16f, maxX)
        val hy = player.mouseY.coerceIn(16f, maxY)
        val radius = 40f * Vars.tilesize // 半径 40 格（直径 80 格，面积为原 3 级炮击的 4 倍）
        val token = hunterTokenCounter.getAndIncrement()
        val epoch = protoSessionEpoch.get()
        activeHunterTeams[team.id] = token

        broadcast(
            "[red][超越协议] [white]{player.name}[red] 在坐标 [white]({x}, {y})[red] 展开了巨型 [white]猎击协议[red] 炮击领域（半径 40 格，持续 300 秒）！".with(
                "player" to player,
                "x" to (hx / Vars.tilesize).roundToInt(),
                "y" to (hy / Vars.tilesize).roundToInt(),
            ),
            quite = true
        )

        launch(Dispatchers.game) {
            val outerId = protoCreateShape(hx, hy, radius, 48, 2.8f, protoCrimson, drawLayer = Layer.effect - 0.8f)
            val innerId = protoCreateShape(hx, hy, radius * 0.65f, 6, 1.8f, protoGold, drawLayer = Layer.effect - 1.2f)
            val pulseId = protoCreateMinimapPulse(hx, hy, 40f, 5f, protoCrimson)
            val labelId = allocProtoLabelId()
            activeProtoLabelIds.add(labelId)
            val endAt = System.currentTimeMillis() + 300_000L
            var locked: MindustryUnit? = null
            var rot = 0f
            try {
                Call.effect(Fx.scatheExplosion, hx, hy, 0f, protoCrimson)
                Call.soundAt(Sounds.waveSpawn, hx, hy, 1.0f, 0.85f)
                while (System.currentTimeMillis() < endAt && protoSessionEpoch.get() == epoch && Vars.state.isPlaying) {
                    rot = (rot + 18f) % 360f
                    Call.updateMarker(innerId, LMarkerControl.rotation, rot.toDouble(), Double.NaN, Double.NaN)
                    val remain = ceil((endAt - System.currentTimeMillis()).coerceAtLeast(0L) / 1000.0).toInt()
                    Call.label("[red]◎ 猎击协议 · 巨型炮击区 (${remain}s)", labelId, 2.0f, hx, hy)
                    Call.effect(Fx.dynamicWave, hx, hy, radius, protoCrimson)

                    val stillValid = locked?.takeIf { it.isValid && !it.dead && it.team != team && it.within(hx, hy, radius) }
                    if (stillValid == null) {
                        var best: MindustryUnit? = null
                        var bestHp = -1f
                        Units.nearbyEnemies(team, hx, hy, radius) { cand ->
                            if (cand.isValid && !cand.dead && cand.maxHealth > bestHp) {
                                best = cand
                                bestHp = cand.maxHealth
                            }
                        }
                        locked = best
                    }
                    locked?.let { target ->
                        val dmg = target.maxHealth * 0.10f + 800f
                        val tx = target.x
                        val ty = target.y
                        val beamId = protoCreateLine(tx, ty + 320f, tx, ty, 5.5f, Color.white, protoCrimson, Layer.effect, true)
                        Call.effect(Fx.scatheExplosion, tx, ty, 0f, protoCrimson)
                        Call.effect(Fx.dynamicSpikes, tx, ty, 38f, protoGold)
                        Call.logicExplosion(team, tx, ty, 14f, 0f, true, true, false, true)
                        target.damage(dmg)
                        Call.label("[red]猎击炮击 -${dmg.roundToInt()}", 1.1f, tx, ty + 14f)
                        launch(Dispatchers.game) {
                            delay(240L)
                            protoRemoveMarker(beamId)
                        }
                        if (!target.isValid || target.dead || target.health <= 0f) locked = null
                    }
                    delay(1_500L)
                }
            } finally {
                if (activeHunterTeams[team.id] == token) activeHunterTeams.remove(team.id)
                protoRemoveMarker(outerId)
                protoRemoveMarker(innerId)
                protoRemoveMarker(pulseId)
                protoRemoveLabel(labelId)
            }
        }
    }
}

// 8. [超越] 救护协议：回复本队所有存活单位 100% 血量（138 MDC，一局一次）
command("proto_medic_all", "超越协议：救护协议".with(), commands = SkillCommands) {
    aliases = listOf("救护协议", "全队救护", "medicall")
    val def = skillByCode.getValue("proto_medic_all")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(-1))
    skillBody {
        val team = player.team()
        val units = team.data().units.toList().filter { it.isValid && !it.dead }
        if (units.isEmpty()) {
            returnReply("[yellow]当前队伍没有存活单位（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        var healed = 0
        var fxCount = 0
        for (u in units) {
            if (u.damaged()) healed++
            u.heal(u.maxHealth())
            if (fxCount < 24) {
                fxCount++
                Call.effect(Fx.healWave, u.x, u.y, 0f, protoGreen)
            }
        }
        player.unit()?.let { anchor ->
            Call.effect(Fx.dynamicSpikes, anchor.x, anchor.y, 76f, protoGreen)
            Call.soundAt(Sounds.healWave, anchor.x, anchor.y, 1.0f, 1.0f)
        }
        broadcast(
            "[red][超越协议] [white]{player.name}[red] 激活了 [white]救护协议[red]！{team}[red] 全军 [white]{total}[red] 台单位恢复满血（治愈受伤 {healed} 台）！".with(
                "player" to player,
                "team" to team.coloredName(),
                "total" to units.size,
                "healed" to healed,
            ),
            quite = true
        )
    }
}

// 9. [超越] 传送协议：起点 + 开火点终点，180s 内直径 10 格友方单位传送（98 MDC，冷却 600s）
command("proto_portal", "超越协议：传送协议".with(), commands = SkillCommands) {
    aliases = listOf("传送协议", "时空传送门", "portal")
    val def = skillByCode.getValue("proto_portal")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 600_000))
    skillBody {
        useRequirementError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }
        if (def.useCost > 0 && SkillCostManager.freeCostSponsor() == null) {
            val playerUid = uid(player)
            val bal = db { with(trustPoint) { getTrustPoints(playerUid) } }
            if (bal < def.useCost) {
                returnReply("[red]无法使用技能：MDC不足：使用该技能需要 ${def.useCost} MDC".with())
            }
        }
        val sourceUnit = player.unit()?.takeIf { it.isValid && !it.dead }
            ?: returnReply("[red]死亡状态无法使用技能".with())
        val team = player.team()
        val sx = sourceUnit.x
        val sy = sourceUnit.y
        val portalRadius = 5f * Vars.tilesize // 直径 10 格 = 半径 5 格 (40px)
        val epoch = protoSessionEpoch.get()

        val previewRingId = protoCreateShape(sx, sy, portalRadius, 24, 2.2f, protoCyan, Layer.effect)
        val previewLabelId = allocProtoLabelId()
        activeProtoLabelIds.add(previewLabelId)
        Call.label("[cyan]◈ 传送起点已锁定\n[gold]请开火点击目标位置设为终点 (20s)", previewLabelId, 20f, sx, sy + portalRadius + 14f)
        player.sendMessage("[cyan][传送协议] 已锁定当前位置为传送起点！请在 [gold]20 秒[cyan] 内按开火点击目标位置生成传送终点。")

        // 若玩家刚点击完菜单仍按着开火，先等待松手（最多 1.2s）防止误触
        var releaseWait = 0
        while (releaseWait < 1200 && player.con?.isConnected == true && (player.shooting || player.unit()?.isShooting == true)) {
            delay(60L)
            releaseWait += 60
        }

        var chosenEnd: Vec2? = null
        val waitDeadline = System.currentTimeMillis() + 20_000L
        try {
            while (System.currentTimeMillis() < waitDeadline) {
                if (protoSessionEpoch.get() != epoch || !Vars.state.isPlaying) break
                if (player.con?.isConnected != true || player.dead()) break
                val curUnit = player.unit()
                if (player.shooting || curUnit?.isShooting == true) {
                    val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
                    val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
                    val rawX = if (player.mouseX != 0f || player.mouseY != 0f) player.mouseX else curUnit?.aimX ?: sx
                    val rawY = if (player.mouseX != 0f || player.mouseY != 0f) player.mouseY else curUnit?.aimY ?: sy
                    chosenEnd = Vec2(rawX.coerceIn(16f, maxX), rawY.coerceIn(16f, maxY))
                    break
                }
                delay(60L)
            }
        } finally {
            protoRemoveMarker(previewRingId)
            protoRemoveLabel(previewLabelId)
        }

        val endPos = chosenEnd
            ?: returnReply("[yellow][传送协议] 选点已超时或中断，传送门未建立（未扣除 MDC 或冷却）。".with())

        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        activePortals.remove(player.uuid())?.let(::destroyPortalEntry)

        val startOuterId = protoCreateShape(sx, sy, portalRadius, 24, 2.6f, protoCyan, Layer.effect - 0.5f)
        val startInnerId = protoCreateShape(sx, sy, portalRadius * 0.65f, 6, 1.8f, Color.white, Layer.effect - 0.8f)
        val startLightId = protoCreateLight(sx, sy, 10f, protoCyan.cpy().a(0.75f))

        val endOuterId = protoCreateShape(endPos.x, endPos.y, portalRadius, 24, 2.6f, protoGold, Layer.effect - 0.5f)
        val endInnerId = protoCreateShape(endPos.x, endPos.y, portalRadius * 0.65f, 6, 1.8f, protoCrimson, Layer.effect - 0.8f)
        val endLightId = protoCreateLight(endPos.x, endPos.y, 10f, protoGold.cpy().a(0.75f))

        val linkLineId = protoCreateLine(sx, sy, endPos.x, endPos.y, 2.2f, protoCyan, protoGold, Layer.effect - 1.5f, true)
        val startLabelId = allocProtoLabelId()
        val endLabelId = allocProtoLabelId()
        activeProtoLabelIds.add(startLabelId)
        activeProtoLabelIds.add(endLabelId)

        val now = System.currentTimeMillis()
        activePortals[player.uuid()] = PortalEntry(
            ownerUuid = player.uuid(),
            team = team,
            startX = sx,
            startY = sy,
            endX = endPos.x,
            endY = endPos.y,
            radius = portalRadius,
            startOuterId = startOuterId,
            startInnerId = startInnerId,
            startLightId = startLightId,
            endOuterId = endOuterId,
            endInnerId = endInnerId,
            endLightId = endLightId,
            linkLineId = linkLineId,
            startLabelId = startLabelId,
            endLabelId = endLabelId,
            expireAt = now + 180_000L,
        )
        Call.effect(Fx.teleportActivate, sx, sy, 0f, protoCyan)
        Call.effect(Fx.teleportActivate, endPos.x, endPos.y, 0f, protoGold)
        Call.effect(Fx.dynamicSpikes, endPos.x, endPos.y, 54f, protoGold)
        Call.soundAt(Sounds.acceleratorCharge, sx, sy, 0.9f, 1.2f)
        broadcast(
            "[red][超越协议] [white]{player.name}[red] 架设了 [white]传送协议[red] 空间门（起点 ({sx},{sy}) -> 终点 ({ex},{ey})，直径 10 格，持续 180 秒）！".with(
                "player" to player,
                "sx" to (sx / Vars.tilesize).roundToInt(),
                "sy" to (sy / Vars.tilesize).roundToInt(),
                "ex" to (endPos.x / Vars.tilesize).roundToInt(),
                "ey" to (endPos.y / Vars.tilesize).roundToInt(),
            ),
            quite = true
        )
    }
}

// 10. [超越] 修复协议：回复本队所有建筑 100% 血量（168 MDC，冷却 600s）
command("proto_repair_all", "超越协议：修复协议".with(), commands = SkillCommands) {
    aliases = listOf("修复协议", "全图修复", "repairall")
    val def = skillByCode.getValue("proto_repair_all")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 600_000))
    skillBody {
        val team = player.team()
        val damagedBuilds = mutableListOf<Building>()
        Groups.build.each { b ->
            if (b.team == team && b.isValid && !b.dead && b.damaged()) {
                damagedBuilds += b
            }
        }
        if (damagedBuilds.isEmpty()) {
            returnReply("[yellow]当前队伍所有建筑均处于满血状态，无需修复（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        var fxCount = 0
        for (b in damagedBuilds) {
            b.heal(b.maxHealth())
            if (fxCount < 24) {
                fxCount++
                Call.effect(Fx.healBlockFull, b.x, b.y, b.block.size.toFloat(), protoGreen)
            }
        }
        player.unit()?.let { anchor ->
            Call.effect(Fx.dynamicSpikes, anchor.x, anchor.y, 76f, protoGreen)
            Call.soundAt(Sounds.healWave, anchor.x, anchor.y, 1.0f, 0.9f)
        }
        broadcast(
            "[red][超越协议] [white]{player.name}[red] 激活了 [white]修复协议[red]！{team}[red] 全图 [white]{count}[red] 座受损建筑已全部满血修复！".with(
                "player" to player,
                "team" to team.coloredName(),
                "count" to damagedBuilds.size,
            ),
            quite = true
        )
    }
}

// 11. [超越] 支援协议：10 秒内每秒生成 3 台 T2~T4 单位（必含 1×T5 + 2×T4），120s 撤离（188 MDC，冷却 600s）
command("proto_reinforce", "超越协议：支援协议".with(), commands = SkillCommands) {
    aliases = listOf("支援协议", "主力支援", "reinforce")
    val def = skillByCode.getValue("proto_reinforce")
    attr(ShopSkillPrecheck(def)); attr(SkillCooldown(def.cooldownMillis ?: 600_000))
    skillBody {
        val team = player.team()
        val u = player.unit() ?: returnReply("[red]当前没有存活单位。".with())
        val initialPool = legalReinforceUnits(team, protoReinforceT2 + protoReinforceT3 + protoReinforceT4 + protoReinforceT5)
        if (initialPool.isEmpty()) {
            returnReply("[yellow]当前地图或单位上限下无法投放支援单位（未扣费/未进冷却）。".with())
        }
        prepareUseError(player, def)?.let { returnReply("[red]无法使用技能：$it".with()) }

        val fallbackX = u.x
        val fallbackY = u.y
        val epoch = protoSessionEpoch.get()
        broadcast(
            "[red][超越协议] [white]{player.name}[red] 呼叫了 [white]支援协议[red]！10 秒内空投 30 台强袭支援编队（含保底 1×T5 + 2×T4），120 秒后撤离！".with(
                "player" to player,
            ),
            quite = true
        )

        launch(Dispatchers.game) {
            for (sec in 1..10) {
                if (protoSessionEpoch.get() != epoch || !Vars.state.isPlaying) break
                val liveUnit = player.unit()?.takeIf { it.isValid && !it.dead }
                val ax = liveUnit?.x ?: fallbackX
                val ay = liveUnit?.y ?: fallbackY
                val legalT24 = legalReinforceUnits(team, protoReinforceT2 + protoReinforceT3 + protoReinforceT4)
                val legalT4 = legalReinforceUnits(team, protoReinforceT4)
                val legalT5 = legalReinforceUnits(team, protoReinforceT5)
                if (legalT24.isEmpty() && legalT5.isEmpty()) break

                val guaranteedType: UnitType? = when (sec) {
                    4, 7 -> legalT4.randomOrNull() ?: legalT24.randomOrNull()
                    10 -> legalT5.randomOrNull() ?: legalT4.randomOrNull() ?: legalT24.randomOrNull()
                    else -> null
                }

                for (slot in 0 until 3) {
                    val chosen = if (slot == 0 && guaranteedType != null) {
                        guaranteedType
                    } else {
                        legalT24.randomOrNull() ?: legalT5.randomOrNull()
                    } ?: continue
                    if (!Units.canCreate(team, chosen)) continue
                    spawnProtoReinforceUnit(team, chosen, ax, ay, isBoss = (slot == 0 && sec == 10))
                }
                if (sec < 10) delay(1_000L)
            }
        }
    }
}
