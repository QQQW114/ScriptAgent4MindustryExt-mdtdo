@file:Depends("wayzer/user/ext/skills", "技能系统核心")

package wayzer.user.ext

import arc.graphics.Color
import arc.math.Mathf
import arc.math.geom.Vec2
import coreMindustry.lib.game
import kotlinx.coroutines.*
import mindustry.Vars
import mindustry.ai.types.HugAI
import mindustry.ai.types.MissileAI
import mindustry.content.Blocks
import mindustry.content.Fx
import mindustry.content.Items
import mindustry.content.Liquids
import mindustry.content.StatusEffects
import mindustry.content.UnitTypes
import mindustry.entities.Damage
import mindustry.entities.Units
import mindustry.entities.bullet.BulletType
import mindustry.entities.bullet.ContinuousBulletType
import mindustry.entities.bullet.EmpBulletType
import mindustry.entities.bullet.LaserBulletType
import mindustry.entities.bullet.PointLaserBulletType
import mindustry.entities.bullet.SapBulletType
import mindustry.entities.bullet.ShrapnelBulletType
import mindustry.game.EventType
import mindustry.game.MapObjectives
import mindustry.game.Team
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.gen.Unit as MindustryUnit
import mindustry.graphics.Layer
import mindustry.logic.LMarkerControl
import mindustry.net.NetConnection
import mindustry.type.Item
import mindustry.type.Liquid
import mindustry.type.UnitType
import mindustry.world.Block
import mindustry.world.blocks.defense.turrets.ItemTurret
import mindustry.world.blocks.defense.turrets.LiquidTurret
import mindustry.world.blocks.defense.turrets.PowerTurret
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.max
import kotlin.random.Random

private val skillsCore = contextScript<wayzer.user.ext.Skills>()

private val maxActiveScriptUnits by config.key(48, "抽奖特化单位全场同时存在上限")
private val maxPlayerScriptUnits by config.key(12, "抽奖特化单位单玩家同时存在上限")

enum class ModuleTier(val code: String, val label: String, val colorTag: String) {
    COMMON("common", "普通", "[white]"),
    EPIC("epic", "史诗", "[purple]"),
    LEGENDARY("legendary", "传说", "[gold]"),
}

enum class ModuleKind(val label: String) {
    ABILITY("能力"),
    WEAPON("武器"),
}

data class ModuleInfo(
    val id: String,
    val name: String,
    val tier: ModuleTier,
    val kind: ModuleKind,
    val shortTag: String,
    val roleDesc: String,
    val desc: String,
    val needsScript: Boolean,
)

data class SignaturePresetInfo(
    val id: String,
    val name: String,
    val unitId: String,
    val unitCnName: String,
    val tier: Int,
    val moduleIds: List<String>,
    val moduleNames: List<String>,
    val abilityNames: List<String>,
    val weaponNames: List<String>,
    val timedSeconds: Int,
    val summary: String,
)

data class UnitSpawnOutcome(
    val spawned: Boolean,
    val capFallback: Boolean,
    val displayName: String,
    val unitId: String,
    val unitCnName: String,
    val tier: Int,
    val isSignature: Boolean,
    val moduleNames: List<String>,
    val abilityNames: List<String>,
    val weaponNames: List<String>,
    val timedSeconds: Int,
    val detailText: String,
)

data class InstantEffectOutcome(
    val applied: Boolean,
    val displayName: String,
    val detailText: String,
)

data class UnitPlanPreview(
    val token: String,
    val unitId: String,
    val tier: Int,
    val displayName: String,
    val unitCnName: String,
    val isSignature: Boolean,
    val moduleNames: List<String>,
    val abilityNames: List<String>,
    val weaponNames: List<String>,
    val timedSeconds: Int,
    val detailText: String,
)

private enum class RolePool {
    ASSAULT_HEAVY,
    SIEGE_ARTILLERY,
    PRECISION_BEAM,
    MISSILE_BARRAGE,
    EW_SUPPRESS,
    ENGINEER_BUILD,
    MEDIC_UNIT,
    MEDIC_BUILD,
    SHIELD_BASTION,
    PAYLOAD_CARRIER,
    NEOPLASM_BIO,
    SAP_ARACHNID,
    UNARMED_BODY,
}

private enum class ChassisPool {
    AIR,
    NAVAL,
    HEAVY_GROUND,
    BOOST_MECH,
    LEGS,
    CRAWLER,
}

private enum class BioRegenAffinity(val weight: Float) {
    CORE(3.0f),
    SHARED(0.85f),
    NONE(0f),
}

private enum class AuxGunStyle {
    BEAM,
    ARTILLERY,
    HEAVY,
    FLAK,
}

private data class PoolUnitSpec(
    val id: String,
    val cnName: String,
    val tier: Int,
    val chassisPool: ChassisPool,
    val roles: Set<RolePool>,
    val bioRegenTier: BioRegenAffinity = BioRegenAffinity.NONE,
    val auxStyle: AuxGunStyle = AuxGunStyle.HEAVY,
    val canTargetAir: Boolean = true,
) {
    val isNaval: Boolean get() = chassisPool == ChassisPool.NAVAL
    val isUnarmed: Boolean get() = RolePool.UNARMED_BODY in roles
    val isCrushingTank: Boolean get() = id == "vanquish" || id == "conquer"
}

private data class ModuleRuntimeContext(
    val state: TrackedScriptUnit,
    val unit: MindustryUnit,
    val now: Long,
    val cooldowns: MutableMap<String, Long>,
)

private data class ModuleDef(
    val info: ModuleInfo,
    val family: String? = null,
    val weightProvider: (PoolUnitSpec) -> Float = { 1.0f },
    val eligible: (PoolUnitSpec, UnitType) -> Boolean,
    val onTick: ((ModuleRuntimeContext) -> Unit)? = null,
)

private data class SignaturePresetDef(
    val id: String,
    val name: String,
    val unitId: String,
    val tier: Int,
    val moduleIds: List<String>,
    val timedSeconds: Int,
    val summary: String,
    val shortLabel: String,
    val b29ExtraThick: Boolean = false,
)

private data class PlannedBuild(
    val unitSpec: PoolUnitSpec,
    val unitType: UnitType,
    val modules: List<ModuleInfo>,
    val displayName: String,
    val shortLabel: String,
    val isSignature: Boolean,
    val signatureId: String?,
    val timedSeconds: Int,
    val b29ExtraThick: Boolean,
    val capFallback: Boolean,
)

private data class UnitVisualRig(
    val themeColor: Color,
    val outerRingId: Int,
    val innerRingId: Int = -1,
    val textureAuraId: Int = -1,
    val arcMarkerId: Int = -1,
    val lightId: Int = -1,
    val minimapId: Int = -1,
    var shieldFlashId: Int = -1,
    var shieldFlashExpireAt: Long = 0L,
    var outerAngle: Float = 0f,
    var innerAngle: Float = 0f,
    var textureAngle: Float = 0f,
    var lastMarkerX: Float = Float.NaN,
    var lastMarkerY: Float = Float.NaN,
    var lastLightX: Float = Float.NaN,
    var lastLightY: Float = Float.NaN,
    var lastMinimapX: Float = Float.NaN,
    var lastMinimapY: Float = Float.NaN,
    var lastRotAt: Long = 0L,
    var lastArcAt: Long = 0L,
    var lastArcPulseAt: Long = 0L,
    var lastArcProgress: Float = -1f,
    var lastArcStartDeg: Float = 90f,
    var lastArcEndDeg: Float = 450f,
    var lastArcPulseToggle: Boolean = false,
    val syncedViewers: MutableSet<Int> = HashSet(),
)

private data class TrackedScriptUnit(
    val unitId: Int,
    val unit: MindustryUnit,
    val ownerUid: String,
    val tier: Int,
    val unitSpec: PoolUnitSpec,
    val displayName: String,
    val shortLabel: String,
    val isSignature: Boolean,
    val signatureId: String?,
    val activeModules: List<ModuleDef>,
    val moduleIds: Set<String>,
    val labelId: Int,
    val timedSeconds: Int,
    val expireAtMillis: Long,
    val visualRig: UnitVisualRig,
    val moduleCooldowns: MutableMap<String, Long> = HashMap(),
    var lastCountdownAnnounced: Int,
    var nextLabelRefreshAt: Long = 0L,
    var lastLabelX: Float = Float.NaN,
    var lastLabelY: Float = Float.NaN,
    var lastLabelText: String = "",
    var lastLabelSentAt: Long = 0L,
    var nextAuraAt: Long = 0L,
    var nextNavalTrailAt: Long = 0L,
    var navalTrailToggle: Boolean = false,
    var nextBioTeamHealAt: Long = 0L,
    var nextNukeReadyAt: Long = 0L,
    var nextNukeAuraAt: Long = 0L,
    var lastNukeWarnAt: Long = 0L,
    var lastFinalVortexAt: Long = 0L,
)

private data class StoredUnitPreview(
    val token: String,
    val ownerUid: String,
    val tier: Int,
    val plan: PlannedBuild,
    val expireAtMillis: Long,
)

private data class SpawnedChildState(
    val unitId: Int,
    val unit: MindustryUnit,
    val parentUnitId: Int,
    val expireAtMillis: Long,
)

private data class ChaosGunState(
    val playerUuid: String,
    val expireAtMillis: Long,
    var lastAuraAt: Long = 0L,
    var nextShotAt: Long = 0L,
    var auraToggle: Boolean = false,
)

private data class ChaosBulletEntry(
    val bullet: BulletType,
    val damage: Float,
    val velScl: Float,
    val lifeScl: Float,
    val color: Color,
)

private data class TargetAim(
    val angle: Float,
    val dist: Float,
    val tx: Float,
    val ty: Float,
    val targetFlying: Boolean,
    val targetUnit: MindustryUnit?,
)

// 有效颜色调色板
private val colorT3Cyan = Color.valueOf("66e0ff")
private val colorT4Purple = Color.valueOf("d082ff")
private val colorT5Gold = Color.valueOf("ffd45c")
private val colorShieldCyan = Color.valueOf("7fd8ff")
private val colorHealGreen = Color.valueOf("84f491")
private val colorStormBlue = Color.valueOf("82c8ff")
private val colorMissileOrange = Color.valueOf("ff9f5a")
private val colorNukeExplosion = Color.valueOf("ff9575")
private val colorNukeReadyOrange = Color.valueOf("ff884d")
private val colorNukeReadyPurple = Color.valueOf("d86cff")
private val colorNavalGold = Color.valueOf("ffe27a")
private val colorChaosPurple = Color.valueOf("c97aff")
private val colorNeoplasm = Color.valueOf("c6e85a")
private val colorSapPurple = Color.valueOf("bf92f9")
private val colorCryoBlue = Color.valueOf("8ce8ff")
private val colorFlameRed = Color.valueOf("ff7b47")
private val colorOilDark = Color.valueOf("504b48")

// ===== 32 种主力单位全量注册表 =====

private val unitPool: List<PoolUnitSpec> = listOf(
    // T3 (11)
    PoolUnitSpec("fortress", "堡垒", 3, ChassisPool.HEAVY_GROUND, setOf(RolePool.SIEGE_ARTILLERY, RolePool.ASSAULT_HEAVY), BioRegenAffinity.NONE, AuxGunStyle.ARTILLERY, canTargetAir = false),
    PoolUnitSpec("quasar", "耀星", 3, ChassisPool.BOOST_MECH, setOf(RolePool.SHIELD_BASTION, RolePool.PRECISION_BEAM, RolePool.ENGINEER_BUILD, RolePool.MEDIC_BUILD), BioRegenAffinity.NONE, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("spiroct", "血蛭", 3, ChassisPool.LEGS, setOf(RolePool.SAP_ARACHNID, RolePool.ASSAULT_HEAVY), BioRegenAffinity.CORE, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("zenith", "苍穹", 3, ChassisPool.AIR, setOf(RolePool.MISSILE_BARRAGE, RolePool.ASSAULT_HEAVY), BioRegenAffinity.NONE, AuxGunStyle.FLAK, canTargetAir = true),
    PoolUnitSpec("mega", "巨像", 3, ChassisPool.AIR, setOf(RolePool.ENGINEER_BUILD, RolePool.MEDIC_BUILD, RolePool.PAYLOAD_CARRIER), BioRegenAffinity.NONE, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("bryde", "戟鲸", 3, ChassisPool.NAVAL, setOf(RolePool.SIEGE_ARTILLERY, RolePool.SHIELD_BASTION, RolePool.MISSILE_BARRAGE), BioRegenAffinity.NONE, AuxGunStyle.ARTILLERY, canTargetAir = true),
    PoolUnitSpec("cyerce", "江豚", 3, ChassisPool.NAVAL, setOf(RolePool.MEDIC_UNIT, RolePool.MEDIC_BUILD, RolePool.ENGINEER_BUILD), BioRegenAffinity.SHARED, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("precept", "准绳", 3, ChassisPool.HEAVY_GROUND, setOf(RolePool.ASSAULT_HEAVY, RolePool.SIEGE_ARTILLERY), BioRegenAffinity.NONE, AuxGunStyle.HEAVY, canTargetAir = true),
    PoolUnitSpec("anthicus", "天灾", 3, ChassisPool.LEGS, setOf(RolePool.MISSILE_BARRAGE, RolePool.SIEGE_ARTILLERY), BioRegenAffinity.NONE, AuxGunStyle.ARTILLERY, canTargetAir = true),
    PoolUnitSpec("obviate", "消散", 3, ChassisPool.AIR, setOf(RolePool.EW_SUPPRESS, RolePool.ASSAULT_HEAVY), BioRegenAffinity.NONE, AuxGunStyle.FLAK, canTargetAir = true),
    PoolUnitSpec("renale", "瘤蠕虫", 3, ChassisPool.CRAWLER, setOf(RolePool.NEOPLASM_BIO, RolePool.UNARMED_BODY), BioRegenAffinity.CORE, AuxGunStyle.ARTILLERY, canTargetAir = false),

    // T4 (10)
    PoolUnitSpec("scepter", "权杖", 4, ChassisPool.HEAVY_GROUND, setOf(RolePool.ASSAULT_HEAVY, RolePool.SHIELD_BASTION, RolePool.EW_SUPPRESS), BioRegenAffinity.SHARED, AuxGunStyle.HEAVY, canTargetAir = true),
    PoolUnitSpec("vela", "灾星", 4, ChassisPool.BOOST_MECH, setOf(RolePool.PRECISION_BEAM, RolePool.MEDIC_UNIT, RolePool.MEDIC_BUILD, RolePool.ENGINEER_BUILD), BioRegenAffinity.SHARED, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("arkyid", "毒蛊", 4, ChassisPool.LEGS, setOf(RolePool.SAP_ARACHNID, RolePool.SIEGE_ARTILLERY), BioRegenAffinity.CORE, AuxGunStyle.ARTILLERY, canTargetAir = true),
    PoolUnitSpec("antumbra", "月影", 4, ChassisPool.AIR, setOf(RolePool.MISSILE_BARRAGE, RolePool.ASSAULT_HEAVY), BioRegenAffinity.NONE, AuxGunStyle.FLAK, canTargetAir = true),
    PoolUnitSpec("quad", "雷霆", 4, ChassisPool.AIR, setOf(RolePool.SIEGE_ARTILLERY, RolePool.ENGINEER_BUILD, RolePool.MEDIC_BUILD, RolePool.PAYLOAD_CARRIER), BioRegenAffinity.NONE, AuxGunStyle.ARTILLERY, canTargetAir = false),
    PoolUnitSpec("sei", "蛟龙", 4, ChassisPool.NAVAL, setOf(RolePool.MISSILE_BARRAGE, RolePool.ASSAULT_HEAVY), BioRegenAffinity.NONE, AuxGunStyle.ARTILLERY, canTargetAir = true),
    PoolUnitSpec("aegires", "玄武", 4, ChassisPool.NAVAL, setOf(RolePool.EW_SUPPRESS, RolePool.SHIELD_BASTION, RolePool.MEDIC_UNIT, RolePool.MEDIC_BUILD, RolePool.ENGINEER_BUILD), BioRegenAffinity.SHARED, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("vanquish", "征服", 4, ChassisPool.HEAVY_GROUND, setOf(RolePool.ASSAULT_HEAVY, RolePool.SIEGE_ARTILLERY), BioRegenAffinity.SHARED, AuxGunStyle.HEAVY, canTargetAir = true),
    PoolUnitSpec("tecta", "天理", 4, ChassisPool.LEGS, setOf(RolePool.SHIELD_BASTION, RolePool.MISSILE_BARRAGE), BioRegenAffinity.SHARED, AuxGunStyle.ARTILLERY, canTargetAir = true),
    PoolUnitSpec("quell", "遏止", 4, ChassisPool.AIR, setOf(RolePool.EW_SUPPRESS, RolePool.MISSILE_BARRAGE, RolePool.PAYLOAD_CARRIER), BioRegenAffinity.NONE, AuxGunStyle.FLAK, canTargetAir = false),

    // T5 (11)
    PoolUnitSpec("reign", "王座", 5, ChassisPool.HEAVY_GROUND, setOf(RolePool.ASSAULT_HEAVY), BioRegenAffinity.SHARED, AuxGunStyle.HEAVY, canTargetAir = true),
    PoolUnitSpec("corvus", "死星", 5, ChassisPool.LEGS, setOf(RolePool.PRECISION_BEAM, RolePool.MEDIC_BUILD), BioRegenAffinity.NONE, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("toxopid", "天蝎", 5, ChassisPool.LEGS, setOf(RolePool.SAP_ARACHNID, RolePool.SIEGE_ARTILLERY, RolePool.ASSAULT_HEAVY), BioRegenAffinity.CORE, AuxGunStyle.ARTILLERY, canTargetAir = true),
    PoolUnitSpec("eclipse", "日蚀", 5, ChassisPool.AIR, setOf(RolePool.ASSAULT_HEAVY, RolePool.PRECISION_BEAM), BioRegenAffinity.NONE, AuxGunStyle.FLAK, canTargetAir = true),
    PoolUnitSpec("oct", "要塞", 5, ChassisPool.AIR, setOf(RolePool.SHIELD_BASTION, RolePool.MEDIC_UNIT, RolePool.ENGINEER_BUILD, RolePool.PAYLOAD_CARRIER, RolePool.UNARMED_BODY), BioRegenAffinity.SHARED, AuxGunStyle.BEAM, canTargetAir = false),
    PoolUnitSpec("omura", "海神", 5, ChassisPool.NAVAL, setOf(RolePool.PRECISION_BEAM, RolePool.ASSAULT_HEAVY), BioRegenAffinity.NONE, AuxGunStyle.HEAVY, canTargetAir = true),
    PoolUnitSpec("navanax", "龙王", 5, ChassisPool.NAVAL, setOf(RolePool.EW_SUPPRESS, RolePool.ENGINEER_BUILD, RolePool.MEDIC_BUILD, RolePool.PRECISION_BEAM), BioRegenAffinity.NONE, AuxGunStyle.BEAM, canTargetAir = true),
    PoolUnitSpec("conquer", "领主", 5, ChassisPool.HEAVY_GROUND, setOf(RolePool.ASSAULT_HEAVY, RolePool.SIEGE_ARTILLERY), BioRegenAffinity.SHARED, AuxGunStyle.HEAVY, canTargetAir = true),
    PoolUnitSpec("collaris", "天帝", 5, ChassisPool.LEGS, setOf(RolePool.SIEGE_ARTILLERY, RolePool.PRECISION_BEAM), BioRegenAffinity.NONE, AuxGunStyle.ARTILLERY, canTargetAir = false),
    PoolUnitSpec("disrupt", "悲怆", 5, ChassisPool.AIR, setOf(RolePool.EW_SUPPRESS, RolePool.MISSILE_BARRAGE, RolePool.PAYLOAD_CARRIER), BioRegenAffinity.NONE, AuxGunStyle.FLAK, canTargetAir = false),
    PoolUnitSpec("latum", "瘤母虫", 5, ChassisPool.CRAWLER, setOf(RolePool.NEOPLASM_BIO, RolePool.UNARMED_BODY), BioRegenAffinity.CORE, AuxGunStyle.ARTILLERY, canTargetAir = false),
)

private val unitPoolByTier = unitPool.groupBy { it.tier }
private val unitPoolById = unitPool.associateBy { it.id }

private val activeScriptUnits = ConcurrentHashMap<Int, TrackedScriptUnit>()
private val spawnedBroodChildren = ConcurrentHashMap<Int, SpawnedChildState>()
private val chaosGunPlayers = ConcurrentHashMap<String, ChaosGunState>()
private val pendingUnitPreviews = ConcurrentHashMap<String, StoredUnitPreview>()
private val activeWorldMarkerIds = ConcurrentHashMap.newKeySet<Int>()
private val activeTextureMarkerRegions = ConcurrentHashMap<Int, String>()
private val nextLabelIdCounter = AtomicInteger(810_000)
private val nextMarkerIdCounter = AtomicInteger(820_000)
private var runtimeTickJob: Job? = null
private var visualFrameTick: Long = 0L
private val visualOnlinePlayersBuf = ArrayList<Player>(32)
private val visualExistingViewersBuf = ArrayList<NetConnection>(32)
private val visualNewViewersBuf = ArrayList<NetConnection>(32)
private val visualCurrentViewerIdsBuf = HashSet<Int>(32)

private val AURA_TEXTURE_KEYS = listOf("royal", "nuke", "storm", "naval", "bio", "summon")
private val AURA_MAX_BYTES = 48 * 1024
private val auraTextureBytes = ConcurrentHashMap<String, ByteArray>()
private val auraSentGen = ConcurrentHashMap<NetConnection, Int>()
private val auraStreamedAt = ConcurrentHashMap<NetConnection, Long>()
private val auraSyncJobs = ConcurrentHashMap<NetConnection, Job>()
private val auraGenCounter = AtomicInteger(0)
private var lastVisualErrLogAt = 0L

private val targetFieldCache = ConcurrentHashMap<Class<*>, Pair<java.lang.reflect.Field?, java.lang.reflect.Field?>>()

private fun readSyncTargetCoords(u: MindustryUnit, out: Vec2) {
    if (!u.isPlayer) {
        out.set(u.x, u.y)
        return
    }
    val pair = targetFieldCache.computeIfAbsent(u.javaClass) { cls ->
        fun findField(name: String): java.lang.reflect.Field? {
            var cur: Class<*>? = cls
            while (cur != null && cur != Any::class.java) {
                runCatching { cur.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()?.let { return it }
                cur = cur.superclass
            }
            return null
        }
        findField("x_TARGET_") to findField("y_TARGET_")
    }
    val fx = pair.first
    val fy = pair.second
    if (fx != null && fy != null) {
        val tx = runCatching { fx.getFloat(u) }.getOrElse { u.x }
        val ty = runCatching { fy.getFloat(u) }.getOrElse { u.y }
        if (tx.isFinite() && ty.isFinite() && Mathf.dst(u.x, u.y, tx, ty) <= 240f) {
            out.set(tx, ty)
            return
        }
    }
    out.set(u.x, u.y)
}

private val visualTargetPosBuf = Vec2()

fun allocMarkerId(): Int {
    val id = nextMarkerIdCounter.getAndIncrement()
    if (id > 858_000) {
        nextMarkerIdCounter.compareAndSet(id + 1, 820_000)
    }
    return id
}

fun auraTextureNetName(key: String): String = "lottery_aura_$key"
fun auraTextureRegionName(key: String): String = "net-lottery_aura_$key"
fun hasAuraTexture(key: String): Boolean = auraTextureBytes.containsKey(key)

private fun locateAuraPng(key: String): File? {
    val fileName = "lottery-aura-$key.png"
    val candidates = buildList {
        runCatching { Vars.dataDirectory?.file() }.getOrNull()?.let { dataDir ->
            add(File(dataDir, "scripts/wayzer/user/ext/$fileName"))
        }
        add(File("config/scripts/wayzer/user/ext/$fileName"))
        add(File("scripts/wayzer/user/ext/$fileName"))
        add(File("mdtserver/config/scripts/wayzer/user/ext/$fileName"))
    }
    return candidates.firstOrNull { it.isFile && it.canRead() }
}

fun reloadAuraTextures(): String {
    var loaded = 0
    var totalBytes = 0
    val loadedMap = HashMap<String, ByteArray>()
    for (key in AURA_TEXTURE_KEYS) {
        val file = locateAuraPng(key) ?: continue
        val size = file.length()
        if (size <= 0L || size > AURA_MAX_BYTES) continue
        runCatching {
            val bytes = file.readBytes()
            loadedMap[key] = bytes
            loaded++
            totalBytes += bytes.size
        }
    }
    auraTextureBytes.clear()
    auraTextureBytes.putAll(loadedMap)
    auraGenCounter.incrementAndGet()
    return "已加载 $loaded/${AURA_TEXTURE_KEYS.size} 张法阵贴图 (${totalBytes / 1024}KB)"
}

fun ensureAuraTexturesStreamed(player: Player, force: Boolean = false): Boolean {
    if (auraTextureBytes.isEmpty()) return false
    val con = player.con ?: return false
    if (!con.isConnected) return false
    val gen = auraGenCounter.get()
    if (!force && auraSentGen[con] == gen) return true
    var okCount = 0
    for ((key, bytes) in auraTextureBytes) {
        runCatching {
            Vars.netServer.sendTexture(con, auraTextureNetName(key), bytes)
            okCount++
        }
    }
    if (okCount > 0) {
        auraSentGen[con] = gen
        auraStreamedAt[con] = System.currentTimeMillis()
        return true
    }
    return false
}

private fun refreshActiveTextureMarkersFor(player: Player) {
    val con = player.con ?: return
    if (!con.isConnected) return
    if (activeTextureMarkerRegions.isEmpty()) return
    activeTextureMarkerRegions.forEach { (id, regionName) ->
        if (id in activeWorldMarkerIds) {
            runCatching { Call.updateMarkerTexture(con, id, regionName) }
        }
    }
}

private fun cancelAllAuraSyncJobs() {
    auraSyncJobs.values.forEach { it.cancel() }
    auraSyncJobs.clear()
}

private fun scheduleAuraSyncForPlayer(
    player: Player,
    forceResend: Boolean = true,
    initialDelayMs: Long = 900L,
) {
    val con = player.con ?: return
    if (!con.isConnected) return
    auraSyncJobs.remove(con)?.cancel()
    val job = launch(Dispatchers.game) {
        try {
            if (initialDelayMs > 0L) delay(initialDelayMs)
            if (!Vars.state.isGame || player.con !== con || !con.isConnected) return@launch
            ensureAuraTexturesStreamed(player, force = forceResend)
            // TextureMarker 不监听客户端 TextureStreamEvent，且 updateMarkerTexture 为不可靠 UDP；
            // 分三次补发，覆盖客户端异步解码延迟与单包丢失，避免中途加入或 /sync 后停留在 error 占位贴图。
            val refreshDelays = longArrayOf(450L, 800L, 1_400L)
            for (waitMs in refreshDelays) {
                delay(waitMs)
                if (!Vars.state.isGame || player.con !== con || !con.isConnected) return@launch
                refreshActiveTextureMarkersFor(player)
            }
        } finally {
            auraSyncJobs.remove(con)
        }
    }
    auraSyncJobs[con] = job
}

private fun hasRecentlyStreamedTextures(): Boolean {
    val now = System.currentTimeMillis()
    var recent = false
    Groups.player.each { p ->
        val con = p.con ?: return@each
        if (!con.isConnected) return@each
        val sentAt = auraStreamedAt[con] ?: 0L
        if (sentAt == 0L || now - sentAt < 1_800L) {
            ensureAuraTexturesStreamed(p)
            recent = true
        }
    }
    return recent
}

fun createWorldShapeMarker(
    id: Int,
    x: Float,
    y: Float,
    radius: Float,
    sides: Int,
    stroke: Float,
    color: Color,
    drawLayer: Float = Layer.effect - 1f,
    fill: Boolean = false,
    outline: Boolean = false,
    rotation: Float = 0f,
    startAngle: Float = 0f,
    endAngle: Float = 360f,
) {
    val marker = MapObjectives.ShapeMarker(x, y, radius, rotation).apply {
        this.sides = sides
        this.stroke = stroke
        this.color = color.cpy()
        this.fill = fill
        this.outline = outline
        this.startAngle = startAngle
        this.endAngle = endAngle
        this.world = 1
        this.minimap = -1
        this.light = -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    activeWorldMarkerIds.add(id)
    Call.createMarker(id, marker)
}

fun createWorldTextureMarker(
    id: Int,
    regionName: String,
    x: Float,
    y: Float,
    size: Float,
    color: Color,
    drawLayer: Float = Layer.bullet + 1f,
    rotation: Float = 0f,
) {
    val marker = MapObjectives.TextureMarker(regionName, x, y, size, size).apply {
        this.color = color.cpy()
        this.rotation = rotation
        this.world = 1
        this.minimap = -1
        this.light = -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    activeWorldMarkerIds.add(id)
    if (regionName.startsWith("net-")) {
        activeTextureMarkerRegions[id] = regionName
    }
    Call.createMarker(id, marker)
    // TextureMarker 不监听客户端 TextureStreamEvent；若贴图刚下发仍在异步解码，延迟补发 refresh 强制重查图集
    if (regionName.startsWith("net-") && hasRecentlyStreamedTextures()) {
        launch(Dispatchers.game) {
            delay(400L)
            if (id in activeWorldMarkerIds) Call.updateMarkerTexture(id, regionName)
            delay(650L)
            if (id in activeWorldMarkerIds) Call.updateMarkerTexture(id, regionName)
        }
    }
}

fun createWorldLightMarker(id: Int, x: Float, y: Float, tileRadius: Float, color: Color) {
    val marker = MapObjectives.LightMarker(x.toInt(), y.toInt(), tileRadius, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = -1
        this.light = 1
        this.autoscale = false
    }
    activeWorldMarkerIds.add(id)
    Call.createMarker(id, marker)
}

fun createWorldLineMarker(
    id: Int,
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    stroke: Float,
    color1: Color,
    color2: Color = color1,
    drawLayer: Float = Layer.effect,
    withLight: Boolean = true,
) {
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
    activeWorldMarkerIds.add(id)
    Call.createMarker(id, marker)
}

fun createMinimapPulseMarker(id: Int, x: Float, y: Float, tileRadius: Float, stroke: Float, color: Color) {
    val marker = MapObjectives.PointMarker(x.toInt(), y.toInt(), tileRadius, stroke, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = 1
        this.light = -1
        this.autoscale = false
    }
    activeWorldMarkerIds.add(id)
    Call.createMarker(id, marker)
}

private fun updateServerMarkerState(
    id: Int,
    control: LMarkerControl,
    p1: Double,
    p2: Double = Double.NaN,
    p3: Double = Double.NaN,
) {
    if (id < 0) return
    Vars.state.markers.get(id)?.control(control, p1, p2, p3)
}

private fun isPointInPlayerView(con: NetConnection, worldX: Float, worldY: Float, pad: Float = 260f): Boolean {
    if (!con.isConnected || !con.hasConnected) return false
    if (con.viewWidth <= 1f || con.viewHeight <= 1f) return true
    val halfW = con.viewWidth * 0.5f + pad
    val halfH = con.viewHeight * 0.5f + pad
    return kotlin.math.abs(worldX - con.viewX) <= halfW && kotlin.math.abs(worldY - con.viewY) <= halfH
}

private fun moveWorldMarkerToViewers(id: Int, worldX: Float, worldY: Float, viewers: List<NetConnection>, syncServer: Boolean = true) {
    if (id < 0) return
    val tx = worldX / 8.0
    val ty = worldY / 8.0
    if (syncServer) updateServerMarkerState(id, LMarkerControl.pos, tx, ty)
    for (i in viewers.indices) {
        Call.updateMarker(viewers[i], id, LMarkerControl.pos, tx, ty, Double.NaN)
    }
}

private fun rotateWorldMarkerToViewers(id: Int, deg: Float, viewers: List<NetConnection>, syncServer: Boolean = true) {
    if (id < 0) return
    val d = deg.toDouble()
    if (syncServer) updateServerMarkerState(id, LMarkerControl.rotation, d)
    for (i in viewers.indices) {
        Call.updateMarker(viewers[i], id, LMarkerControl.rotation, d, Double.NaN, Double.NaN)
    }
}

private fun updateWorldMarkerArcToViewers(id: Int, startDeg: Float, endDeg: Float, viewers: List<NetConnection>, syncServer: Boolean = true) {
    if (id < 0) return
    val s = startDeg.toDouble()
    val e = endDeg.toDouble()
    if (syncServer) updateServerMarkerState(id, LMarkerControl.arc, s, e)
    for (i in viewers.indices) {
        Call.updateMarker(viewers[i], id, LMarkerControl.arc, s, e, Double.NaN)
    }
}

fun moveWorldMarker(id: Int, worldX: Float, worldY: Float) {
    if (id < 0) return
    Call.updateMarker(id, LMarkerControl.pos, worldX / 8.0, worldY / 8.0, Double.NaN)
}

fun rotateWorldMarker(id: Int, deg: Float) {
    if (id < 0) return
    Call.updateMarker(id, LMarkerControl.rotation, deg.toDouble(), Double.NaN, Double.NaN)
}

fun updateWorldMarkerArc(id: Int, startDeg: Float, endDeg: Float) {
    if (id < 0) return
    Call.updateMarker(id, LMarkerControl.arc, startDeg.toDouble(), endDeg.toDouble(), Double.NaN)
}

fun updateWorldMarkerColor(id: Int, color: Color) {
    if (id < 0) return
    Call.updateMarker(id, LMarkerControl.color, color.toDoubleBits(), Double.NaN, Double.NaN)
}

fun updateWorldMarkerRadius(id: Int, radius: Float) {
    if (id < 0) return
    Call.updateMarker(id, LMarkerControl.radius, radius.toDouble(), Double.NaN, Double.NaN)
}

fun updateWorldLineEnd(id: Int, endWorldX: Float, endWorldY: Float) {
    if (id < 0) return
    Call.updateMarker(id, LMarkerControl.endPos, endWorldX / 8.0, endWorldY / 8.0, Double.NaN)
}

fun removeWorldMarker(id: Int) {
    if (id < 0) return
    activeWorldMarkerIds.remove(id)
    activeTextureMarkerRegions.remove(id)
    Call.removeMarker(id)
}

private fun flashUnitShieldHex(state: TrackedScriptUnit, now: Long, color: Color, durationMs: Long = 1_800L) {
    val rig = state.visualRig
    val u = state.unit
    val rad = (u.type.hitSize * 0.72f + 8f).coerceAtLeast(18f)
    if (rig.shieldFlashId < 0) {
        val fid = allocMarkerId()
        createWorldShapeMarker(
            id = fid,
            x = u.x,
            y = u.y,
            radius = rad,
            sides = 6,
            stroke = 1.5f,
            color = color.cpy().a(0.65f),
            drawLayer = Layer.shields,
            fill = true,
            outline = false,
            rotation = rig.outerAngle,
        )
        rig.shieldFlashId = fid
    } else {
        moveWorldMarker(rig.shieldFlashId, u.x, u.y)
        updateWorldMarkerColor(rig.shieldFlashId, color.cpy().a(0.65f))
    }
    rig.shieldFlashExpireAt = now + durationMs
}

private fun selectAuraThemeKey(spec: PoolUnitSpec, signatureId: String?, moduleIds: Set<String>): String? = when {
    "wpn_b29_nuke" in moduleIds || signatureId == "b29_quad" -> "nuke"
    signatureId == "industrial_miracle" -> "summon"
    RolePool.NEOPLASM_BIO in spec.roles || RolePool.SAP_ARACHNID in spec.roles -> "bio"
    signatureId == "storm_navanax" || signatureId == "arc_spiroct" || signatureId == "sky_aegires" ||
        "energy_arc_field" in moduleIds || "wpn_navanax_emp" in moduleIds -> "storm"
    spec.isNaval -> "naval"
    spec.tier >= 5 || signatureId != null -> "royal"
    else -> null
}

private fun selectUnitThemeColor(spec: PoolUnitSpec, tier: Int, signatureId: String?, moduleIds: Set<String>): Color = when {
    "wpn_b29_nuke" in moduleIds || signatureId == "b29_quad" -> colorNukeReadyOrange
    RolePool.NEOPLASM_BIO in spec.roles || RolePool.SAP_ARACHNID in spec.roles -> colorNeoplasm
    signatureId == "storm_navanax" || signatureId == "arc_spiroct" -> colorStormBlue
    signatureId == "industrial_miracle" -> colorHealGreen
    spec.isNaval && tier >= 5 -> colorNavalGold
    else -> tierColor(tier)
}

private fun createUnitVisualRig(unit: MindustryUnit, plan: PlannedBuild): UnitVisualRig {
    val tier = plan.unitSpec.tier
    val modIds = plan.modules.map { it.id }.toSet()
    val themeColor = selectUnitThemeColor(plan.unitSpec, tier, plan.signatureId, modIds)
    val baseRadius = (unit.type.hitSize * 0.68f + 9f).coerceAtLeast(18f)

    val outerId = allocMarkerId()
    val outerSides = if (tier >= 5 || plan.isSignature) 8 else 6
    val outerStroke = if (tier >= 5) 2.2f else if (tier == 4) 1.8f else 1.4f
    createWorldShapeMarker(
        id = outerId,
        x = unit.x,
        y = unit.y,
        radius = baseRadius,
        sides = outerSides,
        stroke = outerStroke,
        color = themeColor,
        drawLayer = Layer.effect - 1f,
        fill = false,
        outline = false,
        rotation = 0f,
    )

    var innerId = -1
    if (tier >= 4 || plan.isSignature) {
        innerId = allocMarkerId()
        createWorldShapeMarker(
            id = innerId,
            x = unit.x,
            y = unit.y,
            radius = (baseRadius * 0.72f).coerceAtLeast(12f),
            sides = if (tier >= 5) 4 else 3,
            stroke = 1.4f,
            color = Color.white.cpy().lerp(themeColor, 0.45f),
            drawLayer = Layer.effect - 1.5f,
            fill = false,
            outline = false,
            rotation = 45f,
        )
    }

    var texId = -1
    val auraKey = selectAuraThemeKey(plan.unitSpec, plan.signatureId, modIds)
    if (auraKey != null && (plan.isSignature || tier >= 5) && hasAuraTexture(auraKey)) {
        texId = allocMarkerId()
        val texSize = (baseRadius * 2.45f).coerceIn(44f, 110f)
        createWorldTextureMarker(
            id = texId,
            regionName = auraTextureRegionName(auraKey),
            x = unit.x,
            y = unit.y,
            size = texSize,
            color = themeColor.cpy().a(0.85f),
            drawLayer = Layer.bullet + 1f,
            rotation = 0f,
        )
    }

    var arcId = -1
    val hasB29 = "wpn_b29_nuke" in modIds
    val hasTimer = plan.timedSeconds > 0
    if (hasB29 || hasTimer) {
        arcId = allocMarkerId()
        createWorldShapeMarker(
            id = arcId,
            x = unit.x,
            y = unit.y,
            radius = baseRadius + 5.5f,
            sides = 36,
            stroke = 2.4f,
            color = if (hasB29) colorNukeReadyOrange else colorT5Gold,
            drawLayer = Layer.effect - 0.5f,
            fill = false,
            outline = false,
            rotation = 0f,
            startAngle = 90f,
            endAngle = 450f,
        )
    }

    var lightId = -1
    if (tier >= 4 || plan.isSignature) {
        lightId = allocMarkerId()
        val lightTileRad = (baseRadius / 8f * 2.2f).coerceIn(5f, 14f)
        createWorldLightMarker(lightId, unit.x, unit.y, lightTileRad, themeColor.cpy().a(0.65f))
    }

    var minimapId = -1
    if (tier >= 5 || plan.isSignature) {
        minimapId = allocMarkerId()
        createMinimapPulseMarker(
            id = minimapId,
            x = unit.x,
            y = unit.y,
            tileRadius = if (tier >= 5) 9f else 6f,
            stroke = if (tier >= 5) 4.5f else 3f,
            color = themeColor,
        )
    }

    val nowMs = System.currentTimeMillis()
    return UnitVisualRig(
        themeColor = themeColor,
        outerRingId = outerId,
        innerRingId = innerId,
        textureAuraId = texId,
        arcMarkerId = arcId,
        lightId = lightId,
        minimapId = minimapId,
        lastMarkerX = unit.x,
        lastMarkerY = unit.y,
        lastLightX = unit.x,
        lastLightY = unit.y,
        lastMinimapX = unit.x,
        lastMinimapY = unit.y,
        lastRotAt = nowMs,
        lastArcAt = nowMs,
        lastArcPulseAt = nowMs,
    )
}

private fun destroyUnitVisualRig(rig: UnitVisualRig) {
    removeWorldMarker(rig.outerRingId)
    removeWorldMarker(rig.innerRingId)
    removeWorldMarker(rig.textureAuraId)
    removeWorldMarker(rig.arcMarkerId)
    removeWorldMarker(rig.lightId)
    removeWorldMarker(rig.minimapId)
    removeWorldMarker(rig.shieldFlashId)
    rig.shieldFlashId = -1
    rig.syncedViewers.clear()
}

private fun tickVisualRigsFrame() {
    if (!Vars.state.isPlaying || activeScriptUnits.isEmpty()) return
    visualFrameTick++

    visualOnlinePlayersBuf.clear()
    Groups.player.each { p ->
        val con = p.con
        if (con != null && con.isConnected && con.hasConnected) {
            visualOnlinePlayersBuf.add(p)
        }
    }
    if (visualOnlinePlayersBuf.isEmpty()) return

    val now = System.currentTimeMillis()
    val frame = visualFrameTick
    val units = activeScriptUnits.values

    // 预估全服同屏 (单位 × 观看玩家) 扇出量，严格限制 UDP 峰值带宽
    var totalFanout = 0
    for (state in units) {
        val u = state.unit
        if (!u.isValid || u.dead) continue
        for (i in visualOnlinePlayersBuf.indices) {
            val con = visualOnlinePlayersBuf[i].con ?: continue
            if (isPointInPlayerView(con, u.x, u.y)) {
                totalFanout++
            }
        }
    }

    // 帧锁定自适应刷新步长（基准 60Hz 游戏帧）：
    // 常规对局全层 60 FPS 无错位贴死跟随；多人同屏自动平滑降档，UDP 上行始终封顶
    val posStride: Long
    val rotStride: Long
    val lightStride: Long
    val labelStride: Long
    when {
        totalFanout <= 20 -> {
            posStride = 1L   // 60 FPS
            rotStride = 1L   // 60 FPS
            lightStride = 1L // 60 FPS
            labelStride = 1L // 60 FPS
        }
        totalFanout <= 56 -> {
            posStride = 2L   // 30 FPS
            rotStride = 2L   // 30 FPS
            lightStride = 2L // 30 FPS
            labelStride = 2L // 30 FPS
        }
        totalFanout <= 120 -> {
            posStride = 3L   // 20 FPS
            rotStride = 3L   // 20 FPS
            lightStride = 4L // 15 FPS
            labelStride = 4L // 15 FPS
        }
        else -> {
            posStride = 4L   // 15 FPS
            rotStride = 5L   // 12 FPS
            lightStride = 6L // 10 FPS
            labelStride = 6L // 10 FPS
        }
    }

    val posDue = (frame % posStride) == 0L
    val rotDue = (frame % rotStride) == 0L
    val lightDue = (frame % lightStride) == 0L
    val labelDue = (frame % labelStride) == 0L
    val minimapDue = (frame % 20L) == 0L // 小地图点 3Hz 足够

    for (state in units) {
        val u = state.unit
        if (!u.isValid || u.dead) continue
        val rig = state.visualRig

        if (rig.shieldFlashId >= 0 && now >= rig.shieldFlashExpireAt) {
            removeWorldMarker(rig.shieldFlashId)
            rig.shieldFlashId = -1
        }

        // 计算当前在视口内的观看者，并区分「刚拖入视口的新观看者」与「已在视口内的老观看者」
        visualExistingViewersBuf.clear()
        visualNewViewersBuf.clear()
        visualCurrentViewerIdsBuf.clear()
        for (i in visualOnlinePlayersBuf.indices) {
            val p = visualOnlinePlayersBuf[i]
            val con = p.con ?: continue
            if (isPointInPlayerView(con, u.x, u.y)) {
                visualCurrentViewerIdsBuf.add(p.id)
                if (rig.syncedViewers.contains(p.id)) {
                    visualExistingViewersBuf.add(con)
                } else {
                    visualNewViewersBuf.add(con)
                }
            }
        }
        rig.syncedViewers.retainAll(visualCurrentViewerIdsBuf)
        if (visualNewViewersBuf.isNotEmpty()) {
            rig.syncedViewers.addAll(visualCurrentViewerIdsBuf)
        }

        // 读取真实位置：玩家附身单位直接取客户端最新目标坐标 + 轻度速度前瞻，跳过服务端 interpolate 拖尾
        readSyncTargetCoords(u, visualTargetPosBuf)
        val leadTicks = if (u.isPlayer) 3.5f else 1.2f
        val maxLead = (u.speed() * 5.5f).coerceAtLeast(0f)
        val leadDx = (u.vel.x * leadTicks).coerceIn(-maxLead, maxLead)
        val leadDy = (u.vel.y * leadTicks).coerceIn(-maxLead, maxLead)
        val ux = visualTargetPosBuf.x + leadDx
        val uy = visualTargetPosBuf.y + leadDy
        val lx = ux
        val ly = uy + u.type.hitSize * 0.65f + 10f

        // 1. 刚进入视口的玩家：立即推送当前完整坐标/朝向/弧度与标签，杜绝静止单位法阵滞留原位
        if (visualNewViewersBuf.isNotEmpty()) {
            moveWorldMarkerToViewers(rig.outerRingId, ux, uy, visualNewViewersBuf, syncServer = false)
            moveWorldMarkerToViewers(rig.innerRingId, ux, uy, visualNewViewersBuf, syncServer = false)
            moveWorldMarkerToViewers(rig.textureAuraId, ux, uy, visualNewViewersBuf, syncServer = false)
            moveWorldMarkerToViewers(rig.arcMarkerId, ux, uy, visualNewViewersBuf, syncServer = false)
            moveWorldMarkerToViewers(rig.lightId, ux, uy, visualNewViewersBuf, syncServer = false)
            if (rig.shieldFlashId >= 0) {
                moveWorldMarkerToViewers(rig.shieldFlashId, ux, uy, visualNewViewersBuf, syncServer = false)
            }
            rotateWorldMarkerToViewers(rig.outerRingId, rig.outerAngle, visualNewViewersBuf, syncServer = false)
            rotateWorldMarkerToViewers(rig.innerRingId, rig.innerAngle, visualNewViewersBuf, syncServer = false)
            rotateWorldMarkerToViewers(rig.textureAuraId, rig.textureAngle, visualNewViewersBuf, syncServer = false)
            if (rig.textureAuraId >= 0) {
                val texRegion = activeTextureMarkerRegions[rig.textureAuraId]
                if (texRegion != null) {
                    for (i in visualNewViewersBuf.indices) {
                        runCatching { Call.updateMarkerTexture(visualNewViewersBuf[i], rig.textureAuraId, texRegion) }
                    }
                }
            }
            if (rig.arcMarkerId >= 0) {
                updateWorldMarkerArcToViewers(rig.arcMarkerId, rig.lastArcStartDeg, rig.lastArcEndDeg, visualNewViewersBuf, syncServer = false)
            }
            val entryTag = buildOverheadTag(state, now)
            for (i in visualNewViewersBuf.indices) {
                Call.label(visualNewViewersBuf[i], entryTag, state.labelId, 1.4f, lx, ly)
            }
        }

        // 2. 高频位置跟随（仅移动 >= 0.25px 时发送，静止单位 0 位置包）
        if (posDue) {
            val moved = rig.lastMarkerX.isNaN() || Mathf.dst(rig.lastMarkerX, rig.lastMarkerY, ux, uy) >= 0.25f
            if (moved) {
                rig.lastMarkerX = ux
                rig.lastMarkerY = uy
                moveWorldMarkerToViewers(rig.outerRingId, ux, uy, visualExistingViewersBuf, syncServer = true)
                moveWorldMarkerToViewers(rig.innerRingId, ux, uy, visualExistingViewersBuf, syncServer = true)
                moveWorldMarkerToViewers(rig.textureAuraId, ux, uy, visualExistingViewersBuf, syncServer = true)
                moveWorldMarkerToViewers(rig.arcMarkerId, ux, uy, visualExistingViewersBuf, syncServer = true)
                if (rig.shieldFlashId >= 0) {
                    moveWorldMarkerToViewers(rig.shieldFlashId, ux, uy, visualExistingViewersBuf, syncServer = true)
                }
            }
        }

        // 3. 软泛光跟随（中频，视觉无损省包）
        if (lightDue && rig.lightId >= 0) {
            val lightMoved = rig.lastLightX.isNaN() || Mathf.dst(rig.lastLightX, rig.lastLightY, ux, uy) >= 1.5f
            if (lightMoved) {
                rig.lastLightX = ux
                rig.lastLightY = uy
                moveWorldMarkerToViewers(rig.lightId, ux, uy, visualExistingViewersBuf, syncServer = true)
            }
        }

        // 4. 顺滑旋转跟随（仅对屏幕内观看者发送）
        if (rotDue) {
            val dtSec = ((now - rig.lastRotAt).coerceIn(16L, 250L)) / 1000f
            rig.lastRotAt = now
            val spinSpeed = if (state.tier >= 5) 48f else if (state.tier == 4) 36f else 28f
            rig.outerAngle = (rig.outerAngle + spinSpeed * dtSec) % 360f
            rotateWorldMarkerToViewers(rig.outerRingId, rig.outerAngle, visualExistingViewersBuf, syncServer = true)
            if (rig.innerRingId >= 0) {
                rig.innerAngle = (rig.innerAngle - spinSpeed * 1.45f * dtSec + 360f) % 360f
                rotateWorldMarkerToViewers(rig.innerRingId, rig.innerAngle, visualExistingViewersBuf, syncServer = true)
            }
            if (rig.textureAuraId >= 0) {
                rig.textureAngle = (rig.textureAngle + 22f * dtSec) % 360f
                rotateWorldMarkerToViewers(rig.textureAuraId, rig.textureAngle, visualExistingViewersBuf, syncServer = true)
            }
        }

        // 5. 小地图雷达点（3Hz 全服同步，位移 >= 6px 才发）
        if (minimapDue && rig.minimapId >= 0) {
            if (rig.lastMinimapX.isNaN() || Mathf.dst(rig.lastMinimapX, rig.lastMinimapY, ux, uy) >= 6f) {
                rig.lastMinimapX = ux
                rig.lastMinimapY = uy
                moveWorldMarker(rig.minimapId, ux, uy)
            }
        }

        // 6. B29 装填弧 / T5 倒计时弧（~5Hz 更新，警报闪烁维持 ~4Hz 节奏）
        if (rig.arcMarkerId >= 0 && now - rig.lastArcAt >= 180L) {
            rig.lastArcAt = now
            val hasB29 = "wpn_b29_nuke" in state.moduleIds
            if (hasB29) {
                val cdRemain = (state.nextNukeReadyAt - now).coerceAtLeast(0L)
                val progress = (1f - (cdRemain / 14_000f)).coerceIn(0f, 1f)
                if (kotlin.math.abs(progress - rig.lastArcProgress) >= 0.02f || (cdRemain == 0L && rig.lastArcProgress < 1f)) {
                    rig.lastArcProgress = progress
                    val sweep = (progress * 360f).coerceIn(6f, 360f)
                    rig.lastArcStartDeg = 90f
                    rig.lastArcEndDeg = 90f + sweep
                    updateWorldMarkerArcToViewers(rig.arcMarkerId, rig.lastArcStartDeg, rig.lastArcEndDeg, visualExistingViewersBuf, syncServer = true)
                }
                if (cdRemain == 0L && now - rig.lastArcPulseAt >= 240L) {
                    rig.lastArcPulseAt = now
                    rig.lastArcPulseToggle = !rig.lastArcPulseToggle
                    val c = if (rig.lastArcPulseToggle) colorFlameRed else colorT5Gold
                    updateServerMarkerState(rig.arcMarkerId, LMarkerControl.color, c.toDoubleBits())
                    for (i in visualExistingViewersBuf.indices) {
                        Call.updateMarker(visualExistingViewersBuf[i], rig.arcMarkerId, LMarkerControl.color, c.toDoubleBits(), Double.NaN, Double.NaN)
                    }
                }
            } else if (state.timedSeconds > 0 && state.expireAtMillis > 0L) {
                val remainMs = (state.expireAtMillis - now).coerceAtLeast(0L)
                val ratio = (remainMs.toFloat() / (state.timedSeconds * 1000f)).coerceIn(0f, 1f)
                if (kotlin.math.abs(ratio - rig.lastArcProgress) >= 0.01f) {
                    rig.lastArcProgress = ratio
                    val sweep = (ratio * 360f).coerceIn(4f, 360f)
                    rig.lastArcStartDeg = 90f
                    rig.lastArcEndDeg = 90f + sweep
                    updateWorldMarkerArcToViewers(rig.arcMarkerId, rig.lastArcStartDeg, rig.lastArcEndDeg, visualExistingViewersBuf, syncServer = true)
                }
                if (remainMs <= 10_000L && now - rig.lastArcPulseAt >= 240L) {
                    rig.lastArcPulseAt = now
                    rig.lastArcPulseToggle = !rig.lastArcPulseToggle
                    val c = if (rig.lastArcPulseToggle) colorFlameRed else colorT5Gold
                    updateServerMarkerState(rig.arcMarkerId, LMarkerControl.color, c.toDoubleBits())
                    for (i in visualExistingViewersBuf.indices) {
                        Call.updateMarker(visualExistingViewersBuf[i], rig.arcMarkerId, LMarkerControl.color, c.toDoubleBits(), Double.NaN, Double.NaN)
                    }
                }
            }
        }

        // 7. 头顶名牌同步跟随（与脚下法阵节奏对齐，按视口定向推送）
        if (labelDue && visualExistingViewersBuf.isNotEmpty()) {
            val tag = buildOverheadTag(state, now)
            val labelMoved = state.lastLabelX.isNaN() || Mathf.dst(state.lastLabelX, state.lastLabelY, lx, ly) >= 0.5f
            val textChanged = tag != state.lastLabelText
            val heartbeatDue = now - state.lastLabelSentAt >= 700L
            if (labelMoved || textChanged || heartbeatDue || now >= state.nextLabelRefreshAt) {
                state.lastLabelX = lx
                state.lastLabelY = ly
                state.lastLabelText = tag
                state.lastLabelSentAt = now
                state.nextLabelRefreshAt = now + 700L
                for (i in visualExistingViewersBuf.indices) {
                    Call.label(visualExistingViewersBuf[i], tag, state.labelId, 1.4f, lx, ly)
                }
            }
        }
    }
}

private val t5CountdownMilestones = listOf(60, 30, 10, 5, 4, 3, 2, 1)

private val smallMissileNames = listOf("anthicus-missile", "quell-missile", "scathe-missile-surge-split")
private val scatheMissileNames = listOf("scathe-missile", "scathe-missile-phase", "scathe-missile-surge")

private fun resolveUnitType(name: String): UnitType? = skillsCore.unitTypeByName(name)

private fun isUnitAvailableInCurrentMap(team: Team, type: UnitType): Boolean =
    type.supportsEnv(Vars.state.rules.env) && !type.isBanned() && Units.canCreate(team, type)

private fun isSafeBullet(bullet: BulletType?): Boolean =
    bullet != null && bullet !is ContinuousBulletType &&
        bullet !is PointLaserBulletType && bullet.spawnUnit == null

private fun itemTurretBullet(block: Block, vararg preferredItems: Item): BulletType? {
    val turret = block as? ItemTurret ?: return null
    for (item in preferredItems) {
        val candidate = turret.ammoTypes.get(item)
        if (isSafeBullet(candidate)) return candidate
    }
    val iter = turret.ammoTypes.values()
    while (iter.hasNext()) {
        val candidate = iter.next()
        if (isSafeBullet(candidate)) return candidate
    }
    return null
}

private fun powerTurretBullet(block: Block): BulletType? =
    (block as? PowerTurret)?.shootType?.takeIf(::isSafeBullet)

private fun liquidTurretBullet(block: Block, liquid: Liquid): BulletType? =
    (block as? LiquidTurret)?.ammoTypes?.get(liquid)?.takeIf(::isSafeBullet)

private fun unitWeaponBullet(type: UnitType): BulletType? {
    for (i in 0 until type.weapons.size) {
        val candidate = type.weapons.get(i)?.bullet
        if (isSafeBullet(candidate)) return candidate
    }
    return null
}

// ===== 缓存安全弹药定义 =====

private val scorchPyraBullet: BulletType? by lazy { itemTurretBullet(Blocks.scorch, Items.pyratite, Items.coal) }
private val scorchCoalBullet: BulletType? by lazy { itemTurretBullet(Blocks.scorch, Items.coal, Items.pyratite) }
private val hailSiliconBullet: BulletType? by lazy { itemTurretBullet(Blocks.hail, Items.silicon, Items.graphite) }
private val hailPyraBullet: BulletType? by lazy { itemTurretBullet(Blocks.hail, Items.pyratite, Items.graphite) }
private val waterLiquidBullet: BulletType? by lazy { liquidTurretBullet(Blocks.tsunami, Liquids.water) }
private val oilLiquidBullet: BulletType? by lazy { liquidTurretBullet(Blocks.tsunami, Liquids.oil) }
private val slagLiquidBullet: BulletType? by lazy { liquidTurretBullet(Blocks.tsunami, Liquids.slag) }
private val diffuseGraphiteBullet: BulletType? by lazy { itemTurretBullet(Blocks.diffuse, Items.graphite, Items.silicon) }
private val diffuseSiliconBullet: BulletType? by lazy { itemTurretBullet(Blocks.diffuse, Items.silicon, Items.graphite) }
private val swarmerBullets: List<BulletType> by lazy {
    listOfNotNull(
        itemTurretBullet(Blocks.swarmer, Items.surgeAlloy),
        itemTurretBullet(Blocks.swarmer, Items.pyratite),
        itemTurretBullet(Blocks.swarmer, Items.blastCompound),
    )
}
private val fuseBullet: BulletType? by lazy { itemTurretBullet(Blocks.fuse, Items.thorium, Items.titanium) }
private val disperseSurgeBullet: BulletType? by lazy { itemTurretBullet(Blocks.disperse, Items.surgeAlloy, Items.tungsten) }
private val disperseSiliconBullet: BulletType? by lazy { itemTurretBullet(Blocks.disperse, Items.silicon, Items.tungsten) }
private val breachBullet: BulletType? by lazy { itemTurretBullet(Blocks.breach, Items.carbide, Items.tungsten) }
private val titanCorrodeBullet: BulletType? by lazy { itemTurretBullet(Blocks.titan, Items.oxide, Items.thorium) }
private val titanClusterBullet: BulletType? by lazy { itemTurretBullet(Blocks.titan, Items.carbide, Items.thorium) }
private val foreshadowRailBullet: BulletType? by lazy { itemTurretBullet(Blocks.foreshadow, Items.surgeAlloy) }
private val afflictOrbBullet: BulletType? by lazy { powerTurretBullet(Blocks.afflict) }
private val smiteStarBullet: BulletType? by lazy { itemTurretBullet(Blocks.smite, Items.surgeAlloy) }
private val lancerBeamBullet: BulletType? by lazy { powerTurretBullet(Blocks.lancer) }

private val navanaxEmpBullet: BulletType? by lazy {
    for (i in 0 until UnitTypes.navanax.weapons.size) {
        val candidate = UnitTypes.navanax.weapons.get(i)?.bullet
        if (candidate is EmpBulletType) return@lazy candidate
    }
    null
}

private val spiroctSapBullet: BulletType? by lazy {
    for (i in 0 until UnitTypes.spiroct.weapons.size) {
        val candidate = UnitTypes.spiroct.weapons.get(i)?.bullet
        if (candidate is SapBulletType) return@lazy candidate
    }
    null
}

private val auxGunBulletsByStyle: Map<AuxGunStyle, BulletType?> by lazy {
    val beam = lancerBeamBullet ?: itemTurretBullet(Blocks.salvo, Items.thorium)
    val artillery = itemTurretBullet(Blocks.ripple, Items.plastanium, Items.blastCompound, Items.graphite) ?: beam
    val heavy = itemTurretBullet(Blocks.spectre, Items.thorium, Items.pyratite, Items.graphite) ?: artillery
    val flak = itemTurretBullet(Blocks.cyclone, Items.surgeAlloy, Items.plastanium, Items.blastCompound) ?: heavy
    mapOf(
        AuxGunStyle.BEAM to beam,
        AuxGunStyle.ARTILLERY to artillery,
        AuxGunStyle.HEAVY to heavy,
        AuxGunStyle.FLAK to flak,
    )
}

private val chaosBulletPool: List<ChaosBulletEntry> by lazy {
    val list = mutableListOf<ChaosBulletEntry>()
    fun add(bullet: BulletType?, dmgScale: Float = 1f, velScl: Float = 1f, lifeScl: Float = 1f, color: Color = colorChaosPurple) {
        if (!isSafeBullet(bullet)) return
        val b = bullet!!
        val baseDmg = if (b.damage > 0f) b.damage else 45f
        list += ChaosBulletEntry(b, (baseDmg * dmgScale).coerceAtLeast(18f), velScl, lifeScl, color)
    }
    add(lancerBeamBullet, 1.0f, 1f, 1f, colorT3Cyan)
    add(foreshadowRailBullet, 0.45f, 1f, 1f, colorT5Gold)
    add(itemTurretBullet(Blocks.swarmer, Items.surgeAlloy, Items.blastCompound), 1.25f, 1.05f, 1f, colorMissileOrange)
    add(itemTurretBullet(Blocks.ripple, Items.plastanium, Items.blastCompound), 1.15f, 1.1f, 0.9f, colorNukeReadyOrange)
    add(itemTurretBullet(Blocks.cyclone, Items.surgeAlloy, Items.plastanium), 1.2f, 1.05f, 1f, colorT5Gold)
    add(itemTurretBullet(Blocks.spectre, Items.thorium, Items.pyratite), 1.1f, 1f, 1f, colorNukeExplosion)
    add(fuseBullet, 1.0f, 1f, 1f, colorT4Purple)
    add(smiteStarBullet, 0.85f, 1.05f, 1f, colorT5Gold)
    add(afflictOrbBullet, 0.95f, 1f, 1f, colorChaosPurple)
    add(breachBullet, 1.0f, 1.05f, 1f, colorShieldCyan)
    add(diffuseGraphiteBullet, 1.15f, 1.0f, 0.65f, colorFlameRed)
    add(itemTurretBullet(Blocks.disperse, Items.thorium, Items.oxide), 0.95f, 1.0f, 1f, colorStormBlue)
    add(itemTurretBullet(Blocks.titan, Items.thorium), 0.8f, 1.1f, 0.9f, colorMissileOrange)
    add(unitWeaponBullet(UnitTypes.scepter), 1.0f, 1f, 1f, colorHealGreen)
    list
}

// ===== 运行时武器与能力辅助执行器 =====

private fun tierColor(tier: Int): Color = when (tier) {
    3 -> colorT3Cyan
    4 -> colorT4Purple
    else -> colorT5Gold
}

private fun tierColorTag(tier: Int): String = when (tier) {
    3 -> "[cyan]"
    4 -> "[purple]"
    else -> "[gold]"
}

private fun tierScale(tier: Int, t3: Float, t4: Float, t5: Float): Float = when (tier) {
    3 -> t3
    4 -> t4
    else -> t5
}

private fun resolveWeaponAim(
    unit: MindustryUnit,
    spec: PoolUnitSpec,
    range: Float,
    airAllowed: Boolean,
    groundAllowed: Boolean,
    airOnly: Boolean = false,
    requireEnemyTarget: Boolean = false,
): TargetAim? {
    if (airOnly) {
        val airEnemy = Units.closestEnemy(unit.team, unit.x, unit.y, range) { e ->
            e.isValid && !e.dead && e.isFlying()
        } ?: return null
        if (!unit.isPlayer() && !spec.isUnarmed) {
            unit.aim(airEnemy.x, airEnemy.y)
        }
        val dst = Mathf.dst(unit.x, unit.y, airEnemy.x, airEnemy.y)
        return TargetAim(unit.angleTo(airEnemy.x, airEnemy.y), dst, airEnemy.x, airEnemy.y, true, airEnemy)
    }

    if (!requireEnemyTarget && !spec.isUnarmed && unit.isShooting) {
        val dx = unit.aimX - unit.x
        val dy = unit.aimY - unit.y
        val d = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        val angle = if (d > 4f) unit.angleTo(unit.aimX, unit.aimY) else unit.rotation
        val clampedDist = if (d > 4f) d.coerceIn(24f, range) else range * 0.7f
        val tx = unit.x + Mathf.cosDeg(angle) * clampedDist
        val ty = unit.y + Mathf.sinDeg(angle) * clampedDist
        return TargetAim(angle, clampedDist, tx, ty, false, null)
    }

    val target = Units.closestTarget(
        unit.team,
        unit.x,
        unit.y,
        range,
        { u -> u.checkTarget(airAllowed, groundAllowed) },
        { groundAllowed },
    ) ?: return null

    if (!unit.isPlayer() && !spec.isUnarmed) {
        unit.aim(target.x(), target.y())
    }
    val tx = target.x()
    val ty = target.y()
    val dst = Mathf.dst(unit.x, unit.y, tx, ty)
    val flying = (target as? MindustryUnit)?.isFlying() == true
    return TargetAim(unit.angleTo(tx, ty), dst, tx, ty, flying, target as? MindustryUnit)
}

private fun bulletEffectiveRange(bullet: BulletType): Float =
    (when {
        bullet.range > 1f -> bullet.range
        bullet.maxRange > 1f -> bullet.maxRange
        else -> bullet.speed * bullet.lifetime
    }).coerceAtLeast(1f)

private fun fireTurretBurst(
    unit: MindustryUnit,
    bullet: BulletType,
    aim: TargetAim,
    shots: Int,
    spreadStepDeg: Float,
    dmgScale: Float = 1f,
    fixedDmg: Float = -1f,
    velScl: Float = 1f,
    overrideLifeScl: Float = -1f,
    preserveLiquidDmg: Boolean = false,
) {
    val front = unit.type.hitSize * 0.55f + 6f
    val dmg = when {
        preserveLiquidDmg -> bullet.damage
        fixedDmg > 0f -> fixedDmg
        else -> {
            val base = if (bullet.damage > 0f) bullet.damage else 45f
            (base * dmgScale).coerceAtLeast(12f)
        }
    }
    val lifeScl = when {
        overrideLifeScl > 0f -> overrideLifeScl
        bullet.scaleLife -> {
            val travel = (aim.dist - front).coerceAtLeast(18f)
            val scaledRange = bulletEffectiveRange(bullet) * velScl.coerceAtLeast(0.1f)
            (travel / scaledRange).coerceIn(0.18f, 1.38f)
        }
        else -> 1f
    }
    val startDist = when {
        bullet is ShrapnelBulletType && aim.dist > front + 90f -> (aim.dist - 88f).coerceAtLeast(front)
        bullet is LaserBulletType && aim.dist > front + 158f -> (aim.dist - 148f).coerceAtLeast(front)
        else -> front
    }
    val half = (shots - 1) / 2f
    for (i in 0 until shots) {
        val angle = aim.angle + (i - half) * spreadStepDeg
        val sx = unit.x + Mathf.cosDeg(angle) * startDist
        val sy = unit.y + Mathf.sinDeg(angle) * startDist
        Call.createBullet(bullet, unit.team, sx, sy, angle, dmg, velScl, lifeScl)
    }
}

private fun availableSmallMissileTypes(): List<UnitType> = smallMissileNames.mapNotNull(::resolveUnitType)
private fun availableScatheMissileTypes(): List<UnitType> = scatheMissileNames.mapNotNull(::resolveUnitType)

private fun spawnTrackedMissile(
    parent: MindustryUnit,
    missileType: UnitType,
    aimAngle: Float,
    spreadDeg: Float,
    sideOffset: Float,
    aimTx: Float,
    aimTy: Float,
) {
    val launchAngle = aimAngle + spreadDeg
    val front = parent.type.hitSize * 0.55f + 8f
    val sx = parent.x + Mathf.cosDeg(aimAngle) * front + Mathf.cosDeg(aimAngle + 90f) * sideOffset
    val sy = parent.y + Mathf.sinDeg(aimAngle) * front + Mathf.sinDeg(aimAngle + 90f) * sideOffset
    val hasValidAim = (parent.aimX != 0f || parent.aimY != 0f) && Mathf.dst(parent.x, parent.y, parent.aimX, parent.aimY) > 2f
    if (!hasValidAim && !parent.isPlayer() && aimTx != 0f) {
        parent.aim(aimTx, aimTy)
    }
    missileType.create(parent.team).apply {
        set(sx, sy)
        rotation(launchAngle)
        val postAimValid = (parent.aimX != 0f || parent.aimY != 0f) && Mathf.dst(parent.x, parent.y, parent.aimX, parent.aimY) > 2f
        if (postAimValid) {
            (controller() as? MissileAI)?.shooter = parent
        }
        add()
    }
}

private fun isNearFriendlyCore(unit: MindustryUnit, tilesRadius: Float): Boolean {
    val worldRadius = tilesRadius * 8f
    val cores = unit.team.cores()
    for (i in 0 until cores.size) {
        val core = cores.get(i)
        if (Mathf.dst(unit.x, unit.y, core.x, core.y) <= worldRadius) return true
    }
    return false
}

private fun triggerFieldRepair(unit: MindustryUnit, radius: Float, unitRatio: Float, buildRatio: Float) {
    var healedAny = false
    var tetherCount = 0
    Units.nearby(unit.team, unit.x, unit.y, radius) { ally ->
        if (ally.isValid && !ally.dead && ally.damaged()) {
            ally.heal(ally.maxHealth() * unitRatio)
            healedAny = true
            if (ally.id != unit.id && tetherCount < 4) {
                tetherCount++
                Call.effect(Fx.pointBeam, unit.x, unit.y, 0f, colorHealGreen, Vec2(ally.x, ally.y))
            }
        }
    }
    Units.nearbyBuildings(unit.x, unit.y, radius) { b ->
        if (b.team == unit.team && b.damaged()) {
            b.heal(b.maxHealth() * buildRatio)
            healedAny = true
            if (tetherCount < 4) {
                tetherCount++
                Call.effect(Fx.pointBeam, unit.x, unit.y, 0f, colorHealGreen, Vec2(b.x, b.y))
            }
        }
    }
    Call.effect(Fx.healWave, unit.x, unit.y, 0f, colorHealGreen)
    if (healedAny) {
        Call.effect(Fx.healWaveDynamic, unit.x, unit.y, radius, colorHealGreen)
    }
}

private inline fun withCooldown(ctx: ModuleRuntimeContext, id: String, periodMs: Long, action: () -> Unit) {
    val next = ctx.cooldowns[id] ?: 0L
    if (ctx.now < next) return
    ctx.cooldowns[id] = ctx.now + periodMs
    action()
}

// ===== 23 能力模块 + 22 武器模块全量注册表 =====

private val moduleDefs: List<ModuleDef> = listOf(
    // ---------------- 能力模块（23 个）----------------
    ModuleDef(
        info = ModuleInfo(
            id = "light_armor",
            name = "轻装镀甲",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "镀甲",
            roleDesc = "通用生存",
            desc = "生命倍率 1.45/1.65/1.80x，护甲 +8/+10/+12",
            needsScript = false,
        ),
        family = "armor",
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "heavy_bastion",
            name = "重装铁壁",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "铁壁",
            roleDesc = "重甲前排",
            desc = "生命倍率 2.0/2.6/2.9x，护甲 ≥16/22/26，出生附 15% 基础血量护盾（B29 特化 4.2x 血甲 28）",
            needsScript = false,
        ),
        family = "armor",
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "reactive_plate",
            name = "反应装甲板",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "反甲",
            roleDesc = "重装 / 虫族 / 蜘蛛",
            desc = "180px 有敌或交战时每 4s 自获基础血量 6%/8%/10% 瞬态护盾（上限 18%）",
            needsScript = true,
        ),
        family = "armor_active",
        eligible = { spec, _ ->
            RolePool.ASSAULT_HEAVY in spec.roles ||
                spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["reactive_plate"] ?: 0L)) {
                val hasEnemy = Units.closestTarget(u.team, u.x, u.y, 180f) != null
                val engaged = (!ctx.state.unitSpec.isUnarmed && u.isShooting) || hasEnemy
                if (engaged) {
                    ctx.cooldowns["reactive_plate"] = ctx.now + 4_000L
                    val gainRatio = tierScale(ctx.state.tier, 0.06f, 0.08f, 0.10f)
                    val cap = u.type.health * 0.18f
                    if (u.shield < cap) {
                        u.shield = (u.shield + u.type.health * gainRatio).coerceAtMost(cap)
                        Call.effect(Fx.forceShrink, u.x, u.y, u.type.hitSize * 0.8f + 8f, colorShieldCyan)
                        flashUnitShieldHex(ctx.state, ctx.now, colorShieldCyan, 1_500L)
                    }
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "swift_engine",
            name = "迅捷引擎",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "迅捷",
            roleDesc = "通用机动",
            desc = "移速倍率 1.35/1.45/1.55x，阻力倍率 0.90x",
            needsScript = false,
        ),
        family = "mobility",
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "naval_flight",
            name = "永续凌空",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "凌空",
            roleDesc = "海军 6 舰专属",
            desc = "舰船永久凌空越墙作战并喷射蓝金尾迹；T4/T5 移速 1.25/1.35x",
            needsScript = true,
        ),
        family = "flight",
        eligible = { spec, _ -> spec.chassisPool == ChassisPool.NAVAL },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.state.unitSpec.isNaval) {
                if (u.elevation < 1f) u.elevation = 1f
                if (ctx.now >= ctx.state.nextNavalTrailAt) {
                    ctx.state.nextNavalTrailAt = ctx.now + 240L
                    ctx.state.navalTrailToggle = !ctx.state.navalTrailToggle
                    val back = u.type.hitSize * 0.45f + 4f
                    val wing = u.type.hitSize * 0.34f + 3f
                    val trailColor = if (ctx.state.navalTrailToggle) colorShieldCyan else colorNavalGold
                    val bx = u.x - Mathf.cosDeg(u.rotation) * back
                    val by = u.y - Mathf.sinDeg(u.rotation) * back
                    val wx = Mathf.cosDeg(u.rotation + 90f) * wing
                    val wy = Mathf.sinDeg(u.rotation + 90f) * wing
                    val trailRad = if (ctx.state.tier >= 5) 3.4f else 2.5f
                    Call.effect(Fx.colorTrail, bx + wx, by + wy, trailRad, trailColor)
                    Call.effect(Fx.colorTrail, bx - wx, by - wy, trailRad, trailColor)
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "lightning_thruster",
            name = "闪电助推器",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "闪推",
            roleDesc = "空军 / 海军 / 重突击",
            desc = "位移中每 1.8s 对 130px 内至多 2/3/3 名敌军劈电弧（40/65/95 伤+带电）",
            needsScript = true,
        ),
        family = "mobility_fx",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.AIR ||
                spec.chassisPool == ChassisPool.NAVAL ||
                RolePool.ASSAULT_HEAVY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["lightning_thruster"] ?: 0L)) {
                val moving = u.vel.len() > 0.05f || u.deltaLen() > 0.05f
                if (moving) {
                    val maxTargets = if (ctx.state.tier >= 4) 3 else 2
                    val targets = mutableListOf<MindustryUnit>()
                    Units.nearbyEnemies(u.team, u.x, u.y, 130f) { enemy ->
                        if (enemy.isValid && !enemy.dead && targets.size < maxTargets) {
                            targets += enemy
                        }
                    }
                    if (targets.isNotEmpty()) {
                        ctx.cooldowns["lightning_thruster"] = ctx.now + 1_800L
                        val dmg = tierScale(ctx.state.tier, 40f, 65f, 95f)
                        for (target in targets) {
                            target.damage(dmg)
                            target.apply(StatusEffects.electrified, 90f)
                            val angle = u.angleTo(target.x, target.y)
                            Call.effect(Fx.chainEmp, u.x, u.y, 0f, colorStormBlue, Vec2(target.x, target.y))
                            Call.effect(Fx.hitEmpSpark, target.x, target.y, angle, colorStormBlue)
                        }
                    }
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "fire_tune",
            name = "火力校调",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "火调",
            roleDesc = "武装单位通用",
            desc = "伤害倍率 1.25/1.35/1.45x，装填速率 1.25/1.35/1.40x",
            needsScript = false,
        ),
        family = "firepower",
        eligible = { spec, _ -> !spec.isUnarmed },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "titan_firepower",
            name = "泰坦火力",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "泰坦",
            roleDesc = "武装输出",
            desc = "伤害倍率 1.55/1.85/2.10x，装填速率 1.45/1.65/1.85x",
            needsScript = false,
        ),
        family = "firepower",
        eligible = { spec, _ -> !spec.isUnarmed },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "shield_plate",
            name = "护盾镀层",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "盾镀",
            roleDesc = "通用防御",
            desc = "出生附自身基础血量 10%/12%/15% 护盾",
            needsScript = false,
        ),
        family = "shield_init",
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "regen_shield",
            name = "高能再生盾",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "再盾",
            roleDesc = "通用自保",
            desc = "出生附 12%/15%/18% 护盾，每 5s 自回 3%/4%/5% 基础血量护盾（上限 20%/25%/30%）",
            needsScript = true,
        ),
        family = "shield_self",
        eligible = { _, _ -> true },
        onTick = { ctx ->
            withCooldown(ctx, "regen_shield", 5_000L) {
                val u = ctx.unit
                val tier = ctx.state.tier
                val cap = u.type.health * tierScale(tier, 0.20f, 0.25f, 0.30f)
                if (u.shield < cap) {
                    val gain = u.type.health * tierScale(tier, 0.03f, 0.04f, 0.05f)
                    u.shield = (u.shield + gain).coerceAtMost(cap)
                    Call.effect(Fx.forceShrink, u.x, u.y, u.type.hitSize * 0.85f + 10f, colorShieldCyan)
                    Call.effect(Fx.dynamicWave, u.x, u.y, u.type.hitSize + 14f, colorShieldCyan)
                    flashUnitShieldHex(ctx.state, ctx.now, colorShieldCyan, 1_600L)
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "shield_regen_field",
            name = "护盾再生场",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "盾场",
            roleDesc = "庇护 / 治疗 / 工程 / 海军",
            desc = "按母体基础血量向周围友军充盾（T3 每3s 1.5%/封顶12%；T4 每5s 0.8%/8%；T5 每5s 0.5%/5%）",
            needsScript = true,
        ),
        family = "shield_aura",
        eligible = { spec, _ ->
            RolePool.SHIELD_BASTION in spec.roles ||
                RolePool.MEDIC_UNIT in spec.roles ||
                RolePool.MEDIC_BUILD in spec.roles ||
                RolePool.ENGINEER_BUILD in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL
        },
        onTick = { ctx ->
            val tier = ctx.state.tier
            val period = if (tier == 3) 3_000L else 5_000L
            withCooldown(ctx, "shield_regen_field", period) {
                val u = ctx.unit
                val radius = tierScale(tier, 200f, 220f, 240f)
                val motherBase = u.type.health
                val amount = motherBase * tierScale(tier, 0.015f, 0.008f, 0.005f)
                val cap = motherBase * tierScale(tier, 0.12f, 0.08f, 0.05f)
                Units.nearby(u.team, u.x, u.y, radius) { ally ->
                    if (ally.isValid && !ally.dead && ally.shield < cap) {
                        ally.shield = (ally.shield + amount).coerceAtMost(cap)
                    }
                }
                Call.effect(Fx.dynamicWave, u.x, u.y, radius, colorShieldCyan)
                Call.effect(Fx.forceShrink, u.x, u.y, u.type.hitSize + 14f, colorShieldCyan)
                flashUnitShieldHex(ctx.state, ctx.now, colorShieldCyan, 1_800L)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "swift_field",
            name = "迅捷状态场",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "速场",
            roleDesc = "运载 / 工程 / 医疗 / 异虫",
            desc = "每 5s 为 180/200/220px 内友军施加 3 秒极速状态",
            needsScript = true,
        ),
        family = "status_aura",
        eligible = { spec, _ ->
            RolePool.PAYLOAD_CARRIER in spec.roles ||
                RolePool.ENGINEER_BUILD in spec.roles ||
                RolePool.MEDIC_UNIT in spec.roles ||
                RolePool.MEDIC_BUILD in spec.roles ||
                RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles
        },
        onTick = { ctx ->
            withCooldown(ctx, "swift_field", 5_000L) {
                val u = ctx.unit
                val radius = tierScale(ctx.state.tier, 180f, 200f, 220f)
                Units.nearby(u.team, u.x, u.y, radius) { ally ->
                    if (ally.isValid && !ally.dead) {
                        ally.apply(StatusEffects.fast, 180f)
                    }
                }
                Call.effect(Fx.dynamicWave, u.x, u.y, radius, colorHealGreen)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "overclock_field",
            name = "超频状态场",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "频场",
            roleDesc = "医疗 / 工程 / 庇护 / 海空",
            desc = "每 5s 为 180/200/220px 内友军施加 3 秒超频增益",
            needsScript = true,
        ),
        family = "status_aura",
        eligible = { spec, _ ->
            RolePool.MEDIC_UNIT in spec.roles ||
                RolePool.MEDIC_BUILD in spec.roles ||
                RolePool.ENGINEER_BUILD in spec.roles ||
                RolePool.SHIELD_BASTION in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL ||
                spec.chassisPool == ChassisPool.AIR
        },
        onTick = { ctx ->
            withCooldown(ctx, "overclock_field", 5_000L) {
                val u = ctx.unit
                val radius = tierScale(ctx.state.tier, 180f, 200f, 220f)
                Units.nearby(u.team, u.x, u.y, radius) { ally ->
                    if (ally.isValid && !ally.dead) {
                        ally.apply(StatusEffects.overclock, 180f)
                    }
                }
                Call.effect(Fx.overdriveWave, u.x, u.y, radius, colorT5Gold)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "warlord_aura",
            name = "超频统帅场",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.ABILITY,
            shortTag = "统帅",
            roleDesc = "T4/T5 统帅核心",
            desc = "每 5s 向 240px 友军按母体血量补盾（T4 0.8%/8% · T5 0.5%/5%）+3s超频；震击敌军 90/140 伤+带电+减速",
            needsScript = true,
        ),
        family = "warlord",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.SHIELD_BASTION in spec.roles ||
                    RolePool.MEDIC_UNIT in spec.roles ||
                    RolePool.ENGINEER_BUILD in spec.roles ||
                    RolePool.ASSAULT_HEAVY in spec.roles ||
                    RolePool.EW_SUPPRESS in spec.roles
                )
        },
        onTick = { ctx ->
            withCooldown(ctx, "warlord_aura", 5_000L) {
                val u = ctx.unit
                val tier = ctx.state.tier
                val motherBase = u.type.health
                val amount = motherBase * (if (tier >= 5) 0.005f else 0.008f)
                val cap = motherBase * (if (tier >= 5) 0.05f else 0.08f)
                val shockDmg = if (tier >= 5) 140f else 90f
                Units.nearby(u.team, u.x, u.y, 240f) { ally ->
                    if (ally.isValid && !ally.dead) {
                        if (ally.shield < cap) {
                            ally.shield = (ally.shield + amount).coerceAtMost(cap)
                        }
                        ally.apply(StatusEffects.overclock, 180f)
                    }
                }
                Units.nearbyEnemies(u.team, u.x, u.y, 240f) { enemy ->
                    if (enemy.isValid && !enemy.dead) {
                        enemy.damage(shockDmg)
                        enemy.apply(StatusEffects.electrified, 90f)
                        enemy.apply(StatusEffects.slow, 150f)
                    }
                }
                Call.effect(Fx.overdriveWave, u.x, u.y, 240f, colorT5Gold)
                Call.effect(Fx.dynamicSpikes, u.x, u.y, 58f, colorT5Gold)
                flashUnitShieldHex(ctx.state, ctx.now, colorT5Gold, 2_000L)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "engineer_boost",
            name = "工程加速",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "工程",
            roleDesc = "工程建造专精",
            desc = "建造速度 4.5/5.5/6.0x，移速 1.45x",
            needsScript = false,
        ),
        family = "engineer",
        eligible = { spec, unitType -> RolePool.ENGINEER_BUILD in spec.roles && unitType.buildSpeed > 0f },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "field_repair_aura",
            name = "战地修复场",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "修场",
            roleDesc = "医疗 / 维修 / 工程",
            desc = "每 3s 修复 190/220/240px 内友方单位与建筑 9%/12%/15% 生命",
            needsScript = true,
        ),
        family = "repair_aura",
        eligible = { spec, _ ->
            RolePool.MEDIC_UNIT in spec.roles ||
                RolePool.MEDIC_BUILD in spec.roles ||
                RolePool.ENGINEER_BUILD in spec.roles
        },
        onTick = { ctx ->
            withCooldown(ctx, "field_repair_aura", 3_000L) {
                val tier = ctx.state.tier
                val radius = tierScale(tier, 190f, 220f, 240f)
                val ratio = tierScale(tier, 0.09f, 0.12f, 0.15f)
                triggerFieldRepair(ctx.unit, radius, ratio, ratio)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "apex_industry",
            name = "极限工业协议",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.ABILITY,
            shortTag = "工业",
            roleDesc = "T4/T5 工程建造终极",
            desc = "建造 8.0x、移速 2.2x、血量 2.5x，每 3s 240px 群修（单位 16%/建筑 18%）",
            needsScript = true,
        ),
        family = "engineer",
        eligible = { spec, unitType ->
            spec.tier >= 4 && RolePool.ENGINEER_BUILD in spec.roles && unitType.buildSpeed > 0f
        },
        onTick = { ctx ->
            withCooldown(ctx, "apex_industry", 3_000L) {
                triggerFieldRepair(ctx.unit, 240f, 0.16f, 0.18f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "energy_arc_field",
            name = "高压能量场",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "电弧",
            roleDesc = "电扰 / 蜘蛛 / 重突击 / 海军",
            desc = "交战或 220px 有敌时每 2.3s 对至多 4/4/5 敌军释放电弧（45/75/110 伤+带电+减速）",
            needsScript = true,
        ),
        family = "emp_arc",
        eligible = { spec, _ ->
            RolePool.EW_SUPPRESS in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                RolePool.ASSAULT_HEAVY in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["energy_arc_field"] ?: 0L)) {
                val maxTargets = if (ctx.state.tier >= 5) 5 else 4
                val enemies = mutableListOf<MindustryUnit>()
                Units.nearbyEnemies(u.team, u.x, u.y, 220f) { enemy ->
                    if (enemy.isValid && !enemy.dead && enemies.size < maxTargets) {
                        enemies += enemy
                    }
                }
                val manualFire = !ctx.state.unitSpec.isUnarmed && u.isShooting
                if (manualFire || enemies.isNotEmpty()) {
                    ctx.cooldowns["energy_arc_field"] = ctx.now + 2_300L
                    val dmg = tierScale(ctx.state.tier, 45f, 75f, 110f)
                    if (enemies.isNotEmpty()) {
                        for (target in enemies) {
                            target.damage(dmg)
                            target.apply(StatusEffects.electrified, 150f)
                            target.apply(StatusEffects.slow, 120f)
                            Call.effect(Fx.chainEmp, u.x, u.y, 0f, colorStormBlue, Vec2(target.x, target.y))
                            Call.effect(Fx.hitEmpSpark, target.x, target.y, 0f, colorStormBlue)
                        }
                    } else {
                        val aimAngle = if (Mathf.dst(u.x, u.y, u.aimX, u.aimY) > 4f) u.angleTo(u.aimX, u.aimY) else u.rotation
                        val ex = u.x + Mathf.cosDeg(aimAngle) * 150f
                        val ey = u.y + Mathf.sinDeg(aimAngle) * 150f
                        Call.effect(Fx.chainEmp, u.x, u.y, 0f, colorStormBlue, Vec2(ex, ey))
                    }
                    Call.effect(Fx.lightningCharge, u.x, u.y, 0f, colorStormBlue)
                    Call.soundAt(Sounds.shootArc, u.x, u.y, 0.9f, 0.7f)
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "suppression_field",
            name = "修复压制场",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "压制",
            roleDesc = "电扰 / 攻城 / 运载",
            desc = "每 3s 压制 200/240/280px 内敌方建筑修复（6s）并施加范围弱化状态",
            needsScript = true,
        ),
        family = "suppress",
        eligible = { spec, _ ->
            RolePool.EW_SUPPRESS in spec.roles ||
                RolePool.SIEGE_ARTILLERY in spec.roles ||
                RolePool.PAYLOAD_CARRIER in spec.roles
        },
        onTick = { ctx ->
            withCooldown(ctx, "suppression_field", 3_000L) {
                val u = ctx.unit
                val radius = tierScale(ctx.state.tier, 200f, 240f, 280f)
                Damage.applySuppression(u.team, u.x, u.y, radius, 60f * 6f, 0f, 0f, u)
                var particleCount = 0
                Units.nearbyBuildings(u.x, u.y, radius) { b ->
                    if (b.team != u.team && b.block.suppressable && particleCount < 16) {
                        particleCount++
                        Call.effect(Fx.regenSuppressParticle, b.x, b.y, 0f, colorSapPurple)
                    }
                }
                Units.nearbyEnemies(u.team, u.x, u.y, radius) { enemy ->
                    if (enemy.isValid && !enemy.dead) {
                        enemy.apply(StatusEffects.sapped, 150f)
                    }
                }
                Call.effect(Fx.dynamicWave, u.x, u.y, radius, colorSapPurple)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "bio_regen",
            name = "生物再生",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.ABILITY,
            shortTag = "再生",
            roleDesc = "虫族 / 蜘蛛 / 肉盾治疗",
            desc = "每 2s 自愈基础血量的 1.5%/2.0%/2.5%",
            needsScript = true,
        ),
        family = "bio_regen",
        weightProvider = { spec -> spec.bioRegenTier.weight },
        eligible = { spec, _ -> spec.bioRegenTier != BioRegenAffinity.NONE },
        onTick = { ctx ->
            withCooldown(ctx, "bio_regen", 2_000L) {
                val u = ctx.unit
                val rate = tierScale(ctx.state.tier, 0.015f, 0.020f, 0.025f)
                u.heal(u.type.health * rate)
                Call.effect(Fx.neoplasmHeal, u.x, u.y, 0f, colorNeoplasm)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "neoplasm_regen_core",
            name = "瘤变再生核",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "瘤核",
            roleDesc = "虫族 / 蜘蛛 / 重甲庇护",
            desc = "每 2s 自回 3.0%/3.8%/4.5% 基础血量（残血翻倍）；每 4s 治疗 120px 友军 5% 生命",
            needsScript = true,
        ),
        family = "bio_regen",
        weightProvider = { spec ->
            when (spec.bioRegenTier) {
                BioRegenAffinity.CORE -> 3.0f
                BioRegenAffinity.SHARED -> 0.7f
                BioRegenAffinity.NONE -> 0f
            }
        },
        eligible = { spec, _ -> spec.bioRegenTier != BioRegenAffinity.NONE },
        onTick = { ctx ->
            val u = ctx.unit
            withCooldown(ctx, "neoplasm_regen_core", 2_000L) {
                val baseRate = tierScale(ctx.state.tier, 0.030f, 0.038f, 0.045f)
                val lowHpMult = if (u.health < u.maxHealth() * 0.5f) 2.0f else 1.0f
                u.heal(u.type.health * baseRate * lowHpMult)
                Call.effect(Fx.neoplasmHeal, u.x, u.y, 0f, colorNeoplasm)
            }
            if (ctx.now >= ctx.state.nextBioTeamHealAt) {
                ctx.state.nextBioTeamHealAt = ctx.now + 4_000L
                var fxEmitted = 0
                Units.nearby(u.team, u.x, u.y, 120f) { ally ->
                    if (ally.isValid && !ally.dead && ally.damaged()) {
                        ally.heal(ally.maxHealth() * 0.05f)
                        if (fxEmitted < 6) {
                            fxEmitted++
                            Call.effect(Fx.heal, ally.x, ally.y, 0f, colorHealGreen)
                        }
                    }
                }
                Call.effect(Fx.neoplasmHeal, u.x, u.y, 0f, colorNeoplasm)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "brood_fission_bay",
            name = "母体裂变舱",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.ABILITY,
            shortTag = "裂变",
            roleDesc = "T4/T5 虫族 / 蜘蛛专属",
            desc = "260px 有敌时每 9s 孵化 2 只限时 20s 的突击瘤蠕虫（单母体上限 4 只）",
            needsScript = true,
        ),
        family = "bio_spawn",
        eligible = { spec, _ ->
            spec.tier >= 4 && (RolePool.NEOPLASM_BIO in spec.roles || RolePool.SAP_ARACHNID in spec.roles)
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["brood_fission_bay"] ?: 0L)) {
                val hasEnemy = Units.closestTarget(u.team, u.x, u.y, 260f) != null
                if (hasEnemy) {
                    val existing = countActiveChildrenFor(u.id)
                    if (existing < 4) {
                        val renaleType = resolveUnitType("renale")
                        if (renaleType != null && isUnitAvailableInCurrentMap(u.team, renaleType)) {
                            ctx.cooldowns["brood_fission_bay"] = ctx.now + 9_000L
                            val toSpawn = (4 - existing).coerceAtMost(2)
                            for (i in 0 until toSpawn) {
                                if (!Units.canCreate(u.team, renaleType)) break
                                val angle = u.rotation + (if (i == 0) -35f else 35f) + (Random.nextFloat() * 16f - 8f)
                                val dist = u.type.hitSize * 0.55f + 14f
                                val cx = (u.x + Mathf.cosDeg(angle) * dist).coerceIn(16f, (Vars.world.unitWidth() - 16f).coerceAtLeast(16f))
                                val cy = (u.y + Mathf.sinDeg(angle) * dist).coerceIn(16f, (Vars.world.unitHeight() - 16f).coerceAtLeast(16f))
                                val child = renaleType.create(u.team).apply {
                                    set(cx, cy)
                                    rotation(angle)
                                    val dyn = applyDynamicStatus()
                                    dyn.healthMultiplier = 1.4f
                                    dyn.speedMultiplier = 1.3f
                                    dyn.damageMultiplier = 1.0f
                                    dyn.reloadMultiplier = 1.0f
                                    dyn.buildSpeedMultiplier = 1.0f
                                    dyn.dragMultiplier = 1.0f
                                    dyn.armorOverride = -1f
                                    controller(HugAI())
                                    add()
                                }
                                spawnedBroodChildren[child.id] = SpawnedChildState(
                                    unitId = child.id,
                                    unit = child,
                                    parentUnitId = u.id,
                                    expireAtMillis = ctx.now + 20_000L,
                                )
                            }
                            Call.effect(Fx.neoplasmSplat, u.x, u.y, 0f, colorNeoplasm)
                        }
                    }
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "cryo_freeze_field",
            name = "低温冻凝场",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.ABILITY,
            shortTag = "冻场",
            roleDesc = "医疗 / 庇护 / 海空 / 攻城",
            desc = "每 3.5s 对 180/200/220px 内敌军施加 3 秒冷冻减速",
            needsScript = true,
        ),
        family = "elem_cold",
        eligible = { spec, _ ->
            RolePool.MEDIC_UNIT in spec.roles ||
                RolePool.MEDIC_BUILD in spec.roles ||
                RolePool.SHIELD_BASTION in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL ||
                spec.chassisPool == ChassisPool.AIR ||
                RolePool.SIEGE_ARTILLERY in spec.roles
        },
        onTick = { ctx ->
            withCooldown(ctx, "cryo_freeze_field", 3_500L) {
                val u = ctx.unit
                val radius = tierScale(ctx.state.tier, 180f, 200f, 220f)
                Units.nearbyEnemies(u.team, u.x, u.y, radius) { enemy ->
                    if (enemy.isValid && !enemy.dead) {
                        enemy.apply(StatusEffects.freezing, 180f)
                    }
                }
                Call.effect(Fx.dynamicWave, u.x, u.y, radius, colorCryoBlue)
            }
        },
    ),

    // ---------------- 武器模块（22 个）----------------
    // 普通武器模块（6）
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_scorch_flame",
            name = "烈焰喷射口",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.WEAPON,
            shortTag = "烈焰",
            roleDesc = "灼热近战（火浪弹）",
            desc = "120px 每 1.4s 扇形喷射 3~4 道高温火焰（附燃烧）",
            needsScript = true,
        ),
        family = "wpn_flame",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                RolePool.ASSAULT_HEAVY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_scorch_flame"] ?: 0L)) {
                val bullet = scorchPyraBullet ?: scorchCoalBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 120f, airAllowed = false, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_scorch_flame"] = ctx.now + 1_400L
                val shots = if (ctx.state.tier >= 5) 4 else 3
                val lifeScl = if (aim.dist > 60f) (aim.dist / 64f).coerceIn(1.0f, 1.9f) else 1f
                fireTurretBurst(u, bullet, aim, shots, 7.5f, dmgScale = tierScale(ctx.state.tier, 1.0f, 1.15f, 1.3f), overrideLifeScl = lifeScl)
                Call.effect(Fx.shootPyraFlame, u.x, u.y, aim.angle, colorFlameRed)
                Call.soundAt(Sounds.shootFlame, u.x, u.y, 0.85f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_hail_mortar",
            name = "冰雹迫击副炮",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.WEAPON,
            shortTag = "冰雹",
            roleDesc = "远程抛射（冰雹弹）",
            desc = "260px 每 2.4s 抛射 2~3 发硅/硫火迫击炮弹",
            needsScript = true,
        ),
        family = "wpn_mortar",
        eligible = { spec, _ ->
            RolePool.SIEGE_ARTILLERY in spec.roles ||
                spec.chassisPool == ChassisPool.LEGS ||
                RolePool.SAP_ARACHNID in spec.roles ||
                spec.chassisPool == ChassisPool.HEAVY_GROUND
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_hail_mortar"] ?: 0L)) {
                val bullet = (if (Random.nextBoolean()) hailSiliconBullet else hailPyraBullet)
                    ?: hailSiliconBullet ?: hailPyraBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 260f, airAllowed = false, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_hail_mortar"] = ctx.now + 2_400L
                val shots = if (ctx.state.tier >= 4) 3 else 2
                fireTurretBurst(u, bullet, aim, shots, 6f, dmgScale = tierScale(ctx.state.tier, 1.0f, 1.2f, 1.35f))
                Call.soundAt(Sounds.shootArtillerySmall, u.x, u.y, 0.8f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_water_cannon",
            name = "高压水炮",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.WEAPON,
            shortTag = "水炮",
            roleDesc = "辅助击退（海啸水弹）",
            desc = "200px 每 1.6s 齐射 4 发高压水弹（强击退+潮湿）",
            needsScript = true,
        ),
        family = "wpn_liquid_water",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.NAVAL ||
                RolePool.EW_SUPPRESS in spec.roles ||
                RolePool.MEDIC_UNIT in spec.roles ||
                RolePool.MEDIC_BUILD in spec.roles ||
                RolePool.SHIELD_BASTION in spec.roles ||
                RolePool.UNARMED_BODY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_water_cannon"] ?: 0L)) {
                val bullet = waterLiquidBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 200f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_water_cannon"] = ctx.now + 1_600L
                fireTurretBurst(u, bullet, aim, 4, 6f, overrideLifeScl = 1.05f, preserveLiquidDmg = true)
                Call.effect(Fx.shootLiquid, u.x, u.y, aim.angle, colorShieldCyan)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_tar_sprayer",
            name = "焦油喷洒器",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.WEAPON,
            shortTag = "焦油",
            roleDesc = "黏滞减速（海啸油弹）",
            desc = "200px 每 2.0s 喷洒 3 发焦油弹（铺油+高额减速）",
            needsScript = true,
        ),
        family = "wpn_liquid_oil",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                RolePool.SIEGE_ARTILLERY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_tar_sprayer"] ?: 0L)) {
                val bullet = oilLiquidBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 200f, airAllowed = false, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_tar_sprayer"] = ctx.now + 2_000L
                fireTurretBurst(u, bullet, aim, 3, 9f, overrideLifeScl = 1.05f, preserveLiquidDmg = true)
                Call.effect(Fx.shootLiquid, u.x, u.y, aim.angle, colorOilDark)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_diffuse_shotgun",
            name = "扩散震退霰弹",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.WEAPON,
            shortTag = "扩散",
            roleDesc = "近战击退（扩散炮弹）",
            desc = "170px 每 2.2s 扇形 26° 齐射 4~5 发击退重霰弹",
            needsScript = true,
        ),
        family = "wpn_shotgun",
        eligible = { spec, _ ->
            RolePool.ASSAULT_HEAVY in spec.roles ||
                spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                RolePool.SHIELD_BASTION in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.UNARMED_BODY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_diffuse_shotgun"] ?: 0L)) {
                val bullet = (if (Random.nextBoolean()) diffuseGraphiteBullet else diffuseSiliconBullet)
                    ?: diffuseGraphiteBullet ?: diffuseSiliconBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 170f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_diffuse_shotgun"] = ctx.now + 2_200L
                val shots = if (ctx.state.tier >= 5) 5 else 4
                val lifeScl = (185f / bulletEffectiveRange(bullet)).coerceIn(0.45f, 1.0f)
                fireTurretBurst(u, bullet, aim, shots, 26f / (shots - 1), dmgScale = tierScale(ctx.state.tier, 0.9f, 1.05f, 1.25f), overrideLifeScl = lifeScl)
                Call.effect(Fx.shootSmokeSquareSparse, u.x, u.y, aim.angle, colorFlameRed)
                Call.soundAt(Sounds.shootDiffuse, u.x, u.y, 0.85f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_swarmer_micro",
            name = "蜂群追踪微导",
            tier = ModuleTier.COMMON,
            kind = ModuleKind.WEAPON,
            shortTag = "蜂群",
            roleDesc = "制导微导（蜂群弹）",
            desc = "280px 每 2.6s 发射 3~4 枚蜂群追踪微型导弹",
            needsScript = true,
        ),
        family = "wpn_swarmer",
        eligible = { spec, _ ->
            RolePool.MISSILE_BARRAGE in spec.roles ||
                spec.chassisPool == ChassisPool.AIR ||
                spec.chassisPool == ChassisPool.NAVAL ||
                RolePool.PAYLOAD_CARRIER in spec.roles ||
                RolePool.UNARMED_BODY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_swarmer_micro"] ?: 0L)) {
                val bullet = swarmerBullets.randomOrNull() ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 280f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_swarmer_micro"] = ctx.now + 2_600L
                val shots = if (ctx.state.tier >= 4) 4 else 3
                fireTurretBurst(u, bullet, aim, shots, 7f, dmgScale = tierScale(ctx.state.tier, 1.05f, 1.2f, 1.4f))
                Call.soundAt(Sounds.shootMissile, u.x, u.y, 0.85f, 1.15f)
            }
        },
    ),

    // 史诗武器模块（9）
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_fuse_shrapnel",
            name = "雷光穿甲霰弹",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "雷光",
            roleDesc = "近战撕裂（雷光弹）",
            desc = "150px 每 2.2s 齐射 3 道对空地穿透电浆光刃",
            needsScript = true,
        ),
        family = "wpn_shotgun",
        eligible = { spec, _ ->
            RolePool.ASSAULT_HEAVY in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL ||
                spec.chassisPool == ChassisPool.HEAVY_GROUND
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_fuse_shrapnel"] ?: 0L)) {
                val bullet = fuseBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 150f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_fuse_shrapnel"] = ctx.now + 2_200L
                fireTurretBurst(u, bullet, aim, 3, 15f, dmgScale = tierScale(ctx.state.tier, 0.9f, 1.1f, 1.3f))
                Call.soundAt(Sounds.shootFuse, u.x, u.y, 0.85f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_disperse_aa",
            name = "驱离防空机炮",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "防空",
            roleDesc = "防空补盲（驱离炮弹）",
            desc = "320px 仅索敌空中单位，每 1.8s 连射 3~4 发防空高爆弹",
            needsScript = true,
        ),
        family = "wpn_aa",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.AIR ||
                !spec.canTargetAir ||
                RolePool.UNARMED_BODY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_disperse_aa"] ?: 0L)) {
                val bullet = (if (Random.nextBoolean()) disperseSurgeBullet else disperseSiliconBullet)
                    ?: disperseSurgeBullet ?: disperseSiliconBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 320f, airAllowed = true, groundAllowed = false, airOnly = true)
                    ?: return@ModuleDef
                ctx.cooldowns["wpn_disperse_aa"] = ctx.now + 1_800L
                val shots = if (ctx.state.tier >= 5) 4 else 3
                fireTurretBurst(u, bullet, aim, shots, 5f, dmgScale = tierScale(ctx.state.tier, 1.0f, 1.15f, 1.35f))
                Call.effect(Fx.shootBig2, u.x, u.y, aim.angle, colorStormBlue)
                Call.soundAt(Sounds.shootDisperse, u.x, u.y, 0.85f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_breach_pierce",
            name = "撕裂穿甲副炮",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "撕裂",
            roleDesc = "重穿压制（撕裂弹）",
            desc = "280px 每 2.3s 齐射 2~3 发碳化/钨穿甲弹",
            needsScript = true,
        ),
        family = "wpn_heavy_aux",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                RolePool.ASSAULT_HEAVY in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_breach_pierce"] ?: 0L)) {
                val bullet = breachBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 280f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_breach_pierce"] = ctx.now + 2_300L
                val shots = if (ctx.state.tier >= 4) 3 else 2
                fireTurretBurst(u, bullet, aim, shots, 5f, dmgScale = tierScale(ctx.state.tier, 0.9f, 1.1f, 1.3f))
                Call.effect(Fx.shootBigColor, u.x, u.y, aim.angle, colorShieldCyan)
                Call.soundAt(Sounds.shootBreachCarbide, u.x, u.y, 0.85f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_pierce_aux",
            name = "破甲副炮",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "破甲",
            roleDesc = "四风格重型副炮",
            desc = "340px 每 2.5s 按单位品系发射蓝瑟/浪涌/幽灵/气旋破甲弹幕",
            needsScript = true,
        ),
        family = "wpn_heavy_aux",
        eligible = { spec, _ ->
            RolePool.SIEGE_ARTILLERY in spec.roles ||
                RolePool.PRECISION_BEAM in spec.roles ||
                RolePool.ASSAULT_HEAVY in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_pierce_aux"] ?: 0L)) {
                val style = ctx.state.unitSpec.auxStyle
                val bullet = auxGunBulletsByStyle[style] ?: lancerBeamBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 340f, airAllowed = bullet.collidesAir, groundAllowed = bullet.collidesGround)
                    ?: return@ModuleDef
                ctx.cooldowns["wpn_pierce_aux"] = ctx.now + 2_500L
                val shots = if (ctx.state.tier == 3) 2 else 3
                val dmgScale = tierScale(ctx.state.tier, 0.90f, 1.15f, 1.40f)
                val front = u.type.hitSize * 0.55f + 6f
                val effRange = bulletEffectiveRange(bullet)
                val lifeOverride = if (!bullet.scaleLife && bullet !is LaserBulletType && aim.dist > front + effRange * 0.85f) {
                    ((aim.dist - front + 32f) / effRange).coerceIn(1.0f, 1.75f)
                } else {
                    -1f
                }
                fireTurretBurst(u, bullet, aim, shots, 4.5f, dmgScale = dmgScale, velScl = 1.05f, overrideLifeScl = lifeOverride)
                Call.effect(Fx.shootBig, u.x, u.y, aim.angle, colorT5Gold)
                val sound = if (style == AuxGunStyle.BEAM) Sounds.shootLancer else Sounds.shootRipple
                Call.soundAt(sound, u.x, u.y, 0.95f, 0.65f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_mini_missile_pod",
            name = "微型导弹巢",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "小导",
            roleDesc = "实体微导齐射",
            desc = "320px 每 3.2s 齐射 4~5 枚追踪小导弹（跟随本单位瞄准方向制导）",
            needsScript = true,
        ),
        family = "missile_entity",
        eligible = { spec, _ ->
            RolePool.MISSILE_BARRAGE in spec.roles ||
                spec.chassisPool == ChassisPool.AIR ||
                spec.chassisPool == ChassisPool.NAVAL ||
                RolePool.ASSAULT_HEAVY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_mini_missile_pod"] ?: 0L)) {
                val missileTypes = availableSmallMissileTypes()
                if (missileTypes.isEmpty()) return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 320f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_mini_missile_pod"] = ctx.now + 3_200L
                val count = if (ctx.state.tier >= 5) 5 else 4
                val half = (count - 1) / 2f
                val airPreferred = if (aim.targetFlying) resolveUnitType("anthicus-missile") else null
                for (i in 0 until count) {
                    val idxOffset = i - half
                    val spread = idxOffset * 9f + (Random.nextFloat() * 3f - 1.5f)
                    val side = idxOffset * 4f
                    val mType = airPreferred ?: missileTypes.random()
                    spawnTrackedMissile(u, mType, aim.angle, spread, side, aim.tx, aim.ty)
                }
                Call.effect(Fx.shootBigSmoke, u.x, u.y, aim.angle, colorMissileOrange)
                Call.soundAt(Sounds.shootMissileSmall, u.x, u.y, 1f, 0.65f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_slag_melter",
            name = "矿渣熔蚀炮",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "矿渣",
            roleDesc = "持续灼烧（海啸矿渣弹）",
            desc = "220px 每 2.4s 发射 4 发高温矿渣弹（留矿渣洼+熔化）",
            needsScript = true,
        ),
        family = "wpn_liquid_slag",
        eligible = { spec, _ ->
            spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                RolePool.SAP_ARACHNID in spec.roles ||
                RolePool.NEOPLASM_BIO in spec.roles ||
                spec.chassisPool == ChassisPool.NAVAL
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_slag_melter"] ?: 0L)) {
                val bullet = slagLiquidBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 220f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_slag_melter"] = ctx.now + 2_400L
                fireTurretBurst(u, bullet, aim, 4, 6f, overrideLifeScl = 1.12f, preserveLiquidDmg = true)
                Call.effect(Fx.shootLiquid, u.x, u.y, aim.angle, colorMissileOrange)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_titan_corrode",
            name = "泰坦腐蚀云炮",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "腐炮",
            roleDesc = "腐蚀重炮（氧化物泰坦）",
            desc = "300px 每 3.0s 轰出 1~2 发泰坦氧化物腐蚀重炮",
            needsScript = true,
        ),
        family = "wpn_corrode",
        eligible = { spec, _ ->
            RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                RolePool.SIEGE_ARTILLERY in spec.roles
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_titan_corrode"] ?: 0L)) {
                val bullet = titanCorrodeBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 300f, airAllowed = false, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_titan_corrode"] = ctx.now + 3_000L
                val shots = if (ctx.state.tier >= 5) 2 else 1
                fireTurretBurst(u, bullet, aim, shots, 7f, dmgScale = tierScale(ctx.state.tier, 0.85f, 1.0f, 1.2f))
                Call.effect(Fx.shootSmokeTitan, u.x, u.y, aim.angle, colorNeoplasm)
                Call.soundAt(Sounds.shootTank, u.x, u.y, 0.9f, 0.9f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_sap_tendril",
            name = "弱化吸血触",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "吸血",
            roleDesc = "虫族 / 蜘蛛专属",
            desc = "120px 自动对至多 2~3 敌军发射弱化束并汲取 50% 伤害回血",
            needsScript = true,
        ),
        family = "wpn_bio_leech",
        eligible = { spec, _ -> RolePool.NEOPLASM_BIO in spec.roles || RolePool.SAP_ARACHNID in spec.roles },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_sap_tendril"] ?: 0L)) {
                val bullet = spiroctSapBullet ?: return@ModuleDef
                val maxTargets = if (ctx.state.tier >= 5) 3 else 2
                val targets = mutableListOf<MindustryUnit>()
                Units.nearbyEnemies(u.team, u.x, u.y, 120f) { enemy ->
                    if (enemy.isValid && !enemy.dead && targets.size < maxTargets) {
                        targets += enemy
                    }
                }
                if (targets.isNotEmpty()) {
                    ctx.cooldowns["wpn_sap_tendril"] = ctx.now + 1_800L
                    val dmg = tierScale(ctx.state.tier, 28f, 40f, 55f)
                    val front = u.type.hitSize * 0.55f + 4f
                    var totalDealt = 0f
                    for (enemy in targets) {
                        val dist = Mathf.dst(u.x, u.y, enemy.x, enemy.y)
                        val angle = u.angleTo(enemy.x, enemy.y)
                        val startDist = if (dist > front + 65f) (dist - 66f).coerceAtLeast(front) else front
                        val sx = u.x + Mathf.cosDeg(angle) * startDist
                        val sy = u.y + Mathf.sinDeg(angle) * startDist
                        val beforeHp = enemy.health + enemy.shield
                        Call.createBullet(bullet, u.team, sx, sy, angle, dmg, 1f, 1f)
                        Call.effect(Fx.pointBeam, enemy.x, enemy.y, 0f, colorSapPurple, Vec2(u.x, u.y))
                        enemy.apply(StatusEffects.sapped, 180f)
                        val afterHp = enemy.health + enemy.shield
                        totalDealt += max(dmg * 0.6f, beforeHp - afterHp)
                    }
                    u.heal(totalDealt * 0.5f)
                    Call.effect(Fx.neoplasmHeal, u.x, u.y, 0f, colorNeoplasm)
                    Call.soundAt(Sounds.shootSap, u.x, u.y, 0.85f, 1.0f)
                }
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_corrode_crush",
            name = "腐蚀碾压波",
            tier = ModuleTier.EPIC,
            kind = ModuleKind.WEAPON,
            shortTag = "腐波",
            roleDesc = "虫族 / 蜘蛛 / 碾压坦克",
            desc = "85/105/135px 有敌自动震荡（65/110/165 伤+腐蚀状态）",
            needsScript = true,
        ),
        family = "wpn_bio_crush",
        eligible = { spec, _ ->
            RolePool.NEOPLASM_BIO in spec.roles ||
                RolePool.SAP_ARACHNID in spec.roles ||
                spec.isCrushingTank
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_corrode_crush"] ?: 0L)) {
                val radius = tierScale(ctx.state.tier, 85f, 105f, 135f)
                val hasEnemy = Units.closestTarget(u.team, u.x, u.y, radius) != null
                if (hasEnemy) {
                    ctx.cooldowns["wpn_corrode_crush"] = ctx.now + 1_500L
                    val dmg = tierScale(ctx.state.tier, 65f, 110f, 165f)
                    Damage.damage(u.team, u.x, u.y, radius, dmg)
                    Units.nearbyEnemies(u.team, u.x, u.y, radius) { enemy ->
                        if (enemy.isValid && !enemy.dead) {
                            enemy.apply(StatusEffects.corroded, 180f)
                        }
                    }
                    Call.effect(Fx.dynamicWave, u.x, u.y, radius, colorNeoplasm)
                    Call.effect(Fx.corrosionVapor, u.x, u.y, 0f, colorNeoplasm)
                }
            }
        },
    ),

    // 传说武器模块（7 —— 仅 T4 / T5）
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_scathe_bay",
            name = "创伤导弹舱",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "创伤",
            roleDesc = "T4/T5 远程重导弹",
            desc = "420px 每 4.2s 齐射 2 枚创伤重导弹（与微型导弹巢互斥）",
            needsScript = true,
        ),
        family = "missile_entity",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.MISSILE_BARRAGE in spec.roles ||
                    spec.chassisPool == ChassisPool.AIR ||
                    spec.chassisPool == ChassisPool.NAVAL ||
                    RolePool.ASSAULT_HEAVY in spec.roles ||
                    RolePool.SIEGE_ARTILLERY in spec.roles
                )
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_scathe_bay"] ?: 0L)) {
                val scatheTypes = availableScatheMissileTypes()
                if (scatheTypes.isEmpty()) return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 420f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_scathe_bay"] = ctx.now + 4_200L
                val spreads = floatArrayOf(-9f, 9f)
                val sides = floatArrayOf(-6f, 6f)
                for (i in 0..1) {
                    spawnTrackedMissile(u, scatheTypes.random(), aim.angle, spreads[i], sides[i], aim.tx, aim.ty)
                }
                Call.effect(Fx.shootBig, u.x, u.y, aim.angle, colorMissileOrange)
                Call.soundAt(Sounds.shootScathe, u.x, u.y, 1f, 0.85f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_foreshadow_rail",
            name = "厄兆磁轨炮",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "磁轨",
            roleDesc = "T4/T5 超远狙击",
            desc = "380px 每 2.8s 发射 1~2 道 750/950 伤厄兆磁轨贯穿光束",
            needsScript = true,
        ),
        family = "wpn_rail",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.PRECISION_BEAM in spec.roles ||
                    RolePool.SIEGE_ARTILLERY in spec.roles ||
                    RolePool.ASSAULT_HEAVY in spec.roles
                )
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_foreshadow_rail"] ?: 0L)) {
                val bullet = foreshadowRailBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 380f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_foreshadow_rail"] = ctx.now + 2_800L
                val shots = if (ctx.state.tier >= 5) 2 else 1
                val railDmg = if (ctx.state.tier >= 5) 950f else 750f
                fireTurretBurst(u, bullet, aim, shots, 3.5f, fixedDmg = railDmg)
                Call.effect(Fx.instShoot, u.x, u.y, aim.angle, colorT5Gold)
                Call.effect(Fx.scatheSlash, u.x, u.y, aim.angle, colorT5Gold)
                Call.effect(Fx.pointBeam, u.x, u.y, 0f, colorT5Gold, Vec2(aim.tx, aim.ty))
                Call.soundAt(Sounds.shootForeshadow, u.x, u.y, 1f, 0.85f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_b29_nuke",
            name = "荷包蛋核爆舱",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "核爆",
            roleDesc = "T4 雷霆(quad) 专属",
            desc = "14s 装填，开火脚下核爆（140px / 3400 真伤含自伤；距己方核心 ≤12 格安全锁定）",
            needsScript = true,
        ),
        family = "wpn_nuke",
        eligible = { spec, _ -> spec.id == "quad" },
        onTick = { ctx ->
            val u = ctx.unit
            val s = ctx.state
            val ready = ctx.now >= s.nextNukeReadyAt
            if (ready) {
                if (ctx.now >= s.nextNukeAuraAt) {
                    s.nextNukeAuraAt = ctx.now + 950L
                    Call.effect(Fx.dynamicSpikes, u.x, u.y, 26f, colorNukeReadyOrange)
                    Call.effect(Fx.circleColorSpark, u.x, u.y, 0f, colorNukeReadyPurple)
                }
                if (u.isShooting) {
                    if (isNearFriendlyCore(u, 12f)) {
                        if (ctx.now - s.lastNukeWarnAt >= 2_500L) {
                            s.lastNukeWarnAt = ctx.now
                            Call.label(
                                "[scarlet]⚠ 距己方核心≤12格，核弹保险锁定",
                                2.0f,
                                u.x,
                                u.y + u.type.hitSize * 0.65f + 22f,
                            )
                            u.getPlayer()?.sendMessage("[scarlet][B29 核爆保险] 距离己方核心不足 12 格，已禁止引爆（未消耗冷却）。")
                        }
                    } else {
                        val nx = u.x
                        val ny = u.y
                        Call.effect(Fx.impactReactorExplosion, nx, ny, 0f, colorNukeExplosion)
                        Call.effect(Fx.scatheExplosion, nx, ny, 0f, colorNukeReadyOrange)
                        Call.effect(Fx.scatheLight, nx, ny, 0f, colorT5Gold)
                        Call.effect(Fx.dynamicWave, nx, ny, 140f, colorNukeReadyPurple)
                        Call.soundAt(Sounds.explosionReactor, nx, ny, 1f, 1f)
                        Damage.damage(nx, ny, 140f, 3400f)
                        s.nextNukeReadyAt = ctx.now + 14_000L
                        s.nextLabelRefreshAt = 0L
                    }
                }
            } else if (ctx.now >= s.nextNukeAuraAt) {
                s.nextNukeAuraAt = ctx.now + 950L
                Call.effect(Fx.colorTrail, u.x, u.y, 3.2f, colorNukeReadyPurple)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_navanax_emp",
            name = "龙王电磁爆",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "电爆",
            roleDesc = "T4/T5 电扰压制（完整 EMP）",
            desc = "320px 锁敌每 4.0s 发射 1~2 发龙王 EMP（300% 电力破坏+友方超速与修复）",
            needsScript = true,
        ),
        family = "wpn_emp",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.EW_SUPPRESS in spec.roles ||
                    spec.chassisPool == ChassisPool.NAVAL ||
                    RolePool.SHIELD_BASTION in spec.roles ||
                    spec.chassisPool == ChassisPool.AIR ||
                    RolePool.UNARMED_BODY in spec.roles
                )
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_navanax_emp"] ?: 0L)) {
                val bullet = navanaxEmpBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(
                    u,
                    ctx.state.unitSpec,
                    320f,
                    airAllowed = true,
                    groundAllowed = true,
                    requireEnemyTarget = true,
                ) ?: return@ModuleDef
                ctx.cooldowns["wpn_navanax_emp"] = ctx.now + 4_000L
                val shots = if (ctx.state.tier >= 5) 2 else 1
                fireTurretBurst(u, bullet, aim, shots, 7f, dmgScale = if (ctx.state.tier >= 5) 1.25f else 1.0f)
                Call.soundAt(Sounds.shootNavanax, u.x, u.y, 0.9f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_titan_cluster",
            name = "泰坦子母重炮",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "子母",
            roleDesc = "T4/T5 碳化重炮（12 枚子母弹）",
            desc = "360px 每 3.4s 发射 1~2 发泰坦碳化裂片子母重炮",
            needsScript = true,
        ),
        family = "wpn_siege_leg",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.SIEGE_ARTILLERY in spec.roles ||
                    spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                    spec.chassisPool == ChassisPool.LEGS
                )
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_titan_cluster"] ?: 0L)) {
                val bullet = titanClusterBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 360f, airAllowed = false, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_titan_cluster"] = ctx.now + 3_400L
                val shots = if (ctx.state.tier >= 5) 2 else 1
                fireTurretBurst(u, bullet, aim, shots, 6f, dmgScale = if (ctx.state.tier >= 5) 1.2f else 1.0f)
                Call.effect(Fx.shootSmokeTitan, u.x, u.y, aim.angle, colorMissileOrange)
                Call.soundAt(Sounds.shootTank, u.x, u.y, 0.95f, 0.9f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_afflict_orb",
            name = "劫难裂变球炮",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "劫难",
            roleDesc = "T4/T5 裂变能量球",
            desc = "360px 每 3.6s 发射 1~2 发劫难裂变球（沿途与爆裂释放海量穿甲追踪子球）",
            needsScript = true,
        ),
        family = "wpn_energy_leg",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.PRECISION_BEAM in spec.roles ||
                    spec.chassisPool == ChassisPool.AIR ||
                    RolePool.EW_SUPPRESS in spec.roles ||
                    RolePool.SAP_ARACHNID in spec.roles
                )
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_afflict_orb"] ?: 0L)) {
                val bullet = afflictOrbBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 360f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_afflict_orb"] = ctx.now + 3_600L
                val shots = if (ctx.state.tier >= 5) 2 else 1
                fireTurretBurst(u, bullet, aim, shots, 8f, dmgScale = if (ctx.state.tier >= 5) 1.2f else 1.0f)
                Call.effect(Fx.shootSmokeTitan, u.x, u.y, aim.angle, colorT5Gold)
                Call.soundAt(Sounds.shootAfflict, u.x, u.y, 0.9f, 1.0f)
            }
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "wpn_smite_star",
            name = "天谴星雷主炮",
            tier = ModuleTier.LEGENDARY,
            kind = ModuleKind.WEAPON,
            shortTag = "天谴",
            roleDesc = "T4/T5 星雷重炮（天谴主炮）",
            desc = "340px 每 3.2s 齐射 2 发天谴穿 4 星雷重炮（沿途高频劈雷）",
            needsScript = true,
        ),
        family = "wpn_energy_leg",
        eligible = { spec, _ ->
            spec.tier >= 4 && (
                RolePool.ASSAULT_HEAVY in spec.roles ||
                    spec.chassisPool == ChassisPool.HEAVY_GROUND ||
                    spec.chassisPool == ChassisPool.NAVAL
                )
        },
        onTick = { ctx ->
            val u = ctx.unit
            if (ctx.now >= (ctx.cooldowns["wpn_smite_star"] ?: 0L)) {
                val bullet = smiteStarBullet ?: return@ModuleDef
                val aim = resolveWeaponAim(u, ctx.state.unitSpec, 340f, airAllowed = true, groundAllowed = true) ?: return@ModuleDef
                ctx.cooldowns["wpn_smite_star"] = ctx.now + 3_200L
                fireTurretBurst(u, bullet, aim, 2, 10f, dmgScale = if (ctx.state.tier >= 5) 1.15f else 0.95f)
                Call.effect(Fx.shootSmokeSmite, u.x, u.y, aim.angle, colorT5Gold)
                Call.soundAt(Sounds.shootSmite, u.x, u.y, 0.9f, 1.0f)
            }
        },
    ),
)

private val moduleDefById = moduleDefs.associateBy { it.info.id }

// ===== 14 台招牌命名预设（35% 招牌 / 65% 随机双槽）=====

private val signaturePresetDefs: List<SignaturePresetDef> = listOf(
    // T3 (4)
    SignaturePresetDef(
        id = "industrial_miracle",
        name = "工业奇迹",
        unitId = "mega",
        tier = 3,
        moduleIds = listOf("engineer_boost", "field_repair_aura", "wpn_water_cannon"),
        timedSeconds = 0,
        summary = "基建与战地双修特例，极速建造配 190px 群修与高压水炮掩护",
        shortLabel = "工业奇迹",
    ),
    SignaturePresetDef(
        id = "sky_bryde",
        name = "浮空戟鲸",
        unitId = "bryde",
        tier = 3,
        moduleIds = listOf("naval_flight", "wpn_pierce_aux", "wpn_swarmer_micro"),
        timedSeconds = 0,
        summary = "海军破壁越障，永续凌空配重型破甲副炮与蜂群微导齐射",
        shortLabel = "浮空戟鲸",
    ),
    SignaturePresetDef(
        id = "arc_spiroct",
        name = "电弧血蛭",
        unitId = "spiroct",
        tier = 3,
        moduleIds = listOf("energy_arc_field", "wpn_scorch_flame", "wpn_diffuse_shotgun"),
        timedSeconds = 0,
        summary = "近战清场蛛魔，电弧牵制配合火焰喷射与扩散重霰弹贴脸爆发",
        shortLabel = "电弧血蛭",
    ),
    SignaturePresetDef(
        id = "nest_renale",
        name = "噬巢瘤蠕虫",
        unitId = "renale",
        tier = 3,
        moduleIds = listOf("bio_regen", "wpn_corrode_crush", "wpn_tar_sprayer"),
        timedSeconds = 0,
        summary = "单只高倍异变瘤虫，自愈再生配焦油黏滞与腐蚀碾压波近身缠斗",
        shortLabel = "噬巢瘤虫",
    ),
    // T4 (5)
    SignaturePresetDef(
        id = "b29_quad",
        name = "B29 荷包蛋运载机",
        unitId = "quad",
        tier = 4,
        moduleIds = listOf("heavy_bastion", "regen_shield", "wpn_b29_nuke"),
        timedSeconds = 0,
        summary = "14s 核爆空投机，4.2x 血厚甲重装铁壁+高能再生盾连扛自伤",
        shortLabel = "B29核爆机",
        b29ExtraThick = true,
    ),
    SignaturePresetDef(
        id = "battlefield_vela",
        name = "战地灾星",
        unitId = "vela",
        tier = 4,
        moduleIds = listOf("heavy_bastion", "field_repair_aura", "wpn_pierce_aux"),
        timedSeconds = 0,
        summary = "陆战重装核心，集铁壁抗伤、战地修复场与破甲激光副炮于一体",
        shortLabel = "战地灾星",
    ),
    SignaturePresetDef(
        id = "sky_sei",
        name = "浮空蛟龙",
        unitId = "sei",
        tier = 4,
        moduleIds = listOf("naval_flight", "heavy_bastion", "wpn_scathe_bay"),
        timedSeconds = 0,
        summary = "凌空战列巡洋舰，厚盾铁壁配双发追踪创伤重导弹舱",
        shortLabel = "浮空蛟龙",
    ),
    SignaturePresetDef(
        id = "sky_aegires",
        name = "浮空玄武",
        unitId = "aegires",
        tier = 4,
        moduleIds = listOf("naval_flight", "shield_regen_field", "wpn_navanax_emp"),
        timedSeconds = 0,
        summary = "凌空电磁盾舰，持续按母体比例为友军充盾并发射完整 EMP 爆裂球",
        shortLabel = "浮空玄武",
    ),
    SignaturePresetDef(
        id = "parasite_arkyid",
        name = "寄生毒蛊",
        unitId = "arkyid",
        tier = 4,
        moduleIds = listOf("neoplasm_regen_core", "reactive_plate", "wpn_titan_corrode"),
        timedSeconds = 0,
        summary = "生物重装蜘蛛，双再生盾甲配泰坦氧化物腐蚀云远程覆盖",
        shortLabel = "寄生毒蛊",
    ),
    // T5 (5, 180s)
    SignaturePresetDef(
        id = "iron_reign",
        name = "铁幕王座",
        unitId = "reign",
        tier = 5,
        moduleIds = listOf("heavy_bastion", "warlord_aura", "reactive_plate", "wpn_scathe_bay", "wpn_smite_star"),
        timedSeconds = 180,
        summary = "180s 正面终极霸主，重甲统帅光环配创伤重导弹与天谴星雷主炮",
        shortLabel = "铁幕王座",
    ),
    SignaturePresetDef(
        id = "sky_omura",
        name = "浮空海神",
        unitId = "omura",
        tier = 5,
        moduleIds = listOf("naval_flight", "titan_firepower", "lightning_thruster", "wpn_scathe_bay", "wpn_foreshadow_rail"),
        timedSeconds = 180,
        summary = "180s 全域制空磁轨巨舰，泰坦火力+闪电助推+创伤与厄兆磁轨齐射",
        shortLabel = "浮空海神",
    ),
    SignaturePresetDef(
        id = "storm_navanax",
        name = "磁暴龙王",
        unitId = "navanax",
        tier = 5,
        moduleIds = listOf("naval_flight", "energy_arc_field", "warlord_aura", "wpn_navanax_emp", "wpn_afflict_orb"),
        timedSeconds = 180,
        summary = "180s EMP 磁暴裂变母舰，高压电弧与统帅光环配双发电爆与劫难裂变球",
        shortLabel = "磁暴龙王",
    ),
    SignaturePresetDef(
        id = "rail_collaris",
        name = "重炮天帝",
        unitId = "collaris",
        tier = 5,
        moduleIds = listOf("titan_firepower", "swift_engine", "suppression_field", "wpn_titan_cluster", "wpn_foreshadow_rail"),
        timedSeconds = 180,
        summary = "180s 超远攻城巨兽，压制修复场配泰坦子母重炮与双发厄兆磁轨狙击",
        shortLabel = "重炮天帝",
    ),
    SignaturePresetDef(
        id = "brood_latum",
        name = "瘤变母皇",
        unitId = "latum",
        tier = 5,
        moduleIds = listOf("neoplasm_regen_core", "brood_fission_bay", "reactive_plate", "wpn_corrode_crush", "wpn_sap_tendril"),
        timedSeconds = 180,
        summary = "180s 虫群繁衍母体，高额再生、孵化突击瘤虫与吸血腐蚀碾压",
        shortLabel = "瘤变母皇",
    ),
)

private val signaturePresetsByTier = signaturePresetDefs.groupBy { it.tier }

// ===== 运行时状态维护 =====

private fun countActiveChildrenFor(parentUnitId: Int): Int {
    val iter = spawnedBroodChildren.entries.iterator()
    val now = System.currentTimeMillis()
    var count = 0
    while (iter.hasNext()) {
        val st = iter.next().value
        if (!st.unit.isValid || st.unit.dead || now >= st.expireAtMillis) {
            if (st.unit.isValid && !st.unit.dead && now >= st.expireAtMillis) {
                Call.unitDespawn(st.unit)
            }
            iter.remove()
        } else if (st.parentUnitId == parentUnitId) {
            count++
        }
    }
    return count
}

private fun tickSpawnedBroodChildren(now: Long) {
    if (spawnedBroodChildren.isEmpty()) return
    val iter = spawnedBroodChildren.entries.iterator()
    while (iter.hasNext()) {
        val st = iter.next().value
        if (!st.unit.isValid || st.unit.dead) {
            iter.remove()
            continue
        }
        if (now >= st.expireAtMillis) {
            iter.remove()
            Call.unitDespawn(st.unit)
        }
    }
}

private fun clearUnitLabel(labelId: Int) {
    Call.labelReliable(null as String?, labelId, 0f, 0f, 0f)
    Call.removeWorldLabel(labelId)
}

private fun pruneDeadScriptUnits() {
    val iter = activeScriptUnits.entries.iterator()
    while (iter.hasNext()) {
        val entry = iter.next()
        val u = entry.value.unit
        if (!u.isValid || u.dead) {
            iter.remove()
            clearUnitLabel(entry.value.labelId)
            destroyUnitVisualRig(entry.value.visualRig)
        }
    }
}

private fun pruneExpiredPreviews(now: Long = System.currentTimeMillis()) {
    val iter = pendingUnitPreviews.entries.iterator()
    while (iter.hasNext()) {
        if (now >= iter.next().value.expireAtMillis) {
            iter.remove()
        }
    }
}

private fun pruneExpiredChaosPlayers(now: Long = System.currentTimeMillis()) {
    val iter = chaosGunPlayers.entries.iterator()
    while (iter.hasNext()) {
        if (now >= iter.next().value.expireAtMillis) {
            iter.remove()
        }
    }
}

private fun clearAllRuntimeState() {
    val snapshot = activeScriptUnits.values.toList()
    activeScriptUnits.clear()
    snapshot.forEach {
        clearUnitLabel(it.labelId)
        destroyUnitVisualRig(it.visualRig)
    }
    val leftoverMarkers = activeWorldMarkerIds.toList()
    activeWorldMarkerIds.clear()
    activeTextureMarkerRegions.clear()
    leftoverMarkers.forEach { runCatching { Call.removeMarker(it) } }
    spawnedBroodChildren.clear()
    chaosGunPlayers.clear()
    pendingUnitPreviews.clear()
}

private fun buildOverheadTag(state: TrackedScriptUnit, now: Long): String {
    val color = tierColorTag(state.tier)
    val icon = if (state.isSignature) "★" else "◆"
    val suffix = buildString {
        if (!state.isSignature) {
            val featureTags = state.activeModules
                .asSequence()
                .filter { it.info.id != "wpn_b29_nuke" }
                .sortedByDescending { it.info.tier.ordinal }
                .map { it.info.shortTag }
                .take(2)
                .toList()
            if (featureTags.isNotEmpty()) {
                append(" [lightgray][${featureTags.joinToString("·")}][]")
            }
        }
        if ("wpn_b29_nuke" in state.moduleIds) {
            val cdMs = state.nextNukeReadyAt - now
            if (cdMs <= 0L) append(" [gold][核弹就绪!][]")
            else append(" [lightgray][装填 ${ceil(cdMs / 1000.0).toInt()}s][]")
        }
        if (state.timedSeconds > 0 && state.expireAtMillis > 0L) {
            val remain = ceil(((state.expireAtMillis - now).coerceAtLeast(0L)) / 1000.0).toInt()
            append(" [gold](${remain}s)[]")
        }
    }
    return "$color$icon ${state.shortLabel}[]$suffix"
}

private fun buildSafeSpawnPoint(anchor: MindustryUnit, unitType: UnitType, hasNavalFlight: Boolean): Vec2 {
    val maxX = (Vars.world.unitWidth() - 16f).coerceAtLeast(16f)
    val maxY = (Vars.world.unitHeight() - 16f).coerceAtLeast(16f)
    fun clampVec(x: Float, y: Float) = Vec2(x.coerceIn(16f, maxX), y.coerceIn(16f, maxY))

    if (unitType.flying || hasNavalFlight) {
        val angle = Random.nextFloat() * 360f
        val dist = 16f + Random.nextFloat() * 24f
        return clampVec(anchor.x + Mathf.cosDeg(angle) * dist, anchor.y + Mathf.sinDeg(angle) * dist)
    }

    for (attempt in 0 until 16) {
        val angle = attempt * 22.5f + Random.nextFloat() * 14f
        val dist = 20f + (attempt % 4) * 10f
        val cx = (anchor.x + Mathf.cosDeg(angle) * dist).coerceIn(16f, maxX)
        val cy = (anchor.y + Mathf.sinDeg(angle) * dist).coerceIn(16f, maxY)
        val tile = Vars.world.tileWorld(cx, cy) ?: continue
        val passable = !tile.solid() && (!tile.floor().isDeep() || unitType.canBoost || unitType.hovering)
        if (passable) return Vec2(cx, cy)
    }
    return clampVec(anchor.x, anchor.y)
}

// ===== 双槽抽取算法与招牌预设规划 =====

private fun pickWeighted(
    candidates: List<ModuleDef>,
    pickedIds: Set<String>,
    pickedFamilies: Set<String>,
    spec: PoolUnitSpec,
): ModuleDef? {
    val filtered = candidates.filter { def ->
        def.info.id !in pickedIds && (def.family == null || def.family !in pickedFamilies)
    }
    if (filtered.isEmpty()) return null
    var totalWeight = 0f
    for (def in filtered) {
        val w = def.weightProvider(spec).coerceAtLeast(0f)
        totalWeight += w
    }
    if (totalWeight <= 0f) return filtered.randomOrNull()
    var roll = Random.nextFloat() * totalWeight
    for (def in filtered) {
        roll -= def.weightProvider(spec).coerceAtLeast(0f)
        if (roll <= 0f) return def
    }
    return filtered.last()
}

private fun buildRandomModules(spec: PoolUnitSpec, unitType: UnitType, tier: Int, statOnly: Boolean): List<ModuleDef> {
    val pickedAbilities = mutableListOf<ModuleDef>()
    val pickedWeapons = mutableListOf<ModuleDef>()
    val pickedIds = mutableSetOf<String>()
    val pickedFamilies = mutableSetOf<String>()

    fun addDef(def: ModuleDef?): Boolean {
        if (def == null) return false
        if (def.info.id in pickedIds) return false
        if (def.family != null && def.family in pickedFamilies) return false
        pickedIds += def.info.id
        def.family?.let { pickedFamilies += it }
        if (def.info.kind == ModuleKind.ABILITY) pickedAbilities += def else pickedWeapons += def
        return true
    }

    if (statOnly) {
        // 上限降级仅针对 T3/T4 非海军非无武装：抽 2/3 个纯强化能力模块，T3 仍至多 1 史诗且 0 传说
        val pool = moduleDefs.filter { def ->
            def.info.kind == ModuleKind.ABILITY &&
                !def.info.needsScript &&
                def.info.id != "naval_flight" &&
                def.info.tier != ModuleTier.LEGENDARY &&
                !(spec.isUnarmed && (def.info.id == "fire_tune" || def.info.id == "titan_firepower")) &&
                def.eligible(spec, unitType)
        }
        val commons = pool.filter { it.info.tier == ModuleTier.COMMON }
        val epics = pool.filter { it.info.tier == ModuleTier.EPIC }
        val targetCount = if (tier == 3) 2 else 3
        var epicCount = 0
        while (pickedAbilities.size < targetCount) {
            val canPickEpic = tier >= 4 || epicCount < 1
            val preferEpic = canPickEpic && Random.nextFloat() < (if (tier == 3) 0.55f else 0.65f)
            val chosen = if (preferEpic) {
                pickWeighted(epics, pickedIds, pickedFamilies, spec)
                    ?: pickWeighted(commons, pickedIds, pickedFamilies, spec)
            } else {
                pickWeighted(commons, pickedIds, pickedFamilies, spec)
                    ?: if (canPickEpic) pickWeighted(epics, pickedIds, pickedFamilies, spec) else null
            } ?: break
            if (addDef(chosen) && chosen.info.tier == ModuleTier.EPIC) epicCount++
        }
        return pickedAbilities
    }

    val eligibleAbilities = moduleDefs.filter { def ->
        def.info.kind == ModuleKind.ABILITY &&
            def.info.id != "naval_flight" &&
            !(def.info.tier == ModuleTier.LEGENDARY && tier < 4) &&
            !(spec.isUnarmed && (def.info.id == "fire_tune" || def.info.id == "titan_firepower")) &&
            def.eligible(spec, unitType)
    }
    val eligibleWeapons = moduleDefs.filter { def ->
        def.info.kind == ModuleKind.WEAPON &&
            !(def.info.tier == ModuleTier.LEGENDARY && tier < 4) &&
            def.eligible(spec, unitType)
    }

    val abilCommon = eligibleAbilities.filter { it.info.tier == ModuleTier.COMMON }
    val abilEpic = eligibleAbilities.filter { it.info.tier == ModuleTier.EPIC }
    val abilLeg = eligibleAbilities.filter { it.info.tier == ModuleTier.LEGENDARY }

    val wpnCommon = eligibleWeapons.filter { it.info.tier == ModuleTier.COMMON }
    val wpnEpic = eligibleWeapons.filter { it.info.tier == ModuleTier.EPIC }
    val wpnLeg = eligibleWeapons.filter { it.info.tier == ModuleTier.LEGENDARY }

    val targetAbility = when (tier) {
        3 -> 1
        4 -> 2
        else -> 3
    }
    val targetWeapon = when (tier) {
        3 -> 2
        4 -> 1
        else -> 2
    }

    // 海军单位强制能力第 1 槽占位：永续凌空
    if (spec.isNaval) {
        addDef(moduleDefById["naval_flight"])
    }

    var epicCount = 0
    fun tryAddFrom(pool: List<ModuleDef>): Boolean {
        val c = pickWeighted(pool, pickedIds, pickedFamilies, spec) ?: return false
        val added = addDef(c)
        if (added && c.info.tier == ModuleTier.EPIC) epicCount++
        return added
    }

    when (tier) {
        3 -> {
            // T3: 1 能力 + 2 武器，0 传说，合计至多 1 史诗
            val wantEpic = Random.nextFloat() < 0.75f
            val epicTargetAbility = wantEpic && pickedAbilities.size < targetAbility && Random.nextBoolean()
            if (pickedAbilities.size < targetAbility) {
                val ok = if (epicTargetAbility) {
                    tryAddFrom(abilEpic) || tryAddFrom(abilCommon)
                } else {
                    tryAddFrom(abilCommon) || (if (epicCount < 1) tryAddFrom(abilEpic) else false)
                }
                if (!ok) tryAddFrom(abilEpic)
            }
            while (pickedWeapons.size < targetWeapon) {
                val allowEpicHere = wantEpic && epicCount < 1
                val ok = if (allowEpicHere) {
                    tryAddFrom(wpnEpic) || tryAddFrom(wpnCommon)
                } else {
                    tryAddFrom(wpnCommon) || (if (epicCount < 1) tryAddFrom(wpnEpic) else false)
                }
                if (!ok) break
            }
        }
        4 -> {
            // T4: 2 能力 + 1 武器，至多 1 传说（65% 尝试，45% 能力 / 55% 武器，不可则跨槽尝试）
            if (Random.nextFloat() < 0.65f) {
                val tryAbilFirst = pickedAbilities.size < targetAbility && Random.nextFloat() < 0.45f
                if (tryAbilFirst) {
                    if (!tryAddFrom(abilLeg) && pickedWeapons.size < targetWeapon) {
                        tryAddFrom(wpnLeg)
                    }
                } else if (pickedWeapons.size < targetWeapon) {
                    if (!tryAddFrom(wpnLeg) && pickedAbilities.size < targetAbility) {
                        tryAddFrom(abilLeg)
                    }
                }
            }
            while (pickedAbilities.size < targetAbility) {
                val ok = if (Random.nextFloat() < 0.75f) {
                    tryAddFrom(abilEpic) || tryAddFrom(abilCommon)
                } else {
                    tryAddFrom(abilCommon) || tryAddFrom(abilEpic)
                }
                if (!ok) break
            }
            while (pickedWeapons.size < targetWeapon) {
                val ok = if (Random.nextFloat() < 0.75f) {
                    tryAddFrom(wpnEpic) || tryAddFrom(wpnCommon)
                } else {
                    tryAddFrom(wpnCommon) || tryAddFrom(wpnEpic)
                }
                if (!ok) break
            }
        }
        else -> {
            // T5: 3 能力 + 2 武器，保底 1~2 传说（1 武器传说 + 0~1 能力传说或跨槽补足）
            val wantTwoLeg = Random.nextFloat() < 0.45f
            val firstInAbil = Random.nextFloat() < 0.35f && pickedAbilities.size < targetAbility
            var legPlaced = 0
            if (firstInAbil) {
                if (tryAddFrom(abilLeg) || tryAddFrom(wpnLeg)) legPlaced++
            } else {
                if (tryAddFrom(wpnLeg) || tryAddFrom(abilLeg)) legPlaced++
            }
            if (wantTwoLeg && legPlaced == 1) {
                val preferOtherAbil = pickedAbilities.count { it.info.tier == ModuleTier.LEGENDARY } == 0 && pickedAbilities.size < targetAbility
                val placedSecond = if (preferOtherAbil) {
                    tryAddFrom(abilLeg) || (pickedWeapons.size < targetWeapon && tryAddFrom(wpnLeg))
                } else {
                    (pickedWeapons.size < targetWeapon && tryAddFrom(wpnLeg)) ||
                        (pickedAbilities.size < targetAbility && tryAddFrom(abilLeg))
                }
                if (placedSecond) legPlaced++
            }
            while (pickedAbilities.size < targetAbility) {
                val ok = if (Random.nextFloat() < 0.78f) {
                    tryAddFrom(abilEpic) || tryAddFrom(abilCommon)
                } else {
                    tryAddFrom(abilCommon) || tryAddFrom(abilEpic)
                }
                if (!ok) break
            }
            while (pickedWeapons.size < targetWeapon) {
                val ok = if (Random.nextFloat() < 0.78f) {
                    tryAddFrom(wpnEpic) || tryAddFrom(wpnCommon)
                } else {
                    tryAddFrom(wpnCommon) || tryAddFrom(wpnEpic)
                }
                if (!ok) break
            }
        }
    }

    return pickedAbilities + pickedWeapons
}

private fun planSignatureBuild(tier: Int, team: Team? = null, excludeUnitIds: Set<String> = emptySet()): PlannedBuild? {
    val allCandidates = signaturePresetsByTier[tier].orEmpty().mapNotNull { preset ->
        val spec = unitPoolById[preset.unitId] ?: return@mapNotNull null
        val type = resolveUnitType(spec.id) ?: return@mapNotNull null
        if (team != null && !isUnitAvailableInCurrentMap(team, type)) return@mapNotNull null
        val mods = preset.moduleIds.mapNotNull { moduleDefById[it] }
        if (mods.size != preset.moduleIds.size) return@mapNotNull null
        Triple(preset, spec, type to mods)
    }
    val preferred = if (excludeUnitIds.isEmpty()) allCandidates else allCandidates.filter { it.second.id !in excludeUnitIds }
    val chosen = (preferred.ifEmpty { allCandidates }).randomOrNull() ?: return null
    val (preset, spec, pair) = chosen
    val (type, modDefs) = pair
    return PlannedBuild(
        unitSpec = spec,
        unitType = type,
        modules = modDefs.map { it.info },
        displayName = preset.name,
        shortLabel = preset.shortLabel,
        isSignature = true,
        signatureId = preset.id,
        timedSeconds = preset.timedSeconds,
        b29ExtraThick = preset.b29ExtraThick,
        capFallback = false,
    )
}

private fun planRandomBuild(tier: Int, statOnly: Boolean, team: Team? = null, excludeUnitIds: Set<String> = emptySet()): PlannedBuild? {
    val allPool = unitPoolByTier[tier].orEmpty().filter { spec ->
        if (statOnly && (spec.isNaval || spec.isUnarmed)) return@filter false
        val type = resolveUnitType(spec.id) ?: return@filter false
        team == null || isUnitAvailableInCurrentMap(team, type)
    }
    val preferred = if (excludeUnitIds.isEmpty()) allPool else allPool.filter { it.id !in excludeUnitIds }
    val spec = (preferred.ifEmpty { allPool }).randomOrNull() ?: return null
    val type = resolveUnitType(spec.id) ?: return null
    val mods = buildRandomModules(spec, type, tier, statOnly).map { it.info }
    val timed = if (tier >= 5) 180 else 0
    val display = "搭载了【${mods.joinToString(" · ") { it.name }}】的 ${spec.cnName}"
    val shortLabel = if ("wpn_b29_nuke" in mods.map { it.id }) "核爆${spec.cnName}" else spec.cnName
    return PlannedBuild(
        unitSpec = spec,
        unitType = type,
        modules = mods,
        displayName = display,
        shortLabel = shortLabel,
        isSignature = false,
        signatureId = null,
        timedSeconds = timed,
        b29ExtraThick = spec.id == "quad" && mods.any { it.id == "wpn_b29_nuke" } && mods.any { it.id == "heavy_bastion" },
        capFallback = statOnly,
    )
}

private fun applyStatModules(unit: MindustryUnit, build: PlannedBuild) {
    val tier = build.unitSpec.tier
    val baseHealth = unit.type.health
    val baseArmor = unit.type.armor

    var healthMult = 1f
    var speedMult = 1f
    var damageMult = 1f
    var reloadMult = 1f
    var buildSpeedMult = 1f
    var dragMult = 1f
    var armorOverride = -1f
    var initialShield = 0f

    // 瘤蠕虫单只高倍异变基础补强（500 -> 1200 基础血线与 10 护甲下限）
    if (build.unitSpec.id == "renale") {
        healthMult *= 2.4f
        armorOverride = max(armorOverride, 10f)
    }

    for (mod in build.modules) {
        when (mod.id) {
            "light_armor" -> {
                healthMult *= tierScale(tier, 1.45f, 1.65f, 1.80f)
                armorOverride = max(armorOverride, baseArmor + tierScale(tier, 8f, 10f, 12f))
            }
            "heavy_bastion" -> {
                if (build.b29ExtraThick) {
                    healthMult *= 4.2f
                    armorOverride = max(armorOverride, max(baseArmor + 10f, 28f))
                    initialShield += baseHealth * 0.15f
                } else {
                    healthMult *= tierScale(tier, 2.0f, 2.6f, 2.9f)
                    armorOverride = max(armorOverride, max(baseArmor + 6f, tierScale(tier, 16f, 22f, 26f)))
                    initialShield += baseHealth * 0.15f
                }
            }
            "swift_engine" -> {
                speedMult *= tierScale(tier, 1.35f, 1.45f, 1.55f)
                dragMult *= 0.90f
            }
            "naval_flight" -> {
                if (tier == 4) speedMult *= 1.25f
                else if (tier >= 5) speedMult *= 1.35f
            }
            "fire_tune" -> {
                if (!build.unitSpec.isUnarmed) {
                    damageMult *= tierScale(tier, 1.25f, 1.35f, 1.45f)
                    reloadMult *= tierScale(tier, 1.25f, 1.35f, 1.40f)
                }
            }
            "titan_firepower" -> {
                if (!build.unitSpec.isUnarmed) {
                    damageMult *= tierScale(tier, 1.55f, 1.85f, 2.10f)
                    reloadMult *= tierScale(tier, 1.45f, 1.65f, 1.85f)
                }
            }
            "shield_plate" -> {
                initialShield += baseHealth * tierScale(tier, 0.10f, 0.12f, 0.15f)
            }
            "regen_shield" -> {
                initialShield += baseHealth * tierScale(tier, 0.12f, 0.15f, 0.18f)
            }
            "engineer_boost" -> {
                if (unit.type.buildSpeed > 0f) {
                    buildSpeedMult *= tierScale(tier, 4.5f, 5.5f, 6.0f)
                }
                speedMult *= 1.45f
            }
            "apex_industry" -> {
                if (unit.type.buildSpeed > 0f) {
                    buildSpeedMult *= 8.0f
                }
                speedMult *= 2.2f
                healthMult *= 2.5f
            }
        }
    }

    val hasDynamicChange =
        healthMult != 1f || speedMult != 1f || damageMult != 1f ||
            reloadMult != 1f || buildSpeedMult != 1f || dragMult != 1f || armorOverride >= 0f

    if (hasDynamicChange) {
        val dyn = unit.applyDynamicStatus()
        // 显式写入全部 7 个字段，防止池化复用实例残留旧数值
        dyn.healthMultiplier = healthMult
        dyn.speedMultiplier = speedMult
        dyn.damageMultiplier = damageMult
        dyn.reloadMultiplier = reloadMult
        dyn.buildSpeedMultiplier = buildSpeedMult
        dyn.dragMultiplier = dragMult
        dyn.armorOverride = armorOverride
    }

    if (initialShield > 0f) {
        val shieldCap = if (build.b29ExtraThick) baseHealth * 0.55f else baseHealth * 0.50f
        unit.shield = (unit.shield + initialShield).coerceAtMost(shieldCap)
    }
}

private fun launchOrbitalPillarFx(sx: Float, sy: Float, color: Color, stroke: Float, durationMs: Long = 520L) {
    val beamId = allocMarkerId()
    val lightId = allocMarkerId()
    val topY = (sy + 380f).coerceAtMost(Vars.world.unitHeight().toFloat() + 120f)
    createWorldLineMarker(
        id = beamId,
        x1 = sx,
        y1 = topY,
        x2 = sx,
        y2 = sy,
        stroke = stroke,
        color1 = Color.white,
        color2 = color,
        drawLayer = Layer.effect,
        withLight = true,
    )
    createWorldLightMarker(lightId, sx, sy, 14f, color.cpy().a(0.85f))
    launch(Dispatchers.game) {
        try {
            val steps = 5
            val stepDelay = (durationMs / steps).coerceAtLeast(60L)
            for (i in 1..steps) {
                delay(stepDelay)
                val fade = (1f - i.toFloat() / steps.toFloat()).coerceAtLeast(0.05f)
                Call.updateMarker(beamId, LMarkerControl.stroke, (stroke * fade).toDouble(), Double.NaN, Double.NaN)
            }
        } finally {
            removeWorldMarker(beamId)
            removeWorldMarker(lightId)
        }
    }
}

private fun emitSpawnVisuals(unit: MindustryUnit, plan: PlannedBuild) {
    val tier = plan.unitSpec.tier
    val modIds = plan.modules.map { it.id }.toSet()
    val color = selectUnitThemeColor(plan.unitSpec, tier, plan.signatureId, modIds)
    val colorTag = tierColorTag(tier)
    val icon = if (plan.isSignature) "★" else "◆"
    val sx = unit.x
    val sy = unit.y

    Call.spawnEffect(sx, sy, unit.rotation, unit.type)
    when (tier) {
        3 -> {
            Call.effect(Fx.dynamicSpikes, sx, sy, 42f, color)
            Call.effect(Fx.pointShockwave, sx, sy, 48f, color)
            Call.effect(Fx.teleportActivate, sx, sy, 0f, color)
            if (plan.isSignature) {
                launchOrbitalPillarFx(sx, sy, color, stroke = 4.5f, durationMs = 420L)
                Call.soundAt(Sounds.unitCreateBig, sx, sy, 0.75f, 1.15f)
            }
        }
        4 -> {
            launchOrbitalPillarFx(sx, sy, color, stroke = 6.5f, durationMs = 520L)
            Call.effect(Fx.scatheLight, sx, sy, 0f, color)
            Call.effect(Fx.dynamicSpikes, sx, sy, 62f, color)
            Call.effect(Fx.forceShrink, sx, sy, unit.type.hitSize + 24f, color)
            Call.effect(Fx.coreLandDust, sx, sy, 0f, color)
            Call.soundAt(Sounds.unitCreateBig, sx, sy, 0.9f, 1.05f)
        }
        else -> {
            launchOrbitalPillarFx(sx, sy, color, stroke = 10f, durationMs = 680L)
            Call.effect(Fx.scatheExplosion, sx, sy, 0f, color)
            Call.effect(Fx.scatheLight, sx, sy, 0f, color)
            Call.effect(Fx.dynamicSpikes, sx, sy, 86f, color)
            Call.effect(Fx.forceShrink, sx, sy, unit.type.hitSize + 36f, color)
            Call.effect(Fx.coreLandDust, sx, sy, 0f, color)
            Call.soundAt(Sounds.unitCreateBig, sx, sy, 1.0f, 0.9f)
            Call.soundAt(Sounds.explosionArtilleryShockBig, sx, sy, 0.75f, 1.15f)
        }
    }
    if (plan.unitSpec.id == "latum" || RolePool.NEOPLASM_BIO in plan.unitSpec.roles) {
        Call.effect(Fx.neoplasmSplat, sx, sy, 0f, colorNeoplasm)
    }

    val badgeText = buildString {
        append("${colorTag}T$tier $icon ${plan.displayName}[]")
        append("\n[lightgray]${plan.modules.joinToString(" · ") { it.name }}[]")
        if (plan.timedSeconds > 0) {
            append("\n[gold]限时降临 ${plan.timedSeconds}s[]")
        }
    }
    Call.label(badgeText, 5.0f, sx, sy + unit.type.hitSize * 0.65f + 16f)
}

private fun tickScriptUnit(state: TrackedScriptUnit, now: Long, totalActiveUnits: Int): Boolean {
    val unit = state.unit
    if (!unit.isValid || unit.dead) return false

    // 1. T5 限时倒计时与到期和平脱控退场
    if (state.timedSeconds > 0 && state.expireAtMillis > 0L) {
        val remainMs = state.expireAtMillis - now
        if (remainMs <= 0L) {
            val sx = unit.x
            val sy = unit.y
            launchOrbitalPillarFx(sx, sy, colorT5Gold, stroke = 8.5f, durationMs = 550L)
            Call.effect(Fx.unitDespawn, sx, sy, unit.rotation, colorT5Gold, unit)
            Call.effect(Fx.scatheExplosion, sx, sy, 0f, colorT5Gold)
            Call.effect(Fx.dynamicSpikes, sx, sy, 82f, colorT5Gold)
            Call.soundAt(Sounds.waveSpawn, sx, sy, 1.05f, 0.85f)
            Call.label("[gold]★ ${state.shortLabel} 限时结束，化星消散", 2.8f, sx, sy + 18f)
            Call.unitDespawn(unit)
            return false
        }
        if (remainMs <= 3_200L && now - state.lastFinalVortexAt >= 480L) {
            state.lastFinalVortexAt = now
            Call.effect(Fx.teleport, unit.x, unit.y, 0f, colorT5Gold)
        }
        val remainSec = ceil(remainMs / 1000.0).toInt()
        for (milestone in t5CountdownMilestones) {
            if (remainSec <= milestone && state.lastCountdownAnnounced > milestone) {
                state.lastCountdownAnnounced = milestone
                Call.label(
                    "[gold]★ ${state.shortLabel} 剩余 ${milestone}s",
                    if (milestone <= 5) 1.0f else 1.8f,
                    unit.x,
                    unit.y + unit.type.hitSize * 0.65f + 24f,
                )
                break
            }
        }
    }

    // 2. 数据驱动模块周期分派
    val ctx = ModuleRuntimeContext(state, unit, now, state.moduleCooldowns)
    for (modDef in state.activeModules) {
        modDef.onTick?.invoke(ctx)
        if (!unit.isValid || unit.dead) return false
    }

    // 3. 主题轻粒子点缀（法阵与头顶标签已解耦至 60Hz 帧锁定自适应视口跟踪）
    if (now >= state.nextAuraAt) {
        state.nextAuraAt = now + if (state.tier >= 5) 1_100L else 1_600L
        val themeColor = state.visualRig.themeColor
        when {
            RolePool.NEOPLASM_BIO in state.unitSpec.roles || RolePool.SAP_ARACHNID in state.unitSpec.roles -> {
                Call.effect(Fx.neoplasiaSmoke, unit.x, unit.y, 0f, colorNeoplasm)
            }
            state.tier >= 5 || state.isSignature -> {
                Call.effect(Fx.circleColorSpark, unit.x, unit.y, 0f, themeColor)
            }
            else -> {
                Call.effect(Fx.colorTrail, unit.x, unit.y, 2.2f, themeColor)
            }
        }
    }

    return true
}

private fun tickChaosGunPlayers(now: Long) {
    if (chaosGunPlayers.isEmpty()) return
    val pool = chaosBulletPool
    val iter = chaosGunPlayers.entries.iterator()
    while (iter.hasNext()) {
        val entry = iter.next()
        val state = entry.value
        if (now >= state.expireAtMillis) {
            iter.remove()
            continue
        }
        val player = Groups.player.find { it.uuid() == state.playerUuid } ?: continue
        val unit = player.unit()?.takeIf { it.isValid && !it.dead } ?: continue

        if (now >= state.lastAuraAt + 650L) {
            state.lastAuraAt = now
            state.auraToggle = !state.auraToggle
            Call.effect(Fx.circleColorSpark, unit.x, unit.y, 0f, if (state.auraToggle) colorChaosPurple else colorT5Gold)
        }

        if (unit.isShooting && pool.isNotEmpty() && now >= state.nextShotAt) {
            state.nextShotAt = now + 200L
            val chosen = pool.random()
            val aimDist = Mathf.dst(unit.x, unit.y, unit.aimX, unit.aimY)
            val aimAngle = if (aimDist > 2f) unit.angleTo(unit.aimX, unit.aimY) else unit.rotation
            val finalAngle = aimAngle + (Random.nextFloat() * 8f - 4f)
            val front = unit.type.hitSize * 0.55f + 6f
            val sx = unit.x + Mathf.cosDeg(aimAngle) * front
            val sy = unit.y + Mathf.sinDeg(aimAngle) * front
            val lifeScl = if (chosen.bullet.scaleLife && aimDist > 4f) {
                ((aimDist - front).coerceAtLeast(18f) / bulletEffectiveRange(chosen.bullet)).coerceIn(0.18f, 1.15f)
            } else {
                chosen.lifeScl
            }
            Call.createBullet(chosen.bullet, unit.team, sx, sy, finalAngle, chosen.damage, chosen.velScl, lifeScl)
            Call.effect(Fx.shootBigColor, sx, sy, finalAngle, chosen.color)
        }
    }
}

private fun tickRuntime() {
    if (!Vars.state.isPlaying) return
    val now = System.currentTimeMillis()
    val totalUnits = activeScriptUnits.size
    if (totalUnits > 0) {
        val iter = activeScriptUnits.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val alive = tickScriptUnit(entry.value, now, totalUnits)
            if (!alive) {
                iter.remove()
                clearUnitLabel(entry.value.labelId)
                destroyUnitVisualRig(entry.value.visualRig)
            }
        }
    }
    tickSpawnedBroodChildren(now)
    tickChaosGunPlayers(now)
    if (pendingUnitPreviews.isNotEmpty()) pruneExpiredPreviews(now)
}

// ===== 公共契约 API =====

fun allModuleInfos(): List<ModuleInfo> = moduleDefs.map { it.info }

fun abilityModuleInfos(): List<ModuleInfo> = moduleDefs.asSequence()
    .map { it.info }
    .filter { it.kind == ModuleKind.ABILITY }
    .toList()

fun weaponModuleInfos(): List<ModuleInfo> = moduleDefs.asSequence()
    .map { it.info }
    .filter { it.kind == ModuleKind.WEAPON }
    .toList()

fun allSignaturePresets(): List<SignaturePresetInfo> = signaturePresetDefs.mapNotNull { def ->
    val spec = unitPoolById[def.unitId] ?: return@mapNotNull null
    val modInfos = def.moduleIds.mapNotNull { moduleDefById[it]?.info }
    SignaturePresetInfo(
        id = def.id,
        name = def.name,
        unitId = def.unitId,
        unitCnName = spec.cnName,
        tier = def.tier,
        moduleIds = def.moduleIds,
        moduleNames = modInfos.map { it.name },
        abilityNames = modInfos.filter { it.kind == ModuleKind.ABILITY }.map { it.name },
        weaponNames = modInfos.filter { it.kind == ModuleKind.WEAPON }.map { it.name },
        timedSeconds = def.timedSeconds,
        summary = def.summary,
    )
}

fun activeScriptUnitCount(): Int {
    pruneDeadScriptUnits()
    return activeScriptUnits.size
}

fun activeScriptUnitLimit(): Int = maxActiveScriptUnits.coerceAtLeast(1)

fun playerScriptUnitCount(uid: String): Int {
    pruneDeadScriptUnits()
    var count = 0
    for (state in activeScriptUnits.values) {
        if (state.ownerUid == uid) count++
    }
    return count
}

fun playerScriptUnitLimit(): Int = maxPlayerScriptUnits.coerceAtLeast(1)

fun activeChaosGunCount(): Int {
    pruneExpiredChaosPlayers()
    return chaosGunPlayers.size
}

private fun formatPlanDetail(plan: PlannedBuild): String {
    val abilNames = plan.modules.filter { it.kind == ModuleKind.ABILITY }.map { it.name }
    val wpnNames = plan.modules.filter { it.kind == ModuleKind.WEAPON }.map { it.name }
    return buildString {
        if (abilNames.isNotEmpty()) append("能力：${abilNames.joinToString(" · ")}")
        if (wpnNames.isNotEmpty()) {
            if (isNotEmpty()) append(" | ")
            append("武器：${wpnNames.joinToString(" · ")}")
        }
        if (plan.timedSeconds > 0) append(" | 限时 ${plan.timedSeconds}s")
        if (plan.capFallback) append(" | 当前特化单位已达上限，已转为常规强化形态")
    }
}

private fun spawnPlannedUnitInternal(player: Player, ownerUid: String, safeTier: Int, initialPlan: PlannedBuild): UnitSpawnOutcome {
    val anchor = player.unit()?.takeIf { it.isValid && !it.dead }
        ?: return UnitSpawnOutcome(
            spawned = false,
            capFallback = false,
            displayName = initialPlan.displayName,
            unitId = initialPlan.unitSpec.id,
            unitCnName = initialPlan.unitSpec.cnName,
            tier = safeTier,
            isSignature = initialPlan.isSignature,
            moduleNames = initialPlan.modules.map { it.name },
            abilityNames = initialPlan.modules.filter { it.kind == ModuleKind.ABILITY }.map { it.name },
            weaponNames = initialPlan.modules.filter { it.kind == ModuleKind.WEAPON }.map { it.name },
            timedSeconds = initialPlan.timedSeconds,
            detailText = "当前没有存活的附身单位，无法在其附近投放单位",
        )

    pruneDeadScriptUnits()
    val globalCount = activeScriptUnits.size
    val globalLimit = activeScriptUnitLimit()
    val playerCount = playerScriptUnitCount(ownerUid)
    val playerLimit = playerScriptUnitLimit()
    val capReached = globalCount >= globalLimit || playerCount >= playerLimit
    val team = player.team()

    val initialNeedsTracking = initialPlan.timedSeconds > 0 || initialPlan.modules.any { it.needsScript }
    val finalPlan = if (initialNeedsTracking && capReached) {
        if (safeTier >= 5) {
            val abilNames = initialPlan.modules.filter { it.kind == ModuleKind.ABILITY }.map { it.name }
            val wpnNames = initialPlan.modules.filter { it.kind == ModuleKind.WEAPON }.map { it.name }
            return UnitSpawnOutcome(
                spawned = false,
                capFallback = true,
                displayName = initialPlan.displayName,
                unitId = initialPlan.unitSpec.id,
                unitCnName = initialPlan.unitSpec.cnName,
                tier = safeTier,
                isSignature = initialPlan.isSignature,
                moduleNames = initialPlan.modules.map { it.name },
                abilityNames = abilNames,
                weaponNames = wpnNames,
                timedSeconds = initialPlan.timedSeconds,
                detailText = "本局或个人特化单位已达上限（全场 $globalCount/$globalLimit，个人 $playerCount/$playerLimit）",
            )
        }
        planRandomBuild(safeTier, statOnly = true, team = team)
            ?: return UnitSpawnOutcome(
                spawned = false,
                capFallback = true,
                displayName = initialPlan.displayName,
                unitId = initialPlan.unitSpec.id,
                unitCnName = initialPlan.unitSpec.cnName,
                tier = safeTier,
                isSignature = false,
                moduleNames = emptyList(),
                abilityNames = emptyList(),
                weaponNames = emptyList(),
                timedSeconds = 0,
                detailText = "当前特化单位已达上限，且本局暂无可替代的常规强化单位，已折算为 MDC 补偿",
            )
    } else {
        initialPlan
    }

    val hasNavalFlight = finalPlan.modules.any { it.id == "naval_flight" } && finalPlan.unitSpec.isNaval
    val spawnPos = buildSafeSpawnPoint(anchor, finalPlan.unitType, hasNavalFlight)

    val spawnedUnit = finalPlan.unitType.create(team).apply {
        set(spawnPos.x, spawnPos.y)
        rotation(anchor.rotation)
        if (hasNavalFlight) {
            elevation = 1f
        }
        applyStatModules(this, finalPlan)
        add()
    }

    ensureAuraTexturesStreamed(player)
    emitSpawnVisuals(spawnedUnit, finalPlan)

    val needsTracking = finalPlan.timedSeconds > 0 || finalPlan.modules.any { it.needsScript }
    if (needsTracking) {
        val now = System.currentTimeMillis()
        val labelId = nextLabelIdCounter.getAndIncrement()
        val expireAt = if (finalPlan.timedSeconds > 0) now + finalPlan.timedSeconds * 1000L else 0L
        val activeModDefs = finalPlan.modules.mapNotNull { moduleDefById[it.id] }
        val cooldownMap = HashMap<String, Long>()
        var weaponStaggerIdx = 0
        for (mod in activeModDefs) {
            when {
                mod.info.id == "wpn_b29_nuke" -> Unit
                mod.info.kind == ModuleKind.WEAPON -> {
                    cooldownMap[mod.info.id] = now + 700L + weaponStaggerIdx * 450L
                    weaponStaggerIdx++
                }
                else -> cooldownMap[mod.info.id] = now + 1_200L
            }
        }
        val rig = createUnitVisualRig(spawnedUnit, finalPlan)
        val tracked = TrackedScriptUnit(
            unitId = spawnedUnit.id,
            unit = spawnedUnit,
            ownerUid = ownerUid,
            tier = safeTier,
            unitSpec = finalPlan.unitSpec,
            displayName = finalPlan.displayName,
            shortLabel = finalPlan.shortLabel,
            isSignature = finalPlan.isSignature,
            signatureId = finalPlan.signatureId,
            activeModules = activeModDefs,
            moduleIds = finalPlan.modules.map { it.id }.toSet(),
            labelId = labelId,
            timedSeconds = finalPlan.timedSeconds,
            expireAtMillis = expireAt,
            visualRig = rig,
            moduleCooldowns = cooldownMap,
            lastCountdownAnnounced = finalPlan.timedSeconds,
            nextLabelRefreshAt = now + 1_200L,
            nextAuraAt = now + 1_200L,
            nextNavalTrailAt = now + 300L,
            nextBioTeamHealAt = now + 2_500L,
            nextNukeReadyAt = now,
            nextNukeAuraAt = now,
        )
        val initLabelX = spawnedUnit.x
        val initLabelY = spawnedUnit.y + spawnedUnit.type.hitSize * 0.65f + 10f
        val initTag = buildOverheadTag(tracked, now)
        tracked.lastLabelX = initLabelX
        tracked.lastLabelY = initLabelY
        tracked.lastLabelText = initTag
        tracked.lastLabelSentAt = now
        tracked.nextLabelRefreshAt = now + 700L
        activeScriptUnits[spawnedUnit.id] = tracked
        Call.label(initTag, labelId, 1.4f, initLabelX, initLabelY)
    }

    val modNames = finalPlan.modules.map { it.name }
    val abilNames = finalPlan.modules.filter { it.kind == ModuleKind.ABILITY }.map { it.name }
    val wpnNames = finalPlan.modules.filter { it.kind == ModuleKind.WEAPON }.map { it.name }

    return UnitSpawnOutcome(
        spawned = true,
        capFallback = finalPlan.capFallback,
        displayName = finalPlan.displayName,
        unitId = finalPlan.unitSpec.id,
        unitCnName = finalPlan.unitSpec.cnName,
        tier = safeTier,
        isSignature = finalPlan.isSignature,
        moduleNames = modNames,
        abilityNames = abilNames,
        weaponNames = wpnNames,
        timedSeconds = finalPlan.timedSeconds,
        detailText = formatPlanDetail(finalPlan),
    )
}

fun previewTierUnit(
    player: Player,
    ownerUid: String,
    tier: Int,
    excludeUnitIds: Set<String> = emptySet(),
): UnitPlanPreview? {
    val safeTier = tier.coerceIn(3, 5)
    val team = player.team()
    val plan = if (Random.nextFloat() < 0.35f) {
        planSignatureBuild(safeTier, team, excludeUnitIds)
            ?: planRandomBuild(safeTier, statOnly = false, team = team, excludeUnitIds = excludeUnitIds)
    } else {
        planRandomBuild(safeTier, statOnly = false, team = team, excludeUnitIds = excludeUnitIds)
    } ?: return null

    val token = UUID.randomUUID().toString()
    pendingUnitPreviews[token] = StoredUnitPreview(
        token = token,
        ownerUid = ownerUid,
        tier = safeTier,
        plan = plan,
        expireAtMillis = System.currentTimeMillis() + 90_000L,
    )
    return UnitPlanPreview(
        token = token,
        unitId = plan.unitSpec.id,
        tier = safeTier,
        displayName = plan.displayName,
        unitCnName = plan.unitSpec.cnName,
        isSignature = plan.isSignature,
        moduleNames = plan.modules.map { it.name },
        abilityNames = plan.modules.filter { it.kind == ModuleKind.ABILITY }.map { it.name },
        weaponNames = plan.modules.filter { it.kind == ModuleKind.WEAPON }.map { it.name },
        timedSeconds = plan.timedSeconds,
        detailText = formatPlanDetail(plan),
    )
}

fun spawnPreviewedUnit(player: Player, ownerUid: String, token: String): UnitSpawnOutcome {
    val stored = pendingUnitPreviews.remove(token)
    if (stored == null || stored.ownerUid != ownerUid) {
        return rollAndSpawnTierUnit(player, ownerUid, 3)
    }
    return spawnPlannedUnitInternal(player, ownerUid, stored.tier, stored.plan)
}

fun discardPreview(token: String) {
    pendingUnitPreviews.remove(token)
}

fun rollAndSpawnTierUnit(player: Player, ownerUid: String, tier: Int): UnitSpawnOutcome {
    val safeTier = tier.coerceIn(3, 5)
    val team = player.team()

    val initialPlan = if (Random.nextFloat() < 0.35f) {
        planSignatureBuild(safeTier, team) ?: planRandomBuild(safeTier, statOnly = false, team = team)
    } else {
        planRandomBuild(safeTier, statOnly = false, team = team)
    } ?: return UnitSpawnOutcome(
        spawned = false,
        capFallback = false,
        displayName = "T$safeTier 单位",
        unitId = "",
        unitCnName = "",
        tier = safeTier,
        isSignature = false,
        moduleNames = emptyList(),
        abilityNames = emptyList(),
        weaponNames = emptyList(),
        timedSeconds = 0,
        detailText = "当前地图或阵容上限下无可用 T$safeTier 单位",
    )

    return spawnPlannedUnitInternal(player, ownerUid, safeTier, initialPlan)
}

fun applyInstantOverclockShield(player: Player): InstantEffectOutcome {
    val unit = player.unit()?.takeIf { it.isValid && !it.dead }
        ?: return InstantEffectOutcome(false, "瞬态超频护盾", "当前没有存活的附身单位")
    unit.apply(StatusEffects.overclock, 60f * 25f)
    unit.apply(StatusEffects.fast, 60f * 25f)
    val bonusShield = unit.type.health * 0.25f
    val maxShield = unit.type.health * 0.40f
    val before = unit.shield
    unit.shield = (before + bonusShield).coerceAtMost(max(before, maxShield))
    val gained = (unit.shield - before).toInt().coerceAtLeast(0)
    Call.effect(Fx.shieldWave, unit.x, unit.y, 0f, colorShieldCyan)
    Call.effect(Fx.overdriveWave, unit.x, unit.y, 90f, colorT5Gold)
    Call.soundAt(Sounds.shieldWave, unit.x, unit.y, 1f, 0.85f)
    Call.label("[cyan]⚡ 超频护盾 +$gained", 2.6f, unit.x, unit.y + unit.type.hitSize * 0.65f + 12f)
    return InstantEffectOutcome(
        applied = true,
        displayName = "瞬态超频护盾",
        detailText = "当前单位获得 25 秒超频与极速，并附加 $gained 点护盾（上限 40% 血量）",
    )
}

fun applyInstantFieldHeal(player: Player): InstantEffectOutcome {
    val unit = player.unit()?.takeIf { it.isValid && !it.dead }
        ?: return InstantEffectOutcome(false, "战地圣光急救", "当前没有存活的附身单位")
    unit.heal(unit.maxHealth())
    var healedUnits = 0
    Units.nearby(unit.team, unit.x, unit.y, 220f) { ally ->
        if (ally.isValid && !ally.dead && ally.damaged()) {
            ally.heal(ally.maxHealth() * 0.55f)
            healedUnits++
        }
    }
    var healedBuildings = 0
    Units.nearbyBuildings(unit.x, unit.y, 220f) { b ->
        if (b.team == unit.team && b.damaged()) {
            b.heal(b.maxHealth() * 0.55f)
            healedBuildings++
        }
    }
    Call.effect(Fx.healWave, unit.x, unit.y, 0f, colorHealGreen)
    Call.effect(Fx.healWaveDynamic, unit.x, unit.y, 220f, colorHealGreen)
    Call.label(
        "[acid]✚ 战地急救 (友军+$healedUnits 建筑+$healedBuildings)",
        2.6f,
        unit.x,
        unit.y + unit.type.hitSize * 0.65f + 12f,
    )
    return InstantEffectOutcome(
        applied = true,
        displayName = "战地圣光急救",
        detailText = "自身回满生命，并治愈 220px 内 $healedUnits 个友方单位与 $healedBuildings 座友方建筑",
    )
}

fun applyChaosGun(player: Player, durationSeconds: Int = 12): InstantEffectOutcome {
    val unit = player.unit()?.takeIf { it.isValid && !it.dead }
        ?: return InstantEffectOutcome(false, "混沌枪膛", "当前没有存活的附身单位")
    val addSec = durationSeconds.coerceAtLeast(1)
    val now = System.currentTimeMillis()
    val uuid = player.uuid()
    val existing = chaosGunPlayers[uuid]
    val stacked = existing != null && existing.expireAtMillis > now
    val newExpire = if (stacked) existing!!.expireAtMillis + addSec * 1000L else now + addSec * 1000L
    chaosGunPlayers[uuid] = ChaosGunState(playerUuid = uuid, expireAtMillis = newExpire)
    val remainSec = ceil((newExpire - now) / 1000.0).toInt()

    Call.effect(Fx.pointShockwave, unit.x, unit.y, 56f, colorChaosPurple)
    Call.effect(Fx.overdriveWave, unit.x, unit.y, 72f, colorT5Gold)
    Call.label(
        "[purple]✦ 混沌枪膛激活 (${remainSec}s)",
        2.6f,
        unit.x,
        unit.y + unit.type.hitSize * 0.65f + 14f,
    )
    return InstantEffectOutcome(
        applied = true,
        displayName = "混沌枪膛",
        detailText = "持续时间${if (stacked) "叠加至" else "生效"} ${remainSec} 秒，开火时持续倾泻随机强力弹幕",
    )
}

fun runtimeStatusLine(): String {
    val active = activeScriptUnitCount()
    val limit = activeScriptUnitLimit()
    val perPlayer = playerScriptUnitLimit()
    val chaos = activeChaosGunCount()
    val abilCount = abilityModuleInfos().size
    val wpnCount = weaponModuleInfos().size
    return "[cyan]特化单位 [white]$active/$limit [gray](单人上限 $perPlayer) [white]| " +
        "[purple]混沌枪膛 [white]$chaos [white]| " +
        "[gold]能力 $abilCount + 武器 $wpnCount / 招牌 ${signaturePresetDefs.size} [white]| [cyan]法阵 ${auraTextureBytes.size}/${AURA_TEXTURE_KEYS.size}[]"
}

// ===== 控制台自检与随机规划压测辅助 =====

data class SimulatedPlanReport(
    val unitId: String,
    val tier: Int,
    val isNaval: Boolean,
    val isUnarmed: Boolean,
    val abilities: List<ModuleInfo>,
    val weapons: List<ModuleInfo>,
    val statOnly: Boolean,
)

fun simulateRandomPlanForTest(tier: Int, statOnly: Boolean = false): SimulatedPlanReport? {
    val build = planRandomBuild(tier.coerceIn(3, 5), statOnly = statOnly, team = null) ?: return null
    val abils = build.modules.filter { it.kind == ModuleKind.ABILITY }
    val wpns = build.modules.filter { it.kind == ModuleKind.WEAPON }
    return SimulatedPlanReport(
        unitId = build.unitSpec.id,
        tier = build.unitSpec.tier,
        isNaval = build.unitSpec.isNaval,
        isUnarmed = build.unitSpec.isUnarmed,
        abilities = abils,
        weapons = wpns,
        statOnly = statOnly,
    )
}

fun verifyBulletAndUnitBindings(): List<String> {
    val errors = mutableListOf<String>()
    if (unitPool.size != 32) errors += "unitPool.size=${unitPool.size}!=32"
    if (abilityModuleInfos().size != 23) errors += "abilityCount=${abilityModuleInfos().size}!=23"
    if (weaponModuleInfos().size != 22) errors += "weaponCount=${weaponModuleInfos().size}!=22"
    if (signaturePresetDefs.size != 14) errors += "presetCount=${signaturePresetDefs.size}!=14"
    for (spec in unitPool) {
        if (resolveUnitType(spec.id) == null) errors += "missing UnitType: ${spec.id}"
    }
    val bulletChecks = mapOf(
        "scorchPyra" to scorchPyraBullet,
        "scorchCoal" to scorchCoalBullet,
        "hailSilicon" to hailSiliconBullet,
        "hailPyra" to hailPyraBullet,
        "waterLiquid" to waterLiquidBullet,
        "oilLiquid" to oilLiquidBullet,
        "slagLiquid" to slagLiquidBullet,
        "diffuseGraphite" to diffuseGraphiteBullet,
        "diffuseSilicon" to diffuseSiliconBullet,
        "fuse" to fuseBullet,
        "disperseSurge" to disperseSurgeBullet,
        "disperseSilicon" to disperseSiliconBullet,
        "breach" to breachBullet,
        "titanCorrode" to titanCorrodeBullet,
        "titanCluster" to titanClusterBullet,
        "foreshadow" to foreshadowRailBullet,
        "afflict" to afflictOrbBullet,
        "smite" to smiteStarBullet,
        "lancer" to lancerBeamBullet,
        "navanaxEmp" to navanaxEmpBullet,
        "spiroctSap" to spiroctSapBullet,
    )
    bulletChecks.forEach { (name, bullet) ->
        if (bullet == null) errors += "null bullet: $name"
    }
    if (swarmerBullets.size < 3) errors += "swarmerBullets.size=${swarmerBullets.size}"
    if (availableSmallMissileTypes().size < 3) errors += "smallMissiles=${availableSmallMissileTypes().size}"
    if (availableScatheMissileTypes().size < 3) errors += "scatheMissiles=${availableScatheMissileTypes().size}"
    if (chaosBulletPool.isEmpty()) errors += "chaosBulletPool empty"
    return errors
}

listen(EventType.Trigger.update) {
    runCatching { tickVisualRigsFrame() }.onFailure { err ->
        val now = System.currentTimeMillis()
        if (now - lastVisualErrLogAt >= 10_000L) {
            lastVisualErrLogAt = now
            logger.warning("[LotteryUnits] 视觉帧同步异常: ${err.message}")
        }
    }
}

listen<EventType.ResetEvent> {
    visualFrameTick = 0L
    cancelAllAuraSyncJobs()
    auraSentGen.clear()
    auraStreamedAt.clear()
    clearAllRuntimeState()
}

listen<EventType.WorldLoadEvent> {
    // 客户端换图时 DataImagePacker.unload() 会清空全部 net-* 动态贴图；
    // 正常情况下每位玩家加载完地图会触发 PlayerConnectionConfirmed 自动补推，这里仅做兜底。
    cancelAllAuraSyncJobs()
    auraSentGen.clear()
    auraStreamedAt.clear()
    launch(Dispatchers.game) {
        delay(1_800L)
        if (!Vars.state.isGame) return@launch
        Groups.player.each { p ->
            val con = p.con ?: return@each
            if (con.isConnected && !auraSentGen.containsKey(con) && !auraSyncJobs.containsKey(con)) {
                scheduleAuraSyncForPlayer(p, forceResend = true, initialDelayMs = 0L)
            }
        }
    }
}

listen<EventType.PlayerConnectionConfirmed> { event ->
    // 覆盖中途加入、/sync 世界重同步、CP/音乐重同步以及换图后的连接确认：
    // 客户端 worldDataBegin() 会清空全部 net-* 动态贴图，且已有 TextureMarker 会缓存成 error 占位图，
    // 因此必须强制重推贴图并延迟向该连接补发 updateMarkerTexture。
    val p = event.player
    val con = p.con
    if (con != null) {
        auraSentGen.remove(con)
        auraStreamedAt.remove(con)
    }
    activeScriptUnits.values.forEach { it.visualRig?.syncedViewers?.remove(p.id) }
    scheduleAuraSyncForPlayer(p, forceResend = true, initialDelayMs = 900L)
}

listen<EventType.PlayerLeave> { event ->
    event.player.con?.let {
        auraSyncJobs.remove(it)?.cancel()
        auraSentGen.remove(it)
        auraStreamedAt.remove(it)
    }
}

onEnable {
    launch(Dispatchers.IO) {
        reloadAuraTextures()
        withContext(Dispatchers.game) {
            Groups.player.forEach { p -> scheduleAuraSyncForPlayer(p, forceResend = true, initialDelayMs = 300L) }
        }
    }
    runtimeTickJob?.cancel()
    runtimeTickJob = launch(Dispatchers.game) {
        while (isActive) {
            runCatching { tickRuntime() }
            delay(80L)
        }
    }
}

onDisable {
    runtimeTickJob?.cancel()
    runtimeTickJob = null
    cancelAllAuraSyncJobs()
    auraSentGen.clear()
    auraStreamedAt.clear()
    clearAllRuntimeState()
}
