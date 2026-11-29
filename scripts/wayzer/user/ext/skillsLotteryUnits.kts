@file:Depends("wayzer/user/ext/skills", "技能系统核心")

package wayzer.user.ext

import arc.graphics.Color
import arc.math.Mathf
import arc.math.geom.Vec2
import kotlinx.coroutines.*
import mindustry.Vars
import mindustry.ai.types.MissileAI
import mindustry.content.Blocks
import mindustry.content.Fx
import mindustry.content.Items
import mindustry.content.StatusEffects
import mindustry.content.UnitTypes
import mindustry.entities.Damage
import mindustry.entities.Lightning
import mindustry.entities.Units
import mindustry.entities.bullet.BulletType
import mindustry.entities.bullet.ContinuousBulletType
import mindustry.game.EventType
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.gen.Unit as MindustryUnit
import mindustry.type.Item
import mindustry.type.UnitType
import mindustry.world.Block
import mindustry.world.blocks.defense.turrets.ItemTurret
import mindustry.world.blocks.defense.turrets.PowerTurret
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.max
import kotlin.random.Random

private val skillsCore = contextScript<wayzer.user.ext.Skills>()

private val maxActiveScriptUnits by config.key(20, "抽奖特化单位全场同时存在上限")
private val maxPlayerScriptUnits by config.key(6, "抽奖特化单位单玩家同时存在上限")

enum class ModuleTier(val code: String, val label: String, val colorTag: String) {
    COMMON("common", "普通", "[white]"),
    EPIC("epic", "史诗", "[purple]"),
    LEGENDARY("legendary", "传说", "[gold]"),
}

data class ModuleInfo(
    val id: String,
    val name: String,
    val tier: ModuleTier,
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
    val timedSeconds: Int,
    val detailText: String,
)

data class InstantEffectOutcome(
    val applied: Boolean,
    val displayName: String,
    val detailText: String,
)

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
    val isNaval: Boolean = false,
    val hasWeapons: Boolean = true,
    val roleTags: Set<String> = emptySet(),
    val auxStyle: AuxGunStyle = AuxGunStyle.HEAVY,
)

private data class ModuleDef(
    val info: ModuleInfo,
    val family: String? = null,
    val eligible: (PoolUnitSpec, UnitType) -> Boolean,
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
    val timedSeconds: Int,
    val b29ExtraThick: Boolean,
    val capFallback: Boolean,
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
    val moduleIds: Set<String>,
    val labelId: Int,
    val timedSeconds: Int,
    val expireAtMillis: Long,
    var lastCountdownAnnounced: Int,
    var nextLabelRefreshAt: Long = 0L,
    var lastLabelX: Float = Float.NaN,
    var lastLabelY: Float = Float.NaN,
    var lastLabelText: String = "",
    var lastLabelSentAt: Long = 0L,
    var nextAuraAt: Long = 0L,
    var nextNavalTrailAt: Long = 0L,
    var navalTrailToggle: Boolean = false,
    var nextRegenShieldAt: Long = 0L,
    var nextHolyHealAt: Long = 0L,
    var nextTeamAegisAt: Long = 0L,
    var nextMiniMissileAt: Long = 0L,
    var nextPierceAuxAt: Long = 0L,
    var nextStormLightningAt: Long = 0L,
    var nextScatheBayAt: Long = 0L,
    var nextRailgunAt: Long = 0L,
    var nextWarlordAuraAt: Long = 0L,
    var nextApexHealAt: Long = 0L,
    var nextNukeReadyAt: Long = 0L,
    var nextNukeAuraAt: Long = 0L,
    var lastNukeWarnAt: Long = 0L,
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

// 调色板（全部使用有效颜色值）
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
private val colorChaosPurple = Color.valueOf("c97aff")
private val colorNavalGold = Color.valueOf("ffd37f")

// 严格海军白名单：永续凌空绝对只能分配给以下 6 种海军单位
private val navalUnitIds = setOf("bryde", "cyerce", "sei", "aegires", "omura", "navanax")

private val unitPool: List<PoolUnitSpec> = listOf(
    // T3 (10)
    PoolUnitSpec("fortress", "堡垒", 3, roleTags = setOf("artillery", "combat", "heavy"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("quasar", "耀星", 3, roleTags = setOf("support", "beam", "assault", "shield"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("spiroct", "血蛭", 3, roleTags = setOf("crawler", "assault", "beam"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("zenith", "苍穹", 3, roleTags = setOf("air", "combat", "assault"), auxStyle = AuxGunStyle.FLAK),
    PoolUnitSpec("mega", "巨像", 3, roleTags = setOf("air", "support", "engineer"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("bryde", "戟鲸", 3, isNaval = true, roleTags = setOf("naval", "combat", "artillery", "assault"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("cyerce", "江豚", 3, isNaval = true, roleTags = setOf("naval", "support", "engineer", "shield"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("precept", "准绳", 3, roleTags = setOf("combat", "heavy", "assault", "artillery"), auxStyle = AuxGunStyle.HEAVY),
    PoolUnitSpec("anthicus", "天灾", 3, roleTags = setOf("combat", "artillery", "crawler"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("obviate", "消散", 3, roleTags = setOf("air", "combat", "support", "shield"), auxStyle = AuxGunStyle.FLAK),
    // T4 (10)
    PoolUnitSpec("scepter", "权杖", 4, roleTags = setOf("combat", "heavy", "assault", "flagship", "long"), auxStyle = AuxGunStyle.HEAVY),
    PoolUnitSpec("vela", "灾星", 4, roleTags = setOf("support", "engineer", "beam", "assault", "heavy", "long"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("arkyid", "毒蛊", 4, roleTags = setOf("crawler", "assault", "combat", "artillery"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("antumbra", "月影", 4, roleTags = setOf("air", "combat", "heavy", "long"), auxStyle = AuxGunStyle.FLAK),
    PoolUnitSpec("quad", "雷霆", 4, roleTags = setOf("air", "support", "engineer", "flagship"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("sei", "蛟龙", 4, isNaval = true, roleTags = setOf("naval", "combat", "heavy", "assault", "long", "flagship"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("aegires", "玄武", 4, isNaval = true, roleTags = setOf("naval", "support", "engineer", "shield", "flagship", "assault"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("vanquish", "征服", 4, roleTags = setOf("combat", "heavy", "assault", "artillery", "long", "flagship"), auxStyle = AuxGunStyle.HEAVY),
    PoolUnitSpec("tecta", "天理", 4, roleTags = setOf("crawler", "support", "shield", "artillery", "assault", "long"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("quell", "遏止", 4, roleTags = setOf("air", "combat", "assault"), auxStyle = AuxGunStyle.FLAK),
    // T5 (10)
    PoolUnitSpec("reign", "王座", 5, roleTags = setOf("combat", "heavy", "assault", "long", "flagship"), auxStyle = AuxGunStyle.HEAVY),
    PoolUnitSpec("corvus", "死星", 5, roleTags = setOf("support", "beam", "long", "heavy", "flagship"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("toxopid", "天蝎", 5, roleTags = setOf("crawler", "combat", "heavy", "assault", "artillery", "long", "flagship"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("eclipse", "日蚀", 5, roleTags = setOf("air", "combat", "heavy", "assault", "long", "flagship"), auxStyle = AuxGunStyle.FLAK),
    PoolUnitSpec("oct", "要塞", 5, hasWeapons = false, roleTags = setOf("air", "support", "engineer", "shield", "flagship"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("omura", "海神", 5, isNaval = true, roleTags = setOf("naval", "combat", "heavy", "assault", "long", "flagship"), auxStyle = AuxGunStyle.HEAVY),
    PoolUnitSpec("navanax", "龙王", 5, isNaval = true, roleTags = setOf("naval", "support", "engineer", "beam", "assault", "long", "flagship"), auxStyle = AuxGunStyle.BEAM),
    PoolUnitSpec("conquer", "领主", 5, roleTags = setOf("combat", "heavy", "assault", "artillery", "long", "flagship"), auxStyle = AuxGunStyle.HEAVY),
    PoolUnitSpec("collaris", "天帝", 5, roleTags = setOf("combat", "heavy", "artillery", "long", "flagship"), auxStyle = AuxGunStyle.ARTILLERY),
    PoolUnitSpec("disrupt", "悲怆", 5, roleTags = setOf("air", "combat", "assault", "shield", "flagship"), auxStyle = AuxGunStyle.FLAK),
)

private val unitPoolById = unitPool.associateBy { it.id }
private val unitPoolByTier = unitPool.groupBy { it.tier }

private val moduleDefs: List<ModuleDef> = listOf(
    // COMMON (6)
    ModuleDef(
        info = ModuleInfo(
            id = "light_armor",
            name = "轻装强化",
            tier = ModuleTier.COMMON,
            roleDesc = "全单位通用",
            desc = "生命倍率 1.45/1.65/1.80x，护甲 +8/+10/+12",
            needsScript = false,
        ),
        family = "armor",
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "swift_engine",
            name = "迅捷引擎",
            tier = ModuleTier.COMMON,
            roleDesc = "全单位通用",
            desc = "移速倍率 1.35/1.45/1.55x，阻力优化",
            needsScript = false,
        ),
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "fire_tune",
            name = "火力微调",
            tier = ModuleTier.COMMON,
            roleDesc = "武装单位通用",
            desc = "伤害倍率 1.25/1.35/1.45x，射速倍率 1.25/1.35/1.40x",
            needsScript = false,
        ),
        family = "firepower",
        eligible = { spec, type -> spec.hasWeapons && type.hasWeapons() },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "shield_plate",
            name = "护盾镀层",
            tier = ModuleTier.COMMON,
            roleDesc = "全单位通用",
            desc = "出生附带 12%/15%/18% 血量上限护盾",
            needsScript = false,
        ),
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "naval_flight",
            name = "永续凌空",
            tier = ModuleTier.COMMON,
            roleDesc = "仅海军单位专属",
            desc = "海军单位强制悬浮凌空越陆且附带蓝金尾迹，T4/T5 移速 1.25/1.35x",
            needsScript = true,
        ),
        eligible = { spec, _ -> spec.isNaval && spec.id in navalUnitIds },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "engineer_boost",
            name = "工程加速",
            tier = ModuleTier.COMMON,
            roleDesc = "仅建造单位",
            desc = "建造速度 4.5/5.5/6.0x，移速 1.45x",
            needsScript = false,
        ),
        family = "engineer",
        eligible = { _, type -> type.buildSpeed > 0f },
    ),
    // EPIC (8)
    ModuleDef(
        info = ModuleInfo(
            id = "heavy_bastion",
            name = "重装铁壁",
            tier = ModuleTier.EPIC,
            roleDesc = "全单位通用",
            desc = "生命倍率 2.0/2.6/2.9x，高护甲强化，初始附带 20% 血量上限护盾",
            needsScript = false,
        ),
        family = "armor",
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "titan_firepower",
            name = "泰坦火力",
            tier = ModuleTier.EPIC,
            roleDesc = "武装单位通用",
            desc = "伤害倍率 1.55/1.85/2.10x，射速倍率 1.45/1.65/1.85x",
            needsScript = false,
        ),
        family = "firepower",
        eligible = { spec, type -> spec.hasWeapons && type.hasWeapons() },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "regen_shield",
            name = "高能再生盾",
            tier = ModuleTier.EPIC,
            roleDesc = "全单位通用",
            desc = "初始 15%/20%/25% 血量护盾，每 5s 回复 4%/5%/6%（上限 25%/32%/40%）",
            needsScript = true,
        ),
        eligible = { _, _ -> true },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "holy_heal_field",
            name = "圣光修复场",
            tier = ModuleTier.EPIC,
            roleDesc = "支援/工程单位",
            desc = "每 3s 治疗 190/220/240px 内友方单位与建筑并释放绿光修复波",
            needsScript = true,
        ),
        eligible = { spec, type ->
            type.buildSpeed > 0f || "support" in spec.roleTags || "engineer" in spec.roleTags
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "team_aegis",
            name = "全队庇护",
            tier = ModuleTier.EPIC,
            roleDesc = "支援/护盾/旗舰单位",
            desc = "每 5s 按友军血量上限补充 4%/5%/6% 护盾（单单位上限 18%/22%/26%）",
            needsScript = true,
        ),
        eligible = { spec, _ ->
            "support" in spec.roleTags || "shield" in spec.roleTags || "flagship" in spec.roleTags
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "mini_missile_pod",
            name = "小导弹副炮",
            tier = ModuleTier.EPIC,
            roleDesc = "作战/海军/空军单位",
            desc = "交战时每 3.2s 沿瞄准方向扇形齐射 4-5 枚追踪小导弹",
            needsScript = true,
        ),
        eligible = { spec, type ->
            spec.hasWeapons && type.hasWeapons() &&
                ("combat" in spec.roleTags || "naval" in spec.roleTags || "air" in spec.roleTags)
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "pierce_aux_gun",
            name = "破甲副炮",
            tier = ModuleTier.EPIC,
            roleDesc = "炮击/光束/远程单位",
            desc = "交战时每 2.5s 沿瞄准方向追加 2-3 发匹配兵种的高穿透副炮弹",
            needsScript = true,
        ),
        eligible = { spec, type ->
            spec.hasWeapons && type.hasWeapons() &&
                ("artillery" in spec.roleTags || "beam" in spec.roleTags || "long" in spec.roleTags || "heavy" in spec.roleTags)
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "storm_lightning",
            name = "高压磁暴",
            tier = ModuleTier.EPIC,
            roleDesc = "突击/爬虫/旗舰单位",
            desc = "交战时每 2.3s 向 220px 内目标释放 4-5 道高压电弧并附加感电与减速",
            needsScript = true,
        ),
        eligible = { spec, type ->
            spec.hasWeapons && type.hasWeapons() &&
                ("assault" in spec.roleTags || "crawler" in spec.roleTags || "flagship" in spec.roleTags)
        },
    ),
    // LEGENDARY (5)
    ModuleDef(
        info = ModuleInfo(
            id = "scathe_missile_bay",
            name = "创伤导弹舱",
            tier = ModuleTier.LEGENDARY,
            roleDesc = "海军/空军/重型突击单位",
            desc = "交战时每 4.2s 发射 2 枚随机创伤导弹，跟随本单位瞄准方向制导",
            needsScript = true,
        ),
        eligible = { spec, type ->
            spec.tier >= 4 && spec.hasWeapons && type.hasWeapons() &&
                ("naval" in spec.roleTags || "air" in spec.roleTags || "heavy" in spec.roleTags || "assault" in spec.roleTags)
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "b29_nuke_bay",
            name = "荷包蛋核爆舱",
            tier = ModuleTier.LEGENDARY,
            roleDesc = "仅雷霆(quad)专属",
            desc = "14s 冷却就绪环提示，攻击即在自身位置引爆高伤核爆（距己方核心≤12格锁定）",
            needsScript = true,
        ),
        eligible = { spec, _ -> spec.id == "quad" },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "railgun_support",
            name = "磁轨主炮支援",
            tier = ModuleTier.LEGENDARY,
            roleDesc = "远程/重型单位",
            desc = "交战时每 2.8s 沿瞄准方向发射 1-2 道厄兆级磁轨炮并伴随金色冲击波",
            needsScript = true,
        ),
        eligible = { spec, type ->
            spec.tier >= 4 && spec.hasWeapons && type.hasWeapons() &&
                ("long" in spec.roleTags || "heavy" in spec.roleTags)
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "warlord_aura",
            name = "战神统帅场",
            tier = ModuleTier.LEGENDARY,
            roleDesc = "旗舰/重型支援单位",
            desc = "每 5s 按友军血量上限补 6%/8% 护盾（上限 24%/30%）并赋 2.5s 超频，震荡减速近敌",
            needsScript = true,
        ),
        eligible = { spec, _ ->
            spec.tier >= 4 && ("flagship" in spec.roleTags || "support" in spec.roleTags || "shield" in spec.roleTags)
        },
    ),
    ModuleDef(
        info = ModuleInfo(
            id = "apex_industry",
            name = "极限工业协议",
            tier = ModuleTier.LEGENDARY,
            roleDesc = "仅建造单位(T4/T5)",
            desc = "建造速度 8.0x、移速 2.2x、生命倍率 2.5x，并定期释放 240px 强效修复波",
            needsScript = true,
        ),
        family = "engineer",
        eligible = { spec, type -> spec.tier >= 4 && type.buildSpeed > 0f },
    ),
)

private val moduleDefById = moduleDefs.associateBy { it.info.id }

private val signaturePresetDefs: List<SignaturePresetDef> = listOf(
    // T3 (3)
    SignaturePresetDef(
        id = "industrial_miracle",
        name = "工业奇迹",
        unitId = "mega",
        tier = 3,
        moduleIds = listOf("engineer_boost", "holy_heal_field"),
        timedSeconds = 0,
        summary = "极速建造叠加 190px 圣光修复场，基建与战地维修核心",
        shortLabel = "工业奇迹",
    ),
    SignaturePresetDef(
        id = "sky_bryde",
        name = "浮空戟鲸",
        unitId = "bryde",
        tier = 3,
        moduleIds = listOf("naval_flight", "pierce_aux_gun"),
        timedSeconds = 0,
        summary = "海军凌空越陆作战，搭载破甲副炮持续远程压制",
        shortLabel = "浮空戟鲸",
    ),
    SignaturePresetDef(
        id = "arc_spiroct",
        name = "电弧血蛭",
        unitId = "spiroct",
        tier = 3,
        moduleIds = listOf("light_armor", "storm_lightning"),
        timedSeconds = 0,
        summary = "高甲吸血爬虫配合高压磁暴电弧，近战清场控制拉满",
        shortLabel = "电弧血蛭",
    ),
    // T4 (4)
    SignaturePresetDef(
        id = "b29_quad",
        name = "B29 荷包蛋运载机",
        unitId = "quad",
        tier = 4,
        moduleIds = listOf("b29_nuke_bay", "heavy_bastion", "regen_shield"),
        timedSeconds = 0,
        summary = "超厚重装铁壁+高能再生盾扛自伤，14s 冷却主动投放 3400 伤核爆",
        shortLabel = "B29",
        b29ExtraThick = true,
    ),
    SignaturePresetDef(
        id = "battlefield_vela",
        name = "战地灾星",
        unitId = "vela",
        tier = 4,
        moduleIds = listOf("heavy_bastion", "holy_heal_field", "pierce_aux_gun"),
        timedSeconds = 0,
        summary = "陆战重装核心，集重甲、范围圣光修复与破甲激光副炮于一体",
        shortLabel = "战地灾星",
    ),
    SignaturePresetDef(
        id = "sky_sei",
        name = "浮空蛟龙",
        unitId = "sei",
        tier = 4,
        moduleIds = listOf("naval_flight", "heavy_bastion", "scathe_missile_bay"),
        timedSeconds = 0,
        summary = "凌空战列巡洋舰，厚盾铁壁配双发追踪创伤导弹舱",
        shortLabel = "浮空蛟龙",
    ),
    SignaturePresetDef(
        id = "sky_aegires",
        name = "浮空盾舰",
        unitId = "aegires",
        tier = 4,
        moduleIds = listOf("naval_flight", "heavy_bastion", "warlord_aura"),
        timedSeconds = 0,
        summary = "空中护盾堡垒，持续为友军提供高额护盾与超频增益",
        shortLabel = "浮空盾舰",
    ),
    // T5 (4, 180s)
    SignaturePresetDef(
        id = "iron_reign",
        name = "铁幕王座",
        unitId = "reign",
        tier = 5,
        moduleIds = listOf("heavy_bastion", "scathe_missile_bay", "warlord_aura"),
        timedSeconds = 180,
        summary = "180s 限时霸主，重装铁壁+创伤导弹舱+战神统帅场正面推进",
        shortLabel = "铁幕王座",
    ),
    SignaturePresetDef(
        id = "sky_omura",
        name = "浮空海神",
        unitId = "omura",
        tier = 5,
        moduleIds = listOf("naval_flight", "titan_firepower", "scathe_missile_bay"),
        timedSeconds = 180,
        summary = "180s 限时凌空巨舰，泰坦火力配双发创伤导弹全域制空制海",
        shortLabel = "浮空海神",
    ),
    SignaturePresetDef(
        id = "storm_navanax",
        name = "磁暴龙王",
        unitId = "navanax",
        tier = 5,
        moduleIds = listOf("naval_flight", "storm_lightning", "warlord_aura"),
        timedSeconds = 180,
        summary = "180s 限时凌空雷霆母舰，高压磁暴链锁配战神统帅光环",
        shortLabel = "磁暴龙王",
    ),
    SignaturePresetDef(
        id = "rail_collaris",
        name = "重炮天帝",
        unitId = "collaris",
        tier = 5,
        moduleIds = listOf("titan_firepower", "mini_missile_pod", "railgun_support"),
        timedSeconds = 180,
        summary = "180s 限时终极狙击，泰坦火力+小导弹齐射+双发厄兆磁轨主炮",
        shortLabel = "重炮天帝",
    ),
)

private val signaturePresetsByTier = signaturePresetDefs.groupBy { it.tier }

private val activeScriptUnits = ConcurrentHashMap<Int, TrackedScriptUnit>()
private val chaosGunPlayers = ConcurrentHashMap<String, ChaosGunState>()
private val nextLabelIdCounter = AtomicInteger(810_000)
private var runtimeTickJob: Job? = null

private val t5CountdownMilestones = listOf(60, 30, 10, 5, 4, 3, 2, 1)

private val smallMissileNames = listOf("anthicus-missile", "quell-missile", "scathe-missile-surge-split")
private val scatheMissileNames = listOf("scathe-missile", "scathe-missile-phase", "scathe-missile-surge")

private fun resolveUnitType(name: String): UnitType? = skillsCore.unitTypeByName(name)

private fun isSafeBullet(bullet: BulletType?): Boolean =
    bullet != null && bullet !is ContinuousBulletType && bullet.spawnUnit == null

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

private fun unitWeaponBullet(type: UnitType): BulletType? {
    for (i in 0 until type.weapons.size) {
        val candidate = type.weapons.get(i)?.bullet
        if (isSafeBullet(candidate)) return candidate
    }
    return null
}

private val arcLightningBullet: BulletType? by lazy { powerTurretBullet(Blocks.arc) }
private val lancerBeamBullet: BulletType? by lazy { powerTurretBullet(Blocks.lancer) }
private val foreshadowRailBullet: BulletType? by lazy {
    itemTurretBullet(Blocks.foreshadow, Items.surgeAlloy)
        ?: lancerBeamBullet
        ?: itemTurretBullet(Blocks.spectre, Items.thorium)
}

private val auxGunBulletsByStyle: Map<AuxGunStyle, BulletType?> by lazy {
    val beam = lancerBeamBullet ?: itemTurretBullet(Blocks.salvo, Items.thorium)
    val artillery = itemTurretBullet(Blocks.ripple, Items.plastanium, Items.blastCompound, Items.graphite)
        ?: itemTurretBullet(Blocks.titan, Items.thorium)
        ?: beam
    val heavy = itemTurretBullet(Blocks.spectre, Items.thorium, Items.pyratite, Items.graphite)
        ?: itemTurretBullet(Blocks.breach, Items.carbide, Items.tungsten)
        ?: artillery
    val flak = itemTurretBullet(Blocks.cyclone, Items.surgeAlloy, Items.plastanium, Items.blastCompound)
        ?: itemTurretBullet(Blocks.swarmer, Items.surgeAlloy, Items.blastCompound)
        ?: heavy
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
    add(powerTurretBullet(Blocks.lancer), 1.0f, 1f, 1f, colorT3Cyan)
    add(powerTurretBullet(Blocks.arc), 1.6f, 1f, 1f, colorStormBlue)
    add(itemTurretBullet(Blocks.foreshadow, Items.surgeAlloy), 0.45f, 1f, 1f, colorT5Gold)
    add(itemTurretBullet(Blocks.swarmer, Items.surgeAlloy, Items.blastCompound), 1.25f, 1.05f, 1f, colorMissileOrange)
    add(itemTurretBullet(Blocks.ripple, Items.plastanium, Items.blastCompound), 1.15f, 1.1f, 0.9f, colorNukeReadyOrange)
    add(itemTurretBullet(Blocks.cyclone, Items.surgeAlloy, Items.plastanium), 1.2f, 1.05f, 1f, colorT5Gold)
    add(itemTurretBullet(Blocks.spectre, Items.thorium, Items.pyratite), 1.1f, 1f, 1f, colorNukeExplosion)
    add(itemTurretBullet(Blocks.fuse, Items.thorium, Items.titanium), 1.0f, 1f, 1f, colorT4Purple)
    add(itemTurretBullet(Blocks.smite, Items.surgeAlloy), 0.85f, 1.05f, 1f, colorT5Gold)
    add(powerTurretBullet(Blocks.afflict), 0.95f, 1f, 1f, colorChaosPurple)
    add(powerTurretBullet(Blocks.malign), 0.95f, 1f, 1f, colorNukeReadyPurple)
    add(itemTurretBullet(Blocks.breach, Items.carbide, Items.tungsten), 1.0f, 1.05f, 1f, colorShieldCyan)
    add(itemTurretBullet(Blocks.titan, Items.thorium), 0.8f, 1.1f, 0.9f, colorMissileOrange)
    add(unitWeaponBullet(UnitTypes.scepter), 1.0f, 1f, 1f, colorHealGreen)
    list
}

private fun availableSmallMissileTypes(): List<UnitType> =
    smallMissileNames.mapNotNull(::resolveUnitType)

private fun availableScatheMissileTypes(): List<UnitType> =
    scatheMissileNames.mapNotNull(::resolveUnitType)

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
    snapshot.forEach { clearUnitLabel(it.labelId) }
    chaosGunPlayers.clear()
}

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

private fun moduleNamesOf(ids: List<String>): List<String> =
    ids.mapNotNull { moduleDefById[it]?.info?.name }

private fun buildOverheadTag(state: TrackedScriptUnit, now: Long): String {
    val color = tierColorTag(state.tier)
    val icon = if (state.isSignature) "★" else "◆"
    val suffix = buildString {
        if ("b29_nuke_bay" in state.moduleIds) {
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

private fun pickDistinctModule(
    candidates: List<ModuleDef>,
    pickedIds: Set<String>,
    pickedFamilies: Set<String>,
): ModuleDef? {
    val filtered = candidates.filter { def ->
        def.info.id !in pickedIds && (def.family == null || def.family !in pickedFamilies)
    }
    return filtered.randomOrNull()
}

private fun buildRandomModules(spec: PoolUnitSpec, unitType: UnitType, tier: Int, statOnly: Boolean): List<ModuleInfo> {
    val picked = mutableListOf<ModuleDef>()
    val pickedIds = mutableSetOf<String>()
    val pickedFamilies = mutableSetOf<String>()

    fun addDef(def: ModuleDef?) {
        if (def == null) return
        if (def.info.id in pickedIds) return
        picked += def
        pickedIds += def.info.id
        def.family?.let { pickedFamilies += it }
    }

    val eligibleAll = moduleDefs.filter { def ->
        if (statOnly && def.info.needsScript) return@filter false
        if (def.info.id == "naval_flight" && !(spec.isNaval && spec.id in navalUnitIds)) return@filter false
        def.eligible(spec, unitType)
    }
    val commons = eligibleAll.filter { it.info.tier == ModuleTier.COMMON && it.info.id != "naval_flight" }
    val epics = eligibleAll.filter { it.info.tier == ModuleTier.EPIC }
    val legendaries = eligibleAll.filter { it.info.tier == ModuleTier.LEGENDARY }

    val targetCount = if (tier == 3) 2 else 3

    // 海军单位（非纯属性降级）必定锁定永续凌空
    if (!statOnly && spec.isNaval && spec.id in navalUnitIds) {
        addDef(moduleDefById["naval_flight"])
    }

    when (tier) {
        3 -> {
            // T3：严格 2 模块，最多 1 史诗 + 1 普通（或 2 普通），绝无传说！
            if (picked.isEmpty()) {
                // 非海军先抽 1 普通，再按 70% 抽 1 史诗 / 30% 抽第 2 普通
                addDef(pickDistinctModule(commons, pickedIds, pickedFamilies))
                val wantEpic = Random.nextFloat() < 0.70f
                val second = if (wantEpic) {
                    pickDistinctModule(epics, pickedIds, pickedFamilies)
                        ?: pickDistinctModule(commons, pickedIds, pickedFamilies)
                } else {
                    pickDistinctModule(commons, pickedIds, pickedFamilies)
                        ?: pickDistinctModule(epics, pickedIds, pickedFamilies)
                }
                addDef(second)
            } else {
                // 海军已占 1 普通槽位（永续凌空），第 2 槽位 75% 史诗 / 25% 普通
                val wantEpic = Random.nextFloat() < 0.75f
                val second = if (wantEpic) {
                    pickDistinctModule(epics, pickedIds, pickedFamilies)
                        ?: pickDistinctModule(commons, pickedIds, pickedFamilies)
                } else {
                    pickDistinctModule(commons, pickedIds, pickedFamilies)
                        ?: pickDistinctModule(epics, pickedIds, pickedFamilies)
                }
                addDef(second)
            }
        }
        4 -> {
            // T4：严格 3 模块，最多 1 传说 + 史诗/普通
            if (!statOnly && legendaries.isNotEmpty() && Random.nextFloat() < 0.62f) {
                addDef(pickDistinctModule(legendaries, pickedIds, pickedFamilies))
            }
            // 优先补史诗（1~2 个）再补普通
            while (picked.size < targetCount) {
                val needCommonBias = !spec.isNaval && picked.count { it.info.tier == ModuleTier.EPIC } >= 2
                val next = if (needCommonBias) {
                    pickDistinctModule(commons, pickedIds, pickedFamilies)
                        ?: pickDistinctModule(epics, pickedIds, pickedFamilies)
                } else {
                    pickDistinctModule(epics, pickedIds, pickedFamilies)
                        ?: pickDistinctModule(commons, pickedIds, pickedFamilies)
                }
                if (next == null) break
                addDef(next)
            }
        }
        else -> {
            // T5：严格 3 模块，必含 1~2 传说 + 其余史诗/普通
            val wantTwoLeg = legendaries.size >= 2 && Random.nextFloat() < 0.45f
            val legCount = if (wantTwoLeg) 2 else 1
            repeat(legCount) {
                if (picked.size < targetCount) {
                    addDef(pickDistinctModule(legendaries, pickedIds, pickedFamilies))
                }
            }
            while (picked.size < targetCount) {
                val next = pickDistinctModule(epics, pickedIds, pickedFamilies)
                    ?: pickDistinctModule(commons, pickedIds, pickedFamilies)
                    ?: pickDistinctModule(legendaries, pickedIds, pickedFamilies)
                if (next == null) break
                addDef(next)
            }
        }
    }

    // 兜底补满槽位（不违反海军与分级隔离）
    if (picked.size < targetCount) {
        val fallbackPool = when (tier) {
            3 -> if (picked.any { it.info.tier == ModuleTier.EPIC }) commons else commons + epics
            4 -> epics + commons
            else -> epics + commons + legendaries
        }
        while (picked.size < targetCount) {
            val next = fallbackPool.firstOrNull { it.info.id !in pickedIds } ?: break
            addDef(next)
        }
    }

    return picked.map { it.info }
}

private fun planSignatureBuild(tier: Int): PlannedBuild? {
    val candidates = signaturePresetsByTier[tier].orEmpty().mapNotNull { preset ->
        val spec = unitPoolById[preset.unitId] ?: return@mapNotNull null
        val type = resolveUnitType(spec.id) ?: return@mapNotNull null
        val mods = preset.moduleIds.mapNotNull { moduleDefById[it]?.info }
        if (mods.size != preset.moduleIds.size) return@mapNotNull null
        Triple(preset, spec, type to mods)
    }
    val chosen = candidates.randomOrNull() ?: return null
    val (preset, spec, pair) = chosen
    val (type, mods) = pair
    return PlannedBuild(
        unitSpec = spec,
        unitType = type,
        modules = mods,
        displayName = preset.name,
        shortLabel = preset.shortLabel,
        isSignature = true,
        timedSeconds = preset.timedSeconds,
        b29ExtraThick = preset.b29ExtraThick,
        capFallback = false,
    )
}

private fun planRandomBuild(tier: Int, statOnly: Boolean): PlannedBuild? {
    val pool = unitPoolByTier[tier].orEmpty().filter { spec ->
        if (statOnly && spec.isNaval) return@filter false
        resolveUnitType(spec.id) != null
    }
    val spec = pool.randomOrNull() ?: return null
    val type = resolveUnitType(spec.id) ?: return null
    val mods = buildRandomModules(spec, type, tier, statOnly)
    val timed = if (tier >= 5) 180 else 0
    val display = "搭载了【${mods.joinToString(" · ") { it.name }}】的 ${spec.cnName}"
    val shortLabel = if ("b29_nuke_bay" in mods.map { it.id }) "核爆${spec.cnName}" else "强化${spec.cnName}"
    return PlannedBuild(
        unitSpec = spec,
        unitType = type,
        modules = mods,
        displayName = display,
        shortLabel = shortLabel,
        isSignature = false,
        timedSeconds = timed,
        b29ExtraThick = spec.id == "quad" && mods.any { it.id == "b29_nuke_bay" } && mods.any { it.id == "heavy_bastion" },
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

    for (mod in build.modules) {
        when (mod.id) {
            "light_armor" -> {
                healthMult *= tierScale(tier, 1.45f, 1.65f, 1.80f)
                armorOverride = max(armorOverride, baseArmor + tierScale(tier, 8f, 10f, 12f))
            }
            "swift_engine" -> {
                speedMult *= tierScale(tier, 1.35f, 1.45f, 1.55f)
                dragMult *= 0.90f
            }
            "fire_tune" -> {
                damageMult *= tierScale(tier, 1.25f, 1.35f, 1.45f)
                reloadMult *= tierScale(tier, 1.25f, 1.35f, 1.40f)
            }
            "shield_plate" -> {
                initialShield += baseHealth * tierScale(tier, 0.12f, 0.15f, 0.18f)
            }
            "naval_flight" -> {
                if (tier == 4) speedMult *= 1.25f
                else if (tier >= 5) speedMult *= 1.35f
            }
            "engineer_boost" -> {
                if (unit.type.buildSpeed > 0f) {
                    buildSpeedMult *= tierScale(tier, 4.5f, 5.5f, 6.0f)
                }
                speedMult *= 1.45f
            }
            "heavy_bastion" -> {
                if (build.b29ExtraThick) {
                    healthMult *= 3.8f
                    armorOverride = max(armorOverride, max(baseArmor + 10f, 26f))
                    initialShield += baseHealth * 0.45f
                } else {
                    healthMult *= tierScale(tier, 2.0f, 2.6f, 2.9f)
                    armorOverride = max(armorOverride, max(baseArmor + 6f, tierScale(tier, 16f, 22f, 26f)))
                    initialShield += baseHealth * 0.20f
                }
            }
            "titan_firepower" -> {
                damageMult *= tierScale(tier, 1.55f, 1.85f, 2.10f)
                reloadMult *= tierScale(tier, 1.45f, 1.65f, 1.85f)
            }
            "regen_shield" -> {
                initialShield += baseHealth * tierScale(tier, 0.15f, 0.20f, 0.25f)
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
        // 显式写入全部 7 个字段，防止 Pools 复用的 StatusEntry 残留旧倍率
        dyn.healthMultiplier = healthMult
        dyn.speedMultiplier = speedMult
        dyn.damageMultiplier = damageMult
        dyn.reloadMultiplier = reloadMult
        dyn.buildSpeedMultiplier = buildSpeedMult
        dyn.dragMultiplier = dragMult
        dyn.armorOverride = armorOverride
    }

    if (initialShield > 0f) {
        val shieldCap = if (build.b29ExtraThick) baseHealth * 0.55f else baseHealth * 0.45f
        unit.shield = (unit.shield + initialShield).coerceAtMost(shieldCap)
    }
}

private fun emitSpawnVisuals(unit: MindustryUnit, build: PlannedBuild) {
    val tier = build.unitSpec.tier
    val color = tierColor(tier)
    val colorTag = tierColorTag(tier)
    val icon = if (build.isSignature) "★" else "◆"
    val sx = unit.x
    val sy = unit.y

    Call.spawnEffect(sx, sy, unit.rotation, unit.type)
    when (tier) {
        3 -> {
            Call.effect(Fx.pointShockwave, sx, sy, 44f, color)
        }
        4 -> {
            Call.effect(Fx.pointShockwave, sx, sy, 64f, color)
            Call.effect(Fx.shieldWave, sx, sy, 0f, color)
        }
        else -> {
            Call.effect(Fx.upgradeCore, sx, sy, 0f, color)
            Call.effect(Fx.pointShockwave, sx, sy, 88f, color)
            Call.soundAt(Sounds.unitCreateBig, sx, sy, 1f, 0.9f)
        }
    }

    val badgeText = buildString {
        append("${colorTag}T$tier $icon ${build.displayName}[]")
        append("\n[lightgray]${build.modules.joinToString(" · ") { it.name }}[]")
        if (build.timedSeconds > 0) {
            append("\n[gold]限时降临 ${build.timedSeconds}s[]")
        }
    }
    Call.label(badgeText, 5.0f, sx, sy + unit.type.hitSize * 0.65f + 16f)
}

private fun resolveEngageAimAngle(unit: MindustryUnit, range: Float): Float? {
    if (unit.isShooting) {
        val dx = unit.aimX - unit.x
        val dy = unit.aimY - unit.y
        return if (dx * dx + dy * dy > 4f) unit.angleTo(unit.aimX, unit.aimY) else unit.rotation
    }
    val target = Units.closestTarget(unit.team, unit.x, unit.y, range) ?: return null
    if (!unit.isPlayer()) {
        unit.aim(target.x(), target.y())
    }
    return unit.angleTo(target.x(), target.y())
}

private fun spawnTrackedMissile(
    parent: MindustryUnit,
    missileType: UnitType,
    aimAngle: Float,
    spreadDeg: Float,
    sideOffset: Float,
) {
    val launchAngle = aimAngle + spreadDeg
    val front = parent.type.hitSize * 0.55f + 8f
    val sx = parent.x + Mathf.cosDeg(aimAngle) * front + Mathf.cosDeg(aimAngle + 90f) * sideOffset
    val sy = parent.y + Mathf.sinDeg(aimAngle) * front + Mathf.sinDeg(aimAngle + 90f) * sideOffset
    val hasValidAim = (parent.aimX != 0f || parent.aimY != 0f) && Mathf.dst(parent.x, parent.y, parent.aimX, parent.aimY) > 2f
    missileType.create(parent.team).apply {
        set(sx, sy)
        rotation(launchAngle)
        if (hasValidAim) {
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

private fun triggerHolyHeal(unit: MindustryUnit, radius: Float, unitRatio: Float, buildRatio: Float) {
    var healedAny = false
    Units.nearby(unit.team, unit.x, unit.y, radius) { ally ->
        if (ally.isValid && !ally.dead && ally.damaged()) {
            ally.heal(ally.maxHealth() * unitRatio)
            healedAny = true
        }
    }
    Units.nearbyBuildings(unit.x, unit.y, radius) { b ->
        if (b.team == unit.team && b.damaged()) {
            b.heal(b.maxHealth() * buildRatio)
            healedAny = true
        }
    }
    Call.effect(Fx.healWave, unit.x, unit.y, 0f, colorHealGreen)
    if (healedAny) {
        Call.effect(Fx.dynamicWave, unit.x, unit.y, radius, colorHealGreen)
    }
}

private fun tickScriptUnit(state: TrackedScriptUnit, now: Long): Boolean {
    val unit = state.unit
    if (!unit.isValid || unit.dead) return false

    // 1. T5 限时倒计时与到期销毁
    if (state.timedSeconds > 0 && state.expireAtMillis > 0L) {
        val remainMs = state.expireAtMillis - now
        if (remainMs <= 0L) {
            val sx = unit.x
            val sy = unit.y
            Call.effect(Fx.upgradeCore, sx, sy, 0f, colorT5Gold)
            Call.effect(Fx.pointShockwave, sx, sy, 96f, colorT5Gold)
            Call.effect(Fx.unitDespawn, sx, sy, 0f, colorT5Gold)
            Call.soundAt(Sounds.waveSpawn, sx, sy, 1.1f, 0.8f)
            Call.label("[gold]★ ${state.shortLabel} 限时结束，化星消散", 2.8f, sx, sy + 18f)
            if (!unit.dead) unit.kill()
            return false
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

    val mods = state.moduleIds
    val tier = state.tier

    // 2. 永续凌空（严格仅海军单位）：每 tick 锁 elevation=1f + 蓝金尾迹
    if ("naval_flight" in mods && state.unitSpec.isNaval) {
        if (unit.elevation < 1f) {
            unit.elevation = 1f
        }
        if (now >= state.nextNavalTrailAt) {
            state.nextNavalTrailAt = now + 600L
            state.navalTrailToggle = !state.navalTrailToggle
            val offset = unit.type.hitSize * 0.45f + 4f
            val tx = unit.x - Mathf.cosDeg(unit.rotation) * offset
            val ty = unit.y - Mathf.sinDeg(unit.rotation) * offset
            val trailColor = if (state.navalTrailToggle) colorShieldCyan else colorNavalGold
            Call.effect(Fx.vaporSmall, tx, ty, unit.rotation + 180f, trailColor)
        }
    }

    // 3. 荷包蛋核爆舱（quad 专属）
    var nukeRingEmitted = false
    if ("b29_nuke_bay" in mods) {
        val ready = now >= state.nextNukeReadyAt
        if (ready) {
            if (now >= state.nextNukeAuraAt) {
                state.nextNukeAuraAt = now + 800L
                Call.effect(Fx.dynamicWave, unit.x, unit.y, 26f, colorNukeReadyOrange)
                Call.effect(Fx.absorb, unit.x, unit.y, 0f, colorNukeReadyPurple)
                nukeRingEmitted = true
            }
            if (unit.isShooting) {
                if (isNearFriendlyCore(unit, 12f)) {
                    if (now - state.lastNukeWarnAt >= 2_500L) {
                        state.lastNukeWarnAt = now
                        Call.label(
                            "[scarlet]⚠ 距己方核心≤12格，核弹保险锁定",
                            2.0f,
                            unit.x,
                            unit.y + unit.type.hitSize * 0.65f + 22f,
                        )
                        unit.getPlayer()?.sendMessage("[scarlet][B29 核爆保险] 距离己方核心不足 12 格，已禁止引爆（未消耗冷却）。")
                    }
                } else {
                    val nx = unit.x
                    val ny = unit.y
                    Call.effect(Fx.reactorExplosion, nx, ny, 0f, colorNukeExplosion)
                    Call.effect(Fx.dynamicWave, nx, ny, 140f, colorNukeReadyPurple)
                    Call.soundAt(Sounds.explosionReactor, nx, ny, 1f, 1f)
                    // 无 team 参数，真实对含自身在内的全体单位造成核爆伤害
                    Damage.damage(nx, ny, 140f, 3400f)
                    state.nextNukeReadyAt = now + 14_000L
                    state.nextLabelRefreshAt = 0L
                    if (!unit.isValid || unit.dead) return false
                }
            }
        } else if (now >= state.nextNukeAuraAt) {
            state.nextNukeAuraAt = now + 800L
            Call.effect(Fx.vaporSmall, unit.x, unit.y, 0f, colorNukeReadyPurple)
        }
    }

    // 4. 高能再生盾（按单位基础血量上限的克制比例回复与封顶）
    if ("regen_shield" in mods && now >= state.nextRegenShieldAt) {
        state.nextRegenShieldAt = now + 5_000L
        val rate = tierScale(tier, 0.04f, 0.05f, 0.06f)
        val capRatio = tierScale(tier, 0.25f, 0.32f, 0.40f)
        val cap = unit.type.health * capRatio
        if (unit.shield < cap) {
            unit.shield = (unit.shield + unit.type.health * rate).coerceAtMost(cap)
            Call.effect(Fx.absorb, unit.x, unit.y, 0f, colorShieldCyan)
            Call.effect(Fx.shieldWave, unit.x, unit.y, 0f, colorShieldCyan)
        }
    }

    // 5. 圣光修复场
    if ("holy_heal_field" in mods && now >= state.nextHolyHealAt) {
        state.nextHolyHealAt = now + 3_000L
        val radius = tierScale(tier, 190f, 220f, 240f)
        val ratio = tierScale(tier, 0.09f, 0.12f, 0.15f)
        triggerHolyHeal(unit, radius, ratio, ratio)
    }

    // 6. 全队庇护（严格按各友军自身血量上限比例补充与封顶）
    if ("team_aegis" in mods && now >= state.nextTeamAegisAt) {
        state.nextTeamAegisAt = now + 5_000L
        val radius = tierScale(tier, 180f, 220f, 240f)
        val ratio = tierScale(tier, 0.04f, 0.05f, 0.06f)
        val capRatio = tierScale(tier, 0.18f, 0.22f, 0.26f)
        Units.nearby(unit.team, unit.x, unit.y, radius) { ally ->
            if (ally.isValid && !ally.dead) {
                val cap = ally.type.health * capRatio
                if (ally.shield < cap) {
                    ally.shield = (ally.shield + ally.type.health * ratio).coerceAtMost(cap)
                }
            }
        }
        Call.effect(Fx.shieldWave, unit.x, unit.y, 0f, colorShieldCyan)
    }

    // 7. 小导弹副炮
    if ("mini_missile_pod" in mods && now >= state.nextMiniMissileAt) {
        val aimAngle = resolveEngageAimAngle(unit, 320f)
        if (aimAngle != null) {
            val missileTypes = availableSmallMissileTypes()
            if (missileTypes.isNotEmpty()) {
                state.nextMiniMissileAt = now + 3_200L
                val count = if (tier >= 5) 5 else 4
                val half = (count - 1) / 2f
                for (i in 0 until count) {
                    val idxOffset = i - half
                    val spread = idxOffset * 9f + (Random.nextFloat() * 3f - 1.5f)
                    val side = idxOffset * 4f
                    spawnTrackedMissile(unit, missileTypes.random(), aimAngle, spread, side)
                }
                Call.effect(Fx.shootBigSmoke, unit.x, unit.y, aimAngle, colorMissileOrange)
                Call.soundAt(Sounds.shootMissileSmall, unit.x, unit.y, 1f, 0.65f)
            }
        }
    }

    // 8. 破甲副炮
    if ("pierce_aux_gun" in mods && now >= state.nextPierceAuxAt) {
        val aimAngle = resolveEngageAimAngle(unit, 340f)
        if (aimAngle != null) {
            val bullet = auxGunBulletsByStyle[state.unitSpec.auxStyle] ?: lancerBeamBullet
            if (bullet != null) {
                state.nextPierceAuxAt = now + 2_500L
                val shots = if (tier == 3) 2 else 3
                val dmgScale = tierScale(tier, 0.90f, 1.15f, 1.40f)
                val dmg = ((if (bullet.damage > 0f) bullet.damage else 55f) * dmgScale).coerceAtLeast(30f)
                val front = unit.type.hitSize * 0.55f + 6f
                val half = (shots - 1) / 2f
                for (i in 0 until shots) {
                    val angle = aimAngle + (i - half) * 4.5f
                    val sx = unit.x + Mathf.cosDeg(angle) * front
                    val sy = unit.y + Mathf.sinDeg(angle) * front
                    Call.createBullet(bullet, unit.team, sx, sy, angle, dmg, 1.05f, 1f)
                }
                Call.effect(Fx.shootBig, unit.x, unit.y, aimAngle, colorT5Gold)
                val sound = if (state.unitSpec.auxStyle == AuxGunStyle.BEAM) Sounds.shootLancer else Sounds.shootRipple
                Call.soundAt(sound, unit.x, unit.y, 1f, 0.6f)
            }
        }
    }

    // 9. 高压磁暴
    if ("storm_lightning" in mods && now >= state.nextStormLightningAt) {
        val enemies = mutableListOf<MindustryUnit>()
        Units.nearbyEnemies(unit.team, unit.x, unit.y, 220f) { enemy ->
            if (enemy.isValid && !enemy.dead && enemies.size < 6) {
                enemies += enemy
            }
        }
        if (unit.isShooting || enemies.isNotEmpty()) {
            state.nextStormLightningAt = now + 2_300L
            val bolts = if (tier >= 5) 5 else 4
            val boltDmg = tierScale(tier, 45f, 75f, 110f)
            val baseAngle = if (unit.isShooting && Mathf.dst(unit.x, unit.y, unit.aimX, unit.aimY) > 2f) {
                unit.angleTo(unit.aimX, unit.aimY)
            } else unit.rotation
            val lightningBullet = arcLightningBullet
            for (i in 0 until bolts) {
                val target = if (enemies.isNotEmpty()) enemies[i % enemies.size] else null
                val angle = target?.let { unit.angleTo(it.x, it.y) }
                    ?: (baseAngle + (i - (bolts - 1) / 2f) * 14f)
                if (lightningBullet != null) {
                    Call.createBullet(lightningBullet, unit.team, unit.x, unit.y, angle, boltDmg, 1f, 1f)
                } else {
                    Lightning.create(unit.team, colorStormBlue, boltDmg, unit.x, unit.y, angle, 18)
                }
                if (target != null) {
                    Call.effect(Fx.chainLightning, unit.x, unit.y, 0f, colorStormBlue, Vec2(target.x, target.y))
                    target.apply(StatusEffects.electrified, 60f * 2.5f)
                    target.apply(StatusEffects.slow, 60f * 2.0f)
                }
            }
            Call.soundAt(Sounds.shootArc, unit.x, unit.y, 1f, 0.7f)
        }
    }

    // 10. 创伤导弹舱
    if ("scathe_missile_bay" in mods && now >= state.nextScatheBayAt) {
        val aimAngle = resolveEngageAimAngle(unit, 420f)
        if (aimAngle != null) {
            val scatheTypes = availableScatheMissileTypes()
            if (scatheTypes.isNotEmpty()) {
                state.nextScatheBayAt = now + 4_200L
                val spreads = floatArrayOf(-9f, 9f)
                val sides = floatArrayOf(-6f, 6f)
                for (i in 0..1) {
                    spawnTrackedMissile(unit, scatheTypes.random(), aimAngle, spreads[i], sides[i])
                }
                Call.effect(Fx.shootBig, unit.x, unit.y, aimAngle, colorMissileOrange)
                Call.soundAt(Sounds.shootScathe, unit.x, unit.y, 1f, 0.85f)
            }
        }
    }

    // 11. 磁轨主炮支援
    if ("railgun_support" in mods && now >= state.nextRailgunAt) {
        val aimAngle = resolveEngageAimAngle(unit, 380f)
        if (aimAngle != null) {
            val railBullet = foreshadowRailBullet
            if (railBullet != null) {
                state.nextRailgunAt = now + 2_800L
                val shots = if (tier >= 5) 2 else 1
                val railDmg = if (tier >= 5) 950f else 750f
                val front = unit.type.hitSize * 0.55f + 8f
                val half = (shots - 1) / 2f
                for (i in 0 until shots) {
                    val angle = aimAngle + (i - half) * 3.5f
                    val sx = unit.x + Mathf.cosDeg(angle) * front
                    val sy = unit.y + Mathf.sinDeg(angle) * front
                    Call.createBullet(railBullet, unit.team, sx, sy, angle, railDmg, 1f, 1f)
                }
                Call.effect(Fx.instShoot, unit.x, unit.y, aimAngle, colorT5Gold)
                Call.effect(Fx.shockwave, unit.x, unit.y, 0f, colorT5Gold)
                Call.soundAt(Sounds.shootForeshadow, unit.x, unit.y, 1f, 0.85f)
            }
        }
    }

    // 12. 战神统帅场（按友军血量上限比例补盾与封顶）
    if ("warlord_aura" in mods && now >= state.nextWarlordAuraAt) {
        state.nextWarlordAuraAt = now + 5_000L
        val shieldRate = if (tier >= 5) 0.08f else 0.06f
        val capRatio = if (tier >= 5) 0.30f else 0.24f
        val shockDmg = if (tier >= 5) 140f else 90f
        Units.nearby(unit.team, unit.x, unit.y, 240f) { ally ->
            if (ally.isValid && !ally.dead) {
                val cap = ally.type.health * capRatio
                if (ally.shield < cap) {
                    ally.shield = (ally.shield + ally.type.health * shieldRate).coerceAtMost(cap)
                }
                ally.apply(StatusEffects.overdrive, 60f * 2.5f)
            }
        }
        Units.nearbyEnemies(unit.team, unit.x, unit.y, 240f) { enemy ->
            if (enemy.isValid && !enemy.dead) {
                enemy.apply(StatusEffects.shocked, 60f * 1.5f)
                enemy.apply(StatusEffects.slow, 60f * 2.5f)
                enemy.damage(shockDmg)
            }
        }
        Call.effect(Fx.overdriveWave, unit.x, unit.y, 240f, colorT5Gold)
        Call.effect(Fx.shieldWave, unit.x, unit.y, 0f, colorT5Gold)
    }

    // 13. 极限工业协议修复波
    if ("apex_industry" in mods && now >= state.nextApexHealAt) {
        state.nextApexHealAt = now + 3_000L
        triggerHolyHeal(unit, 240f, 0.16f, 0.18f)
    }

    // 14. 定期轻光环与高频顺滑头顶名称追踪（移动即 80ms 紧跟，静止 700ms 心跳保活）
    if (now >= state.nextAuraAt) {
        state.nextAuraAt = now + 1_200L
        if (!nukeRingEmitted) {
            Call.effect(Fx.absorb, unit.x, unit.y, 0f, tierColor(tier))
        }
    }
    val lx = unit.x
    val ly = unit.y + unit.type.hitSize * 0.65f + 10f
    val tag = buildOverheadTag(state, now)
    val moved = state.lastLabelX.isNaN() || Mathf.dst(state.lastLabelX, state.lastLabelY, lx, ly) >= 1.5f
    val textChanged = tag != state.lastLabelText
    val heartbeatDue = now - state.lastLabelSentAt >= 700L
    if (moved || textChanged || heartbeatDue || now >= state.nextLabelRefreshAt) {
        state.lastLabelX = lx
        state.lastLabelY = ly
        state.lastLabelText = tag
        state.lastLabelSentAt = now
        state.nextLabelRefreshAt = now + 700L
        Call.label(tag, state.labelId, 1.4f, lx, ly)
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

        if (now >= state.lastAuraAt + 800L) {
            state.lastAuraAt = now
            state.auraToggle = !state.auraToggle
            Call.effect(Fx.absorb, unit.x, unit.y, 0f, if (state.auraToggle) colorChaosPurple else colorT5Gold)
        }

        if (unit.isShooting && pool.isNotEmpty() && now >= state.nextShotAt) {
            state.nextShotAt = now + 200L
            val chosen = pool.random()
            val aimAngle = if (Mathf.dst(unit.x, unit.y, unit.aimX, unit.aimY) > 2f) {
                unit.angleTo(unit.aimX, unit.aimY)
            } else unit.rotation
            val finalAngle = aimAngle + (Random.nextFloat() * 8f - 4f)
            val front = unit.type.hitSize * 0.55f + 6f
            val sx = unit.x + Mathf.cosDeg(aimAngle) * front
            val sy = unit.y + Mathf.sinDeg(aimAngle) * front
            Call.createBullet(chosen.bullet, unit.team, sx, sy, finalAngle, chosen.damage, chosen.velScl, chosen.lifeScl)
            Call.effect(Fx.shootBigColor, sx, sy, finalAngle, chosen.color)
        }
    }
}

private fun tickRuntime() {
    if (!Vars.state.isPlaying) return
    val now = System.currentTimeMillis()
    if (activeScriptUnits.isNotEmpty()) {
        val iter = activeScriptUnits.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val alive = tickScriptUnit(entry.value, now)
            if (!alive) {
                iter.remove()
                clearUnitLabel(entry.value.labelId)
            }
        }
    }
    tickChaosGunPlayers(now)
}

// ===== 公共契约 API =====

fun allModuleInfos(): List<ModuleInfo> = moduleDefs.map { it.info }

fun allSignaturePresets(): List<SignaturePresetInfo> = signaturePresetDefs.mapNotNull { def ->
    val spec = unitPoolById[def.unitId] ?: return@mapNotNull null
    SignaturePresetInfo(
        id = def.id,
        name = def.name,
        unitId = def.unitId,
        unitCnName = spec.cnName,
        tier = def.tier,
        moduleIds = def.moduleIds,
        moduleNames = moduleNamesOf(def.moduleIds),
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

fun rollAndSpawnTierUnit(player: Player, ownerUid: String, tier: Int): UnitSpawnOutcome {
    val safeTier = tier.coerceIn(3, 5)
    val anchor = player.unit()?.takeIf { it.isValid && !it.dead }
        ?: return UnitSpawnOutcome(
            spawned = false,
            capFallback = false,
            displayName = "T$safeTier 单位",
            unitId = "",
            unitCnName = "",
            tier = safeTier,
            isSignature = false,
            moduleNames = emptyList(),
            timedSeconds = 0,
            detailText = "当前没有存活的附身单位，无法在其附近投放单位",
        )

    pruneDeadScriptUnits()
    val globalCount = activeScriptUnits.size
    val globalLimit = activeScriptUnitLimit()
    val playerCount = playerScriptUnitCount(ownerUid)
    val playerLimit = playerScriptUnitLimit()
    val capReached = globalCount >= globalLimit || playerCount >= playerLimit

    // 双轨抽取：40% 命名预设 / 60% 随机模块化
    val initialPlan = if (Random.nextFloat() < 0.40f) {
        planSignatureBuild(safeTier) ?: planRandomBuild(safeTier, statOnly = false)
    } else {
        planRandomBuild(safeTier, statOnly = false)
    } ?: return UnitSpawnOutcome(
        spawned = false,
        capFallback = false,
        displayName = "T$safeTier 单位",
        unitId = "",
        unitCnName = "",
        tier = safeTier,
        isSignature = false,
        moduleNames = emptyList(),
        timedSeconds = 0,
        detailText = "当前地图内容库中无可用 T$safeTier 单位",
    )

    val initialNeedsTracking = initialPlan.timedSeconds > 0 || initialPlan.modules.any { it.needsScript }

    val finalPlan = if (initialNeedsTracking && capReached) {
        if (safeTier >= 5) {
            // T5 限时 180s 必须由脚本跟踪回收，不可无计时永久释放
            return UnitSpawnOutcome(
                spawned = false,
                capFallback = true,
                displayName = initialPlan.displayName,
                unitId = initialPlan.unitSpec.id,
                unitCnName = initialPlan.unitSpec.cnName,
                tier = safeTier,
                isSignature = initialPlan.isSignature,
                moduleNames = initialPlan.modules.map { it.name },
                timedSeconds = initialPlan.timedSeconds,
                detailText = "本局或个人特化单位已达上限（全场 $globalCount/$globalLimit，个人 $playerCount/$playerLimit）",
            )
        }
        // T3/T4 在上限满时降级为常规属性强化非海军形态（不占用特化名额）
        planRandomBuild(safeTier, statOnly = true)
            ?: return UnitSpawnOutcome(
                spawned = false,
                capFallback = true,
                displayName = initialPlan.displayName,
                unitId = initialPlan.unitSpec.id,
                unitCnName = initialPlan.unitSpec.cnName,
                tier = safeTier,
                isSignature = false,
                moduleNames = emptyList(),
                timedSeconds = 0,
                detailText = "当前特化单位已达上限",
            )
    } else {
        initialPlan
    }

    val hasNavalFlight = finalPlan.modules.any { it.id == "naval_flight" } && finalPlan.unitSpec.isNaval
    val spawnPos = buildSafeSpawnPoint(anchor, finalPlan.unitType, hasNavalFlight)

    val spawnedUnit = finalPlan.unitType.create(player.team()).apply {
        set(spawnPos.x, spawnPos.y)
        rotation(anchor.rotation)
        if (hasNavalFlight) {
            elevation = 1f
        }
        applyStatModules(this, finalPlan)
        add()
    }

    emitSpawnVisuals(spawnedUnit, finalPlan)

    val needsTracking = finalPlan.timedSeconds > 0 || finalPlan.modules.any { it.needsScript }
    if (needsTracking) {
        val now = System.currentTimeMillis()
        val labelId = nextLabelIdCounter.getAndIncrement()
        val expireAt = if (finalPlan.timedSeconds > 0) now + finalPlan.timedSeconds * 1000L else 0L
        val tracked = TrackedScriptUnit(
            unitId = spawnedUnit.id,
            unit = spawnedUnit,
            ownerUid = ownerUid,
            tier = safeTier,
            unitSpec = finalPlan.unitSpec,
            displayName = finalPlan.displayName,
            shortLabel = finalPlan.shortLabel,
            isSignature = finalPlan.isSignature,
            moduleIds = finalPlan.modules.map { it.id }.toSet(),
            labelId = labelId,
            timedSeconds = finalPlan.timedSeconds,
            expireAtMillis = expireAt,
            lastCountdownAnnounced = finalPlan.timedSeconds,
            nextLabelRefreshAt = now + 1_200L,
            nextAuraAt = now + 1_200L,
            nextRegenShieldAt = now + 5_000L,
            nextHolyHealAt = now + 1_500L,
            nextTeamAegisAt = now + 1_500L,
            nextMiniMissileAt = now + 1_200L,
            nextPierceAuxAt = now + 1_000L,
            nextStormLightningAt = now + 1_000L,
            nextScatheBayAt = now + 1_500L,
            nextRailgunAt = now + 1_200L,
            nextWarlordAuraAt = now + 1_500L,
            nextApexHealAt = now + 1_500L,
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
    val detail = buildString {
        append("模块：${modNames.joinToString(" · ")}")
        if (finalPlan.timedSeconds > 0) append(" | 限时 ${finalPlan.timedSeconds}s")
        if (finalPlan.capFallback) append(" | 当前特化单位已达上限，已转为常规强化形态")
    }

    return UnitSpawnOutcome(
        spawned = true,
        capFallback = finalPlan.capFallback,
        displayName = finalPlan.displayName,
        unitId = finalPlan.unitSpec.id,
        unitCnName = finalPlan.unitSpec.cnName,
        tier = safeTier,
        isSignature = finalPlan.isSignature,
        moduleNames = modNames,
        timedSeconds = finalPlan.timedSeconds,
        detailText = detail,
    )
}

fun applyInstantOverclockShield(player: Player): InstantEffectOutcome {
    val unit = player.unit()?.takeIf { it.isValid && !it.dead }
        ?: return InstantEffectOutcome(false, "瞬态超频护盾", "当前没有存活的附身单位")
    unit.apply(StatusEffects.overdrive, 60f * 25f)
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
    Call.effect(Fx.dynamicWave, unit.x, unit.y, 220f, colorHealGreen)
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
    return "[cyan]特化单位 [white]$active/$limit [gray](单人上限 $perPlayer) [white]| " +
        "[purple]混沌枪膛 [white]$chaos [white]| " +
        "[gold]模块 ${moduleDefs.size} / 预设 ${signaturePresetDefs.size}[]"
}

listen<EventType.ResetEvent> {
    clearAllRuntimeState()
}

onEnable {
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
    clearAllRuntimeState()
}
