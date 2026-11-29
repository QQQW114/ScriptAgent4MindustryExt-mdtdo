@file:Depends("coreMindustry/menu", "MenuV3 抽奖大厅与跨菜单导航")
@file:Depends("coreLibrary/db", "极简保底表持久化")
@file:Depends("wayzer/user/trustPoint", "MDC 扣除与奖励发放")
@file:Depends("wayzer/user/ext/skills", "资历等级校验与技能主菜单入口")
@file:Depends("wayzer/user/ext/skillsLotteryUnits", "分级模块化特殊单位与即时特效引擎")

package wayzer.user.ext

import arc.graphics.Color
import arc.util.Scaling
import cf.wayzer.placehold.PlaceHoldApi.with
import coreLib.db.DBApi
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.get
import coreLibrary.lib.onComplete
import coreLibrary.lib.requirePermission
import coreMindustry.MenuV3
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuNav
import coreMindustry.lib.broadcast
import coreMindustry.lib.game
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.Vars
import mindustry.content.Fx
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.net.NetConnection
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction as exposedTransaction
import org.jetbrains.exposed.sql.update
import wayzer.lib.PlayerData
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

name = "抽奖系统"

private val skillsCore = contextScript<Skills>()
private val trustPoint = contextScript<wayzer.user.TrustPoint>()
private val unitEngine = contextScript<SkillsLotteryUnits>()

private val singleCost by config.key(50, "单抽消耗 MDC 数量")
private val tenCost by config.key(450, "十连抽消耗 MDC 数量")
private val pityLimit by config.key(80, "传说保底抽数上限")
private var lotteryEnabled by config.key(true, "是否启用抽奖系统")
private val externalJokesFile by config.key(
    "config/lottery/jokes.txt",
    "可选外部冷笑话文件（每行一条，# 开头为注释；留空或不存在时使用内置笑话库）"
)

private val BANNER_TEXTURE_NAME = "lottery_banner"
private val BANNER_MAX_BYTES = 64 * 1024
private val MENU_TIMEOUT_SECONDS = 180L
private val LOBBY_WIDTH = 540f
private val GUIDE_WIDTH = 620f
private val RESULT_WIDTH = 560f

private val FALLBACK_MDC_T3 = 40
private val FALLBACK_MDC_T4 = 120
private val FALLBACK_MDC_T5 = 350
private val FALLBACK_MDC_SHIELD = 15
private val FALLBACK_MDC_HEAL = 15
private val FALLBACK_MDC_CHAOS = 45

private val BUILTIN_JOKES = listOf(
    "路由器塞了五个出口，结果最忙的还是那个反向分拣器。",
    "前线没硅的时候，大家突然都成了物流规划大师。",
    "钍反应堆说它今天情绪很稳定——只要没人拆掉最后一台冷冻液混合机。",
    "问：怎么让队友瞬间回头？答：在核心旁放一个无冷却钍堆。",
    "传送带从不堵车，除非你急着用那一批硅。",
    "双管炮的梦想很大，只是子弹暂时还没铺过去。",
    "超速穹顶一开，发电厂先比前线进入紧急状态。",
    "有人修了半小时电网，最后发现是少接了一根能量节点。",
    "逻辑处理器写了一百行，结果只是让一台采矿机原地转圈。",
    "每当你拆掉一条看似没用的管道，整个基地都会陷入安静。",
    "前线火势凶猛，后方正在认真调整地砖对称度。",
    "铜墙虽然很薄，但胜在大家都很舍得修。",
    "今天也在和装卸器讨论为什么它只搬沙子。",
    "空军还没起飞，防空阵地已经先把自己电网拉闸了。",
    "说好只借核心一点硅，一转眼核心仓库清得像刚开局。",
    "最快的建筑速度，永远出现在敌方 Boss 走进射程的那十秒。",
    "抽卡不歪叫欧气，歪了叫替下一发出金垫概率。",
    "冷冻液管道接错成石油的那一刻，炮台陷入了沉思。",
    "冲击反应堆启动失败时，总有人悄悄往后退了两格。",
    "质量驱动器对准了半天，发射前发现忘了给对面留空位。",
    "建筑无人机飞得再快，也赶不上队友拆图的速度。",
    "有人问基地缺什么，标准答案永远是：缺硅、缺电、缺人手。",
    "每一座宏伟的工业奇迹，最初都只是一个孤独的钻头。",
    "防线守不住不要慌，先把核心周围围三层塑料墙压压惊。",
    "如果一条桥连不通，那就再架一条桥，直到谁也看不懂。",
    "这一抽虽是蓝天白云，但你的保底进度条悄悄往前迈了一步。",
    "相位织布机表示：别催了，沙子和钍还在半路上堵着呢。",
    "炮塔没子弹并不可怕，可怕的是子弹装进了旁边的焚化炉。",
    "据说在核心旁边跳两圈再抽，出金率……依然严格按公示概率走。",
    "胜败乃兵家常事，大侠不妨清清传送带再抽一发。"
)

// 极简保底表：仅记录账号保底进度，不建背包/历史/名人堂冗余表
private object MdtLotteryPity : Table("MdtLotteryPity") {
    val uid = varchar("uid", 64)
    val pity = integer("pity").default(0)
    val updatedAt = long("updatedAt").default(0L)
    override val primaryKey = PrimaryKey(uid)
}
DBApi.registerTable(MdtLotteryPity)

private enum class LotteryQuality(
    val rank: Int,
    val label: String,
    val badge: String,
    val colorTag: String,
    val accentHex: String,
    val fxColor: Color,
) {
    COMMON(0, "普通", "○", "[white]", "#d8e2ec", Color.valueOf("d8e2ec")),
    RARE(1, "稀有", "●", "[cyan]", "#5ce1e6", Color.valueOf("5ce1e6")),
    EPIC(2, "史诗", "◆", "[purple]", "#c084fc", Color.valueOf("c084fc")),
    LEGENDARY(3, "传说", "★", "[gold]", "#ffd37f", Color.valueOf("ffd37f")),
}

private enum class RewardKind(val quality: LotteryQuality, val displayLabel: String) {
    COMMON_MDC_10(LotteryQuality.COMMON, "+10 MDC（含冷笑话）"),
    COMMON_MDC_20(LotteryQuality.COMMON, "+20 MDC（含冷笑话）"),
    COMMON_SHIELD(LotteryQuality.COMMON, "瞬态超频护盾(25s)"),
    COMMON_HEAL(LotteryQuality.COMMON, "战地群体修复"),
    RARE_UNIT_T3(LotteryQuality.RARE, "3 模块特色 T3 单位"),
    RARE_CHAOS_GUN(LotteryQuality.RARE, "混沌枪膛(12s)"),
    RARE_MDC_50(LotteryQuality.RARE, "+50 MDC"),
    EPIC_UNIT_T4(LotteryQuality.EPIC, "3 模块招牌/随机 T4 单位"),
    EPIC_MDC_150(LotteryQuality.EPIC, "+150 MDC"),
    LEGENDARY_UNIT_T5(LotteryQuality.LEGENDARY, "5 模块限时 180s T5 单位"),
    LEGENDARY_MDC_1000(LotteryQuality.LEGENDARY, "+1000 MDC"),
}

private data class PlannedRoll(
    val index: Int,
    val reward: RewardKind,
    val isHardPity: Boolean,
    val isTenGuarantee: Boolean,
)

private data class ResolvedDraw(
    val roll: PlannedRoll,
    val quality: LotteryQuality,
    val title: String,
    val floatingTitle: String,
    val detail: String,
    val joke: String?,
    val mdcGained: Int,
    val isFallback: Boolean,
    val broadcastPrizeName: String,
)

private data class DrawBatchSummary(
    val count: Int,
    val cost: Int,
    val totalMdcGained: Int,
    val newPity: Int,
    val balanceAfter: Int,
    val results: List<ResolvedDraw>,
)

private val drawingPlayers = ConcurrentHashMap.newKeySet<String>()
private val skipAnimPrefs = ConcurrentHashMap<String, Boolean>()
private val bannerSentGen = ConcurrentHashMap<NetConnection, Int>()
private val bannerGenCounter = AtomicInteger(0)

@Volatile
private var bannerBytes: ByteArray? = null

@Volatile
private var bannerSourcePath: String = "未加载"

@Volatile
private var activeJokes: List<String> = BUILTIN_JOKES

@Volatile
private var jokesSourceLabel: String = "内置 ${BUILTIN_JOKES.size} 条"

private fun effectiveSingleCost(): Int = singleCost.coerceAtLeast(1)
private fun effectiveTenCost(): Int = tenCost.coerceAtLeast(1)
private fun effectivePityLimit(): Int = pityLimit.coerceAtLeast(1)

private fun isAccountAuthed(player: Player): Boolean {
    val data = PlayerData[player]
    return data.authed && data.id.startsWith("account:") &&
        data.id.substringAfter("account:").toIntOrNull() != null
}

private fun isPlayerOnline(player: Player): Boolean {
    val con = player.con ?: return false
    return con.isConnected && Groups.player.contains(player)
}

private fun mapRuleDisableReason(): String? {
    if (!lotteryEnabled) return "[yellow]抽奖系统当前已被管理员关闭。"
    if (!Vars.state.isGame) return "[yellow]当前没有进行中的对局，暂时无法抽奖。"
    if (Vars.state.rules.pvp) return "[red]当前处于 PVP 模式，抽奖功能已禁用。"
    if (Vars.state.rules.tags.getBool("@noSkills")) return "[red]当前地图已禁用技能（@noSkills），无法使用抽奖。"
    if (Vars.state.rules.tags.getBool("@pure")) return "[red]当前地图处于纯净模式（@pure），无法使用抽奖。"
    if (Vars.state.rules.tags.getBool("@pureNoLevel3Skills")) return "[red]当前处于投票纯净模式（@pureNoLevel3Skills），无法使用抽奖。"
    return null
}

private fun checkLotteryAccess(player: Player): String? {
    mapRuleDisableReason()?.let { return it }
    if (!isAccountAuthed(player)) {
        return "[yellow]未登录游客无法参与抽奖，请先使用 [gold]/login[] 登录或 [gold]/register[] 注册账号。"
    }
    if (skillsCore.levelOrder(player) < skillsCore.requiredOrder("2")) {
        return "[yellow]抽奖大厅需要资历 2 级及以上才可解锁。"
    }
    return null
}

// ---------------------------------------------------------------------------
// 极简保底 DB & MDC IO 封装（所有 DB 读写严格在 Dispatchers.IO 中执行）
// ---------------------------------------------------------------------------

private suspend fun <T> lotteryDb(block: () -> T): T = withContext(Dispatchers.IO) {
    val database = DBApi.db.get()
    exposedTransaction(database) { block() }
}

private suspend fun loadPity(uid: String): Int = runCatching {
    lotteryDb {
        MdtLotteryPity.selectAll()
            .where { MdtLotteryPity.uid eq uid }
            .firstOrNull()
            ?.get(MdtLotteryPity.pity)
            ?.coerceAtLeast(0)
            ?: 0
    }
}.onFailure {
    logger.warning("[Lottery] 读取保底进度失败 uid=$uid: ${it.message}")
}.getOrDefault(0)

private suspend fun savePity(uid: String, newPity: Int) {
    val safePity = newPity.coerceAtLeast(0)
    val now = System.currentTimeMillis()
    runCatching {
        lotteryDb {
            val updated = MdtLotteryPity.update({ MdtLotteryPity.uid eq uid }) {
                it[pity] = safePity
                it[updatedAt] = now
            }
            if (updated == 0) {
                MdtLotteryPity.insert {
                    it[MdtLotteryPity.uid] = uid
                    it[pity] = safePity
                    it[updatedAt] = now
                }
            }
        }
    }.onFailure {
        logger.warning("[Lottery] 保存保底进度失败 uid=$uid pity=$safePity: ${it.message}")
    }
}

private suspend fun readMdcBalance(uid: String): Int = withContext(Dispatchers.IO) {
    runCatching { trustPoint.getTrustPoints(uid) }.getOrDefault(0)
}

private suspend fun spendMdc(uid: String, amount: Int, reason: String): Boolean = withContext(Dispatchers.IO) {
    runCatching { trustPoint.spendTrustPoints(uid, amount, reason) }.getOrDefault(false)
}

private suspend fun rewardMdc(uid: String, amount: Int, reason: String): Int = withContext(Dispatchers.IO) {
    if (amount <= 0) return@withContext runCatching { trustPoint.getTrustPoints(uid) }.getOrDefault(0)
    runCatching { trustPoint.addTrustPoints(uid, amount, reason) }.getOrDefault(0)
}

// ---------------------------------------------------------------------------
// 自定义横幅贴图加载与按连接单次流式下发（netServer.sendTexture）
// ---------------------------------------------------------------------------

private fun locateBannerFile(): File? {
    val candidates = buildList {
        runCatching { Vars.dataDirectory?.file() }.getOrNull()?.let { dataDir ->
            add(File(dataDir, "scripts/wayzer/user/ext/lottery-banner.png"))
        }
        add(File("config/scripts/wayzer/user/ext/lottery-banner.png"))
        add(File("scripts/wayzer/user/ext/lottery-banner.png"))
        add(File("mdtserver/config/scripts/wayzer/user/ext/lottery-banner.png"))
    }
    return candidates.firstOrNull { it.isFile && it.canRead() }
}

private fun reloadBannerResource(): String {
    val file = locateBannerFile()
    if (file == null) {
        bannerBytes = null
        bannerSourcePath = "未找到 lottery-banner.png"
        return bannerSourcePath
    }
    val size = file.length()
    if (size <= 0L || size > BANNER_MAX_BYTES) {
        bannerBytes = null
        bannerSourcePath = "横幅体积超限或为空(${size}B，上限${BANNER_MAX_BYTES}B)"
        logger.warning("[Lottery] $bannerSourcePath: ${file.path}")
        return bannerSourcePath
    }
    return runCatching {
        val bytes = file.readBytes()
        bannerBytes = bytes
        bannerSourcePath = file.path
        bannerGenCounter.incrementAndGet()
        "已加载 ${bytes.size}B (${file.name})"
    }.onFailure {
        bannerBytes = null
        bannerSourcePath = "读取失败: ${it.message}"
        logger.warning("[Lottery] 加载横幅贴图失败: ${it.message}")
    }.getOrElse { "读取失败" }
}

private fun ensureBannerStreamed(player: Player): Boolean {
    val bytes = bannerBytes ?: return false
    val con = player.con ?: return false
    if (!con.isConnected) return false
    val gen = bannerGenCounter.get()
    if (bannerSentGen[con] == gen) return true
    return runCatching {
        Vars.netServer.sendTexture(con, BANNER_TEXTURE_NAME, bytes)
        bannerSentGen[con] = gen
        true
    }.onFailure {
        logger.warning("[Lottery] 下发横幅贴图失败 player=${player.plainName()}: ${it.message}")
    }.getOrDefault(false)
}

private fun locateJokesFile(): File? {
    val rawPath = externalJokesFile.trim()
    if (rawPath.isEmpty()) return null
    val candidates = buildList {
        val direct = File(rawPath)
        add(direct)
        if (!direct.isAbsolute) {
            runCatching { Vars.dataDirectory?.file() }.getOrNull()?.let { dataDir ->
                val rel = rawPath.removePrefix("config/").removePrefix("config\\")
                add(File(dataDir, rel))
            }
        }
    }
    return candidates.firstOrNull { it.isFile && it.canRead() }
}

private fun reloadJokesResource(): String {
    val file = locateJokesFile()
    if (file == null) {
        activeJokes = BUILTIN_JOKES
        jokesSourceLabel = "内置 ${BUILTIN_JOKES.size} 条"
        return jokesSourceLabel
    }
    return runCatching {
        val lines = file.readLines(StandardCharsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        if (lines.isEmpty()) {
            activeJokes = BUILTIN_JOKES
            jokesSourceLabel = "外部文件为空，改用内置 ${BUILTIN_JOKES.size} 条"
        } else {
            activeJokes = lines
            jokesSourceLabel = "外部 ${lines.size} 条 (${file.name})"
        }
        jokesSourceLabel
    }.onFailure {
        activeJokes = BUILTIN_JOKES
        jokesSourceLabel = "外部读取失败，改用内置 ${BUILTIN_JOKES.size} 条"
        logger.warning("[Lottery] 读取外部笑话文件失败: ${it.message}")
    }.getOrElse { jokesSourceLabel }
}

// ---------------------------------------------------------------------------
// 奖池概率、80 抽硬保底与十连必出史诗+
// ---------------------------------------------------------------------------

private fun rollLegendaryReward(): RewardKind =
    if (Random.nextInt(100) < 80) RewardKind.LEGENDARY_UNIT_T5 else RewardKind.LEGENDARY_MDC_1000

private fun rollEpicReward(): RewardKind =
    if (Random.nextInt(100) < 85) RewardKind.EPIC_UNIT_T4 else RewardKind.EPIC_MDC_150

private fun rollNormalReward(): RewardKind {
    // 总权重 1000：普通 550 (55%) / 稀有 320 (32%) / 史诗 100 (10%) / 传说 30 (3%)
    val r = Random.nextInt(1000)
    return when {
        r < 220 -> RewardKind.COMMON_MDC_10      // 22.0%
        r < 350 -> RewardKind.COMMON_MDC_20      // 13.0%
        r < 460 -> RewardKind.COMMON_SHIELD      // 11.0%
        r < 550 -> RewardKind.COMMON_HEAL        //  9.0%
        r < 760 -> RewardKind.RARE_UNIT_T3       // 21.0%
        r < 830 -> RewardKind.RARE_CHAOS_GUN     //  7.0%
        r < 870 -> RewardKind.RARE_MDC_50        //  4.0%
        r < 955 -> RewardKind.EPIC_UNIT_T4       //  8.5%
        r < 970 -> RewardKind.EPIC_MDC_150       //  1.5%
        r < 994 -> RewardKind.LEGENDARY_UNIT_T5  //  2.4% (金池 80%)
        else -> RewardKind.LEGENDARY_MDC_1000    //  0.6% (金池 20%)
    }
}

private fun planDrawBatch(count: Int, startPity: Int, limit: Int): Pair<List<PlannedRoll>, Int> {
    var curPity = startPity.coerceAtLeast(0)
    val planned = ArrayList<PlannedRoll>(count)
    for (i in 0 until count) {
        val hitHardPity = curPity + 1 >= limit
        val reward = if (hitHardPity) rollLegendaryReward() else rollNormalReward()
        if (reward.quality == LotteryQuality.LEGENDARY) {
            curPity = 0
        } else {
            curPity++
        }
        planned.add(
            PlannedRoll(
                index = i,
                reward = reward,
                isHardPity = hitHardPity,
                isTenGuarantee = false,
            )
        )
    }
    if (count >= 10 && planned.none {
            it.reward.quality == LotteryQuality.EPIC || it.reward.quality == LotteryQuality.LEGENDARY
        }
    ) {
        val last = planned.last()
        planned[planned.lastIndex] = last.copy(
            reward = rollEpicReward(),
            isTenGuarantee = true,
        )
    }
    return planned to curPity
}

private fun pickBatchJoke(usedIndices: MutableSet<Int>): String {
    val pool = activeJokes
    if (pool.isEmpty()) return "抽卡不歪叫欧气，歪了叫替下一发垫概率。"
    if (usedIndices.size >= pool.size) usedIndices.clear()
    var idx = Random.nextInt(pool.size)
    var tries = 0
    while (idx in usedIndices && tries < 12) {
        idx = Random.nextInt(pool.size)
        tries++
    }
    usedIndices.add(idx)
    return pool[idx]
}

// ---------------------------------------------------------------------------
// 奖励落地执行（含单位上限折算补偿 & 无存活单位即时增益补偿）
// ---------------------------------------------------------------------------

private fun resolveUnitRewardOnGameThread(
    player: Player,
    uid: String,
    roll: PlannedRoll,
    tier: Int,
    fallbackMdc: Int,
    online: Boolean,
): ResolvedDraw {
    val outcome = if (online) {
        runCatching { unitEngine.rollAndSpawnTierUnit(player, uid, tier) }
            .onFailure { logger.warning("[Lottery] 生成 T$tier 单位异常 uid=$uid: ${it.message}") }
            .getOrNull()
    } else {
        null
    }

    if (outcome != null && outcome.spawned) {
        val timedSuffix = if (outcome.timedSeconds > 0) "（限时${outcome.timedSeconds}秒）" else ""
        val fullTitle = "${outcome.displayName}$timedSuffix"
        val floatTitle = if (outcome.isSignature) {
            outcome.displayName.take(22)
        } else {
            "T${outcome.tier} 特化·${outcome.unitCnName}"
        }
        val abilList = outcome.abilityNames
        val wpnList = outcome.weaponNames
        val broadcastModules = (abilList + wpnList).ifEmpty { outcome.moduleNames }
        val broadcastName = when {
            outcome.isSignature -> fullTitle
            broadcastModules.isNotEmpty() ->
                "搭载了【${broadcastModules.joinToString(" · ")}】的 ${outcome.unitCnName}$timedSuffix"
            else -> fullTitle
        }
        val detail = outcome.detailText.ifBlank {
            buildString {
                if (abilList.isNotEmpty()) append("能力：${abilList.joinToString(" · ")}")
                if (wpnList.isNotEmpty()) {
                    if (isNotEmpty()) append(" | ")
                    append("武器：${wpnList.joinToString(" · ")}")
                }
                if (isEmpty() && outcome.moduleNames.isNotEmpty()) {
                    append("模块：${outcome.moduleNames.joinToString(" · ")}")
                }
                if (isEmpty()) append("${outcome.unitCnName} 已空投至战场")
            }
        }
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = fullTitle,
            floatingTitle = floatTitle,
            detail = detail,
            joke = null,
            mdcGained = 0,
            isFallback = outcome.capFallback,
            broadcastPrizeName = broadcastName,
        )
    }

    val reasonNote = when {
        !online -> "玩家离线，已自动折算"
        outcome != null && outcome.detailText.isNotBlank() -> outcome.detailText
        else -> "本局或个人特化单位已达上限"
    }
    return ResolvedDraw(
        roll = roll,
        quality = roll.reward.quality,
        title = "T${tier} 单位折算 +${fallbackMdc} MDC",
        floatingTitle = "+${fallbackMdc} MDC(上限补偿)",
        detail = "$reasonNote，已自动补偿 +$fallbackMdc MDC",
        joke = null,
        mdcGained = fallbackMdc,
        isFallback = true,
        broadcastPrizeName = "${roll.reward.quality.label} T${tier} 单位上限折算 ${fallbackMdc} MDC",
    )
}

private fun resolveInstantBuffOnGameThread(
    player: Player,
    roll: PlannedRoll,
    fallbackMdc: Int,
    online: Boolean,
    applier: () -> SkillsLotteryUnits.InstantEffectOutcome,
): ResolvedDraw {
    val outcome = if (online) {
        runCatching { applier() }
            .onFailure { logger.warning("[Lottery] 施加即时特效失败 kind=${roll.reward}: ${it.message}") }
            .getOrNull()
    } else {
        null
    }

    if (outcome != null && outcome.applied) {
        return ResolvedDraw(
            roll = roll,
            quality = roll.reward.quality,
            title = outcome.displayName,
            floatingTitle = outcome.displayName.take(20),
            detail = outcome.detailText.ifBlank { "即时战地增益已生效" },
            joke = null,
            mdcGained = 0,
            isFallback = false,
            broadcastPrizeName = outcome.displayName,
        )
    }

    return ResolvedDraw(
        roll = roll,
        quality = roll.reward.quality,
        title = "${roll.reward.displayLabel} -> +${fallbackMdc} MDC",
        floatingTitle = "+${fallbackMdc} MDC(补偿)",
        detail = "当前无存活受术单位，已自动折算补偿 +$fallbackMdc MDC",
        joke = null,
        mdcGained = fallbackMdc,
        isFallback = true,
        broadcastPrizeName = "+${fallbackMdc} MDC",
    )
}

private fun executeSingleRollOnGameThread(
    player: Player,
    uid: String,
    roll: PlannedRoll,
    usedJokes: MutableSet<Int>,
    online: Boolean,
): ResolvedDraw = when (roll.reward) {
    RewardKind.COMMON_MDC_10 -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.COMMON,
        title = "+10 MDC",
        floatingTitle = "+10 MDC",
        detail = "返还 10 MDC（计入当前与累计）",
        joke = pickBatchJoke(usedJokes),
        mdcGained = 10,
        isFallback = false,
        broadcastPrizeName = "10 MDC",
    )
    RewardKind.COMMON_MDC_20 -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.COMMON,
        title = "+20 MDC",
        floatingTitle = "+20 MDC",
        detail = "返还 20 MDC（计入当前与累计）",
        joke = pickBatchJoke(usedJokes),
        mdcGained = 20,
        isFallback = false,
        broadcastPrizeName = "20 MDC",
    )
    RewardKind.COMMON_SHIELD -> resolveInstantBuffOnGameThread(
        player, roll, FALLBACK_MDC_SHIELD, online
    ) { unitEngine.applyInstantOverclockShield(player) }
    RewardKind.COMMON_HEAL -> resolveInstantBuffOnGameThread(
        player, roll, FALLBACK_MDC_HEAL, online
    ) { unitEngine.applyInstantFieldHeal(player) }
    RewardKind.RARE_UNIT_T3 -> resolveUnitRewardOnGameThread(
        player, uid, roll, tier = 3, fallbackMdc = FALLBACK_MDC_T3, online = online
    )
    RewardKind.RARE_CHAOS_GUN -> resolveInstantBuffOnGameThread(
        player, roll, FALLBACK_MDC_CHAOS, online
    ) { unitEngine.applyChaosGun(player, 12) }
    RewardKind.RARE_MDC_50 -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.RARE,
        title = "+50 MDC",
        floatingTitle = "+50 MDC",
        detail = "稀有资金补给 +50 MDC（计入当前与累计）",
        joke = null,
        mdcGained = 50,
        isFallback = false,
        broadcastPrizeName = "50 MDC",
    )
    RewardKind.EPIC_UNIT_T4 -> resolveUnitRewardOnGameThread(
        player, uid, roll, tier = 4, fallbackMdc = FALLBACK_MDC_T4, online = online
    )
    RewardKind.EPIC_MDC_150 -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.EPIC,
        title = "+150 MDC",
        floatingTitle = "+150 MDC",
        detail = "史诗资金补给 +150 MDC（计入当前与累计）",
        joke = null,
        mdcGained = 150,
        isFallback = false,
        broadcastPrizeName = "150 MDC",
    )
    RewardKind.LEGENDARY_UNIT_T5 -> resolveUnitRewardOnGameThread(
        player, uid, roll, tier = 5, fallbackMdc = FALLBACK_MDC_T5, online = online
    )
    RewardKind.LEGENDARY_MDC_1000 -> ResolvedDraw(
        roll = roll,
        quality = LotteryQuality.LEGENDARY,
        title = "+1000 MDC",
        floatingTitle = "★ +1000 MDC",
        detail = "传说巨额大奖 +1000 MDC（计入当前与累计）",
        joke = null,
        mdcGained = 1000,
        isFallback = false,
        broadcastPrizeName = "1000 MDC",
    )
}

// ---------------------------------------------------------------------------
// 世界空间高情绪开奖演出
// ---------------------------------------------------------------------------

private fun playerAnchor(player: Player): Pair<Float, Float> {
    val unit = player.unit()
    if (unit != null && !unit.dead && unit.isValid) {
        return unit.x to unit.y
    }
    if (player.x != 0f || player.y != 0f) {
        return player.x to player.y
    }
    val core = player.team()?.core()
    if (core != null) {
        return core.x to core.y
    }
    return (Vars.world.unitWidth() / 2f) to (Vars.world.unitHeight() / 2f)
}

private fun staggeredLabelPos(cx: Float, cy: Float, index: Int, total: Int): Pair<Float, Float> {
    val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
    val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
    if (total <= 1) {
        return cx.coerceIn(16f, maxX) to (cy + 34f).coerceIn(16f, maxY)
    }
    val angle = (Math.PI * 2.0 * index.toDouble() / total.toDouble()) - (Math.PI / 2.0)
    // 内外双环交错排布（46 / 76），十连浮标互不遮挡
    val radius = if (index % 2 == 0) 46f else 76f
    val lx = (cx + cos(angle).toFloat() * radius).coerceIn(16f, maxX)
    val ly = (cy + sin(angle).toFloat() * radius).coerceIn(16f, maxY)
    return lx to ly
}

private fun playRevealFx(cx: Float, cy: Float, lx: Float, ly: Float, draw: ResolvedDraw) {
    val q = draw.quality
    when (q) {
        LotteryQuality.LEGENDARY -> {
            Call.effect(Fx.upgradeCore, lx, ly, 0f, q.fxColor)
            Call.effect(Fx.greenBomb, lx, ly, 0f, q.fxColor)
            Call.effect(Fx.pointShockwave, cx, cy, 112f, q.fxColor)
            Call.soundAt(Sounds.unitCreateBig, lx, ly, 1.0f, 1.0f)
            Call.soundAt(Sounds.waveSpawn, cx, cy, 0.9f, 1.25f)
        }
        LotteryQuality.EPIC -> {
            Call.effect(Fx.shieldWave, lx, ly, 44f, q.fxColor)
            Call.effect(Fx.spawn, lx, ly, 0f, q.fxColor)
            Call.soundAt(Sounds.unitCreateBig, lx, ly, 0.8f, 1.15f)
        }
        LotteryQuality.RARE -> {
            Call.effect(Fx.spawn, lx, ly, 0f, q.fxColor)
            Call.effect(Fx.absorb, lx, ly, 0f, q.fxColor)
            Call.soundAt(Sounds.shootLancer, lx, ly, 0.7f, 1.25f)
        }
        LotteryQuality.COMMON -> {
            Call.effect(Fx.absorb, lx, ly, 0f, q.fxColor)
            Call.soundAt(Sounds.uiButton, lx, ly, 0.65f, 1.1f)
        }
    }
    val tag = buildString {
        append(q.colorTag)
        append(q.badge)
        append(' ')
        append(draw.floatingTitle)
        if (draw.roll.isHardPity) append(" [yellow](保底)")
        else if (draw.roll.isTenGuarantee) append(" [purple](十连)")
        append("[]")
    }
    Call.label(tag, 5.5f, lx, ly)
}

private fun broadcastGoldPrize(playerName: String, draw: ResolvedDraw) {
    val pityTag = if (draw.roll.isHardPity) "[yellow]（保底）" else ""
    broadcast(
        "[gold]★ [抽奖出金] [white]{name}[gold] 抽中了传说大奖$pityTag：[white]{prize}[gold]！"
            .with("name" to playerName, "prize" to draw.broadcastPrizeName),
        quite = true
    )
}

private suspend fun performDraw(player: Player, count: Int) {
    checkLotteryAccess(player)?.let { err ->
        player.sendMessage(err)
        return
    }
    val uid = PlayerData[player].id
    val cost = if (count >= 10) effectiveTenCost() else effectiveSingleCost()
    if (!drawingPlayers.add(uid)) {
        player.sendMessage("[yellow]你当前正在抽奖中，请稍候本轮开奖完成。")
        return
    }

    try {
        val paid = spendMdc(uid, cost, "Lottery:draw")
        if (!paid) {
            val currentBal = readMdcBalance(uid)
            player.sendMessage("[red]MDC 余额不足：本次需要 [white]$cost MDC[red]，当前余额 [white]$currentBal MDC[red]。")
            return
        }

        val limit = effectivePityLimit()
        val oldPity = loadPity(uid)
        val (planned, newPity) = planDrawBatch(count, oldPity, limit)
        savePity(uid, newPity)

        val playerName = player.plainName()
        val modeLabel = if (count >= 10) "十连抽" else "单抽"
        broadcast(
            "[gold][抽奖] [white]{name}[gold] 消耗 [white]{cost} MDC[gold] 开启了{mode}！"
                .with("name" to playerName, "cost" to cost, "mode" to modeLabel),
            quite = true
        )

        val bestPlannedQuality = planned.maxOf { it.reward.quality }
        val skipAnim = skipAnimPrefs[uid] == true
        val usedJokes = mutableSetOf<Int>()
        val resolvedList = ArrayList<ResolvedDraw>(planned.size)

        if (skipAnim) {
            var totalMdc = 0
            val online = isPlayerOnline(player)
            val allowWorldEffect = online && mapRuleDisableReason() == null
            val (ax, ay) = playerAnchor(player)
            for (roll in planned) {
                val res = executeSingleRollOnGameThread(player, uid, roll, usedJokes, allowWorldEffect)
                resolvedList.add(res)
                totalMdc += res.mdcGained
                if (res.quality == LotteryQuality.LEGENDARY) {
                    broadcastGoldPrize(playerName, res)
                }
            }
            if (totalMdc > 0) {
                rewardMdc(uid, totalMdc, "Lottery:reward")
            }
            if (online) {
                Call.effect(Fx.pointShockwave, ax, ay, if (bestPlannedQuality == LotteryQuality.LEGENDARY) 104f else 64f, bestPlannedQuality.fxColor)
                if (bestPlannedQuality == LotteryQuality.LEGENDARY) {
                    Call.effect(Fx.upgradeCore, ax, ay, 0f, LotteryQuality.LEGENDARY.fxColor)
                    Call.soundAt(Sounds.waveSpawn, ax, ay, 1.0f, 1.15f)
                } else {
                    Call.effect(Fx.spawn, ax, ay, 0f, bestPlannedQuality.fxColor)
                    Call.soundAt(Sounds.unitCreateBig, ax, ay, 0.8f, 1.1f)
                }
            }
            val balanceAfter = readMdcBalance(uid)
            if (isPlayerOnline(player)) {
                openResultMenu(
                    player,
                    DrawBatchSummary(
                        count = count,
                        cost = cost,
                        totalMdcGained = totalMdc,
                        newPity = newPity,
                        balanceAfter = balanceAfter,
                        results = resolvedList,
                    )
                )
            }
            return
        }

        // 完整开奖演出：蓄能脉冲 -> 逐抽环绕揭晓 + 即时落地
        if (isPlayerOnline(player)) {
            val (ax, ay) = playerAnchor(player)
            Call.effect(Fx.coreLaunchConstruct, ax, ay, 48f, bestPlannedQuality.fxColor)
            Call.effect(
                Fx.pointShockwave,
                ax,
                ay,
                if (bestPlannedQuality == LotteryQuality.LEGENDARY) 96f else 64f,
                bestPlannedQuality.fxColor
            )
            Call.soundAt(
                if (bestPlannedQuality == LotteryQuality.LEGENDARY) Sounds.chargeCorvus else Sounds.chargeLancer,
                ax,
                ay,
                0.9f,
                1.0f
            )
            if (bestPlannedQuality == LotteryQuality.LEGENDARY) {
                delay(220L)
                if (isPlayerOnline(player)) {
                    val (ax2, ay2) = playerAnchor(player)
                    Call.effect(Fx.upgradeCore, ax2, ay2, 0f, LotteryQuality.LEGENDARY.fxColor)
                    Call.soundAt(Sounds.waveSpawn, ax2, ay2, 1.0f, 1.15f)
                }
                delay(300L)
            } else {
                delay(320L)
            }
        }

        var totalMdc = 0
        for (roll in planned) {
            val online = isPlayerOnline(player)
            val allowWorldEffect = online && mapRuleDisableReason() == null
            val res = executeSingleRollOnGameThread(player, uid, roll, usedJokes, allowWorldEffect)
            resolvedList.add(res)
            if (res.mdcGained > 0) {
                totalMdc += res.mdcGained
                rewardMdc(uid, res.mdcGained, "Lottery:reward")
            }
            if (res.quality == LotteryQuality.LEGENDARY) {
                broadcastGoldPrize(playerName, res)
            }
            if (allowWorldEffect) {
                val (cx, cy) = playerAnchor(player)
                val (lx, ly) = staggeredLabelPos(cx, cy, roll.index, planned.size)
                playRevealFx(cx, cy, lx, ly, res)
                if (planned.size > 1) {
                    val stepDelay = if (res.quality == LotteryQuality.LEGENDARY) 2_500L + 600L else 2_500L
                    if (roll.index < planned.lastIndex || res.quality == LotteryQuality.LEGENDARY) {
                        delay(stepDelay)
                    }
                } else {
                    delay(if (res.quality == LotteryQuality.LEGENDARY) 900L else 500L)
                }
            }
        }

        val balanceAfter = readMdcBalance(uid)
        if (isPlayerOnline(player)) {
            delay(320L)
        }
        if (isPlayerOnline(player)) {
            openResultMenu(
                player,
                DrawBatchSummary(
                    count = count,
                    cost = cost,
                    totalMdcGained = totalMdc,
                    newPity = newPity,
                    balanceAfter = balanceAfter,
                    results = resolvedList,
                )
            )
        }
    } finally {
        drawingPlayers.remove(uid)
    }
}

// ---------------------------------------------------------------------------
// MenuV3 三页界面（严格遵守 fillScreen=false / wrapInPane=false / <=680px）
// ---------------------------------------------------------------------------

private fun buildPityProgressBar(pity: Int, limit: Int, slots: Int = 10): String {
    val safeLimit = limit.coerceAtLeast(1)
    val filled = ((pity.coerceIn(0, safeLimit).toFloat() / safeLimit.toFloat()) * slots).toInt().coerceIn(0, slots)
    val bar = buildString {
        append("[gold]")
        repeat(filled) { append('=') }
        append("[gray]")
        repeat(slots - filled) { append('-') }
        append("[]")
    }
    return "$bar [white]$pity/$safeLimit"
}

private suspend fun openLotteryLobby(player: Player) {
    checkLotteryAccess(player)?.let { err ->
        player.sendMessage(err)
        return
    }
    val uid = PlayerData[player].id

    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = LOBBY_WIDTH
        optionHeight = 52f
        cellPad = 4f

        val balance = readMdcBalance(uid)
        val pity = loadPity(uid)
        val bannerReady = ensureBannerStreamed(player)
        val limit = effectivePityLimit()
        val sCost = effectiveSingleCost()
        val tCost = effectiveTenCost()
        val skipAnim = skipAnimPrefs[uid] == true
        val globalUnits = unitEngine.activeScriptUnitCount()
        val globalLimit = unitEngine.activeScriptUnitLimit()
        val myUnits = unitEngine.playerScriptUnitCount(uid)
        val myLimit = unitEngine.playerScriptUnitLimit()

        title = "抽奖"

        if (bannerReady) {
            image("net-$BANNER_TEXTURE_NAME", 460f, 92f, placeholder = "whiteui", scaling = Scaling.fit)
        } else {
            accentBar("#ffd37f", 3f)
        }

        panel("lotteryStats", background = "pane-solid", margin = 8f) {
            val summaryText = """
                |[gold]余额：[white]$balance MDC  [gray]|  [lightgray]特化单位 [white]$globalUnits/$globalLimit [gray](我 $myUnits/$myLimit)
                |[gold]保底：${buildPityProgressBar(pity, limit)}  [purple]十连必出紫+
                |[gold]★ T5五模(180s)/1000MDC [purple]◆ T4三模 [cyan]● T3三模
            """.trimMargin()
            label(summaryText, align = "center", wrap = true)
        }

        accentBar("#ffd37f", 3f)

        column(2) {
            option("[cyan]单抽 · $sCost MDC", icon = "play") {
                close()
                launch(Dispatchers.game) { performDraw(player, 1) }
            }
            option("[gold]十连 · $tCost MDC", icon = "effect") {
                close()
                launch(Dispatchers.game) { performDraw(player, 10) }
            }
        }

        column(2) {
            option("概率与模块图鉴", icon = "book") {
                close()
                launch(Dispatchers.game) { openLotteryGuide(player) }
            }
            option("跳过演出：${if (skipAnim) "[green]开[]" else "[gray]关[]"}", icon = "refresh") {
                skipAnimPrefs[uid] = !skipAnim
                refresh()
            }
        }

        if (MenuNav.peek(player) != null) {
            option("返回上一页", icon = "left") {
                val navTarget = MenuNav.take(player)
                close()
                navTarget?.let { target ->
                    runCatching { target.action() }.onFailure {
                        logger.warning("[Lottery] 返回上一页失败: ${it.message}")
                    }
                }
            }
        }
    }.send().awaitWithTimeout(MENU_TIMEOUT_SECONDS.seconds)
}

private fun formatGuideRulesText(): String {
    val sCost = effectiveSingleCost()
    val tCost = effectiveTenCost()
    val limit = effectivePityLimit()
    val globalLimit = unitEngine.activeScriptUnitLimit()
    val perPlayerLimit = unitEngine.playerScriptUnitLimit()
    return """
        |[gold]=== 基础规则与门槛 ===
        |[white]• 消耗：[cyan]单抽 $sCost MDC[white] / [gold]十连 $tCost MDC[white]（十连 9 折）
        |[white]• 解锁：需已登录账号且资历达到 [green]2 级[white]（信任4级/管理员自动满足）
        |[white]• 地图限制：PVP、@noSkills、@pure、@pureNoLevel3Skills 地图禁用；沙盒与编辑模式正常开放。
        |[white]• MDC 奖励同时计入[gold]当前余额与累计 MDC[white]。
        |
        |[gold]=== 公示概率（严格独立随机）===
        |[gold]★ 传说（3%）：
        |[lightgray]  • 5 模块限时 180s T5 单位（占金池 80% / 2.4%）
        |[lightgray]  • +1000 MDC 巨额大奖（占金池 20% / 0.6%）
        |[purple]◆ 史诗（10%）：
        |[lightgray]  • 3 模块招牌/随机 T4 单位（8.5%）  • +150 MDC（1.5%）
        |[cyan]● 稀有（32%）：
        |[lightgray]  • 3 模块特色 T3 单位（21%）  • 混沌枪膛 12s（7%）  • +50 MDC（4%）
        |[white]○ 普通（55%）：
        |[lightgray]  • +10 MDC 含冷笑话（22%）  • +20 MDC 含冷笑话（13%）
        |[lightgray]  • 瞬态超频护盾 25s（11%）  • 战地群体修复（9%）
        |
        |[gold]=== 保底与双槽装配 ===
        |[white]• [gold]传说硬保底[white]：连续未出金计入保底，第 [gold]$limit[white] 抽必出传说并重置；提前出金亦重置。
        |[white]• [purple]十连保底[white]：每次十连至少包含 1 个史诗及以上奖励。
        |[white]• [cyan]能力/武器双槽[white]：共 32 台主力单位、23 能力 + 22 武器模块及 14 台招牌预设（35% 招牌 / 65% 随机双槽）。
        |[white]• [cyan]阶位配比[white]：T3 携 [white]1 能力 + 2 武器[white]（至多 1 史诗，0 传说）；T4 携 [white]2 能力 + 1 武器[white]（至多 1 传说）；T5 携 [white]3 能力 + 2 武器[white]（保底 1~2 传说，限时 180s 退场）。
        |[white]• [orange]容量与折算[white]：全场特化上限 [white]$globalLimit[white]（单人上限 [white]$perPlayerLimit[white]）；T3/T4 满员时转为常规强化形态，T5 与无法投放场景自动折算 MDC（T3 +$FALLBACK_MDC_T3 / T4 +$FALLBACK_MDC_T4 / T5 +$FALLBACK_MDC_T5）；无存活单位抽到即时增益自动补偿（护盾/修复 +$FALLBACK_MDC_SHIELD / 混沌枪膛 +$FALLBACK_MDC_CHAOS）。
    """.trimMargin()
}

private fun formatModuleListByKind(modules: List<SkillsLotteryUnits.ModuleInfo>, kindTitle: String): String {
    if (modules.isEmpty()) return "[gray]暂无已注册${kindTitle}模块信息。"
    val grouped = listOf(
        Triple(SkillsLotteryUnits.ModuleTier.LEGENDARY, "[gold]=== 传说$kindTitle（T4≤1 · T5 1~2）===", "[gold]"),
        Triple(SkillsLotteryUnits.ModuleTier.EPIC, "[purple]=== 史诗$kindTitle（T3 至多1个 / T4·T5 可组合）===", "[purple]"),
        Triple(SkillsLotteryUnits.ModuleTier.COMMON, "[white]=== 普通$kindTitle（全阶通用）===", "[white]"),
    )
    return buildString {
        grouped.forEachIndexed { idx, (tier, header, color) ->
            val list = modules.filter { it.tier == tier }
            if (list.isEmpty()) return@forEachIndexed
            if (idx > 0 && isNotEmpty()) append("\n\n")
            append(header)
            list.forEach { m ->
                val engineTag = if (m.needsScript) "[cyan][主动]" else "[gray][强化]"
                append("\n$color• ${m.name}[] $engineTag [lightgray]${m.roleDesc}")
                append("\n[gray]  ${m.desc}")
            }
        }
    }
}

private fun formatGuideAbilityModulesText(): String {
    val modules = runCatching { unitEngine.abilityModuleInfos() }.getOrDefault(emptyList())
    return formatModuleListByKind(modules, "能力模块")
}

private fun formatGuideWeaponModulesText(): String {
    val modules = runCatching { unitEngine.weaponModuleInfos() }.getOrDefault(emptyList())
    return formatModuleListByKind(modules, "武器模块")
}

private fun formatGuideSignaturesText(): String {
    val presets = runCatching { unitEngine.allSignaturePresets() }.getOrDefault(emptyList())
    if (presets.isEmpty()) return "[gray]暂无招牌单位预设。"
    val sorted = presets.sortedByDescending { it.tier }
    return buildString {
        append("[gold]=== 招牌特化单位一览（共 ${presets.size} 台）===")
        append("\n[gray]抽取对应阶位单位时有 35% 概率直接召唤以下定型招牌机，能力与武器高度协同。")
        sorted.forEach { p ->
            val tierColor = when (p.tier) {
                5 -> "[gold]"
                4 -> "[purple]"
                else -> "[cyan]"
            }
            val timed = if (p.timedSeconds > 0) " [yellow]限时${p.timedSeconds}s" else ""
            val abilText = if (p.abilityNames.isNotEmpty()) p.abilityNames.joinToString(" · ") else "无"
            val wpnText = if (p.weaponNames.isNotEmpty()) p.weaponNames.joinToString(" · ") else "无"
            append("\n\n$tierColor★ [T${p.tier}] ${p.name}[] [white](${p.unitCnName})$timed")
            append("\n[cyan]  搭载能力：[white]$abilText  [orange]|  搭载武器：[white]$wpnText")
            append("\n[gray]  ${p.summary}")
        }
    }
}

private suspend fun openLotteryGuide(player: Player) {
    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = GUIDE_WIDTH
        optionHeight = 46f
        cellPad = 4f

        var tab by stateKey(0, keyPrefix = "lotteryGuideTab")
        title = "概率与模块图鉴"

        column(4) {
            option(if (tab == 0) "[gold]▶ 概率规则[]" else "[lightgray]概率规则") {
                tab = 0
                refresh()
            }
            option(if (tab == 1) "[cyan]▶ 能力模块[]" else "[lightgray]能力模块") {
                tab = 1
                refresh()
            }
            option(if (tab == 2) "[orange]▶ 武器模块[]" else "[lightgray]武器模块") {
                tab = 2
                refresh()
            }
            option(if (tab == 3) "[purple]▶ 招牌单位[]" else "[lightgray]招牌单位") {
                tab = 3
                refresh()
            }
        }

        val barHex = when (tab) {
            1 -> "#5ce1e6"
            2 -> "#ff9f5a"
            3 -> "#c084fc"
            else -> "#ffd37f"
        }
        accentBar(barHex, 3f)

        val bodyText = when (tab) {
            1 -> formatGuideAbilityModulesText()
            2 -> formatGuideWeaponModulesText()
            3 -> formatGuideSignaturesText()
            else -> formatGuideRulesText()
        }
        pane("lotteryGuidePane", 350f) {
            label(bodyText, align = "left", wrap = true)
        }

        option("返回抽奖大厅", icon = "left") {
            close()
            launch(Dispatchers.game) { openLotteryLobby(player) }
        }
    }.send().awaitWithTimeout(MENU_TIMEOUT_SECONDS.seconds)
}

private fun resultHeadline(best: LotteryQuality): String = when (best) {
    LotteryQuality.LEGENDARY -> "[gold]★ 金光降临！天选欧皇！"
    LotteryQuality.EPIC -> "[purple]◆ 紫气东来！高阶出货！"
    LotteryQuality.RARE -> "[cyan]● 稀有入列！战力升级！"
    LotteryQuality.COMMON -> "[lightgray]○ 小试牛刀，下次必出金！"
}

private fun formatResultEntries(results: List<ResolvedDraw>): String {
    val sorted = results.sortedWith(
        compareByDescending<ResolvedDraw> { it.quality.rank }.thenBy { it.roll.index }
    )
    return buildString {
        sorted.forEachIndexed { idx, item ->
            if (idx > 0) append("\n")
            val tags = buildString {
                if (item.roll.isHardPity) append(" [yellow][保底]")
                if (item.roll.isTenGuarantee) append(" [purple][十连保底]")
                if (item.isFallback) append(" [orange][折算补偿]")
            }
            append("${item.quality.colorTag}${item.quality.badge} [${item.quality.label}] ${item.title}[]$tags")
            if (item.detail.isNotBlank()) {
                append("\n[gray]  └ ${item.detail}")
            }
            if (!item.joke.isNullOrBlank()) {
                append("\n[lightgray]  「${item.joke}」")
            }
        }
    }
}

private suspend fun openResultMenu(player: Player, summary: DrawBatchSummary) {
    val best = summary.results.maxOfOrNull { it.quality } ?: LotteryQuality.COMMON
    val limit = effectivePityLimit()
    val sCost = effectiveSingleCost()
    val tCost = effectiveTenCost()

    MenuV3(player) {
        fillScreen = false
        wrapInPane = false
        rootWidth = RESULT_WIDTH
        optionHeight = 48f
        cellPad = 4f

        title = "抽奖结果"

        panel("lotteryResultHeader", background = "pane-solid", margin = 8f) {
            val mdcGainPart = if (summary.totalMdcGained > 0) "[green]获赠 +${summary.totalMdcGained} MDC" else "[gray]获赠 +0 MDC"
            val headerText = """
                |${resultHeadline(best)}
                |[gray]消耗 [white]${summary.cost} MDC  [gray]|  $mdcGainPart  [gray]|  [gold]余额 [white]${summary.balanceAfter}  [gray]|  [gold]保底 [white]${summary.newPity}/$limit
            """.trimMargin()
            label(headerText, align = "center", wrap = true)
        }

        accentBar(best.accentHex, 3f)

        pane("lotteryResultPane", 290f) {
            label(formatResultEntries(summary.results), align = "left", wrap = true)
        }

        column(2) {
            option("[cyan]再抽一次 · $sCost", icon = "play") {
                close()
                launch(Dispatchers.game) { performDraw(player, 1) }
            }
            option("[gold]再来十连 · $tCost", icon = "effect") {
                close()
                launch(Dispatchers.game) { performDraw(player, 10) }
            }
        }

        option("返回抽奖大厅", icon = "left") {
            close()
            launch(Dispatchers.game) { openLotteryLobby(player) }
        }
    }.send().awaitWithTimeout(MENU_TIMEOUT_SECONDS.seconds)
}

// ---------------------------------------------------------------------------
// 生命周期与事件监听
// ---------------------------------------------------------------------------

listen<EventType.PlayerLeave> { event ->
    event.player.con?.let { bannerSentGen.remove(it) }
    skipAnimPrefs.remove(PlayerData[event.player].id)
}

onEnable {
    launch(Dispatchers.IO) {
        reloadBannerResource()
        reloadJokesResource()
    }
    SkillMainMenuRegistry.register(
        SkillMainMenuEntry(
            "lottery_hall",
            "[gold]抽奖[]\n[gray]资历2级解锁：消耗MDC抽取特殊单位与大奖",
            visible = { skillsCore.levelOrder(it) >= skillsCore.requiredOrder("2") },
            action = { player ->
                MenuNav.push(player, "返回技能菜单") {
                    launch(Dispatchers.game) { skillsCore.openSkillMainMenu(player) }
                }
                launch(Dispatchers.game) { openLotteryLobby(player) }
            },
        )
    )
}

onDisable {
    SkillMainMenuRegistry.unregister("lottery_hall")
    drawingPlayers.clear()
    bannerSentGen.clear()
    skipAnimPrefs.clear()
}

// ---------------------------------------------------------------------------
// 玩家指令与管理员指令
// ---------------------------------------------------------------------------

command("lottery", "打开抽奖大厅") {
    aliases = listOf("抽奖")
    attr(ClientOnly)
    body {
        openLotteryLobby(player!!)
    }
}

command("lotteryadmin", "抽奖管理：status/toggle/reload") {
    usage = "<status|toggle|reload>"
    aliases = listOf("抽奖管理")
    requirePermission("wayzer.admin.lottery")
    onComplete {
        onComplete(0) { listOf("status", "toggle", "reload") }
    }
    body {
        val op = arg.firstOrNull()?.lowercase() ?: "status"
        when (op) {
            "status", "info", "状态" -> {
                val mapState = mapRuleDisableReason() ?: "[green]当前地图可用"
                val bannerInfo = bannerBytes?.let { "[green]已加载 (${it.size}B, $bannerSourcePath)" }
                    ?: "[yellow]未加载 ($bannerSourcePath)"
                val engineLine = runCatching { unitEngine.runtimeStatusLine() }
                    .getOrElse { "[red]引擎状态读取失败: ${it.message}" }
                reply(
                    """
                        |[gold]=== 抽奖系统运行状态 ===
                        |[cyan]全局开关：[white]${if (lotteryEnabled) "[green]开启" else "[red]关闭"}  [cyan]当前地图：[white]$mapState
                        |[cyan]经济参数：[white]单抽 ${effectiveSingleCost()} MDC / 十连 ${effectiveTenCost()} MDC / 保底 ${effectivePityLimit()} 抽
                        |[cyan]横幅贴图：[white]$bannerInfo  [gray](已下发连接 ${bannerSentGen.size})
                        |[cyan]笑话词库：[white]$jokesSourceLabel
                        |[cyan]正在开奖：[white]${drawingPlayers.size} 人  [cyan]混沌枪膛活跃：[white]${unitEngine.activeChaosGunCount()}
                        |[cyan]单位引擎：[white]$engineLine
                    """.trimMargin().with()
                )
            }
            "toggle", "开关" -> {
                val next = !lotteryEnabled
                withContext(Dispatchers.IO) {
                    lotteryEnabled = next
                }
                reply(
                    if (next) "[green]抽奖系统已开启。".with()
                    else "[yellow]抽奖系统已关闭（所有入口立即拦截）。".with()
                )
            }
            "reload", "重载" -> {
                val (bannerMsg, jokesMsg) = withContext(Dispatchers.IO) {
                    reloadBannerResource() to reloadJokesResource()
                }
                reply(
                    """
                        |[green]抽奖资源已重载：
                        |[cyan]• 横幅：[white]$bannerMsg
                        |[cyan]• 笑话：[white]$jokesMsg
                    """.trimMargin().with()
                )
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.admin.lottery", group = "@admin")
