@file:Depends("wayzer/user/ext/skills", "技能系统核心")

package wayzer.user.ext

import arc.audio.Sound
import arc.graphics.Color
import arc.math.Interp
import arc.math.Mathf
import arc.math.geom.Vec2
import arc.struct.Seq
import arc.util.pooling.Pools
import arc.util.serialization.Jval
import arc.util.Scaling
import cf.wayzer.placehold.PlaceHoldApi.with
import coreLibrary.lib.*
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.RootCommands
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.actionRow
import coreMindustry.lib.broadcast
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.compactNavTile
import coreMindustry.lib.divider
import coreMindustry.lib.hasPermission
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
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
import mindustry.entities.Damage
import mindustry.entities.Effect
import mindustry.entities.Fires
import mindustry.entities.abilities.Ability
import mindustry.entities.abilities.UnitSpawnAbility
import mindustry.entities.bullet.BulletType
import mindustry.entities.bullet.ContinuousBulletType
import mindustry.entities.bullet.LiquidBulletType
import mindustry.entities.units.StatusEntry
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
import mindustry.world.blocks.defense.turrets.LiquidTurret
import mindustry.world.blocks.defense.turrets.PowerTurret
import mindustry.world.blocks.defense.turrets.Turret
import mindustry.world.blocks.environment.StaticWall
import wayzer.lib.PlayerData
import java.lang.reflect.Modifier
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

private val skillsCore = contextScript<Skills>()
private val funRules get() = skillsCore.funRules
private val trustPoint get() = skillsCore.trustPoint
private fun godMenuAllowed(player: Player): Boolean = skillsCore.godMenuAllowed(player)
private fun skillAdmin(player: Player): Boolean = skillsCore.skillAdmin(player)
private suspend fun openSkillMainMenu(player: Player) = skillsCore.openSkillMainMenu(player)
private fun setBlockSquare(player: Player, block: mindustry.world.Block, range: IntRange) = skillsCore.setBlockSquare(player, block, range)
private fun spawnOverlapError(player: Player, range: IntRange, displayName: String): String? =
    skillsCore.spawnOverlapError(player, range, displayName)
private fun placeBlockAtPlayer(player: Player, block: mindustry.world.Block, requireAir: Boolean = false): Boolean = skillsCore.placeBlockAtPlayer(player, block, requireAir)
private fun smashWalls(player: Player, range: IntRange): Int = skillsCore.smashWalls(player, range)
private fun spawnAround(type: UnitType, player: Player, count: Int, radius: Float = 56f, configure: (mindustry.gen.Unit) -> Unit = {}) =
    skillsCore.spawnAround(type, player, count, radius, configure)
private fun gaokaoReward(score: Int): Int = skillsCore.gaokaoReward(score)

private data class ExamResult(
    val uid: String,
    val name: String,
    val score: Int,
    val reward: Int,
)

private data class GodMultiplier(
    val label: String,
    val desc: String,
    val globalGetter: () -> Float,
    val globalSetter: (Float) -> Unit,
    val teamGetter: ((Team) -> Float)? = null,
    val teamSetter: ((Team, Float) -> Unit)? = null,
    val effectiveGetter: ((Team) -> Float)? = null,
)

private val godMultipliers = listOf(
    GodMultiplier(
        "建筑血量倍率",
        "影响所有建筑最大血量",
        { Vars.state.rules.blockHealthMultiplier },
        { Vars.state.rules.blockHealthMultiplier = it },
        { team -> Vars.state.rules.teams[team].blockHealthMultiplier },
        { team, value -> Vars.state.rules.teams[team].blockHealthMultiplier = value },
        { team -> Vars.state.rules.blockHealth(team) }
    ),
    GodMultiplier(
        "建筑伤害倍率",
        "影响建筑/炮塔造成的伤害",
        { Vars.state.rules.blockDamageMultiplier },
        { Vars.state.rules.blockDamageMultiplier = it },
        { team -> Vars.state.rules.teams[team].blockDamageMultiplier },
        { team, value -> Vars.state.rules.teams[team].blockDamageMultiplier = value },
        { team -> Vars.state.rules.blockDamage(team) }
    ),
    GodMultiplier(
        "单位血量/生命倍率",
        "影响所有单位最大血量",
        { Vars.state.rules.unitHealthMultiplier },
        { Vars.state.rules.unitHealthMultiplier = it },
        { team -> Vars.state.rules.teams[team].unitHealthMultiplier },
        { team, value -> Vars.state.rules.teams[team].unitHealthMultiplier = value },
        { team -> Vars.state.rules.unitHealth(team) }
    ),
    GodMultiplier(
        "单位攻击倍率",
        "影响单位武器造成的伤害",
        { Vars.state.rules.unitDamageMultiplier },
        { Vars.state.rules.unitDamageMultiplier = it },
        { team -> Vars.state.rules.teams[team].unitDamageMultiplier },
        { team, value -> Vars.state.rules.teams[team].unitDamageMultiplier = value },
        { team -> Vars.state.rules.unitDamage(team) }
    ),
    GodMultiplier(
        "单位坠毁伤害倍率",
        "影响单位坠毁伤害",
        { Vars.state.rules.unitCrashDamageMultiplier },
        { Vars.state.rules.unitCrashDamageMultiplier = it },
        { team -> Vars.state.rules.teams[team].unitCrashDamageMultiplier },
        { team, value -> Vars.state.rules.teams[team].unitCrashDamageMultiplier = value },
        { team -> Vars.state.rules.unitCrashDamage(team) }
    ),
    GodMultiplier(
        "单位建造速度倍率",
        "影响单位建造速度",
        { Vars.state.rules.unitBuildSpeedMultiplier },
        { Vars.state.rules.unitBuildSpeedMultiplier = it },
        { team -> Vars.state.rules.teams[team].unitBuildSpeedMultiplier },
        { team, value -> Vars.state.rules.teams[team].unitBuildSpeedMultiplier = value },
        { team -> Vars.state.rules.unitBuildSpeed(team) }
    ),
    GodMultiplier(
        "单位造价倍率",
        "影响单位生产成本",
        { Vars.state.rules.unitCostMultiplier },
        { Vars.state.rules.unitCostMultiplier = it },
        { team -> Vars.state.rules.teams[team].unitCostMultiplier },
        { team, value -> Vars.state.rules.teams[team].unitCostMultiplier = value },
        { team -> Vars.state.rules.unitCost(team) }
    ),
    GodMultiplier(
        "单位采矿速度倍率",
        "影响单位采矿速度",
        { Vars.state.rules.unitMineSpeedMultiplier },
        { Vars.state.rules.unitMineSpeedMultiplier = it },
        { team -> Vars.state.rules.teams[team].unitMineSpeedMultiplier },
        { team, value -> Vars.state.rules.teams[team].unitMineSpeedMultiplier = value },
        { team -> Vars.state.rules.unitMineSpeed(team) }
    ),
    GodMultiplier(
        "建造速度倍率",
        "影响方块建造速度",
        { Vars.state.rules.buildSpeedMultiplier },
        { Vars.state.rules.buildSpeedMultiplier = it },
        { team -> Vars.state.rules.teams[team].buildSpeedMultiplier },
        { team, value -> Vars.state.rules.teams[team].buildSpeedMultiplier = value },
        { team -> Vars.state.rules.buildSpeed(team) }
    ),
    GodMultiplier(
        "建造消耗倍率",
        "影响全局建造资源消耗",
        { Vars.state.rules.buildCostMultiplier },
        { Vars.state.rules.buildCostMultiplier = it },
        null,
        null,
        null
    ),
    GodMultiplier(
        "太阳能发电倍率",
        "影响太阳能板等太阳能发电输出",
        { Vars.state.rules.solarMultiplier },
        { Vars.state.rules.solarMultiplier = it },
        null,
        null,
        null
    ),
    GodMultiplier(
        "拆除返还倍率",
        "影响拆除建筑时返还资源比例",
        { Vars.state.rules.deconstructRefundMultiplier },
        { Vars.state.rules.deconstructRefundMultiplier = it },
        null,
        null,
        null
    ),
)

private fun godFmt(value: Float): String = "%.3f".format(value).trimEnd('0').trimEnd('.')

private fun syncGodRules() {
    Call.setRules(Vars.state.rules)
}

private suspend fun askGodMultiplier(player: Player, field: GodMultiplier, current: Float): Float? {
    val currentText = godFmt(current)
    var submitted: Float? = null
    val presets = listOf(0.5f, 1f, 2f, 5f, 10f)
    MenuV4.openModal(player, title = "设置${field.label}", timeout = 60.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("god_mult_ok") { res ->
                val raw = res.string("god_mult_input")?.trim()
                val value = raw?.toFloatOrNull()
                if (value == null || value.isNaN() || value.isInfinite() || value < 0f) {
                    MenuV4Toast.info(player, "[yellow]倍率必须是不小于 0 的数字", 3f)
                    player.sendMessage("[yellow]已取消或输入无效，倍率必须是不小于0的数字。")
                    return@action
                }
                submitted = value.coerceAtMost(1000f)
                selfModal.close()
            }
            val cancelAct = action("god_mult_cancel") {
                selfModal.close()
            }
            val presetActs = presets.mapIndexed { idx, preset ->
                action("god_mult_preset_$idx") {
                    submitted = preset
                    selfModal.close()
                }
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                margin = 14f,
            ) {
                table(cell = { growX(); padBottom(2f) }) {
                    label("[#f2f4f8]${field.label}[]", align = "left", wrap = true, cell = { growX() })
                    monoLabel("当前 $currentText", color = MenuV4Theme.ACCENT, align = "right", cell = { padLeft(8f) })
                }
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "${field.desc}（范围 0 ~ 1000）"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(8f) },
                )
                row()
                table(cell = { growX(); padBottom(8f) }) {
                    defaults { height(36f); pad(2f); uniformX(); growX() }
                    presets.forEachIndexed { idx, preset ->
                        button(
                            text = "x${godFmt(preset)}",
                            style = "flatBordert",
                            action = presetActs[idx],
                        )
                    }
                }
                row()
                field(
                    id = "god_mult_input",
                    text = currentText,
                    hint = "输入 0 ~ 1000 的数字（回车确认）",
                    maxLength = 16,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
    return submitted
}

private suspend fun askGodTeam(player: Player): Team? {
    var submitted: Team? = null
    MenuV4.openModal(player, title = "选择队伍", timeout = 60.seconds, layer = MenuV4Layer.MODAL) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("god_team_input_ok") { res ->
                val raw = res.string("god_team_input")?.trim().orEmpty()
                if (raw.isBlank()) {
                    MenuV4Toast.info(player, "[yellow]请输入队伍 ID 或英文名", 3f)
                    return@action
                }
                val id = raw.toIntOrNull()
                if (id != null) {
                    if (id !in 0..255 || id !in Team.all.indices) {
                        player.sendMessage("[red]队伍ID超出范围：$id，请输入 0-255。")
                        MenuV4Toast.info(player, "[red]队伍ID超出范围：$id", 3f)
                        return@action
                    }
                    submitted = Team.get(id)
                    selfModal.close()
                    return@action
                }
                val team = Team.all.firstOrNull {
                    it.name.equals(raw, ignoreCase = true) || it.localized().equals(raw, ignoreCase = true)
                }
                if (team == null) {
                    player.sendMessage("[red]未找到队伍：$raw")
                    MenuV4Toast.info(player, "[red]未找到队伍：$raw", 3f)
                    return@action
                }
                submitted = team
                selfModal.close()
            }
            val cancelAct = action("god_team_input_cancel") {
                selfModal.close()
            }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_CONFIRM,
                compactWidth = MenuV4Theme.WIDTH_CONFIRM_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_CONFIRM,
                margin = 14f,
            ) {
                label(
                    MenuV4Theme.tint(
                        MenuV4Theme.TEXT_SECONDARY,
                        "请输入队伍 ID (0-255) 或英文名，例如 crux / sharded / 1；可用于调整当前未激活的其它队伍倍率。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                field(
                    id = "god_team_input",
                    text = "",
                    hint = "0-255 或 crux / sharded（回车确认）",
                    maxLength = 24,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "defaultt",
                        action = submitAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 7f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        action = cancelAct,
                    )
                }
            }
        }
    }
    return submitted
}

private fun godTeamCandidates(): List<Team> {
    val teams = linkedSetOf<Team>()
    teams += Vars.state.rules.defaultTeam
    teams += Vars.state.rules.waveTeam
    Team.baseTeams.forEach { team ->
        if (team != Team.derelict) teams += team
    }
    Groups.player.forEach { teams += it.team() }
    Team.all.forEach { team ->
        if (team != Team.derelict && team.active()) teams += team
    }
    return teams.filter { it != Team.derelict }.distinctBy { it.id }.sortedBy { it.id }
}

private fun godTeamName(team: Team): String = "${team.name}[gray](id:${team.id})[]"

private fun clearHiddenBuildItemsCompat(rules: Any): Int {
    val field = runCatching { rules.javaClass.getField("hiddenBuildItems") }.getOrNull() ?: return 0
    val value = field.get(rules) ?: return 0
    val size = runCatching { value.javaClass.getField("size").getInt(value) }
        .getOrElse { (value as? Collection<*>)?.size ?: 0 }
    runCatching { value.javaClass.methods.firstOrNull { it.name == "clear" && it.parameterCount == 0 }?.invoke(value) }
    return size
}

private fun openAllTechLimits(operator: Player, allPlanets: Boolean = false): String {
    val rules = Vars.state.rules
    val planet = rules.planet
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
    if (allPlanets) {
        // 原版注释：rules.planet 为 sun 时启用 mixed tech，两个星球科技互通。
        rules.planet = Planets.sun
    }
    fun shouldResearch(content: UnlockableContent): Boolean =
        allPlanets || content.isOnPlanet(planet)
    Vars.content.blocks().forEach { if (shouldResearch(it)) rules.researched.add(it) }
    Vars.content.units().forEach { if (shouldResearch(it)) rules.researched.add(it) }
    Vars.content.items().forEach { if (shouldResearch(it)) rules.researched.add(it) }
    Vars.content.liquids().forEach { if (shouldResearch(it)) rules.researched.add(it) }
    val researchedAdded = (rules.researched.size - researchedBefore).coerceAtLeast(0)
    syncGodRules()
    val scopeText = if (allPlanets) "全部星球科技/建造限制" else "当前星球(${planet.localizedName})科技/建造限制"
    broadcast(
        "[gold][神权][white]{player.name}[gold] 开放了$scopeText。".with("player" to operator),
        quite = true
    )
    return "已清理禁用方块 $bannedBlocks 个、禁用单位 $bannedUnits 个、隐藏建造物品 $hiddenItems 个，并新增标记已研究内容 $researchedAdded 个。"
}

private suspend fun openGodGlobalMenu(player: Player) {
    if (!godMenuAllowed(player)) {
        player.sendMessage("[red]权限不足：神权菜单仅限4级信任等级/已登录原生admin使用。")
        return
    }
    MenuV4.open(
        player = player,
        title = "神权菜单 - 全局规则倍率",
        fillScreen = true,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        ui {
            val selfMenu = this@open
            val backAct = action("god_global_back") {
                selfMenu.close()
                launch(Dispatchers.game) { openGodMenu(player) }
            }
            val editActions = godMultipliers.indices.map { idx ->
                action("god_global_edit_$idx") {
                    val field = godMultipliers[idx]
                    val value = askGodMultiplier(player, field, field.globalGetter()) ?: return@action
                    field.globalSetter(value)
                    syncGodRules()
                    broadcast(
                        "[gold][神权][white]{player.name}[gold] 将全局 ${field.label} 设置为 [white]${godFmt(value)}".with("player" to player),
                        quite = true,
                    )
                    if (!selfMenu.isClosed) selfMenu.refresh()
                }
            }

            table(align = "top", cell = { grow(); maxWidth(720f); pad(6f) }) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回神权菜单"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(36f); minWidth(130f) },
                    )
                    space(growX = true)
                    monoLabel("${godMultipliers.size} 项全局规则", color = MenuV4Theme.TEXT_MUTED)
                }
                row()
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 8f, cell = { growX(); padBottom(6f) }) {
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "修改当前地图全局规则倍率，保存后立即同步全服规则。点击条目可输入数值或选用预设。"),
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                }
                row()
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 680f, mediumWidth = 560f, compactWidth = 408f) {
                        godMultipliers.forEachIndexed { idx, field ->
                            if (idx > 0) row()
                            val curVal = field.globalGetter()
                            val isDefault = kotlin.math.abs(curVal - 1f) < 0.0005f
                            buttonTable(
                                style = "flatBordert",
                                margin = 10f,
                                action = editActions[idx],
                                cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
                            ) {
                                table(align = "left", cell = { growX(); align("left") }) {
                                    label("[#f2f4f8]${field.label}[]", align = "left", wrap = true, cell = { growX() })
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, field.desc),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(2f) },
                                    )
                                }
                                monoLabel(
                                    text = "x${godFmt(curVal)}",
                                    color = if (isDefault) MenuV4Theme.TEXT_SECONDARY else MenuV4Theme.ACCENT,
                                    align = "right",
                                    cell = { padLeft(10f); align("right") },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun openGodTeamMenu(player: Player, team: Team) {
    if (!godMenuAllowed(player)) {
        player.sendMessage("[red]权限不足：神权菜单仅限4级信任等级/已登录原生admin使用。")
        return
    }
    val fields = godMultipliers.filter { it.teamGetter != null && it.teamSetter != null }
    val teamHex = String.format("#%06x", team.color.rgb888() and 0xFFFFFF)
    MenuV4.open(
        player = player,
        title = "神权菜单 - 队伍倍率",
        fillScreen = true,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        ui {
            val selfMenu = this@open
            val backMainAct = action("god_team_back_main") {
                selfMenu.close()
                launch(Dispatchers.game) { openGodMenu(player) }
            }
            val backListAct = action("god_team_back_list") {
                selfMenu.close()
                launch(Dispatchers.game) { openGodTeamChooseMenu(player) }
            }
            val editActions = fields.indices.map { idx ->
                action("god_team_edit_$idx") {
                    val field = fields[idx]
                    val teamValue = field.teamGetter!!.invoke(team)
                    val value = askGodMultiplier(player, field, teamValue) ?: return@action
                    field.teamSetter!!.invoke(team, value)
                    syncGodRules()
                    broadcast(
                        "[gold][神权][white]{player.name}[gold] 将队伍 [white]${team.name}[gold] 的 ${field.label} 设置为 [white]${godFmt(value)}".with("player" to player),
                        quite = true,
                    )
                    if (!selfMenu.isClosed) selfMenu.refresh()
                }
            }

            table(align = "top", cell = { grow(); maxWidth(720f); pad(6f) }) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回神权菜单"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backMainAct,
                        cell = { height(36f); minWidth(130f); padRight(6f) },
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "切换队伍"),
                        icon = "players",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.TEXT_SECONDARY,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backListAct,
                        cell = { height(36f); minWidth(104f) },
                    )
                    space(growX = true)
                    monoLabel("ID:${team.id} · ${fields.size}项", color = MenuV4Theme.TEXT_MUTED)
                }
                row()
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 8f, cell = { growX(); padBottom(6f) }) {
                    label(
                        "[$teamHex]■[] [#f2f4f8]${team.name}[]  [lightgray](ID: ${team.id})[]",
                        align = "left",
                        wrap = true,
                        cell = { growX() },
                    )
                    row()
                    label(
                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "队伍倍率会与全局倍率共同影响实际效果；点击条目可输入数值或选用预设。"),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padTop(2f) },
                    )
                }
                row()
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(desktopWidth = 680f, mediumWidth = 560f, compactWidth = 408f) {
                        fields.forEachIndexed { idx, field ->
                            if (idx > 0) row()
                            val teamValue = field.teamGetter!!.invoke(team)
                            val effective = field.effectiveGetter?.invoke(team)
                            val effectiveText = effective?.let { " · 实际 x${godFmt(it)}" } ?: ""
                            val isDefault = kotlin.math.abs(teamValue - 1f) < 0.0005f
                            buttonTable(
                                style = "flatBordert",
                                margin = 10f,
                                action = editActions[idx],
                                cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
                            ) {
                                table(align = "left", cell = { growX(); align("left") }) {
                                    label("[#f2f4f8]${field.label}[]", align = "left", wrap = true, cell = { growX() })
                                    row()
                                    label(
                                        MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "${field.desc}$effectiveText"),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX(); padTop(2f) },
                                    )
                                }
                                monoLabel(
                                    text = "x${godFmt(teamValue)}",
                                    color = if (isDefault) MenuV4Theme.TEXT_SECONDARY else MenuV4Theme.ACCENT,
                                    align = "right",
                                    cell = { padLeft(10f); align("right") },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun openGodTeamChooseMenu(player: Player) {
    if (!godMenuAllowed(player)) {
        player.sendMessage("[red]权限不足：神权菜单仅限4级信任等级/已登录原生admin使用。")
        return
    }
    val teams = godTeamCandidates()
    MenuV4.open(
        player = player,
        title = "神权菜单 - 选择队伍",
        fillScreen = false,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        rootAlign = "center"
        ui {
            val selfMenu = this@open
            val backAct = action("god_team_choose_back") {
                selfMenu.close()
                launch(Dispatchers.game) { openGodMenu(player) }
            }
            val manualAct = action("god_team_choose_manual") {
                val selected = askGodTeam(player) ?: return@action
                selfMenu.close()
                launch(Dispatchers.game) { openGodTeamMenu(player, selected) }
            }
            val teamActions = teams.associateWith { team ->
                action("god_team_choose_${team.id}") {
                    selfMenu.close()
                    launch(Dispatchers.game) { openGodTeamMenu(player, team) }
                }
            }

            fun coreMindustry.lib.UiContainerScope.renderTeamRows() {
                teams.forEachIndexed { idx, team ->
                    if (idx > 0) row()
                    val teamHex = String.format("#%06x", team.color.rgb888() and 0xFFFFFF)
                    val activeHint = if (team.active()) "活跃" else "预设"
                    actionRow(
                        title = "[$teamHex]■[] [#f2f4f8]${team.name}[]",
                        subtitle = "ID: ${team.id} · $activeHint",
                        trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "调整"),
                        minHeight = MenuV4Theme.ROW_HEIGHT_ACTION,
                        action = teamActions[team],
                        cell = { growX(); padBottom(4f) },
                    )
                }
            }

            responsiveModal(
                desktopWidth = 520f,
                compactWidth = 412f,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                background = MenuV4Theme.SURFACE_TOOLBAR,
                margin = 12f,
            ) {
                table(cell = { growX(); padBottom(6f) }) {
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回神权菜单"),
                        icon = "leftSmall",
                        iconSize = 18f,
                        iconGap = 6f,
                        iconColor = MenuV4Theme.ACCENT_SOFT,
                        style = "flatBordert",
                        padV = 4f,
                        padH = 10f,
                        action = backAct,
                        cell = { height(36f); minWidth(130f) },
                    )
                    space(growX = true)
                    monoLabel("${teams.size} 个队伍", color = MenuV4Theme.TEXT_MUTED)
                }
                row()
                label(
                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "可调整其它队伍/敌对队伍的血量与攻击倍率，或输入 0-255 队伍 ID 手动选择。"),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(6f) },
                )
                row()
                actionRow(
                    title = "[#ffd37f]按队伍 ID / 名称输入[]",
                    subtitle = "可输入 0-255 队伍 ID 或英文名手动选择",
                    icon = "edit",
                    iconColor = MenuV4Theme.ACCENT,
                    trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "输入"),
                    minHeight = MenuV4Theme.ROW_HEIGHT_ACTION,
                    action = manualAct,
                    cell = { growX(); padBottom(4f) },
                )
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()
                if (teams.size <= 6) {
                    renderTeamRows()
                } else {
                    pane(style = "smallPane", align = "top", cell = { growX(); height(280f) }) {
                        renderTeamRows()
                    }
                }
            }
        }
    }
}

private suspend fun openGodMenu(player: Player) {
    if (!godMenuAllowed(player)) {
        player.sendMessage("[red]权限不足：神权菜单仅限4级信任等级/已登录原生admin使用。")
        return
    }
    MenuV4.open(
        player = player,
        title = "神权菜单",
        fillScreen = false,
        timeout = 120.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        rootAlign = "center"
        val editorOn = with(funRules) { isSandboxEnabled() }
        val infiniteOn = with(funRules) { isInfiniteFireEnabled() }
        val rules = Vars.state.rules

        ui {
            val selfMenu = this@open
            val backSkillAct = action("god_back_skill") {
                selfMenu.close()
                launch(Dispatchers.game) { openSkillMainMenu(player) }
            }
            val openGlobalAct = action("god_open_global") {
                selfMenu.close()
                launch(Dispatchers.game) { openGodGlobalMenu(player) }
            }
            val openTeamAct = action("god_open_team") {
                selfMenu.close()
                launch(Dispatchers.game) { openGodTeamChooseMenu(player) }
            }
            val techCurrentAct = action("god_tech_current") {
                player.sendMessage("[green]${openAllTechLimits(player, allPlanets = false)}")
                if (!selfMenu.isClosed) selfMenu.refresh()
            }
            val techAllAct = action("god_tech_all") {
                player.sendMessage("[green]${openAllTechLimits(player, allPlanets = true)}")
                if (!selfMenu.isClosed) selfMenu.refresh()
            }
            val editorToggleAct = action("god_toggle_editor") {
                val nowOn = with(funRules) { isSandboxEnabled() }
                if (nowOn) with(funRules) { disableSandbox(player.plainName()) }
                else with(funRules) { enableSandbox(0L, player.plainName()) }
                if (!selfMenu.isClosed) selfMenu.refresh()
            }
            val infiniteToggleAct = action("god_toggle_infinite") {
                val nowOn = with(funRules) { isInfiniteFireEnabled() }
                if (nowOn) with(funRules) { disableInfiniteFire(player.plainName()) }
                else with(funRules) { enableInfiniteFire(0L, player.plainName()) }
                if (!selfMenu.isClosed) selfMenu.refresh()
            }

            responsiveModal(
                desktopWidth = 560f,
                compactWidth = 424f,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                background = null,
                margin = 0f,
            ) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar(
                        currentTitle = "神权菜单",
                        rightContent = {
                            monoLabel("TRUST 4", color = MenuV4Theme.TEXT_MUTED)
                        },
                        cell = { growX(); padBottom(6f) },
                    )
                } else {
                    table(cell = { growX(); padBottom(6f) }) {
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.ACCENT_SOFT, "返回技能列表"),
                            icon = "leftSmall",
                            iconSize = 18f,
                            iconGap = 6f,
                            iconColor = MenuV4Theme.ACCENT_SOFT,
                            style = "flatBordert",
                            padV = 4f,
                            padH = 10f,
                            action = backSkillAct,
                            cell = { height(36f); minWidth(120f) },
                        )
                        space(growX = true)
                        monoLabel("TRUST 4", color = MenuV4Theme.TEXT_MUTED)
                    }
                }
                row()

                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                    table(cell = { growX(); padBottom(6f) }) {
                        image(
                            region = "whiteui",
                            width = 3f,
                            height = 14f,
                            scaling = Scaling.stretch,
                            color = MenuV4Theme.ACCENT,
                            cell = { width(3f); height(14f); padRight(7f) },
                        )
                        label("[#ffd37f]当前地图规则控制台[]", align = "left", cell = { growX() })
                        monoLabel(MenuV4Theme.stripColorMarkup(rules.planet.localizedName), color = MenuV4Theme.TEXT_MUTED, align = "right")
                    }
                    row()
                    table(cell = { growX() }) {
                        defaults { uniformX(); growX(); pad(2f, 4f) }
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "建筑血量")} [#f2f4f8]x${godFmt(rules.blockHealthMultiplier)}[]", align = "left")
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "建筑伤害")} [#f2f4f8]x${godFmt(rules.blockDamageMultiplier)}[]", align = "left")
                        row()
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "单位生命")} [#f2f4f8]x${godFmt(rules.unitHealthMultiplier)}[]", align = "left")
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "单位攻击")} [#f2f4f8]x${godFmt(rules.unitDamageMultiplier)}[]", align = "left")
                        row()
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "太阳能")} [#f2f4f8]x${godFmt(rules.solarMultiplier)}[]", align = "left")
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "拆除返还")} [#f2f4f8]x${godFmt(rules.deconstructRefundMultiplier)}[]", align = "left")
                        row()
                        val editorText = if (editorOn) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "开启") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "关闭")
                        val infText = if (infiniteOn) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "开启") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "关闭")
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "编辑器模式")} $editorText", align = "left")
                        label("${MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "无限火力promax")} $infText", align = "left")
                    }
                }
                row()

                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX() }) {
                    accentGroupHeading("倍率调整", accentColor = MenuV4Theme.ACCENT, padTop = 2f, padBottom = 5f)
                    row()
                    actionRow(
                        title = "[#f2f4f8]全局规则倍率[]",
                        subtitle = "建筑/单位血量、攻击、建造等 ${godMultipliers.size} 项全局倍率",
                        icon = "edit",
                        iconColor = MenuV4Theme.ACCENT,
                        trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "${godMultipliers.size}项"),
                        minHeight = 46f,
                        action = openGlobalAct,
                        cell = { growX(); padBottom(5f) },
                    )
                    row()
                    actionRow(
                        title = "[#f2f4f8]队伍规则倍率[]",
                        subtitle = "调整其它队伍/敌对队伍的血量、攻击等倍率",
                        icon = "players",
                        iconColor = MenuV4Theme.INFO,
                        trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "选队"),
                        minHeight = 46f,
                        action = openTeamAct,
                        cell = { growX(); padBottom(6f) },
                    )
                    row()
                    accentGroupHeading("科技与模式切换", accentColor = MenuV4Theme.INFO, padTop = 4f, padBottom = 5f)
                    row()
                    table(cell = { growX() }) {
                        defaults { uniformX(); growX(); height(42f); pad(3f) }
                        compactNavTile(
                            title = "开放当前星球科技",
                            icon = "map",
                            iconColor = MenuV4Theme.INFO,
                            action = techCurrentAct,
                        )
                        compactNavTile(
                            title = "开放全部科技",
                            icon = "book",
                            iconColor = MenuV4Theme.ACCENT,
                            action = techAllAct,
                        )
                        row()
                        compactNavTile(
                            title = "编辑器模式",
                            icon = "box",
                            iconColor = if (editorOn) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_SECONDARY,
                            trailing = if (editorOn) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "开启") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "关闭"),
                            action = editorToggleAct,
                        )
                        compactNavTile(
                            title = "无限火力",
                            icon = "effect",
                            iconColor = if (infiniteOn) MenuV4Theme.SUCCESS else MenuV4Theme.TEXT_SECONDARY,
                            trailing = if (infiniteOn) MenuV4Theme.tint(MenuV4Theme.SUCCESS, "开启") else MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "关闭"),
                            action = infiniteToggleAct,
                        )
                    }
                }
            }
        }
    }
}


onEnable {
    SkillMainMenuRegistry.register(
        SkillMainMenuEntry(
            "godmenu",
            "神权菜单\n[gray]信任4级专用：调整地图倍率、科技限制、编辑器/无限火力",
            visible = { godMenuAllowed(it) },
            action = { openGodMenu(it) },
        )
    )
}

onDisable { SkillMainMenuRegistry.unregister("godmenu") }

// 神权菜单：信任4级专用，不放入“管理员技能”分类。
command("godmenu", "神权菜单".with(), commands = SkillCommands) {
    aliases = listOf("神权菜单", "god", "godmenu")
    attr(ClientOnly)
    skillBody {
        if (!godMenuAllowed(player)) returnReply("[red]权限不足：神权菜单仅限4级信任等级/已登录原生admin使用。".with())
        launch(Dispatchers.game) { openGodMenu(player) }
        CommandInfo.Return()
    }
}

command("examtime", "管理员技能：考试时间！".with(), commands = SkillCommands) {
    aliases = listOf("考试时间", "全员高考", "examTime")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val participants = Groups.player.toList().map {
            val score = Random.nextInt(0, 751)
            ExamResult(PlayerData[it].id, it.name, score, gaokaoReward(score))
        }.shuffled()
        if (participants.isEmpty()) returnReply("[yellow]当前没有可参加高考的玩家。".with())
        broadcast("[yellow]{player.name}[white]：高考时间！，所有玩家开始参加高考！".with("player" to player), quite = true)
        launch(Dispatchers.game) {
            participants.forEach { result ->
                delay(1_000L)
                broadcast("[yellow]${result.name}[white]在高考中取得了[accent]${result.score}分[white]的傲人成绩！".with(), quite = true)
            }
            val top = participants.sortedByDescending { it.score }.take(3)
            withContext(Dispatchers.IO) {
                top.forEach { result ->
                    if (result.uid.startsWith("account:")) {
                        with(trustPoint) { addTrustPoints(result.uid, result.reward, "Skill:examtime") }
                    }
                }
            }
            val champion = top.first()
            val topNames = top.joinToString(",") { it.name }
            val rewards = top.joinToString("，") {
                if (it.uid.startsWith("account:")) "${it.reward}MDC" else "0MDC(未登录)"
            }
            broadcast(
                "[gold]考试完毕，[white]${champion.name}[gold]是高考状元！前三：[white]$topNames[gold]，他们的奖励分别为：[white]$rewards[gold]！".with(),
                quite = true
            )
        }
    }
}

command("source", "管理员技能：物品源".with(), commands = SkillCommands) {
    aliases = listOf("物品源")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        spawnOverlapError(player, -1..1, "物品源")?.let { returnReply(it.with()) }
        setBlockSquare(player, Blocks.itemSource, -1..1)
        broadcastSkill("物品源")
    }
}

command("ecore", "管理员技能：E星核心".with(), commands = SkillCommands) {
    aliases = listOf("E星核心", "核心")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        spawnOverlapError(player, -1..1, "E星核心")?.let { returnReply(it.with()) }
        setBlockSquare(player, Blocks.coreBastion, -1..1)
        broadcastSkill("E星核心")
    }
}

command("invincible", "管理员技能：无敌".with(), commands = SkillCommands) {
    aliases = listOf("无敌")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val duration = 500_000f
        val unit = player.unit() ?: returnReply("[red]无法获取当前单位".with())
        unit.apply {
            apply(StatusEffects.invincible, duration)
            apply(StatusEffects.overclock, duration)
            apply(StatusEffects.shielded, duration)
            apply(StatusEffects.overdrive, duration)
            apply(StatusEffects.fast, duration)
            apply(StatusEffects.boss, duration)
        }
        broadcastSkill("无敌")
    }
}

command("freeSkillCost", "管理员技能：全场技能消费买单".with(), commands = SkillCommands) {
    aliases = listOf("技能买单", "买单", "freecost")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        SkillCostManager.enableFreeCost(player.plainName())
        broadcast("[gold]全场技能消费由 [white]{player.name}[gold] 买单！本局游戏释放技能不消耗 MDC。".with("player" to player), quite = true)
    }
}

command("doublemdcreward", "管理员技能：本局结算MDC翻倍".with(), commands = SkillCommands) {
    aliases = listOf("结算翻倍", "MDC结算翻倍", "doublemdc", "doubleReward")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        Vars.state.rules.tags.put("@doubleMdcReward", "true")
        broadcast("[gold][管理员技能][white]{player.name}[gold] 已开启本局贡献结算 MDC 翻倍。".with("player" to player), quite = true)
    }
}

command("killallunits", "管理员技能：击杀所有单位".with(), commands = SkillCommands) {
    aliases = listOf("击杀所有单位", "clearunits")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val count = with(funRules) { killAllUnits() }
        broadcast("[red][管理员技能][white]{player.name}[red] 击杀了所有单位，共 [yellow]{count}[red] 个。".with("player" to player, "count" to count), quite = true)
    }
}

command("infinitefire", "管理员技能：无限火力promax".with(), commands = SkillCommands) {
    aliases = listOf("无限火力", "firepower")
    usage = "[on/off]"
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        when (arg.firstOrNull()?.lowercase()) {
            "off", "close", "disable", "0", "false", "关", "关闭" -> {
                val disabled = with(funRules) { disableInfiniteFire(player.plainName()) }
                if (!disabled) returnReply("[yellow]当前没有正在生效的无限火力。".with())
            }
            "on", "open", "enable", "1", "true", "开", "开启", null -> {
                with(funRules) { enableInfiniteFire(120_000L, player.plainName()) }
            }
            else -> returnReply("[red]用法：/skill infinitefire [on/off]".with())
        }
    }
}

command("wallkillerpro", "管理员技能：墙体粉碎者pro".with(), commands = SkillCommands) {
    aliases = listOf("墙体粉碎者pro", "强力破墙")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val removed = smashWalls(player, -2..2)
        player.sendMessage("[green]已粉碎周围5x5墙壁/天然墙：[white]$removed")
        broadcastSkill("墙体粉碎者pro")
    }
}

command("daoshengyi", "管理员技能：道生一....".with(), commands = SkillCommands) {
    aliases = listOf("道生一", "道生一....", "mono雨")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        launch(Dispatchers.game) {
            repeat(20) {
                spawnAround(UnitTypes.mono, player, 1, 32f) { unit ->
                    launch(Dispatchers.game) {
                        delay(20_000L)
                        if (unit.isValid && !unit.dead) unit.kill()
                    }
                }
                delay(1_000L)
            }
        }
        broadcastSkill("道生一....")
    }
}

command("powersource", "管理员技能：现在的发电量是1m！电力，轻而易举啊".with(), commands = SkillCommands) {
    aliases = listOf("电力轻而易举", "电力源", "power-source")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        // 出生点保护（2026-09-27 口径①）：方块放在脚下，压到 Blocks.spawn 标记会占住刷怪点。
        spawnOverlapError(player, 0..0, "电力源")?.let { returnReply(it.with()) }
        if (!placeBlockAtPlayer(player, Blocks.powerSource, requireAir = true)) {
            returnReply("[red]脚下已有方块，无法放置 power-source".with())
        }
        broadcastSkill("现在的发电量是1m！电力，轻而易举啊")
    }
}

command("floodon", "管理员技能：开启洪水地图脚本".with(), commands = SkillCommands) {
    aliases = listOf("开启洪水", "floodOn")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val result = with(funRules) { setFloodModeDetailed(true) }
        reply(
            if (result.success) "[green]已开启洪水地图脚本：[white]${result.message}".with()
            else "[red]洪水地图脚本加载失败：[white]${result.message}".with()
        )
    }
}

command("floodoff", "管理员技能：关闭洪水地图脚本".with(), commands = SkillCommands) {
    aliases = listOf("关闭洪水", "floodOff")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val result = with(funRules) { setFloodModeDetailed(false) }
        reply(
            if (result.success) "[green]已关闭洪水地图脚本：[white]${result.message}".with()
            else "[red]洪水地图脚本关闭失败：[white]${result.message}".with()
        )
    }
}

command("lordon", "管理员技能：开启Lord地图脚本".with(), commands = SkillCommands) {
    aliases = listOf("开启lord", "lordOn", "lordofwar")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val result = with(funRules) { setLordOfWarModeDetailed(true) }
        reply(
            if (result.success) "[green]已加载 Lord of War 脚本 mapScript/14668：[white]${result.message}".with()
            else "[red]加载 Lord of War 脚本失败：[white]${result.message}".with()
        )
    }
}

command("lordoff", "管理员技能：关闭Lord地图脚本".with(), commands = SkillCommands) {
    aliases = listOf("关闭lord", "lordOff")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val result = with(funRules) { setLordOfWarModeDetailed(false) }
        reply(
            if (result.success) "[green]已关闭 Lord of War 脚本：[white]${result.message}".with()
            else "[red]关闭 Lord of War 脚本失败：[white]${result.message}".with()
        )
    }
}

command("addnoskill", "管理员技能：开启当前地图noskill限制".with(), commands = SkillCommands) {
    aliases = listOf("开启noskill", "noSkillOn")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val changed = with(funRules) { addNoSkillsTag() }
        val msg = if (changed) "[yellow][管理员技能][white]{player.name}[yellow] 已开启当前地图 @noSkills 限制。"
        else "[yellow][管理员技能][white]{player.name}[yellow] 当前地图已经存在 @noSkills 标签。"
        broadcast(msg.with("player" to player), quite = true)
    }
}

command("removenoskill", "管理员技能：解除当前地图noskill限制".with(), commands = SkillCommands) {
    aliases = listOf("解除noskill", "noSkillOff")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val had = with(funRules) { removeNoSkillsTag() }
        val msg = if (had) "[yellow][管理员技能][white]{player.name}[yellow] 已解除当前地图 @noSkills 限制。"
        else "[yellow][管理员技能][white]{player.name}[yellow] 当前地图没有 @noSkills 标签。"
        broadcast(msg.with("player" to player), quite = true)
    }
}

command("puremodeon", "管理员技能：开启本局纯净模式".with(), commands = SkillCommands) {
    aliases = listOf("开启纯净模式", "pureOn", "cleanmodeon")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val changed = with(funRules) { enablePureMode("管理员技能:${player.plainName()}") }
        if (!changed) returnReply("[yellow]当前这局已经开启纯净模式。".with())
    }
}

command("puremodeoff", "管理员技能：关闭本局纯净模式".with(), commands = SkillCommands) {
    aliases = listOf("关闭纯净模式", "pureOff", "cleanmodeoff")
    attr(ClientOnly)
    skillBody {
        if (!skillAdmin(player)) returnReply("[red]需要资历 4 级/信任4级/已登录admin 才能使用管理员技能".with())
        val changed = with(funRules) { disablePureMode("管理员技能:${player.plainName()}") }
        if (!changed) returnReply("[yellow]当前这局没有开启纯净模式。".with())
    }
}
