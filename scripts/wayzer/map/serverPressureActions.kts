@file:Depends("wayzer/map/serverPressure", "服务器压力判断")
@file:Depends("wayzer/map/performanceGuard", "性能优化模式")
@file:Depends("wayzer/maps", "地图管理")
@file:Depends("wayzer/vote", "投票服务")
@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")

package wayzer.map

import mindustry.Vars
import mindustry.content.Blocks
import mindustry.content.UnitTypes
import mindustry.core.GameState
import mindustry.game.EventType
import mindustry.game.Team
import mindustry.gen.BuildingTetherc
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.TimedKillc
import mindustry.gen.Unit as MindustryUnit
import mindustry.type.UnitType
import mindustry.world.Block
import mindustry.world.blocks.logic.LogicBlock
import wayzer.MapManager
import wayzer.MapRegistry
import wayzer.VoteEvent
import wayzer.lib.MdtStorage
import wayzer.user.TrustLevel
import java.time.Duration
import java.util.PriorityQueue

name = "服务器压力措施执行"

private val pressure = contextScript<ServerPressure>()
private val perfGuard = contextScript<PerformanceGuard>()
private val trustLevel = contextScript<TrustLevel>()

private val FORCE_MAP_BYPASS_KEY = "performanceGuard.experimental.forceChangingMap"
private val DISABLED_LOGIC_POSITIONS_KEY = "performanceGuard.experimental.disabledLogicPositions"

private val actionIntervalMillis by config.key(5_000L, "压力措施执行间隔(ms)")
private val level1BulletThreshold by config.key(300, "压力等级1开始清理子弹的最小子弹数门槛")
private val level2BulletThreshold by config.key(100, "压力等级2及以上开始清理子弹的最小子弹数门槛")
private val level1RemovePerPass by config.key(30, "压力等级1每轮最多清理单位")
private val level2RemovePerPass by config.key(80, "压力等级2每轮最多清理单位")
private val level3RemovePerPass by config.key(200, "压力等级3每轮最多清理单位")
private val level4RemovePerPass by config.key(320, "压力等级4每轮最多清理单位")
private val level1MaxUnitTier by config.key(1, "压力等级1最高清理单位阶级")
private val level2MaxUnitTier by config.key(2, "压力等级2最高清理单位阶级")
private val level3MaxUnitTier by config.key(3, "压力等级3最高清理单位阶级")
private val level4MaxUnitTier by config.key(5, "压力等级4最高清理单位阶级")
private val unitKillBatchSize by config.key(18, "分帧清理每批最多击杀单位数")
private val unitKillBatchIntervalMillis by config.key(100L, "分帧清理批次间隔(ms)")
private val extremeLowTpsMillis by config.key(120_000L, "TPS持续低于5后多久才允许换图(ms)")
private val ppsTrafficRatio by config.key(0.90, "疑似PPS顶满检测上行预算倍率")
private val ppsWindowMillis by config.key(2_000L, "疑似PPS顶满退出检测窗口(ms)")
private val ppsMinLeaves by config.key(2, "疑似PPS顶满窗口内退出人数阈值")
private val ppsContinuousLeaves by config.key(3, "疑似PPS顶满连续退出人数阈值")
private val ppsCleanupCooldownMillis by config.key(30_000L, "疑似PPS顶满清理冷却(ms)")
private val ppsMaxRemovePerPass by config.key(120, "疑似PPS顶满单次最多清理单位数")
private val severeTrafficRatio by config.key(2.0, "严重上行超预算清理倍率")
private val severeTrafficCleanupCooldownMillis by config.key(30_000L, "严重上行超预算清理冷却(ms)")
private val severeTrafficMaxRemovePerPass by config.key(200, "严重上行超预算单次最多清理单位数")
private val level4TopUnitCleanupCooldownMillis by config.key(30_000L, "压力等级4数量前三单位清理冷却(ms)")
private val level4TopUnitMaxRemovePerPass by config.key(200, "压力等级4数量前三单位单次最多清理单位数")
private val cleanupBroadcastCooldownMillis by config.key(30_000L, "普通压力清理日志聚合间隔(ms)")
private val stalePressureSnapshotMillis by config.key(30_000L, "压力快照过期后停止自动措施(ms)")

private data class RuleSnapshot(
    val fire: Boolean,
    val waveTimer: Boolean,
    val waveSending: Boolean,
    val unitCap: Int,
    val disableUnitCap: Boolean,
    val disableWorldProcessors: Boolean,
    val wavetime: Float,
)

private var snapshot: RuleSnapshot? = null
private var activeLevel = 0
private var announcedLevel = 0
private var forceMapInProgress = false
private var level3SustainedPasses = 0
private var level4Samples = 0
private var mayHaveDisabledLogicPositions = false
private var disabledLogicPositionsCache: MutableSet<Int>? = null
private val recentLeaveTimes = ArrayDeque<Long>()
private var continuousLeaveCount = 0
private var lastLeaveAt = 0L
private var lastPpsCleanupAt = 0L
private var lastSevereTrafficCleanupAt = 0L
private var lastLevel4TopUnitCleanupAt = 0L
private var lowTpsSinceMillis = 0L
private var pendingBulletCleanupCount = 0
private var pendingUnitCleanupCount = 0
private var pendingProcessorDisableCount = 0
private var pendingUnitCleanupLevel = 0
private var lastCleanupLogAt = 0L
private var lastActionErrorLogMillis = 0L
private var lastBroadcastErrorLogMillis = 0L
private var roundRecoveryAnnounced = false
private var ppsCleanupAnnounced = false
private var severeTrafficCleanupAnnounced = false
private var level4TopCleanupAnnounced = false
// 压力系统出波暂停开关：仅内存运行态，不落盘；默认开启，L2及以上自动暂停出波。
private var wavePauseEnabled = true
// 分帧击杀队列：避免单帧瞬间击杀数百单位引发 unitDeath 可靠 TCP 风暴与二次雪崩。
private val pendingKillQueue = ArrayDeque<MindustryUnit>()
private val pendingKillIds = HashSet<Int>()
private val MAX_PENDING_KILLS = 600

private fun safePressureBroadcast(label: String, action: () -> Unit): Boolean {
    return runCatching {
        action()
        true
    }.getOrElse {
        val now = System.currentTimeMillis()
        if (now - lastBroadcastErrorLogMillis >= 30_000L) {
            lastBroadcastErrorLogMillis = now
            logger.warning("压力措施广播失败($label)，措施仍会继续：${it.message}")
        }
        false
    }
}

private fun canManagePause(operator: Player?): Boolean {
    if (operator == null) return true
    return with(trustLevel) { hasTrustLevel(operator, "3+") }
}

private fun clearPendingKills() {
    pendingKillQueue.clear()
    pendingKillIds.clear()
}

private fun enqueueUnitKills(units: List<MindustryUnit>): Int {
    var queued = 0
    for (unit in units) {
        if (pendingKillQueue.size >= MAX_PENDING_KILLS) break
        if (!isPressureUnitCandidate(unit)) continue
        val id = unit.id()
        if (pendingKillIds.add(id)) {
            pendingKillQueue.addLast(unit)
            queued++
        }
    }
    return queued
}

private fun drainPendingKillsBatch() {
    if (pendingKillQueue.isEmpty()) return
    val batch = unitKillBatchSize.coerceIn(1, 100)
    var processed = 0
    while (processed < batch && pendingKillQueue.isNotEmpty()) {
        val unit = pendingKillQueue.removeFirst()
        pendingKillIds.remove(unit.id())
        if (!unit.isValid || unit.dead() || unit.player != null || !unit.killable()) continue
        runCatching { unit.kill() }
        processed++
    }
}

private fun ensureSnapshot() {
    if (snapshot != null) return
    snapshot = RuleSnapshot(
        fire = state.rules.fire,
        waveTimer = state.rules.waveTimer,
        waveSending = state.rules.waveSending,
        unitCap = state.rules.unitCap,
        disableUnitCap = state.rules.disableUnitCap,
        disableWorldProcessors = state.rules.disableWorldProcessors,
        wavetime = state.wavetime,
    )
}

private fun syncBooleanRule(name: String, current: Boolean, target: Boolean, setter: (Boolean) -> Unit): Boolean {
    if (current == target) return false
    setter(target)
    // 不使用 Call.setRules(state.rules)：它会把完整 Rules 发给客户端，并覆盖客户端本地只改显示用的 fog/staticFog 等字段。
    runCatching { Call.setRule(name, target.toString()) }.onFailure {
        logger.warning("同步压力规则失败 $name=$target：${it.message}")
    }
    return true
}

private fun syncIntRule(name: String, current: Int, target: Int, setter: (Int) -> Unit): Boolean {
    if (current == target) return false
    setter(target)
    runCatching { Call.setRule(name, target.toString()) }.onFailure {
        logger.warning("同步压力规则失败 $name=$target：${it.message}")
    }
    return true
}

private fun setFireRule(value: Boolean) =
    syncBooleanRule("fire", state.rules.fire, value) { state.rules.fire = it }

private fun setWaveTimerRule(value: Boolean) =
    syncBooleanRule("waveTimer", state.rules.waveTimer, value) { state.rules.waveTimer = it }

private fun setWaveSendingRule(value: Boolean) =
    syncBooleanRule("waveSending", state.rules.waveSending, value) { state.rules.waveSending = it }

private fun setDisableUnitCapRule(value: Boolean) =
    syncBooleanRule("disableUnitCap", state.rules.disableUnitCap, value) { state.rules.disableUnitCap = it }

private fun setDisableWorldProcessorsRule(value: Boolean) =
    syncBooleanRule("disableWorldProcessors", state.rules.disableWorldProcessors, value) { state.rules.disableWorldProcessors = it }

private fun setUnitCapRule(value: Int) =
    syncIntRule("unitCap", state.rules.unitCap, value) { state.rules.unitCap = it }

private fun clearBulletsForLevel(level: Int): Int {
    val totalBullets = Groups.bullet.size()
    val threshold = if (level <= 1) level1BulletThreshold.coerceAtLeast(0) else level2BulletThreshold.coerceAtLeast(0)
    if (totalBullets < threshold) return 0

    val playerTeams = if (level <= 1) playerTeams() else emptySet()
    val targets = ArrayList<mindustry.gen.Bullet>(totalBullets)
    Groups.bullet.each { b ->
        // L1 仅优先清理非玩家队伍子弹，避免轻微上行波动打断玩家正常开火。
        if (level >= 2 || b.team !in playerTeams) {
            targets.add(b)
        }
    }
    var removed = 0
    for (b in targets) {
        if (runCatching { b.remove() }.isSuccess) removed++
    }
    return removed
}

private fun disabledLogicPositions(): MutableSet<Int> {
    return disabledLogicPositionsCache ?: mutableSetOf()
}

private fun saveDisabledLogicPositions(positions: Set<Int>) {
    val next = positions.toMutableSet()
    disabledLogicPositionsCache = next
    mayHaveDisabledLogicPositions = next.isNotEmpty()
    val serialized = next.sorted().joinToString(",").takeIf { it.isNotBlank() }
    launch(Dispatchers.IO) {
        runCatching {
            MdtStorage.setSetting(DISABLED_LOGIC_POSITIONS_KEY, serialized)
        }.onFailure {
            logger.warning("保存压力系统已关闭处理器记录失败：${it.message}")
        }
    }
}

private fun disableLogicBlocksOfTypes(targetBlocks: List<Block>): Int {
    val positions = disabledLogicPositions()
    var count = 0
    // 使用 TeamData.getBuildings(Block) 精准定位逻辑方块，彻底消除全图 Groups.build 遍历拷贝。
    Vars.state.teams.present.each { teamData ->
        for (block in targetBlocks) {
            val builds = teamData.getBuildings(block)
            for (i in 0 until builds.size) {
                val build = builds.get(i)
                if (build is LogicBlock.LogicBuild && build.enabled) {
                    runCatching {
                        positions += build.tile.pos()
                        build.enabled = false
                        count++
                    }
                }
            }
        }
    }
    if (count > 0) saveDisabledLogicPositions(positions)
    return count
}

private fun disableLogicProcessorsForLevel(level: Int): Int {
    // 按算力与发包风险梯度关闭：先超处理器 -> 持续高压再关逻辑处理器 -> L4 才关微处理器。
    val targetBlocks = when {
        level >= 4 -> listOf(Blocks.hyperProcessor, Blocks.logicProcessor, Blocks.microProcessor)
        level3SustainedPasses >= 2 -> listOf(Blocks.hyperProcessor, Blocks.logicProcessor)
        else -> listOf(Blocks.hyperProcessor)
    }
    return disableLogicBlocksOfTypes(targetBlocks)
}

private fun restoreLogicProcessors(): Int {
    if (!mayHaveDisabledLogicPositions) return 0
    val positions = disabledLogicPositions()
    if (positions.isEmpty()) {
        mayHaveDisabledLogicPositions = false
        return 0
    }
    var count = 0
    // 直接通过 world.build(pos) 按坐标 O(1) 精准恢复，零全图建筑扫描。
    for (pos in positions) {
        val build = Vars.world.build(pos)
        if (build is LogicBlock.LogicBuild && !build.enabled) {
            if (runCatching { build.enabled = true }.isSuccess) count++
        }
    }
    saveDisabledLogicPositions(emptySet())
    return count
}

private fun playerTeams(): Set<Team> = Groups.player.map { it.team() }.toSet()

// 保护基础辅助/采矿/建造线：mono、T2/T3陆辅pulsar/quasar、T2/T3空辅poly/mega。
private val protectedSupportUnitNames = setOf("mono", "pulsar", "quasar", "poly", "mega")
// 高发包导弹单位在压力清理中排在最前。
private val missileLauncherUnitNames = setOf("quell", "disrupt", "anthicus")

private val knownUnitTiers: Map<UnitType, Int> = mapOf(
    // Serpulo ground/naval/air/support trees
    UnitTypes.dagger to 1, UnitTypes.crawler to 1, UnitTypes.nova to 1, UnitTypes.flare to 1,
    UnitTypes.mono to 1, UnitTypes.risso to 1, UnitTypes.retusa to 1, UnitTypes.alpha to 1,
    UnitTypes.mace to 2, UnitTypes.atrax to 2, UnitTypes.pulsar to 2, UnitTypes.horizon to 2,
    UnitTypes.poly to 2, UnitTypes.minke to 2, UnitTypes.oxynoe to 2, UnitTypes.beta to 2,
    UnitTypes.fortress to 3, UnitTypes.spiroct to 3, UnitTypes.quasar to 3, UnitTypes.zenith to 3,
    UnitTypes.mega to 3, UnitTypes.bryde to 3, UnitTypes.cyerce to 3, UnitTypes.gamma to 3,
    UnitTypes.scepter to 4, UnitTypes.arkyid to 4, UnitTypes.vela to 4, UnitTypes.antumbra to 4,
    UnitTypes.quad to 4, UnitTypes.sei to 4, UnitTypes.aegires to 4,
    UnitTypes.reign to 5, UnitTypes.toxopid to 5, UnitTypes.corvus to 5, UnitTypes.eclipse to 5,
    UnitTypes.oct to 5, UnitTypes.omura to 5, UnitTypes.navanax to 5,

    // Erekir trees
    UnitTypes.stell to 1, UnitTypes.merui to 1, UnitTypes.elude to 1, UnitTypes.evoke to 1,
    UnitTypes.locus to 2, UnitTypes.cleroi to 2, UnitTypes.avert to 2, UnitTypes.incite to 2,
    UnitTypes.precept to 3, UnitTypes.anthicus to 3, UnitTypes.obviate to 3, UnitTypes.emanate to 3,
    UnitTypes.vanquish to 4, UnitTypes.tecta to 4, UnitTypes.quell to 4,
    UnitTypes.conquer to 5, UnitTypes.collaris to 5, UnitTypes.disrupt to 5,
)

private fun fallbackUnitTier(type: UnitType): Int = when {
    !type.useUnitCap -> 1
    type.health <= 800f && type.hitSize <= 12f -> 1
    type.health <= 2500f && type.hitSize <= 22f -> 2
    type.health <= 9000f && type.hitSize <= 36f -> 3
    type.health <= 30000f -> 4
    else -> 5
}

private fun unitTier(type: UnitType): Int = (knownUnitTiers[type] ?: fallbackUnitTier(type)).coerceIn(1, 5)

private fun isPressureUnitCandidate(unit: MindustryUnit): Boolean =
    unit.isValid &&
        unit.player == null &&
        !unit.dead() &&
        unit.killable() &&
        !unit.spawnedByCore &&
        unit !is TimedKillc &&
        unit !is BuildingTetherc &&
        unit.id() !in pendingKillIds

private fun unitTeamPriority(unit: MindustryUnit, playerTeams: Set<Team>): Int = when {
    unit.team() == state.rules.waveTeam -> 0
    unit.team() !in playerTeams -> 1
    state.rules.pvp -> 3
    else -> 2
}

private fun unitRolePriority(unit: MindustryUnit, isPlayerTeam: Boolean): Int {
    val name = unit.type().name
    return when {
        name in missileLauncherUnitNames -> 0
        isPlayerTeam && name in protectedSupportUnitNames -> 2
        else -> 1
    }
}

private enum class PressureRanking { STANDARD, TRAFFIC, TOP_TYPES }

private data class RankedPressureUnit(
    val unit: MindustryUnit,
    val team: Int,
    val role: Int,
    val tier: Int,
    val health: Float,
    val hitSize: Float,
    val id: Int,
    val order: Int,
)

private val pressureRankOrder = compareBy<RankedPressureUnit> { it.team }
    .thenBy { it.role }
    .thenBy { it.tier }
    .thenBy { it.health }
    .thenBy { it.hitSize }
    .thenBy { it.id }
    .thenBy { it.order }

private fun rankPressureUnits(
    limit: Int,
    ranking: PressureRanking,
    playerTeams: Set<Team>,
    eligible: (MindustryUnit, Int) -> Boolean,
): List<MindustryUnit> {
    if (limit <= 0) return emptyList()
    val best = PriorityQueue(limit.coerceAtMost(64), pressureRankOrder.reversed())
    var order = 0
    // 只维护本轮能入队的前 K 个候选，避免高压时对全场做排序。平分时仍按原遍历顺序。
    Groups.unit.each { unit ->
        if (!isPressureUnitCandidate(unit)) return@each
        val tier = if (ranking == PressureRanking.TOP_TYPES) 0 else unitTier(unit.type())
        if (!eligible(unit, tier)) return@each
        val candidate = RankedPressureUnit(
            unit,
            unitTeamPriority(unit, playerTeams),
            if (ranking == PressureRanking.TOP_TYPES) 0
            else unitRolePriority(unit, unit.team() in playerTeams && unit.team() != state.rules.waveTeam),
            tier,
            unit.health,
            if (ranking == PressureRanking.STANDARD) unit.type().hitSize else 0f,
            if (ranking == PressureRanking.STANDARD) unit.id() else 0,
            order++,
        )
        if (best.size < limit) best.add(candidate)
        else if (pressureRankOrder.compare(candidate, best.peek()) < 0) {
            best.poll()
            best.add(candidate)
        }
    }
    return best.sortedWith(pressureRankOrder).map { it.unit }
}

private fun removePressureUnits(maxRemove: Int, includePlayerTeams: Boolean = false, maxTier: Int = 1): Int {
    val playerTeams = playerTeams()
    val tierLimit = maxTier.coerceIn(1, 5)
    val remaining = (MAX_PENDING_KILLS - pendingKillQueue.size).coerceAtMost(maxRemove)
    val candidates = rankPressureUnits(remaining, PressureRanking.STANDARD, playerTeams) { unit, tier ->
        val inPlayerTeam = unit.team() in playerTeams && unit.team() != state.rules.waveTeam
        (includePlayerTeams || !inPlayerTeam) && tier <= tierLimit
    }
    // 保留原版 kill() 和已有分帧逻辑；这里只改变候选查找算法。
    return enqueueUnitKills(candidates)
}

private fun enqueuePressureUnitsWhere(maxRemove: Int, predicate: (MindustryUnit, Int) -> Boolean): Int {
    val remaining = (MAX_PENDING_KILLS - pendingKillQueue.size).coerceAtMost(maxRemove)
    return enqueueUnitKills(rankPressureUnits(remaining, PressureRanking.TRAFFIC, playerTeams(), predicate))
}


private fun trafficOverRatio(trafficMbps: Double, budgetMbps: Double, ratio: Double): Boolean =
    budgetMbps > 0.0 && trafficMbps >= budgetMbps * ratio

private fun cleanupPpsOverload(now: Long, trafficMbps: Double, budgetMbps: Double) {
    lastPpsCleanupAt = now
    recentLeaveTimes.clear()
    continuousLeaveCount = 0

    // 不再拆毁玩家已建造的 scathe 炮台，仅对高发包导弹单位与非辅助 T1-T3 单位执行有上限分帧清理。
    val units = enqueuePressureUnitsWhere(ppsMaxRemovePerPass.coerceAtLeast(1)) { unit, tier ->
        val type = unit.type()
        val name = type.name
        (tier <= 3 && name !in protectedSupportUnitNames) || name in missileLauncherUnitNames
    }
    if (units <= 0) return

    if (!ppsCleanupAnnounced) {
        val announced = safePressureBroadcast("PPS清理") {
            broadcast(
                "[yellow]服务器发包高负载，正在分批清理高负载单位以缓解卡顿；若持续出现玩家超时情况，请适当减少单位数量。"
                    .with()
            )
        }
        if (announced) ppsCleanupAnnounced = true
    }
    logger.info("[压力措施] PPS分批清理：入队单位 $units；上行 ${"%.2f".format(trafficMbps)} Mbps / 预算 ${"%.2f".format(budgetMbps)} Mbps")
}

private fun cleanupSevereTrafficIfNeeded(trafficMbps: Double, budgetMbps: Double, inTransferWindow: Boolean) {
    if (inTransferWindow) return
    if (!trafficOverRatio(trafficMbps, budgetMbps, severeTrafficRatio.coerceAtLeast(1.0))) return
    val now = System.currentTimeMillis()
    if (now - lastSevereTrafficCleanupAt < severeTrafficCleanupCooldownMillis.coerceAtLeast(1_000L)) return

    lastSevereTrafficCleanupAt = now
    val units = enqueuePressureUnitsWhere(severeTrafficMaxRemovePerPass.coerceAtLeast(1)) { unit, tier ->
        tier <= 4 && unit.type().name !in protectedSupportUnitNames
    }
    if (units <= 0) return
    if (!severeTrafficCleanupAnnounced) {
        val announced = safePressureBroadcast("严重上行清理") {
            broadcast("[red]服务器上行压力过高，正在分批清理部分单位以保障流畅；如卡顿持续，请减少单位数量。".with())
        }
        if (announced) severeTrafficCleanupAnnounced = true
    }
    logger.info("[压力措施] 严重上行分批清理：入队单位 $units；上行 ${"%.2f".format(trafficMbps)} Mbps / 预算 ${"%.2f".format(budgetMbps)} Mbps")
}

private fun cleanupTopUnitTypesIfNeeded(level: Int) {
    if (level < 4) return
    val now = System.currentTimeMillis()
    if (now - lastLevel4TopUnitCleanupAt < level4TopUnitCleanupCooldownMillis.coerceAtLeast(1_000L)) return

    val playerTeams = playerTeams()
    val counts = LinkedHashMap<UnitType, Int>()
    Groups.unit.each { unit ->
        if (isPressureUnitCandidate(unit) && unit.type().name !in protectedSupportUnitNames) {
            val type = unit.type()
            counts[type] = (counts[type] ?: 0) + 1
        }
    }
    val topTypes = counts.entries.sortedByDescending { it.value }.take(3)
    if (topTypes.isEmpty()) return

    lastLevel4TopUnitCleanupAt = now
    val topSet = topTypes.map { it.key }.toSet()
    val remaining = (MAX_PENDING_KILLS - pendingKillQueue.size).coerceAtMost(level4TopUnitMaxRemovePerPass.coerceAtLeast(1))
    val selected = rankPressureUnits(remaining, PressureRanking.TOP_TYPES, playerTeams) { unit, _ ->
        unit.type() in topSet
    }
    val removed = enqueueUnitKills(selected)
    if (removed <= 0) return

    val summary = topTypes.joinToString("、") { "${it.key.localizedName}(${it.value})" }
    if (!level4TopCleanupAnnounced) {
        val announced = safePressureBroadcast("等级4前三单位清理") {
            broadcast("[yellow]已分批清理数量排名前三的战斗单位；如卡顿持续，请减少单位数量。".with())
        }
        if (announced) level4TopCleanupAnnounced = true
    }
    logger.info("[压力措施] 清理：$summary；分批入队 $removed 个")
}

/**
 * 记录由压力措施人为抬高的 wavetime（单位：游戏刻），恢复时按哨兵回退并允许轻微帧漂移。
 */
private var artificialWaveTime: Float? = null

private fun pushWaveTimeFloor(floor: Float) {
    if (floor <= 0f) return
    if (state.wavetime >= floor) return
    state.wavetime = floor
    artificialWaveTime = floor
}

private fun restoreWaveTimeFrom(saved: Float) {
    val artificial = artificialWaveTime
    artificialWaveTime = null
    // 允许 2 秒（120 刻）以内的帧递减误差，防止因切规则瞬间扣掉零点几刻导致不恢复。
    if (artificial != null && state.wavetime >= artificial - 120f) {
        state.wavetime = saved.coerceAtLeast(0f)
    }
}

private fun restoreMeasuresAbove(targetLevel: Int): Int {
    val saved = snapshot ?: return 0
    var restoredProcessors = 0

    if (targetLevel < 3 && activeLevel >= 3) {
        restoredProcessors = restoreLogicProcessors()
        setDisableWorldProcessorsRule(saved.disableWorldProcessors)
        level3SustainedPasses = 0
    }

    if (targetLevel < 2 && activeLevel >= 2) {
        setWaveTimerRule(saved.waveTimer)
        setWaveSendingRule(saved.waveSending)
        setUnitCapRule(saved.unitCap)
        setDisableUnitCapRule(saved.disableUnitCap)
        restoreWaveTimeFrom(saved.wavetime)
    }

    return restoredProcessors
}

private fun maxTierForLevel(level: Int): Int = when (level.coerceIn(1, 4)) {
    1 -> level1MaxUnitTier
    2 -> level2MaxUnitTier
    3 -> level3MaxUnitTier
    else -> level4MaxUnitTier
}.coerceIn(1, 5)

private fun flushPendingCleanup(force: Boolean = false): Boolean {
    if (pendingBulletCleanupCount <= 0 &&
        pendingUnitCleanupCount <= 0 && pendingProcessorDisableCount <= 0
    ) return true
    val now = System.currentTimeMillis()
    val cooldown = cleanupBroadcastCooldownMillis.coerceAtLeast(5_000L)
    if (!force && lastCleanupLogAt > 0L && now - lastCleanupLogAt < cooldown) return false

    val level = pendingUnitCleanupLevel.coerceIn(1, 4)
    val actions = mutableListOf<String>()
    if (pendingBulletCleanupCount > 0) actions += "清理子弹${pendingBulletCleanupCount}发"
    if (pendingUnitCleanupCount > 0) {
        actions += "分批清理T${maxTierForLevel(level)}及以下压力单位${pendingUnitCleanupCount}个"
    }
    if (pendingProcessorDisableCount > 0) actions += "关闭逻辑处理器${pendingProcessorDisableCount}个"
    logger.info("[压力措施] 普通压力清理：level=$level ${actions.joinToString("、")}")
    pendingBulletCleanupCount = 0
    pendingUnitCleanupCount = 0
    pendingProcessorDisableCount = 0
    pendingUnitCleanupLevel = 0
    lastCleanupLogAt = now
    return true
}

private fun recordCleanup(level: Int, bullets: Int, units: Int, processors: Int) {
    if (bullets <= 0 && units <= 0 && processors <= 0) return
    pendingBulletCleanupCount += bullets.coerceAtLeast(0)
    pendingUnitCleanupCount += units.coerceAtLeast(0)
    pendingProcessorDisableCount += processors.coerceAtLeast(0)
    pendingUnitCleanupLevel = maxOf(pendingUnitCleanupLevel, level.coerceIn(1, 4))
    flushPendingCleanup()
}

private fun clearPendingCleanup() {
    pendingBulletCleanupCount = 0
    pendingUnitCleanupCount = 0
    pendingProcessorDisableCount = 0
    pendingUnitCleanupLevel = 0
}

private fun pressureLevelName(level: Int): String = when (level.coerceIn(1, 4)) {
    1 -> "L1"
    2 -> "L2"
    3 -> "L3"
    else -> "L4"
}

private fun applyLevel(level: Int, reason: String) {
    if (level <= 0) return
    ensureSnapshot()
    val previousLevel = activeLevel
    val restoredProcessors = restoreMeasuresAbove(level)

    var bullets = 0
    var units = 0
    var processors = 0

    if (level >= 1) {
        setFireRule(false)
        bullets = clearBulletsForLevel(level)
    }
    if (level >= 2) {
        if (wavePauseEnabled) {
            setWaveTimerRule(false)
            setWaveSendingRule(false)
            pushWaveTimeFloor(60f * 30f)
        } else {
            restoreWaveRules()
        }
    }
    if (level >= 3) {
        level3SustainedPasses++
        setDisableWorldProcessorsRule(true)
        processors = disableLogicProcessorsForLevel(level)
    } else {
        level3SustainedPasses = 0
    }

    units = when (level) {
        1 -> removePressureUnits(level1RemovePerPass, includePlayerTeams = false, maxTier = level1MaxUnitTier)
        2 -> removePressureUnits(level2RemovePerPass, includePlayerTeams = false, maxTier = level2MaxUnitTier)
        3 -> removePressureUnits(level3RemovePerPass, includePlayerTeams = true, maxTier = level3MaxUnitTier)
        else -> removePressureUnits(level4RemovePerPass, includePlayerTeams = true, maxTier = level4MaxUnitTier)
    }

    val reEnteringLevel4 = level >= 4 && previousLevel < 4
    if (reEnteringLevel4 || level > announcedLevel) {
        flushPendingCleanup(force = true)
        val broadcasted = safePressureBroadcast("进入等级$level") {
            broadcast(
                ("[yellow]服务器负载过高（{reason}），已自动开启[white]{level}[yellow]性能保护：临时暂停部分玩法并分批清理压力单位，以缓解卡顿。请适当减少单位数量，帮助服务器恢复流畅。").with(
                    "level" to pressureLevelName(level),
                    "reason" to reason,
                )
            )
        }
        if (broadcasted) {
            announcedLevel = level
        } else {
            recordCleanup(level, bullets, units, processors)
        }
    } else {
        recordCleanup(level, bullets, units, processors)
    }

    if (previousLevel > level) {
        if (restoredProcessors > 0) {
            safePressureBroadcast("降档恢复处理器") {
                broadcast("[green]服务器压力降低，恢复部分处理器功能。".with())
            }
        } else {
            logger.info("[压力措施] 压力等级降至 $level")
        }
    }
    flushPendingCleanup()
    activeLevel = level
}

private fun restoreWaveRules() {
    snapshot?.let {
        setWaveTimerRule(it.waveTimer)
        setWaveSendingRule(it.waveSending)
        restoreWaveTimeFrom(it.wavetime)
    }
}

private fun restorePressureRules(reason: String = "压力恢复", silent: Boolean = false) {
    clearPendingKills()
    if (silent) clearPendingCleanup() else flushPendingCleanup(force = true)
    if (snapshot == null && activeLevel <= 0 && !mayHaveDisabledLogicPositions) return
    restoreLogicProcessors()
    snapshot?.let {
        setFireRule(it.fire)
        restoreWaveRules()
        setUnitCapRule(it.unitCap)
        setDisableUnitCapRule(it.disableUnitCap)
        setDisableWorldProcessorsRule(it.disableWorldProcessors)
    }
    snapshot = null
    activeLevel = 0
    level3SustainedPasses = 0
    level4Samples = 0
    lowTpsSinceMillis = 0L
    lastCleanupLogAt = 0L
    logger.info("[压力措施] 压力规则恢复：$reason")
    if (!silent && !roundRecoveryAnnounced) {
        val recovered = safePressureBroadcast("恢复") {
            broadcast("[green]服务器压力已恢复正常，性能保护已自动解除。".with())
        }
        if (recovered) roundRecoveryAnnounced = true
    }
}

private var lastRestoreRequestVersion = 0L

private fun checkExternalRestoreRequest() {
    val version = with(perfGuard) { pressureRestoreRequestVersion() }
    if (version == lastRestoreRequestVersion) return
    lastRestoreRequestVersion = version
    restorePressureRules("性能优化状态被手动恢复")
    lowTpsSinceMillis = 0L
    level4Samples = 0
}

fun setGamePaused(paused: Boolean, reason: String = "手动操作", operator: String = "系统") {
    if (paused) {
        if (!state.isPaused) {
            state.set(GameState.State.paused)
            safePressureBroadcast("暂停游戏") {
                broadcast("[yellow]{operator} 已暂停当前游戏：{reason}".with("operator" to operator, "reason" to reason))
            }
        }
    } else {
        if (state.isPaused) {
            state.set(GameState.State.playing)
            safePressureBroadcast("手动恢复游戏") {
                broadcast("[green]{operator} 已恢复当前游戏：{reason}".with("operator" to operator, "reason" to reason))
            }
        }
    }
}

private suspend fun forceChangeMapFallback(): Boolean {
    if (forceMapInProgress) return false
    forceMapInProgress = true
    try {
        val maps = MapRegistry.searchMaps().filter { it != MapManager.current }
        val next = maps.randomOrNull()
        if (next == null) {
            safePressureBroadcast("兜底换图无地图") {
                broadcast("[red]服务器持续严重卡顿，但未找到可切换的地图。".with())
            }
            return false
        }
        safePressureBroadcast("开始兜底换图") {
            broadcast("[red]服务器持续严重卡顿，疑似炸服图，将切换地图：[white]{map.name}[]（[yellow]{map.id}[]）".with("map" to next))
        }
        withContext(Dispatchers.IO) {
            runCatching { MdtStorage.setSetting(FORCE_MAP_BYPASS_KEY, "true") }
        }
        val ok = try {
            MapManager.loadMapSync(next)
        } finally {
            withContext(Dispatchers.IO) {
                runCatching { MdtStorage.setSetting(FORCE_MAP_BYPASS_KEY, null) }
            }
        }
        if (ok) {
            restorePressureRules("兜底换图完成", silent = true)
            safePressureBroadcast("兜底换图完成") {
                broadcast("[green]地图切换完成".with())
            }
        }
        return ok
    } finally {
        forceMapInProgress = false
    }
}

private suspend fun handleLevel4() {
    level4Samples++
    if (lowTpsSinceMillis <= 0L || System.currentTimeMillis() - lowTpsSinceMillis < extremeLowTpsMillis.coerceAtLeast(60_000L)) {
        return
    }
    if (!forceMapInProgress) {
        forceChangeMapFallback()
    }
}

private fun updateExtremeTpsTimer(currentTps: Int, averageTps: Double) {
    if (currentTps < 5 && averageTps < 5.0) {
        if (lowTpsSinceMillis <= 0L) lowTpsSinceMillis = System.currentTimeMillis()
    } else {
        lowTpsSinceMillis = 0L
    }
}

private suspend fun tickActions() {
    checkExternalRestoreRequest()
    val modeNow = with(perfGuard) { performanceMode() }
    if (modeNow == "off") {
        restorePressureRules("性能优化关闭", silent = true)
        level4Samples = 0
        lowTpsSinceMillis = 0L
        return
    }

    val s = with(pressure) { currentPressure() }
    if (System.currentTimeMillis() - s.updatedAtMillis > stalePressureSnapshotMillis.coerceAtLeast(5_000L)) {
        restorePressureRules("压力判断快照已过期", silent = true)
        level4Samples = 0
        lowTpsSinceMillis = 0L
        return
    }
    if (s.mode == "off") {
        restorePressureRules("性能优化关闭", silent = true)
        level4Samples = 0
        lowTpsSinceMillis = 0L
        return
    }

    val trafficMbps = maxOf(s.currentSyncTrafficMbps, s.averageSyncTrafficMbps)
    if (s.trafficLevel >= 3) {
        cleanupSevereTrafficIfNeeded(trafficMbps, s.trafficBudgetMbps, s.inTransferWindow)
    }

    if (s.level <= 0) {
        lowTpsSinceMillis = 0L
        level4Samples = 0
        restorePressureRules("TPS/游戏同步上行恢复")
        return
    }

    applyLevel(s.level, s.reason)
    cleanupTopUnitTypesIfNeeded(s.level)
    updateExtremeTpsTimer(s.currentTps, s.averageTps)
    if (s.level >= 4) handleLevel4() else {
        level4Samples = 0
        if (s.averageTps >= 5.0) lowTpsSinceMillis = 0L
    }
}

private suspend fun startPauseVote(starter: Player, paused: Boolean): Boolean {
    val desc = if (paused) "暂停当前游戏" else "继续当前游戏"
    val event = VoteEvent(
        thisScript,
        starter,
        voteDesc = desc.with(),
        extDesc = if (paused)
            "[yellow]通过后会将当前游戏状态切换为暂停。"
        else
            "[yellow]通过后会从暂停状态恢复。",
        supportSingle = true,
    )
    if (!event.awaitResult()) return false
    setGamePaused(paused, "投票通过", starter.name)
    return true
}

private fun setWavePauseEnabled(enabled: Boolean, operator: String) {
    if (wavePauseEnabled == enabled) {
        safePressureBroadcast("出波暂停开关") {
            broadcast("[yellow]压力出波暂停已处于${if (enabled) "开启" else "关闭"}状态，无需重复操作。".with())
        }
        return
    }
    wavePauseEnabled = enabled
    if (!enabled) restoreWaveRules()
    logger.info("[压力措施] 出波暂停被 $operator 切换为${if (enabled) "开启" else "关闭"}")
    safePressureBroadcast("出波暂停开关") {
        if (enabled)
            broadcast("[green]压力出波暂停已开启：L2及以上将自动暂停出波。".with())
        else
            broadcast("[yellow]压力出波暂停已关闭：压力期间不再自动暂停出波。".with())
    }
}

private suspend fun startWavePauseVote(starter: Player, enabled: Boolean): Boolean {
    val event = VoteEvent(
        thisScript,
        starter,
        voteDesc = (if (enabled) "[green]开启压力出波暂停" else "[yellow]关闭压力出波暂停").with(),
        extDesc = if (enabled)
            "[yellow]通过后压力系统在L2及以上将自动暂停出波。"
        else
            "[yellow]通过后压力系统不再因负载暂停出波，当前已暂停的波次会立即恢复。",
        supportSingle = true,
    )
    if (!event.awaitResult()) return false
    setWavePauseEnabled(enabled, "投票通过")
    return true
}

listen<EventType.PlayerLeave> {
    if (with(perfGuard) { performanceMode() } == "off") return@listen

    val now = System.currentTimeMillis()
    val window = ppsWindowMillis.coerceAtLeast(500L)
    while (recentLeaveTimes.isNotEmpty() && now - recentLeaveTimes.first() > window) {
        recentLeaveTimes.removeFirst()
    }
    recentLeaveTimes.addLast(now)

    continuousLeaveCount = if (lastLeaveAt > 0L && now - lastLeaveAt <= window) continuousLeaveCount + 1 else 1
    lastLeaveAt = now

    if (now - lastPpsCleanupAt < ppsCleanupCooldownMillis.coerceAtLeast(1_000L)) return@listen
    val s = with(pressure) { currentPressure() }
    if (now - s.updatedAtMillis > stalePressureSnapshotMillis.coerceAtLeast(5_000L)) return@listen
    // 传输窗口期内禁止因世界流或重同步触发 PPS 清理。
    if (s.inTransferWindow) return@listen
    val trafficMbps = maxOf(s.currentSyncTrafficMbps, s.averageSyncTrafficMbps)
    val ratio = ppsTrafficRatio.coerceIn(0.5, 10.0)
    val trulyHighTraffic = trafficOverRatio(trafficMbps, s.trafficBudgetMbps, ratio) &&
        (s.congestedConnections >= 1 || s.averageSyncTrafficMbps >= s.trafficBudgetMbps * ratio)
    if (!trulyHighTraffic) return@listen
    if (recentLeaveTimes.size >= ppsMinLeaves.coerceAtLeast(1) ||
        continuousLeaveCount >= ppsContinuousLeaves.coerceAtLeast(1)
    ) {
        cleanupPpsOverload(now, trafficMbps, s.trafficBudgetMbps)
    }
}

private fun resetRoundState() {
    clearPendingKills()
    snapshot = null
    artificialWaveTime = null
    activeLevel = 0
    announcedLevel = 0
    level3SustainedPasses = 0
    roundRecoveryAnnounced = false
    ppsCleanupAnnounced = false
    severeTrafficCleanupAnnounced = false
    level4TopCleanupAnnounced = false
    level4Samples = 0
    recentLeaveTimes.clear()
    continuousLeaveCount = 0
    lastLeaveAt = 0L
    lowTpsSinceMillis = 0L
    clearPendingCleanup()
    lastCleanupLogAt = 0L
    saveDisabledLogicPositions(emptySet())
}

listen<EventType.WorldLoadEvent> { resetRoundState() }
listen<EventType.ResetEvent> { resetRoundState() }

onDisable {
    restorePressureRules("脚本卸载", silent = true)
}

onEnable {
    disabledLogicPositionsCache = null
    clearPendingKills()
    launch(Dispatchers.IO) {
        val loaded = runCatching {
            MdtStorage.getSetting(DISABLED_LOGIC_POSITIONS_KEY)
                .orEmpty()
                .split(',')
                .mapNotNull { it.trim().toIntOrNull() }
                .toMutableSet()
        }.onFailure {
            logger.warning("读取压力系统已关闭处理器记录失败：${it.message}")
        }.getOrDefault(mutableSetOf())
        withContext(Dispatchers.game) {
            if (disabledLogicPositionsCache == null) {
                disabledLogicPositionsCache = loaded
                mayHaveDisabledLogicPositions = loaded.isNotEmpty()
            }
        }
    }

    // 分帧单位清理执行协程：将大批量击杀摊薄到多个短批次，避免 TCP unitDeath 包风暴。
    launch(Dispatchers.game) {
        while (true) {
            delay(unitKillBatchIntervalMillis.coerceIn(50L, 1_000L))
            if (pendingKillQueue.isNotEmpty()) {
                try {
                    drainPendingKillsBatch()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.warning("分帧清理单位异常：${e.message}")
                }
            }
        }
    }

    launch(Dispatchers.game) {
        while (true) {
            delay(Duration.ofMillis(actionIntervalMillis.coerceAtLeast(1000L)).toMillis())
            try {
                tickActions()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                val now = System.currentTimeMillis()
                if (now - lastActionErrorLogMillis >= 30_000L) {
                    lastActionErrorLogMillis = now
                    logger.warning("服务器压力措施执行异常，下一轮将继续：${e.message}")
                }
            }
        }
    }

    val script = this
    VoteEvent.VoteCommands += CommandInfo(script, "pause", "[yellow]暂停当前游戏[gray]（需50%同意）") {
        aliases = listOf("暂停", "pausegame")
        permission = "wayzer.vote.gamepause"
        body {
            startPauseVote(player!!, true)
        }
    }
    VoteEvent.VoteCommands += CommandInfo(script, "resume", "[yellow]继续当前游戏[gray]（需50%同意）") {
        aliases = listOf("继续", "unpause", "continue")
        permission = "wayzer.vote.gamepause"
        body {
            startPauseVote(player!!, false)
        }
    }
    VoteEvent.VoteCommands += CommandInfo(script, "wavepauseoff", "[yellow]关闭压力出波暂停[gray]（需50%同意）") {
        aliases = listOf("关出波暂停")
        permission = "wayzer.vote.wavepause"
        body {
            startWavePauseVote(player!!, false)
        }
    }
    VoteEvent.VoteCommands += CommandInfo(script, "wavepauseon", "[yellow]开启压力出波暂停[gray]（需50%同意）") {
        aliases = listOf("开出波暂停")
        permission = "wayzer.vote.wavepause"
        body {
            startWavePauseVote(player!!, true)
        }
    }
}

command("gamepause", "暂停/继续当前游戏") {
    usage = "<on|off|status>"
    aliases = listOf("pausegame", "pause", "resume")
    body {
        val op = arg.getOrNull(0)?.lowercase() ?: "status"
        when (op) {
            "status", "状态" -> reply(
                (if (state.isPaused) "[yellow]当前游戏：已暂停" else "[green]当前游戏：运行中")
                    .with()
            )
            "on", "true", "1", "pause", "暂停" -> {
                if (!canManagePause(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以直接暂停游戏。".with())
                setGamePaused(true, "管理员指令", player?.name ?: "控制台")
            }
            "off", "false", "0", "resume", "continue", "继续" -> {
                if (!canManagePause(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以直接继续游戏。".with())
                setGamePaused(false, "管理员指令", player?.name ?: "控制台")
            }
            else -> replyUsage()
        }
    }
}

command("wavepause", "启停压力系统出波暂停") {
    usage = "<on|off|status>"
    aliases = listOf("出波暂停")
    body {
        val op = arg.getOrNull(0)?.lowercase()
        when (op) {
            "status", "状态" -> reply(
                (if (wavePauseEnabled) "[green]当前压力出波暂停：已开启（默认）" else "[yellow]当前压力出波暂停：已关闭")
                    .with()
            )
            "on", "true", "1", "开", "开启" -> {
                if (!canManagePause(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以开启出波暂停。".with())
                setWavePauseEnabled(true, player?.name ?: "控制台")
            }
            "off", "false", "0", "关", "关闭" -> {
                if (!canManagePause(player)) returnReply("[red]权限不足：只有 3+级、4级/admin 或控制台可以关闭出波暂停。".with())
                setWavePauseEnabled(false, player?.name ?: "控制台")
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("wayzer.vote.gamepause")
PermissionApi.registerDefault("wayzer.vote.wavepause")
