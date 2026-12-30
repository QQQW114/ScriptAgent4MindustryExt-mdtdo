@file:Depends("wayzer/user/ext/skills", "技能系统核心")
@file:Depends("wayzer/ext/soundEffectMenu", "服务器小音效菜单")

package wayzer.user.ext

import mindustry.game.EventType
import mindustry.gen.SendChatMessageCallPacket
import mindustry.net.NetConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import coreMindustry.lib.listenPacket2Server
import arc.audio.Sound
import arc.graphics.Color
import arc.math.Interp
import arc.math.Mathf
import arc.math.geom.Vec2
import arc.struct.Seq
import arc.util.Scaling
import arc.util.pooling.Pools
import arc.util.serialization.Jval
import cf.wayzer.placehold.PlaceHoldApi.with
import coreLibrary.lib.*
import coreMindustry.lib.ClientOnly
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.RootCommands
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.actionRow
import coreMindustry.lib.broadcast
import coreMindustry.lib.hasPermission
import coreMindustry.lib.pagerBar
import coreMindustry.lib.player
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import mindustry.ai.types.CommandAI
import mindustry.gen.UnitControlCallPacket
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
import mindustry.entities.Units
import mindustry.entities.abilities.Ability
import mindustry.entities.abilities.UnitSpawnAbility
import mindustry.entities.bullet.BulletType
import mindustry.entities.bullet.ContinuousBulletType
import mindustry.entities.bullet.LiquidBulletType
import mindustry.entities.units.StatusEntry
import mindustry.game.MapObjectives
import mindustry.game.Team
import mindustry.gen.BlockUnitc
import mindustry.gen.Building
import mindustry.gen.Call
import mindustry.gen.Groups
import mindustry.gen.Payloadc
import mindustry.gen.Player
import mindustry.gen.Sounds
import mindustry.graphics.Layer
import mindustry.logic.LMarkerControl
import mindustry.type.Item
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
import mindustry.world.blocks.payloads.BuildPayload
import wayzer.lib.PlayerData
import java.lang.reflect.Modifier
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

private val skillsCore = contextScript<Skills>()
private val soundEffects = contextScript<wayzer.ext.SoundEffectMenu>()
private fun levelError(player: Player, required: String): String? = skillsCore.levelError(player, required)
private suspend fun spendSkillCost(player: Player, cost: Int, code: String): Boolean = skillsCore.spendSkillCost(player, cost, code)
private fun canAffordSkillCost(player: Player, cost: Int): Boolean = skillsCore.canAffordSkillCost(player, cost)
private suspend fun spendOrAbort(
    player: Player,
    cost: Int,
    code: String,
    displayName: String,
    requirePlaying: Boolean = true,
    requireAliveUnit: Boolean = true,
    requireSameTeam: Boolean = true,
    extraError: (() -> String?)? = null,
) {
    val ctx = skillsCore.captureSkillCastContext(player)
    val paid = skillsCore.spendSkillCostAmount(player, cost, code)
    if (paid < 0) {
        if (Groups.player.contains(player) && player.con != null) {
            player.sendMessage("[red]MDC不足：${displayName}需要 ${cost} MDC")
        }
        CommandInfo.Return()
    }
    if (skillsCore.abortSkillSpendIfInvalid(
            player = player,
            ctx = ctx,
            paidAmount = paid,
            code = code,
            requirePlaying = requirePlaying,
            requireAliveUnit = requireAliveUnit,
            requireSameTeam = requireSameTeam,
            extraError = extraError,
        ) != null
    ) {
        CommandInfo.Return()
    }
}
private val trustPoint get() = skillsCore.trustPoint
private val playerTitle get() = skillsCore.playerTitle
private val tietieColor: Color get() = skillsCore.tietieColor
private val nukeColor: Color get() = skillsCore.nukeColor
private fun clampedAimTarget(unit: mindustry.gen.Unit, maxDistance: Float): Vec2 = skillsCore.clampedAimTarget(unit, maxDistance)
private fun spawnBlitzWave(player: Player, count: Int, target: Vec2) = skillsCore.spawnBlitzWave(player, count, target)
private fun damageAllUnits(percent: Float) = skillsCore.damageAllUnits(percent)
private fun randomWeather() = skillsCore.randomWeather()
private fun clearNearbyFires(player: Player, radiusTiles: Int = 10): Int = skillsCore.clearNearbyFires(player, radiusTiles)
private fun prefabAreaError(player: Player, range: IntRange, displayName: String): String? = skillsCore.prefabAreaError(player, range, displayName)
private fun spawnOverlapError(player: Player, range: IntRange, displayName: String): String? = skillsCore.spawnOverlapError(player, range, displayName)
private suspend fun buildStandardPrefabDefense(player: Player) = skillsCore.buildStandardPrefabDefense(player)
private fun unitTypeByName(name: String): UnitType? = skillsCore.unitTypeByName(name)
private fun spawnAround(type: UnitType, player: Player, count: Int, radius: Float = 56f, configure: (mindustry.gen.Unit) -> Unit = {}) =
    skillsCore.spawnAround(type, player, count, radius, configure)
private fun gaokaoReward(score: Int): Int = skillsCore.gaokaoReward(score)
private fun resolveOnlinePlayer(text: String): Player? = skillsCore.resolveOnlinePlayer(text)

private fun availableSupplyItems(): List<Item> =
    Vars.content.items()
        .filter { !it.hidden }
        .sortedWith(compareBy<Item> { it.localizedName }.thenBy { it.name })

private fun resolveSupplyItem(text: String): Item? {
    val fixed = text.trim()
    if (fixed.isBlank()) return null
    return availableSupplyItems().firstOrNull {
        it.name.equals(fixed, ignoreCase = true) ||
                it.localizedName.equals(fixed, ignoreCase = true) ||
                it.emoji().equals(fixed, ignoreCase = true)
    }
}

private fun validRandomMegaPayloadBlock(block: Block): Boolean {
    if (block.isAir || block.isFloor || block.isOverlay) return false
    if (block.category == null) return false
    if (!block.canBeBuilt() || !block.hasBuilding() || block.buildType == null) return false

    // 只验证该方块能作为 BuildPayload 构造；实际塞入 mega 时仍直接 addPayload，
    // 不调用 canPickup/canPickupPayload，从而保留原本“可突破载荷上限”的效果。
    return runCatching { BuildPayload(block, Team.derelict) }.isSuccess
}

private fun randomMegaPayloadBlock(): Block? =
    Vars.content.blocks()
        .filter(::validRandomMegaPayloadBlock)
        .randomOrNull()

private fun summonPayloadMega(player: Player, block: Block): mindustry.gen.Unit {
    val source = player.unit()
    val mega = UnitTypes.mega.create(player.team()).apply {
        set(source?.x ?: player.x, source?.y ?: player.y)
        elevation = 1f
        rotation(source?.rotation ?: 0f)
        add()
    }
    (mega as? Payloadc)?.addPayload(BuildPayload(block, player.team()))
    return mega
}

private suspend fun openSupplyItemMenu(caster: Player) {
    if (caster.con == null) return
    val items = availableSupplyItems()
    if (items.isEmpty()) {
        caster.sendMessage("[yellow]当前内容列表中没有可用物资。")
        return
    }
    val perPage = 8
    val isCompact = items.size <= 6
    MenuV4.open(
        player = caster,
        title = "选择物资补给",
        fillScreen = !isCompact,
        timeout = 60.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        if (isCompact) rootAlign = "center"
        var curPage by state(1)

        ui {
            val selfMenu = this@open
            fun UiContainerScope.renderItemRow(item: Item, rowAct: MenuV4Action) {
                buttonTable(
                    style = "flatBordert",
                    margin = 10f,
                    action = rowAct,
                    cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
                ) {
                    image(
                        region = MenuV4Theme.itemSprite(item.name),
                        size = 24f,
                        placeholder = "boxSmall",
                        scaling = Scaling.fit,
                        cell = { size(28f); padLeft(2f); padRight(10f); align("center") },
                    )
                    table(align = "left", cell = { growX(); align("left") }) {
                        label("[#f2f4f8]${item.localizedName}[]", align = "left", wrap = true, cell = { growX() })
                        row()
                        label(
                            MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "${item.name} · 消耗 15 MDC，为本队核心 +100"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    label(
                        MenuV4Theme.tint(MenuV4Theme.ACCENT, "+100"),
                        align = "right",
                        cell = { padLeft(10f); align("right") },
                    )
                }
            }

            if (isCompact) {
                val itemActs = items.mapIndexed { idx, item ->
                    action("supply_item_$idx") {
                        if (selfMenu.isClosed) return@action
                        selfMenu.close()
                        launch(Dispatchers.game) {
                            RootCommands.handleInput("/skill supplyitem ${item.name}", caster, "/")
                        }
                    }
                }
                responsiveModal(desktopWidth = 540f, compactWidth = 420f) {
                    label(
                        "[#5ec8f2]选择一种当前内容列表中的物资；确认后消耗 [#ffd37f]15 MDC[#5ec8f2]，为你所在队伍核心添加 [#ffd37f]100[#5ec8f2] 该物资。[]",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    items.forEachIndexed { idx, item ->
                        row()
                        renderItemRow(item, itemActs[idx])
                    }
                }
            } else {
                table(align = "top", cell = { grow(); maxWidth(640f); pad(6f) }) {
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                        label(
                            "[#5ec8f2]选择一种当前内容列表中的物资；确认后消耗 [#ffd37f]15 MDC[#5ec8f2]，为你所在队伍核心添加 [#ffd37f]100[#5ec8f2] 该物资。[]",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    region("supplyBody", align = "top", cell = { grow() }) {
                        val totalPages = ((items.size + perPage - 1) / perPage).coerceAtLeast(1)
                        val safePage = curPage.coerceIn(1, totalPages)
                        curPage = safePage
                        val startIdx = (safePage - 1) * perPage
                        val endIdx = minOf(startIdx + perPage, items.size)
                        val slice = items.subList(startIdx, endIdx)

                        val itemActs = slice.mapIndexed { idx, item ->
                            action("supply_item_$idx") {
                                if (selfMenu.isClosed) return@action
                                selfMenu.close()
                                launch(Dispatchers.game) {
                                    RootCommands.handleInput("/skill supplyitem ${item.name}", caster, "/")
                                }
                            }
                        }
                        val prevAct = action("supply_prev") {
                            if (safePage > 1) {
                                curPage = safePage - 1
                                selfMenu.updateRegion("supplyBody")
                            }
                        }
                        val nextAct = action("supply_next") {
                            if (safePage < totalPages) {
                                curPage = safePage + 1
                                selfMenu.updateRegion("supplyBody")
                            }
                        }

                        pane(style = "smallPane", align = "top", cell = { grow() }) {
                            responsiveListColumn(desktopWidth = 600f, mediumWidth = null, compactWidth = 420f, desktopBp = 640) {
                                slice.forEachIndexed { idx, item ->
                                    if (idx > 0) row()
                                    renderItemRow(item, itemActs[idx])
                                }
                            }
                        }
                        if (totalPages > 1) {
                            row()
                            pagerBar(
                                page = safePage,
                                totalPages = totalPages,
                                onPrev = prevAct,
                                onNext = nextAct,
                                extraText = "共 ${items.size} 种",
                            )
                        }
                    }
                }
            }
        }
    }
}

private val randomT1Units = listOf(
    UnitTypes.dagger, UnitTypes.crawler, UnitTypes.nova, UnitTypes.flare, UnitTypes.mono,
    UnitTypes.risso, UnitTypes.retusa, UnitTypes.stell, UnitTypes.merui, UnitTypes.elude
)
private val randomT2Units = listOf(
    UnitTypes.mace, UnitTypes.atrax, UnitTypes.pulsar, UnitTypes.horizon, UnitTypes.poly,
    UnitTypes.minke, UnitTypes.oxynoe, UnitTypes.locus, UnitTypes.cleroi, UnitTypes.avert
)
private val randomT3Units = listOf(
    UnitTypes.fortress, UnitTypes.spiroct, UnitTypes.quasar, UnitTypes.zenith, UnitTypes.mega,
    UnitTypes.bryde, UnitTypes.cyerce, UnitTypes.precept, UnitTypes.anthicus, UnitTypes.obviate
)
private val randomT4Units = listOf(
    UnitTypes.scepter, UnitTypes.arkyid, UnitTypes.vela, UnitTypes.antumbra, UnitTypes.quad,
    UnitTypes.sei, UnitTypes.aegires, UnitTypes.vanquish, UnitTypes.tecta, UnitTypes.quell
)

private fun randomTierUnit(maxTier: Int): UnitType = when (maxTier.coerceIn(1, 4)) {
    1 -> randomT1Units
    2 -> randomT1Units + randomT2Units
    3 -> randomT1Units + randomT2Units + randomT3Units
    else -> randomT1Units + randomT2Units + randomT3Units + randomT4Units
}.random()

private fun spawnAt(type: UnitType, team: mindustry.game.Team, x: Float, y: Float, radius: Float = 24f) {
    val angle = Random.nextFloat() * 360f
    val distance = Random.nextFloat() * radius
    type.create(team).apply {
        set(x + Mathf.cosDeg(angle) * distance, y + Mathf.sinDeg(angle) * distance)
        add()
    }
}

private fun spawnRandomUnitsAt(player: Player, maxTier: Int, count: Int) {
    val unit = player.unit() ?: return
    repeat(count) {
        spawnAt(randomTierUnit(maxTier), player.team(), unit.x, unit.y)
    }
}


private suspend fun openTietieTargetMenu(caster: Player) {
    if (caster.con == null) return
    val targets = Groups.player.toList().filter { it !== caster }.sortedBy { it.plainName() }
    if (targets.isEmpty()) {
        caster.sendMessage("[yellow]当前没有可贴贴的在线目标。")
        return
    }
    val perPage = 6
    val isCompact = targets.size <= perPage
    MenuV4.open(
        player = caster,
        title = "选择贴贴对象",
        fillScreen = !isCompact,
        timeout = 60.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        if (isCompact) rootAlign = "center"
        var curPage by state(1)

        ui {
            val selfMenu = this@open
            fun UiContainerScope.renderTargetRow(target: Player, rowAct: MenuV4Action) {
                val data = PlayerData[target]
                actionRow(
                    title = "[#f2f4f8]${target.name}[]",
                    subtitle = "点击后发送贴贴请求",
                    icon = "players",
                    iconColor = "#ff85c0",
                    trailing = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "#${data.shortId}"),
                    minHeight = MenuV4Theme.ROW_HEIGHT,
                    action = rowAct,
                    cell = { growX(); padBottom(MenuV4Theme.ROW_GAP) },
                )
            }

            if (isCompact) {
                val targetActs = targets.mapIndexed { idx, target ->
                    val shortId = PlayerData[target].shortId
                    action("tietie_target_$idx") {
                        if (selfMenu.isClosed) return@action
                        selfMenu.close()
                        launch(Dispatchers.game) {
                            RootCommands.handleInput("/skill tietie $shortId", caster, "/")
                        }
                    }
                }
                responsiveModal(desktopWidth = 540f, compactWidth = 420f) {
                    label(
                        "[#5ec8f2]选择一个在线玩家发送贴贴请求；目标拒绝或超时会触发失败效果。[]",
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    targets.forEachIndexed { idx, target ->
                        row()
                        renderTargetRow(target, targetActs[idx])
                    }
                }
            } else {
                table(align = "top", cell = { grow(); maxWidth(640f); pad(6f) }) {
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX(); padBottom(6f) }) {
                        label(
                            "[#5ec8f2]选择一个在线玩家发送贴贴请求；目标拒绝或超时会触发失败效果。[]",
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    region("tietieBody", align = "top", cell = { grow() }) {
                        val totalPages = ((targets.size + perPage - 1) / perPage).coerceAtLeast(1)
                        val safePage = curPage.coerceIn(1, totalPages)
                        curPage = safePage
                        val startIdx = (safePage - 1) * perPage
                        val endIdx = minOf(startIdx + perPage, targets.size)
                        val slice = targets.subList(startIdx, endIdx)

                        val targetActs = slice.mapIndexed { idx, target ->
                            val shortId = PlayerData[target].shortId
                            action("tietie_target_$idx") {
                                if (selfMenu.isClosed) return@action
                                selfMenu.close()
                                launch(Dispatchers.game) {
                                    RootCommands.handleInput("/skill tietie $shortId", caster, "/")
                                }
                            }
                        }
                        val prevAct = action("tietie_prev") {
                            if (safePage > 1) {
                                curPage = safePage - 1
                                selfMenu.updateRegion("tietieBody")
                            }
                        }
                        val nextAct = action("tietie_next") {
                            if (safePage < totalPages) {
                                curPage = safePage + 1
                                selfMenu.updateRegion("tietieBody")
                            }
                        }

                        pane(style = "smallPane", align = "top", cell = { grow() }) {
                            responsiveListColumn(desktopWidth = 600f, mediumWidth = null, compactWidth = 420f, desktopBp = 640) {
                                slice.forEachIndexed { idx, target ->
                                    if (idx > 0) row()
                                    renderTargetRow(target, targetActs[idx])
                                }
                            }
                        }
                        if (totalPages > 1) {
                            row()
                            pagerBar(
                                page = safePage,
                                totalPages = totalPages,
                                onPrev = prevAct,
                                onNext = nextAct,
                                extraText = "共 ${targets.size} 人",
                            )
                        }
                    }
                }
            }
        }
    }
}

private suspend fun askTietieAccept(caster: Player, target: Player): Boolean? {
    if (target.con == null) return null
    var accepted: Boolean? = null
    MenuV4.openModal(
        player = target,
        title = "贴贴请求",
        timeout = 15.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val selfModal = this@openModal
            val acceptAct = action("tietie_accept") {
                accepted = true
                selfModal.close()
            }
            val rejectAct = action("tietie_reject") {
                accepted = false
                selfModal.close()
            }
            responsiveModal(
                desktopWidth = 480f,
                compactWidth = 408f,
                breakpoint = 520,
                margin = 14f,
            ) {
                image(
                    region = "whiteui",
                    height = 3f,
                    scaling = Scaling.stretch,
                    color = "#ff85c0",
                    cell = { growX(); height(3f); padBottom(10f) },
                )
                row()
                label(
                    text = "[#ff85c0]\"${caster.plainName()}\"[white] 想要和你贴贴，是否接受？",
                    align = "center",
                    wrap = true,
                    cell = { growX(); padTop(4f); padBottom(6f) },
                )
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "15 秒内未回应将自动视为拒绝"),
                    align = "center",
                    wrap = true,
                    cell = { growX(); padBottom(12f) },
                )
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "接受"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.SUCCESS,
                        style = "flatBordert",
                        action = acceptAct,
                    )
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, "拒绝"),
                        icon = "cancel",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.DANGER,
                        style = "flatBordert",
                        action = rejectAct,
                    )
                }
            }
        }
    }
    return accepted
}

private fun startTietieSuccess(caster: Player, target: Player) {
    val casterUnit = caster.unit()
    val targetUnit = target.unit()
    if (casterUnit == null || targetUnit == null || casterUnit.dead || targetUnit.dead) {
        caster.sendMessage("[yellow]贴贴失败：双方都需要拥有有效单位。")
        target.sendMessage("[yellow]贴贴失败：双方都需要拥有有效单位。")
        return
    }
    val tile = casterUnit.tileOn()
    val x = tile?.worldx() ?: casterUnit.x
    val y = tile?.worldy() ?: casterUnit.y
    casterUnit.apply(StatusEffects.unmoving, 10f * 60f)
    targetUnit.apply(StatusEffects.unmoving, 10f * 60f)
    broadcast("[pink]{caster.name}[white]和[pink]{target.name}[white]正在贴贴！".with("caster" to caster, "target" to target), quite = true)
    launch(Dispatchers.game) {
        repeat(20) {
            listOf(caster, target).forEach { p ->
                if (!p.dead()) {
                    val unit = p.unit() ?: return@forEach
                    if (unit.isValid && !unit.dead) {
                        unit.set(x, y)
                        unit.snapInterpolation()
                        Call.effect(Fx.healBlock, unit.x, unit.y, 1.2f, tietieColor)
                    }
                }
            }
            delay(500L)
        }
    }
    launch(Dispatchers.game) {
        delay(4_000L)
        repeat(6) {
            spawnRandomUnitsAt(caster, 4, 1)
            spawnRandomUnitsAt(target, 4, 1)
            delay(1_000L)
        }
    }
}

private fun startTietieFailure(caster: Player, target: Player) {
    broadcast(
        "[pink]{target.name}[white]拒绝了[pink]{caster.name}[white]的贴贴请求！ {caster.name}[white]只能自交力！（悲）"
            .with("caster" to caster, "target" to target),
        quite = true
    )
    spawnRandomUnitsAt(caster, 3, 10)
}

private fun triggerThoriumExplosion(x: Float, y: Float) {
    Call.effect(Fx.reactorExplosion, x, y, 0f, nukeColor)
    Damage.damage(x, y, 160f, 5000f)
}

// BOM-30 的时间按游戏 tick 计算，暂停时停表。呼叫冷却仍由全服技能框架管理。
private val STONE_COST = 500
private val STONE_COOLDOWN_MS = 180_000
private val STONE_RADIUS = 40f * Vars.tilesize
private val STONE_SHOCK_RADIUS = 75f * Vars.tilesize
private val STONE_BLIND_RADIUS = 105f * Vars.tilesize
private val STONE_INTERACT_RADIUS = 3f * Vars.tilesize
private val STONE_DELIVERY_TICKS = 9.75 * 60
private val STONE_ARM_TICKS = 1.5 * 60
private val STONE_PULSE_TICKS = 0.5 * 60
private val STONE_PULSES = 23
private val STONE_BLIND_DISARM_TICKS = 1.5f * 60f
private val STONE_SHOCK_MAX_HIT_SIZE = 26f
private val STONE_SHOCK_MAX_TILES = 26f
private val STONE_SHOCK_DURATION_TICKS = 16

private val stoneBlue = Color.valueOf("61d9ff")
private val stoneCoreWhite = Color.valueOf("f4feff")
private val stoneDeepBlue = Color.valueOf("1b6eff")
private val stonePlasma = Color.valueOf("9ef2ff")
private val stoneBlinding = Color.valueOf("dff9ff")
private val stoneDanger = Color.valueOf("ff5a43")
private val stoneAmber = Color.valueOf("ffb84d")
private val stoneMolten = Color.valueOf("ff7a2e")

private enum class StonePhase(val label: String) {
    INBOUND("轨道空投中"), GROUND("待部署"), CARRIED("携行中"), ARMING("武装中"), ARMED("武装就绪"),
    CARRIED_ARMED("携行 · 已武装"), BURNING("J射线辐射中");

    val carried get() = this == CARRIED || this == CARRIED_ARMED
}

private class StoneBurner(val owner: Player, val uid: String, val team: Team, var x: Float, var y: Float) {
    var phase = StonePhase.INBOUND
    var unitId = -1
    var nextTick = 0.0
    var nextLabelTick = 0.0
    var phaseStartTick = 0.0
    var nextVisualTick = 0.0
    var nextRingTick = 0.0
    var nextCoreTick = 0.0
    var nextHaloTick = 0.0
    var finalDropCuePlayed = false
    val lastWarnings = mutableMapOf<String, Pair<String, Double>>()
    var phaseRevision = 0L
    var pulses = 0
    var cueMask = 0L
    var shellStep = -1
    val markers = mutableMapOf<Int, MapObjectives.ObjectiveMarker>()
    var reticleMarkerId = -1
    var arcMarkerId = -1
    var lightMarkerId = -1
    var columnLightId = -1
    var beamHaloId = -1
    var beamOuterId = -1
    var beamMidId = -1
    var beamCoreId = -1
    var beamFilamentId = -1
    var crunchRingId = -1
    var machRingId = -1
    var killRingId = -1
    var coreHotId = -1
    var coreBloomId = -1
    var coreHaloId = -1
    var outerAuraId = -1
    var outerHazeId = -1
    val ringLightIds = IntArray(4) { -1 }
    var moltenRimId = -1
    var perimeterId = -1
    var arcAId = -1
    var arcBId = -1
    val waveIds = IntArray(3) { -1 }
    val waveInward = BooleanArray(3)
    val waveFlipE = DoubleArray(3)
    val waveLastU = FloatArray(3)
    val location get() = "(${(x / Vars.tilesize).roundToInt()}, ${(y / Vars.tilesize).roundToInt()})"
}

private class StoneShockPush(
    val player: Player,
    val unitId: Int,
    val dirX: Float,
    val dirY: Float,
    val totalDist: Float,
    val durationTicks: Int = STONE_SHOCK_DURATION_TICKS,
    var elapsed: Int = 0,
)

private val stoneBurners = mutableMapOf<String, StoneBurner>()
private val stoneShockPushes = mutableListOf<StoneShockPush>()
private val STONE_MARKER_ID_MIN = 910_000
private val STONE_MARKER_ID_MAX = 949_999
private var stoneMarkerId = STONE_MARKER_ID_MIN

private fun allocStoneMarkerId(): Int {
    val span = STONE_MARKER_ID_MAX - STONE_MARKER_ID_MIN + 1
    var attempts = 0
    while (attempts < span) {
        val candidate = stoneMarkerId
        stoneMarkerId = if (candidate >= STONE_MARKER_ID_MAX) STONE_MARKER_ID_MIN else candidate + 1
        if (!Vars.state.markers.has(candidate)) return candidate
        attempts++
    }
    return STONE_MARKER_ID_MIN
}

private fun stoneColorAlpha(base: Color, alpha: Float): Color =
    Color(base.r, base.g, base.b, alpha.coerceIn(0f, 1f))

private fun stoneEaseOut(p: Float, k: Float): Float = 1f - Mathf.pow(1f - p.coerceIn(0f, 1f), k)
private fun stoneEaseIn(p: Float, k: Float): Float = Mathf.pow(p.coerceIn(0f, 1f), k)
private fun stoneWin(e: Double, a: Double, b: Double): Float = ((e - a) / (b - a)).toFloat().coerceIn(0f, 1f)

private inline fun StoneBurner.cue(bit: Int, e: Double, at: Double, block: () -> Unit) {
    val mask = 1L shl bit
    if (e >= at && (cueMask and mask) == 0L) {
        cueMask = cueMask or mask
        block()
    }
}

private fun stoneRing(
    x: Float,
    y: Float,
    r: Float,
    stroke: Float,
    c: Color,
    layer: Float,
    sides: Int = 120,
    minimap: Int = -1,
) = MapObjectives.ShapeMarker(x, y, r, 0f).apply {
    this.sides = sides
    fill = false
    outline = false
    this.stroke = stroke
    color = c
    world = 1
    this.minimap = minimap
    light = -1
    autoscale = false
    control(LMarkerControl.drawLayer, layer.toDouble(), Double.NaN, Double.NaN)
}

private fun stoneDisc(x: Float, y: Float, r: Float, c: Color, layer: Float, sides: Int = 48) =
    MapObjectives.ShapeMarker(x, y, r, 0f).apply {
        this.sides = sides
        fill = true
        outline = false
        color = c
        world = 1
        minimap = -1
        light = -1
        autoscale = false
        control(LMarkerControl.drawLayer, layer.toDouble(), Double.NaN, Double.NaN)
    }

private fun stoneBeam(
    x: Float,
    y: Float,
    len: Float,
    stroke: Float,
    c1: Color,
    c2: Color,
    layer: Float,
    lit: Boolean,
) = MapObjectives.LineMarker(x, y, x, y + len, stroke).apply {
    color1 = c1
    color2 = c2
    outline = false
    world = 1
    minimap = -1
    light = if (lit) 1 else -1
    autoscale = false
    control(LMarkerControl.drawLayer, layer.toDouble(), Double.NaN, Double.NaN)
}

private fun StoneBurner.ringFx(
    fx: Effect,
    n: Int,
    r: Float,
    off: Float,
    c: Color,
    inward: Boolean = false,
    jitter: Float = 8f,
) {
    for (k in 0 until n) {
        val a = off + 360f * k / n + (Random.nextFloat() * 2f - 1f) * jitter
        Call.effect(fx, x + Mathf.cosDeg(a) * r, y + Mathf.sinDeg(a) * r, if (inward) a + 180f else a, c)
    }
}

private fun StoneBurner.resetVisualIds() {
    reticleMarkerId = -1
    arcMarkerId = -1
    lightMarkerId = -1
    columnLightId = -1
    beamHaloId = -1
    beamOuterId = -1
    beamMidId = -1
    beamCoreId = -1
    beamFilamentId = -1
    crunchRingId = -1
    machRingId = -1
    killRingId = -1
    coreHotId = -1
    coreBloomId = -1
    coreHaloId = -1
    outerAuraId = -1
    outerHazeId = -1
    ringLightIds.fill(-1)
    moltenRimId = -1
    perimeterId = -1
    arcAId = -1
    arcBId = -1
    waveIds.fill(-1)
    waveInward.fill(false)
    waveFlipE.fill(0.0)
    waveLastU.fill(0f)
}

// 仅向客户端投放临时标记，不随地图存档写入。中途加入的玩家补发当前阶段的标记。
private fun StoneBurner.mark(marker: MapObjectives.ObjectiveMarker): Int {
    val id = allocStoneMarkerId()
    markers[id] = marker
    Groups.player.each { viewer -> viewer.con?.let { Call.createMarker(it, id, marker) } }
    return id
}

private fun StoneBurner.updateMarker(
    id: Int,
    ctrl: LMarkerControl,
    p1: Double,
    p2: Double = Double.NaN,
    p3: Double = Double.NaN,
) {
    if (id < 0) return
    val marker = markers[id] ?: return
    marker.control(ctrl, p1, p2, p3)
    // 保留本地快照供中途加入者使用，在线玩家共用一次引擎广播。
    Call.updateMarker(id, ctrl, p1, p2, p3)
}

private fun StoneBurner.removeSingleMarker(id: Int) {
    if (id < 0) return
    if (markers.remove(id) == null) return
    Groups.player.each { viewer -> viewer.con?.let { Call.removeMarker(it, id) } }
}

private fun StoneBurner.clearMarkers() {
    if (markers.isNotEmpty()) {
        val ids = markers.keys.toList()
        Groups.player.each { viewer ->
            viewer.con?.let { con -> ids.forEach { Call.removeMarker(con, it) } }
        }
        markers.clear()
    }
    resetVisualIds()
}

private fun updateStoneShockPushes() {
    if (stoneShockPushes.isEmpty()) return
    val iter = stoneShockPushes.iterator()
    while (iter.hasNext()) {
        val push = iter.next()
        val p = push.player
        val con = p.con
        if (!p.isAdded || con == null || p.dead()) {
            iter.remove()
            continue
        }
        val unit = p.unit()
        if (unit == null || unit.id != push.unitId || !unit.isValid || unit.dead) {
            iter.remove()
            continue
        }
        val weight = 2f * (push.durationTicks - push.elapsed) / (push.durationTicks * (push.durationTicks + 1f))
        val step = push.totalDist * weight
        val margin = unit.hitSize * 0.5f + 8f
        val nx = (unit.x + push.dirX * step).coerceIn(margin, (Vars.world.unitWidth() - margin).coerceAtLeast(margin))
        val ny = (unit.y + push.dirY * step).coerceIn(margin, (Vars.world.unitHeight() - margin).coerceAtLeast(margin))
        if (!unit.isFlying) {
            val tile = Vars.world.tileWorld(nx, ny)
            if (tile == null || tile.solid() || (!unit.type.naval && tile.floor().isDeep)) {
                iter.remove()
                continue
            }
        }
        unit.set(nx, ny)
        unit.snapInterpolation()
        Call.setPosition(con, nx, ny)
        if (push.elapsed % 4 == 0) {
            Call.effect(Fx.smokePuff, nx, ny, 0f, stoneCoreWhite)
        }
        push.elapsed++
        if (push.elapsed >= push.durationTicks) iter.remove()
    }
}

private fun StoneBurner.showPhase(next: StonePhase) {
    clearMarkers()
    phase = next
    phaseRevision++
    val now = Vars.state.tick
    phaseStartTick = now
    nextVisualTick = now
    nextRingTick = now
    nextCoreTick = now
    nextHaloTick = now
    cueMask = 0L
    shellStep = -1
    finalDropCuePlayed = false
    if (next.carried) return

    when (next) {
        StonePhase.INBOUND -> {
            beamOuterId = mark(
                stoneBeam(
                    x, y, 85f * Vars.tilesize, 6f,
                    stoneColorAlpha(stoneBlue, 0.73f), stoneColorAlpha(stoneDeepBlue, 0f),
                    Layer.effect, true
                )
            )
            beamCoreId = mark(
                stoneBeam(
                    x, y, 85f * Vars.tilesize, 2.4f,
                    stoneCoreWhite.cpy(), Color.valueOf("afffff00"),
                    Layer.effect + 0.5f, false
                )
            )
            reticleMarkerId = mark(stoneRing(x, y, 12f * Vars.tilesize, 2.2f, stoneBlue.cpy(), Layer.effect, 48))
            arcMarkerId = mark(stoneRing(x, y, 5.5f * Vars.tilesize, 2.6f, stoneCoreWhite.cpy(), Layer.effect, 60).apply {
                startAngle = 0f
                endAngle = 360f
            })
            lightMarkerId = mark(MapObjectives.LightMarker(x.toInt(), y.toInt(), 15f, stoneBlue.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            })
            mark(MapObjectives.PointMarker(x.toInt(), y.toInt(), 18f, 2.5f, stoneBlue.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = 1
                light = -1
                autoscale = false
            })
            mark(MapObjectives.ShapeTextMarker("[cyan]▼ BOM-30 轨道空投", x, y, 9f, 45f).apply {
                color = stoneBlue.cpy()
                fontSize = 0.7f
            })
        }
        StonePhase.GROUND -> {
            mark(stoneRing(x, y, 2.8f * Vars.tilesize, 1.6f, stoneColorAlpha(stoneBlue, 0.8f), Layer.effect, 40))
            mark(stoneDisc(x, y, 1.4f * Vars.tilesize, stoneColorAlpha(stoneBlue, 0.27f), Layer.effect, 24))
            lightMarkerId = mark(MapObjectives.LightMarker(x.toInt(), y.toInt(), 10f, stoneBlue.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            })
            mark(MapObjectives.ShapeTextMarker("[cyan]◆ BOM-30 石焚器 · 待部署", x, y, 9f, 45f).apply {
                color = stoneBlue.cpy()
                fontSize = 0.75f
            })
        }
        StonePhase.ARMING -> {
            mark(stoneRing(x, y, STONE_RADIUS, 1.4f, stoneColorAlpha(stoneDanger, 0.7f), Layer.effect, 120, minimap = 1))
            arcMarkerId = mark(stoneRing(x, y, 6f * Vars.tilesize, 3.2f, stoneAmber.cpy(), Layer.effect, 64).apply {
                startAngle = 0f
                endAngle = 1f
            })
            reticleMarkerId = mark(stoneRing(x, y, 3.2f * Vars.tilesize, 2.2f, stoneCoreWhite.cpy(), Layer.effect, 6))
            lightMarkerId = mark(MapObjectives.LightMarker(x.toInt(), y.toInt(), 14f, stoneAmber.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            })
            mark(MapObjectives.ShapeTextMarker("[gold]▲ BOM-30 正在武装...", x, y, 9f, 45f).apply {
                color = stoneAmber.cpy()
                fontSize = 0.75f
            })
        }
        StonePhase.ARMED -> {
            mark(stoneRing(x, y, STONE_RADIUS, 1.8f, stoneColorAlpha(stoneDanger, 0.85f), Layer.effect, 120, minimap = 1))
            mark(stoneRing(x, y, STONE_SHOCK_RADIUS, 1.0f, stoneColorAlpha(stoneBlue, 0.22f), Layer.effect, 120))
            arcAId = mark(stoneRing(x, y, STONE_RADIUS, 2.6f, stoneColorAlpha(stoneDanger, 0.9f), Layer.effect + 0.1f, 96).apply {
                startAngle = 0f
                endAngle = 38f
            })
            arcBId = mark(stoneRing(x, y, STONE_RADIUS, 2.6f, stoneColorAlpha(stoneDanger, 0.9f), Layer.effect + 0.1f, 96).apply {
                startAngle = 0f
                endAngle = 24f
            })
            reticleMarkerId = mark(stoneRing(x, y, 4.5f * Vars.tilesize, 2.2f, stoneDanger.cpy(), Layer.effect, 8))
            lightMarkerId = mark(MapObjectives.LightMarker(x.toInt(), y.toInt(), 18f, stoneDanger.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            })
            mark(MapObjectives.ShapeTextMarker("[scarlet]⚠ BOM-30 武装就绪 · 立即撤离", x, y, 9f, 45f).apply {
                color = stoneDanger.cpy()
                fontSize = 0.75f
            })
        }
        StonePhase.BURNING -> {
            // 第一幕起始仅创建内爆收缩环、暗场光源与小地图点，其余标记按三幕时序懒创建并在结束前彻底回收。
            crunchRingId = mark(stoneRing(x, y, 112f, 2f, stoneColorAlpha(stoneBlue, 0.9f), Layer.flyingUnit + 4f, 96))
            lightMarkerId = mark(MapObjectives.LightMarker(x.toInt(), y.toInt(), 4f, stoneBlue.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            })
            mark(MapObjectives.PointMarker(x.toInt(), y.toInt(), 40f, 3f, stoneBlue.cpy()).apply {
                pos.set(x, y)
                world = -1
                minimap = 1
                light = -1
                autoscale = false
            })
        }
        StonePhase.CARRIED, StonePhase.CARRIED_ARMED -> Unit
    }
}

// 只对单位施加辐射。首爆额外命中敌方建筑一次，并在 40~75 格触发按体型缩放的一次性冲击波、105 格短暂缴械。
private fun StoneBurner.strike(initial: Boolean) {
    val range = if (initial) STONE_BLIND_RADIUS else STONE_RADIUS
    Units.nearby(null, x, y, range) { unit ->
        if (!unit.isValid || unit.dead || unit is BlockUnitc) return@nearby
        val distance = unit.dst(x, y)
        if (distance <= STONE_RADIUS) unit.damagePierce(if (initial) 10_000f else 4_000f)
        if (initial && unit.isValid && !unit.dead) {
            if (distance > STONE_RADIUS && distance < STONE_SHOCK_RADIUS) {
                val sizeRatio = ((STONE_SHOCK_MAX_HIT_SIZE - unit.hitSize) / (STONE_SHOCK_MAX_HIT_SIZE - 6f)).coerceIn(0f, 1f)
                val sizeFactor = sizeRatio * sizeRatio
                if (sizeFactor > 0.005f) {
                    val falloff = ((STONE_SHOCK_RADIUS - distance) / (STONE_SHOCK_RADIUS - STONE_RADIUS)).coerceIn(0f, 1f)
                    val targetDistWorld = (STONE_SHOCK_MAX_TILES * Vars.tilesize) * sizeFactor * falloff
                    val drag = unit.type.drag.coerceIn(0.03f, 0.25f)
                    val initSpeed = (targetDistWorld * drag).coerceAtMost(28f)
                    val impulseMag = initSpeed * unit.mass()
                    val dx = (unit.x - x) / distance
                    val dy = (unit.y - y) / distance
                    unit.impulseNet(Vec2(dx * impulseMag, dy * impulseMag))
                    if (unit.isPlayer && targetDistWorld >= 4f) {
                        val p = unit.player
                        if (p != null && p.isAdded && p.con != null) {
                            stoneShockPushes.removeAll { it.player === p }
                            stoneShockPushes.add(StoneShockPush(p, unit.id, dx, dy, targetDistWorld))
                        }
                    }
                }
            }
            if (distance <= STONE_BLIND_RADIUS) {
                unit.apply(StatusEffects.disarmed, STONE_BLIND_DISARM_TICKS)
            }
        }
    }
    if (!initial) return
    // 建筑被摧毁时可能触发其他范围查询，先退出索引器的共享遍历再结算。
    val targets = mutableListOf<Building>()
    Vars.indexer.allBuildings(x, y, STONE_RADIUS) { build ->
        if (build.team != team && build.team != Team.derelict && build.dst(x, y) <= STONE_RADIUS) targets.add(build)
    }
    targets.forEach { if (it.isValid && it.team != team && it.team != Team.derelict) it.damage(team, 10_000f) }
}

private fun StoneBurner.detonate() {
    showPhase(StonePhase.BURNING)
    val now = Vars.state.tick
    nextTick = now + STONE_PULSE_TICKS
    // 第一幕起手：0.1 秒静默内爆吸入，随后在 e=6 迸发通天光柱与石焚狂焰。
    Call.effect(Fx.greenLaserChargeSmall, x, y, 0f, stoneBlue)
    Call.effect(Fx.lightningCharge, x, y, 0f, stoneCoreWhite)
    Call.effect(Fx.lancerLaserChargeBegin, x, y, 0f, stoneCoreWhite)
    broadcast("[scarlet]自由的巨光冲天而起！[white]BOM-30 石焚器于 $location 引爆释放！".with(), quite = true)
    strike(initial = true)
}

private fun StoneBurner.putDown() {
    showPhase(if (phase == StonePhase.CARRIED_ARMED) StonePhase.ARMED else StonePhase.GROUND)
    Call.effect(Fx.podLandShockwave, x, y, 0f, stoneBlue)
    if (phase == StonePhase.ARMED) {
        Call.label("[scarlet]BOM-30 · 武装就绪", 3f, x, y + 40f)
        // 搬运会改变原来的预警坐标。只提醒新落点附近的玩家，避免反复放下刷屏。
        val now = Vars.state.tick
        val newLocation = location
        lastWarnings.entries.removeIf { now - it.value.second >= 180 }
        Groups.player.each { viewer ->
            if (viewer !== owner && !viewer.dead() && viewer.unit().within(x, y, STONE_SHOCK_RADIUS)) {
                val last = lastWarnings[viewer.uuid()]
                if (last?.first != newLocation) {
                    lastWarnings[viewer.uuid()] = newLocation to now
                    viewer.sendMessage("[scarlet]紧急通告：已武装的石焚器被重新部署至 $location！")
                }
            }
        }
    }
}

private fun StoneBurner.updateBurningVisuals(now: Double, e: Double) {
    // 终幕真空回弹与彻底清理：无论 tick 是否发生跳变，e >= 684 后均不再新建任何标记。
    if (e >= 684.0) {
        cue(23, e, 684.0) {
            clearMarkers()
            Call.effect(Fx.scatheLight, x, y, 0f, stoneCoreWhite)
            Call.effect(Fx.shockwave, x, y, 0f, stoneCoreWhite)
            Call.effect(Fx.pointShockwave, x, y, 72f, stoneCoreWhite)
            ringFx(Fx.colorSparkBig, 8, 10f, 0f, stoneCoreWhite)
            Call.effect(Fx.steamCoolSmoke, x, y, 0f, stonePlasma)
            Call.effect(Fx.vapor, x, y, 0f, stoneBlue)
            Call.soundAt(Sounds.shockwaveTower, x, y, 0.8f, 1.4f)
        }
        cue(24, e, 686.0) {
            Call.soundAt(Sounds.explosionCore, x, y, 0.5f, 1.6f)
        }
        cue(25, e, 688.0) {
            ringFx(Fx.smokePuff, 4, 12f, 45f, stoneCoreWhite)
        }
        return
    }

    // 第一幕 e0..5：逐 tick 内爆坍缩（无声，蓄积爆破反差）。
    if (e < 6.0) {
        if (crunchRingId >= 0 && now >= nextVisualTick) {
            nextVisualTick = now + 1.0
            val p = (e / 5.0).toFloat().coerceIn(0f, 1f)
            val r = 4f + 108f * (1f - stoneEaseIn(p, 2f))
            val stroke = 2f + 5f * p
            val col = stoneBlue.cpy().lerp(stoneCoreWhite, p)
            col.a = 0.9f + 0.1f * p
            updateMarker(crunchRingId, LMarkerControl.radius, r.toDouble())
            updateMarker(crunchRingId, LMarkerControl.stroke, stroke.toDouble())
            updateMarker(crunchRingId, LMarkerControl.color, col.toDoubleBits())
            updateMarker(lightMarkerId, LMarkerControl.radius, (4f - 2f * p).toDouble())
        }
        return
    }

    // 第一幕 e6：石焚主爆发 + 5 层锥形光柱向上冲天 + 地面炽热核心 + 马赫环与 40 格边界冲击环。
    cue(0, e, 6.0) {
        removeSingleMarker(crunchRingId)
        crunchRingId = -1
        coreHotId = mark(stoneDisc(x, y, 176f, stoneColorAlpha(Color.white, 0.98f), Layer.flyingUnit + 1.8f, 56))
        coreBloomId = mark(stoneDisc(x, y, 280f, stoneColorAlpha(stoneCoreWhite, 0.82f), Layer.flyingUnit + 1.6f, 72))
        coreHaloId = mark(stoneDisc(x, y, 342f, stoneColorAlpha(stoneBlinding, 0.86f), Layer.flyingUnit + 1.4f, 96))
        outerAuraId = mark(stoneDisc(x, y, 412f, stoneColorAlpha(stoneBlinding, 0.44f), Layer.flyingUnit + 1.2f, 96))
        outerHazeId = mark(stoneDisc(x, y, 472f, stoneColorAlpha(stonePlasma, 0.36f), Layer.flyingUnit + 1.1f, 96))
        for (i in 0 until 4) {
            val ang = i * 90f
            val lx = x + Mathf.cosDeg(ang) * (26f * Vars.tilesize)
            val ly = y + Mathf.sinDeg(ang) * (26f * Vars.tilesize)
            ringLightIds[i] = mark(MapObjectives.LightMarker(lx.toInt(), ly.toInt(), 40f, stonePlasma.cpy()).apply {
                pos.set(lx, ly)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            })
        }
        machRingId = mark(stoneRing(x, y, 24f, 15f, stoneCoreWhite.cpy(), Layer.flyingUnit + 4.2f))
        killRingId = mark(stoneRing(x, y, 24f, 9f, stonePlasma.cpy(), Layer.flyingUnit + 4.0f))
        beamHaloId = mark(
            stoneBeam(
                x, y, 8f, 96f,
                stoneColorAlpha(stoneDeepBlue, 0.22f), stoneColorAlpha(stoneDeepBlue, 0f),
                Layer.flyingUnit + 3.0f, true
            )
        )
        beamOuterId = mark(
            stoneBeam(
                x, y, 8f, 72f,
                stoneColorAlpha(stoneBlue, 0.45f), stoneColorAlpha(stoneDeepBlue, 0f),
                Layer.flyingUnit + 3.2f, true
            )
        )
        beamMidId = mark(
            stoneBeam(
                x, y, 8f, 40f,
                stoneColorAlpha(stonePlasma, 0.80f), stoneColorAlpha(stoneBlue, 0f),
                Layer.flyingUnit + 3.4f, true
            )
        )
        beamCoreId = mark(
            stoneBeam(
                x, y, 8f, 18f,
                Color.white.cpy(), stoneColorAlpha(stonePlasma, 0f),
                Layer.flyingUnit + 3.6f, false
            )
        )
        beamFilamentId = mark(
            stoneBeam(
                x, y, 8f, 4f,
                Color.white.cpy(), stoneColorAlpha(Color.white, 0.25f),
                Layer.flyingUnit + 3.8f, false
            )
        )
        columnLightId = mark(
            MapObjectives.LightMarker(x.toInt(), (y + 20f * Vars.tilesize).toInt(), 24f, stonePlasma.cpy()).apply {
                pos.set(x, y + 20f * Vars.tilesize)
                world = -1
                minimap = -1
                light = 1
                autoscale = false
            }
        )
        updateMarker(lightMarkerId, LMarkerControl.radius, 130.0)
        updateMarker(lightMarkerId, LMarkerControl.color, Color.white.toDoubleBits())

        Call.effectReliable(Fx.impactReactorExplosion, x, y, 0f, stoneCoreWhite)
        Call.effectReliable(Fx.titanExplosionLarge, x, y, 0f, stoneCoreWhite)
        Call.effectReliable(Fx.scatheExplosion, x, y, 0f, stonePlasma)
        Call.effectReliable(Fx.massiveExplosion, x, y, 0f, stoneCoreWhite)
        Call.effectReliable(Fx.upgradeCoreBloom, x, y, 0f, stoneCoreWhite)
        Call.effectReliable(Fx.scatheLight, x, y, 0f, stoneCoreWhite)
        Call.effectReliable(Fx.scatheSlash, x, y, 0f, stoneCoreWhite)
        Call.effectReliable(Fx.scatheSlash, x, y, 45f, stoneBlue)
        Call.effectReliable(Fx.scatheSlash, x, y, 90f, stonePlasma)
        Call.effectReliable(Fx.scatheSlash, x, y, 135f, stoneCoreWhite)
        Call.effectReliable(Fx.dynamicSpikes, x, y, 420f, stoneCoreWhite)
        Call.effectReliable(Fx.dynamicWave, x, y, 400f, stonePlasma)
        Call.effectReliable(Fx.healWaveDynamic, x, y, 360f, stoneBlue)
        Call.effectReliable(Fx.dynamicWave, x, y, STONE_SHOCK_RADIUS, stoneBlue)
        Call.effectReliable(Fx.pointShockwave, x, y, STONE_SHOCK_RADIUS, stoneCoreWhite)
        Call.soundAt(Sounds.explosionReactor2, x, y, 1f, 0.7f)
        Call.soundAt(Sounds.explosionArtilleryShockBig, x, y, 1f, 0.72f)
        nextVisualTick = now
        nextRingTick = now
        nextCoreTick = now
        nextHaloTick = now
    }

    // 第一幕逐拍熔岩焦燃与错峰轰鸣（仅视觉与音效，零额外伤害）。
    cue(1, e, 7.0) {
        Call.effect(Fx.coreExplosion, x, y, 0f, stoneBlue)
        Call.effect(Fx.reactorExplosion, x, y, 0f, stoneAmber)
        ringFx(Fx.blastExplosion, 6, STONE_RADIUS * 0.18f, 0f, stoneMolten)
    }
    cue(2, e, 8.0) {
        Call.soundAt(Sounds.explosionTitan, x, y, 1f, 0.78f)
    }
    cue(3, e, 9.0) {
        ringFx(Fx.titanExplosionSmall, 8, STONE_RADIUS * 0.35f, 18f, stoneMolten)
        ringFx(Fx.scatheLightSmall, 8, STONE_RADIUS * 0.48f, 22.5f, stoneCoreWhite)
        ringFx(Fx.melting, 8, STONE_RADIUS * 0.45f, 22.5f, stoneAmber)
    }
    cue(4, e, 12.0) {
        Call.effect(Fx.dynamicWave, x, y, STONE_SHOCK_RADIUS * 0.95f, stonePlasma)
        ringFx(Fx.scatheExplosionSmall, 8, STONE_RADIUS * 0.72f, 22.5f, stoneBlue)
        ringFx(Fx.flakExplosionBig, 6, STONE_RADIUS * 0.68f, 0f, stoneMolten)
    }
    cue(5, e, 14.0) {
        Call.soundAt(Sounds.shockwaveTower, x, y, 0.9f, 0.65f)
        Call.soundAt(Sounds.explosionCore, x, y, 0.95f, 0.72f)
        ringFx(Fx.magmasmoke, 12, STONE_RADIUS * 0.62f, 7f, stoneMolten)
        ringFx(Fx.titanExplosionFrag, 8, STONE_RADIUS * 0.82f, 30f, stoneAmber)
    }
    cue(6, e, 18.0) {
        ringFx(Fx.scatheLightSmall, 12, STONE_RADIUS * 0.96f, 15f, stoneCoreWhite)
        ringFx(Fx.hitFlamePlasma, 12, STONE_RADIUS * 0.86f, 15f, stoneCoreWhite)
    }
    cue(7, e, 22.0) {
        ringFx(Fx.titanExplosionSmall, 10, STONE_RADIUS * 1.15f, 0f, stonePlasma)
        ringFx(Fx.fireSmoke, 14, STONE_RADIUS * 1.12f, 0f, stoneMolten)
        ringFx(Fx.burning, 8, STONE_RADIUS * 1.16f, 22.5f, stoneAmber)
    }
    cue(8, e, 24.0) {
        removeSingleMarker(killRingId)
        killRingId = -1
        perimeterId = mark(stoneRing(x, y, STONE_RADIUS, 1.6f, stoneColorAlpha(stoneBlue, 0.60f), Layer.flyingUnit + 2.4f, 120, minimap = 1))
        arcAId = mark(stoneRing(x, y, STONE_RADIUS, 3f, stoneColorAlpha(stonePlasma, 0.85f), Layer.flyingUnit + 2.5f, 96).apply {
            startAngle = 0f
            endAngle = 38f
        })
        arcBId = mark(stoneRing(x, y, STONE_RADIUS, 3f, stoneColorAlpha(stonePlasma, 0.85f), Layer.flyingUnit + 2.5f, 96).apply {
            startAngle = 0f
            endAngle = 26f
        })
    }
    cue(9, e, 26.0) {
        Call.soundAt(Sounds.explosionReactor, x, y, 0.85f, 0.65f)
    }
    cue(10, e, 36.0) {
        removeSingleMarker(machRingId)
        machRingId = -1
        for (i in 0 until 3) {
            waveIds[i] = mark(stoneRing(x, y, 32f, 8.5f, stoneColorAlpha(stoneCoreWhite, 0f), Layer.flyingUnit + 2.6f, 112))
            waveInward[i] = false
            waveFlipE[i] = 0.0
            waveLastU[i] = 0f
        }
        moltenRimId = mark(stoneRing(x, y, 215f, 5.5f, stoneColorAlpha(stoneMolten, 0.72f), Layer.flyingUnit + 2.2f, 64))
    }
    cue(11, e, 60.0) {
        updateMarker(lightMarkerId, LMarkerControl.color, stoneBlue.toDoubleBits())
    }

    fun riseBeam(id: Int, maxTiles: Float, a: Double, b: Double) {
        if (id < 0 || e < a) return
        val h = (maxTiles * Vars.tilesize * stoneEaseOut(stoneWin(e, a, b), 4f)).coerceAtLeast(8f)
        updateMarker(id, LMarkerControl.endPos, x / 8.0, (y + h) / 8.0)
    }

    // 保证光柱五层在 e27 到达完整目标高度（即使帧间隔跳过中间 tick）。
    cue(26, e, 27.0) {
        riseBeam(beamFilamentId, 150f, 6.0, 12.0)
        riseBeam(beamCoreId, 115f, 6.0, 15.0)
        riseBeam(beamMidId, 78f, 7.0, 19.0)
        riseBeam(beamOuterId, 46f, 8.0, 23.0)
        riseBeam(beamHaloId, 24f, 9.0, 27.0)
    }

    if (e < 36.0) {
        // 第一幕光柱向上喷发（e6..14 每 tick，e14..27 每 2 tick）。
        if (e < 27.0 && now >= nextVisualTick) {
            nextVisualTick = now + if (e < 14.0) 1.0 else 2.0
            riseBeam(beamFilamentId, 150f, 6.0, 12.0)
            riseBeam(beamCoreId, 115f, 6.0, 15.0)
            riseBeam(beamMidId, 78f, 7.0, 19.0)
            riseBeam(beamOuterId, 46f, 8.0, 23.0)
            riseBeam(beamHaloId, 24f, 9.0, 27.0)
        }
        // 马赫冲击环与 40 格边界环扩散（每 2 tick）。
        if (now >= nextRingTick) {
            nextRingTick = now + 2.0
            if (machRingId >= 0) {
                val mp = stoneWin(e, 6.0, 36.0)
                val mr = 16f + 584f * stoneEaseOut(mp, 3f)
                val ms = 12f * (1f - mp) + 1.2f
                val ma = Mathf.pow(1f - mp, 0.8f)
                updateMarker(machRingId, LMarkerControl.radius, mr.toDouble())
                updateMarker(machRingId, LMarkerControl.stroke, ms.toDouble())
                updateMarker(machRingId, LMarkerControl.color, stoneColorAlpha(stoneCoreWhite, ma).toDoubleBits())
            }
            if (killRingId >= 0) {
                val kq = stoneWin(e, 6.0, 24.0)
                val kr = 16f + 304f * stoneEaseOut(kq, 2.4f)
                val ks = 7f - 5f * kq
                val kc = stonePlasma.cpy().lerp(stoneBlue, kq)
                updateMarker(killRingId, LMarkerControl.radius, kr.toDouble())
                updateMarker(killRingId, LMarkerControl.stroke, ks.toDouble())
                updateMarker(killRingId, LMarkerControl.color, kc.toDoubleBits())
            }
        }
        // 核心光盘衰减、光柱宽幅回落、光源过渡（每 3 tick）。
        if (now >= nextCoreTick) {
            nextCoreTick = now + 3.0
            val cp = stoneWin(e, 6.0, 36.0)
            updateMarker(coreHotId, LMarkerControl.radius, (176f - 24f * cp).toDouble())
            updateMarker(coreHotId, LMarkerControl.color, stoneColorAlpha(Color.white, 0.98f - 0.04f * cp).toDoubleBits())
            updateMarker(coreBloomId, LMarkerControl.radius, (280f - 20f * cp).toDouble())
            updateMarker(coreBloomId, LMarkerControl.color, stoneColorAlpha(stoneCoreWhite, 0.82f - 0.10f * cp).toDoubleBits())
            updateMarker(coreHaloId, LMarkerControl.radius, (342f - 16f * cp).toDouble())
            updateMarker(coreHaloId, LMarkerControl.color, stoneColorAlpha(stoneBlinding, 0.86f - 0.10f * cp).toDoubleBits())
            updateMarker(outerAuraId, LMarkerControl.radius, (412f - 24f * cp).toDouble())
            updateMarker(outerAuraId, LMarkerControl.color, stoneColorAlpha(stoneBlinding, 0.44f - 0.10f * cp).toDoubleBits())
            updateMarker(outerHazeId, LMarkerControl.radius, (472f - 24f * cp).toDouble())
            updateMarker(outerHazeId, LMarkerControl.color, stoneColorAlpha(stonePlasma, 0.36f - 0.08f * cp).toDoubleBits())

            val sp = stoneWin(e, 6.0, 30.0)
            updateMarker(beamCoreId, LMarkerControl.stroke, (18f - 8f * sp).toDouble())
            updateMarker(beamMidId, LMarkerControl.stroke, (40f - 10f * sp).toDouble())
            updateMarker(beamOuterId, LMarkerControl.stroke, (72f - 18f * sp).toDouble())
            updateMarker(beamHaloId, LMarkerControl.stroke, (96f - 16f * sp).toDouble())
            updateMarker(beamFilamentId, LMarkerControl.stroke, (4f - 1f * sp).toDouble())

            val lp = stoneWin(e, 6.0, 60.0)
            updateMarker(lightMarkerId, LMarkerControl.radius, (130f - 48f * lp).toDouble())
            val lc = Color.white.cpy().lerp(stoneBlue, lp)
            updateMarker(lightMarkerId, LMarkerControl.color, lc.toDoubleBits())
        }
        return
    }

    if (e < 585.0) {
        // 第二幕：3 道粗实错峰外涌波纹环，扫过 40 格伤害圈并溢出至 50 格（400px）。
        if (now >= nextRingTick) {
            nextRingTick = now + 3.0
            for (i in 0 until 3) {
                val id = waveIds[i]
                if (id < 0) continue
                val u = (((e - 36.0) + i * 20.0) % 60.0).toFloat() / 60f
                waveLastU[i] = u
                val r = 32f + 416f * stoneEaseOut(u, 1.55f)
                val stroke = 8.5f * (1f - u) + 1.8f
                val a = 0.78f * Mathf.pow(1f - u, 1.1f) * (u / 0.06f).coerceAtMost(1f)
                val col = when {
                    u < 0.45f -> stoneCoreWhite.cpy().lerp(stoneBlue, u / 0.45f)
                    else -> stoneBlue.cpy().lerp(stoneAmber, (u - 0.45f) / 0.55f * 0.5f)
                }
                col.a = a.coerceIn(0f, 1f)
                updateMarker(id, LMarkerControl.radius, r.toDouble())
                updateMarker(id, LMarkerControl.stroke, stroke.toDouble())
                updateMarker(id, LMarkerControl.color, col.toDoubleBits())
            }
        }
        // 第二幕：每 4 tick 一层覆盖 14~53 格（穿出伤害圈并在外圈柔光带闪烁）的高密度炽亮爆炸/等离子/熔岩壳层。
        val j = ((e - 36.0) / 4.0).toInt()
        if (j > shellStep) {
            shellStep = j
            val s = j % 5
            val r = STONE_RADIUS * when (s) {
                0 -> 0.35f
                1 -> 0.62f
                2 -> 0.90f
                3 -> 1.12f
                else -> 1.32f
            }
            val n = when (s) {
                0 -> 6
                1, 2 -> 8
                else -> 10
            }
            val off = ((j * 17) % 360).toFloat()
            when (s) {
                0 -> {
                    ringFx(Fx.scatheLightSmall, n, r, off, stoneCoreWhite)
                    ringFx(Fx.titanExplosionSmall, n, r, off + 30f, stonePlasma)
                    ringFx(Fx.hitFlamePlasma, n, r, off, stoneCoreWhite)
                }
                1 -> {
                    ringFx(Fx.scatheExplosionSmall, n, r, off, stoneBlue)
                    ringFx(Fx.titanLightSmall, n, r, off + 22f, stoneCoreWhite)
                    ringFx(Fx.blastExplosion, n / 2, r, off + 11f, stoneMolten)
                }
                2 -> {
                    ringFx(Fx.titanExplosionFrag, n, r, off, stoneAmber)
                    ringFx(Fx.scatheLightSmall, n, r, off + 22f, stonePlasma)
                    ringFx(Fx.hitLaserBlast, n, r, off, stoneCoreWhite)
                    ringFx(Fx.circleColorSpark, n / 2, r, off + 15f, stoneBlue)
                }
                3 -> {
                    ringFx(Fx.flakExplosionBig, n / 2, r, off, stoneMolten)
                    ringFx(Fx.scatheLightSmall, n, r, off + 18f, stoneBlue)
                    ringFx(Fx.hitFlamePlasma, n, r, off, stoneCoreWhite)
                    ringFx(Fx.magmasmoke, n / 2, r, off + 9f, stoneMolten)
                }
                else -> {
                    ringFx(Fx.bigShockwave, n / 2, r, off, stonePlasma)
                    ringFx(Fx.scatheLightSmall, n, r, off + 18f, stoneCoreWhite)
                    ringFx(Fx.colorSparkBig, n, r, off, stoneBlue)
                    ringFx(Fx.fireSmoke, n / 2, r, off + 12f, stoneMolten)
                    ringFx(Fx.vapor, n / 2, r, off + 24f, stonePlasma)
                }
            }
        }
        // 第二幕：大尺度核心光场呼吸、熔岩热环、双弧旋转、光柱脉动、光源呼吸（每 6 tick）。
        if (now >= nextCoreTick) {
            nextCoreTick = now + 6.0
            val ef = e.toFloat()
            val b = 0.5f + 0.5f * Mathf.sin(ef * 0.21f)
            updateMarker(coreHotId, LMarkerControl.radius, (144f + 16f * b).toDouble())
            updateMarker(coreHotId, LMarkerControl.color, stoneColorAlpha(Color.white, 0.92f + 0.06f * b).toDoubleBits())
            updateMarker(coreBloomId, LMarkerControl.radius, (250f + 18f * b).toDouble())
            updateMarker(coreBloomId, LMarkerControl.color, stoneColorAlpha(stoneCoreWhite, 0.66f + 0.14f * b).toDoubleBits())

            val mPhase = 0.5f + 0.5f * Mathf.sin(ef * 0.45f)
            val mCol = stoneMolten.cpy().lerp(stoneDanger, mPhase)
            mCol.a = 0.64f + 0.20f * mPhase
            updateMarker(moltenRimId, LMarkerControl.radius, (215f + 25f * mPhase).toDouble())
            updateMarker(moltenRimId, LMarkerControl.color, mCol.toDoubleBits())

            updateMarker(arcAId, LMarkerControl.rotation, (e * 1.6) % 360.0)
            updateMarker(arcBId, LMarkerControl.rotation, (((180.0 - e * 1.1) % 360.0) + 360.0) % 360.0)

            val flicker = 1f + 0.14f * Mathf.sin(ef * 0.42f) + 0.06f * Mathf.sin(ef * 1.37f)
            updateMarker(beamCoreId, LMarkerControl.stroke, (10f * flicker).toDouble())
            updateMarker(beamMidId, LMarkerControl.stroke, (30f * flicker).toDouble())
            updateMarker(beamOuterId, LMarkerControl.stroke, (54f * flicker).toDouble())
            val tipH = (150f + 8f * Mathf.sin(ef * 0.09f)) * Vars.tilesize
            updateMarker(beamFilamentId, LMarkerControl.endPos, x / 8.0, (y + tipH) / 8.0)

            if (e < 60.0) {
                val lp = stoneWin(e, 6.0, 60.0)
                updateMarker(lightMarkerId, LMarkerControl.radius, (130f - 48f * lp).toDouble())
                updateMarker(lightMarkerId, LMarkerControl.color, Color.white.cpy().lerp(stoneBlue, lp).toDoubleBits())
            } else {
                updateMarker(lightMarkerId, LMarkerControl.radius, (76f + 14f * Mathf.sin(ef * 0.25f)).toDouble())
            }
        }
        // 外层铺满与溢出光场 + 4 盏环绕动态光源慢旋呼吸（每 12 tick）。
        if (now >= nextHaloTick) {
            nextHaloTick = now + 12.0
            val ef = e.toFloat()
            val b = 0.5f + 0.5f * Mathf.sin(ef * 0.19f)
            updateMarker(coreHaloId, LMarkerControl.radius, (320f + 14f * b).toDouble())
            updateMarker(coreHaloId, LMarkerControl.color, stoneColorAlpha(stoneBlinding, 0.72f + 0.10f * b).toDoubleBits())
            updateMarker(outerAuraId, LMarkerControl.radius, (376f + 16f * Mathf.sin(ef * 0.14f)).toDouble())
            updateMarker(outerAuraId, LMarkerControl.color, stoneColorAlpha(stoneBlinding, 0.28f + 0.08f * b).toDoubleBits())
            updateMarker(outerHazeId, LMarkerControl.radius, (438f + 18f * Mathf.sin(ef * 0.11f)).toDouble())
            updateMarker(outerHazeId, LMarkerControl.color, stoneColorAlpha(stonePlasma, 0.24f + 0.06f * b).toDoubleBits())
            val baseAng = ef * 0.45f
            val orbitR = 26f * Vars.tilesize
            val lightR = 34f + 8f * b
            for (i in 0 until 4) {
                val lid = ringLightIds[i]
                if (lid < 0) continue
                val ang = baseAng + i * 90f
                val lx = x + Mathf.cosDeg(ang) * orbitR
                val ly = y + Mathf.sinDeg(ang) * orbitR
                updateMarker(lid, LMarkerControl.pos, lx / 8.0, ly / 8.0)
                updateMarker(lid, LMarkerControl.radius, lightR.toDouble())
            }
        }
        return
    }

    // 第三幕 e585..684：全面向内回收坍缩（波纹反转 + 周界收缩 + 光柱回落 + 核心压缩 + 吸入粒子）。
    val p = stoneWin(e, 585.0, 684.0)
    cue(12, e, 588.0) { Call.effect(Fx.lightningCharge, x, y, 0f, stoneBlue) }
    cue(13, e, 604.0) { Call.effect(Fx.greenLaserCharge, x, y, 0f, stoneBlue) }
    cue(14, e, 612.0) { Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite) }
    cue(15, e, 624.0) { Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite) }
    cue(16, e, 630.0) { Call.effect(Fx.lightningCharge, x, y, 0f, stoneCoreWhite) }
    cue(17, e, 636.0) { Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite) }
    cue(18, e, 644.0) { Call.effect(Fx.greenLaserChargeSmall, x, y, 0f, stoneCoreWhite) }
    cue(19, e, 648.0) { Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite) }
    cue(20, e, 656.0) { Call.effect(Fx.lightningCharge, x, y, 0f, stoneCoreWhite) }
    cue(21, e, 660.0) { Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite) }
    cue(22, e, 672.0) { Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite) }

    // 波纹环在下一次回绕时无缝翻转为向内坍缩，e678 全部移除。
    if (e >= 678.0) {
        for (i in 0 until 3) {
            if (waveIds[i] >= 0) {
                removeSingleMarker(waveIds[i])
                waveIds[i] = -1
            }
        }
    } else if (now >= nextRingTick) {
        nextRingTick = now + 3.0
        for (i in 0 until 3) {
            val id = waveIds[i]
            if (id < 0) continue
            if (!waveInward[i]) {
                val outU = (((e - 36.0) + i * 20.0) % 60.0).toFloat() / 60f
                if (outU < waveLastU[i]) {
                    waveInward[i] = true
                    waveFlipE[i] = e
                } else {
                    waveLastU[i] = outU
                    val r = 32f + 416f * stoneEaseOut(outU, 1.55f)
                    val stroke = 8.5f * (1f - outU) + 1.8f
                    val a = 0.78f * Mathf.pow(1f - outU, 1.1f) * (outU / 0.06f).coerceAtMost(1f)
                    val col = stoneCoreWhite.cpy().lerp(stoneBlue, outU)
                    col.a = a.coerceIn(0f, 1f)
                    updateMarker(id, LMarkerControl.radius, r.toDouble())
                    updateMarker(id, LMarkerControl.stroke, stroke.toDouble())
                    updateMarker(id, LMarkerControl.color, col.toDoubleBits())
                }
            }
            if (waveInward[i]) {
                val u = (((e - waveFlipE[i]) % 36.0) / 36.0).toFloat().coerceIn(0f, 1f)
                val r = 8f + 440f * (1f - stoneEaseIn(u, 1.8f))
                val stroke = 2.0f + 6.5f * u
                val a = (0.20f + 0.75f * u) * ((1f - u) / 0.05f).coerceAtMost(1f)
                val col = stoneDeepBlue.cpy().lerp(stoneCoreWhite, u)
                col.a = a.coerceIn(0f, 1f)
                updateMarker(id, LMarkerControl.radius, r.toDouble())
                updateMarker(id, LMarkerControl.stroke, stroke.toDouble())
                updateMarker(id, LMarkerControl.color, col.toDoubleBits())
            }
        }
    }

    // 5 层光柱按错开的时间窗逐层回落，回到底部立即移除（杜绝零长度方块）。
    if (now >= nextVisualTick) {
        nextVisualTick = now + if (e >= 660.0) 1.0 else 3.0
        fun retractBeam(id: Int, maxTiles: Float, baseStroke: Float, a: Double, b: Double): Int {
            if (id < 0 || e < a) return id
            val q = stoneWin(e, a, b)
            if (q >= 1f) {
                removeSingleMarker(id)
                return -1
            }
            val h = (maxTiles * Vars.tilesize * (1f - stoneEaseIn(q, 2.2f))).coerceAtLeast(4f)
            updateMarker(id, LMarkerControl.endPos, x / 8.0, (y + h) / 8.0)
            updateMarker(id, LMarkerControl.stroke, (baseStroke * (1f - 0.6f * q)).toDouble())
            return id
        }
        beamHaloId = retractBeam(beamHaloId, 24f, 80f, 585.0, 615.0)
        beamOuterId = retractBeam(beamOuterId, 46f, 54f, 590.0, 632.0)
        beamMidId = retractBeam(beamMidId, 78f, 30f, 598.0, 654.0)
        beamCoreId = retractBeam(beamCoreId, 115f, 10f, 606.0, 676.0)
        beamFilamentId = retractBeam(beamFilamentId, 150f, 3f, 612.0, 684.0)
        if (columnLightId >= 0) {
            if (e >= 640.0) {
                removeSingleMarker(columnLightId)
                columnLightId = -1
            } else {
                val mq = stoneWin(e, 598.0, 654.0)
                val mh = 78f * Vars.tilesize * (1f - stoneEaseIn(mq, 2.2f))
                updateMarker(columnLightId, LMarkerControl.pos, x / 8.0, (y + mh * 0.5f) / 8.0)
            }
        }
    }

    // 周界收缩、双弧加速收拢、核心压缩成炽白点、光源坍缩（每 3 tick）。
    if (now >= nextCoreTick) {
        nextCoreTick = now + 3.0
        val perimR = 4f + 316f * (1f - stoneEaseIn(p, 2.6f))
        val perimCol = stoneBlue.cpy().lerp(stoneCoreWhite, p)
        perimCol.a = 0.60f + 0.40f * p
        updateMarker(perimeterId, LMarkerControl.radius, perimR.toDouble())
        updateMarker(perimeterId, LMarkerControl.stroke, (1.6f + 3.4f * p).toDouble())
        updateMarker(perimeterId, LMarkerControl.color, perimCol.toDoubleBits())
        if (p >= 0.85f) {
            removeSingleMarker(arcAId); arcAId = -1
            removeSingleMarker(arcBId); arcBId = -1
        } else {
            val dt = e - 585.0
            val thetaA = (585.0 * 1.6 + dt * 1.6 * (1.0 + 2.0 * p)) % 360.0
            val thetaB = (((180.0 - 585.0 * 1.1 - dt * 1.1 * (1.0 + 2.0 * p)) % 360.0) + 360.0) % 360.0
            updateMarker(arcAId, LMarkerControl.radius, perimR.toDouble())
            updateMarker(arcAId, LMarkerControl.rotation, thetaA)
            updateMarker(arcBId, LMarkerControl.radius, perimR.toDouble())
            updateMarker(arcBId, LMarkerControl.rotation, thetaB)
        }

        val hotR = 8f + 144f * (1f - stoneEaseIn(p, 1.5f))
        updateMarker(coreHotId, LMarkerControl.radius, hotR.toDouble())
        updateMarker(coreHotId, LMarkerControl.color, Color.white.toDoubleBits())
        val bloomR = 4f + 252f * (1f - stoneEaseIn(p, 1.6f))
        updateMarker(coreBloomId, LMarkerControl.radius, bloomR.toDouble())
        updateMarker(coreBloomId, LMarkerControl.color, stoneColorAlpha(stoneCoreWhite, 0.72f * (1f - 0.3f * p)).toDoubleBits())
        if (coreHaloId >= 0) {
            if (p >= 0.85f) {
                removeSingleMarker(coreHaloId)
                coreHaloId = -1
            } else {
                val hp = (p / 0.85f).coerceIn(0f, 1f)
                updateMarker(coreHaloId, LMarkerControl.radius, (4f + 324f * (1f - stoneEaseIn(hp, 1.8f))).toDouble())
                updateMarker(coreHaloId, LMarkerControl.color, stoneColorAlpha(stoneBlinding, 0.76f * (1f - hp * 0.65f)).toDoubleBits())
            }
        }
        if (outerAuraId >= 0) {
            if (p >= 0.80f) {
                removeSingleMarker(outerAuraId)
                outerAuraId = -1
            } else {
                val ap = (p / 0.80f).coerceIn(0f, 1f)
                updateMarker(outerAuraId, LMarkerControl.radius, (4f + 380f * (1f - stoneEaseIn(ap, 1.9f))).toDouble())
                updateMarker(outerAuraId, LMarkerControl.color, stoneColorAlpha(stoneBlinding, 0.34f * (1f - ap)).toDoubleBits())
            }
        }
        if (outerHazeId >= 0) {
            if (p >= 0.76f) {
                removeSingleMarker(outerHazeId)
                outerHazeId = -1
            } else {
                val zp = (p / 0.76f).coerceIn(0f, 1f)
                updateMarker(outerHazeId, LMarkerControl.radius, (4f + 444f * (1f - stoneEaseIn(zp, 2.0f))).toDouble())
                updateMarker(outerHazeId, LMarkerControl.color, stoneColorAlpha(stonePlasma, 0.28f * (1f - zp)).toDoubleBits())
            }
        }
        if (moltenRimId >= 0) {
            if (e >= 670.0) {
                removeSingleMarker(moltenRimId)
                moltenRimId = -1
            } else {
                val mp = stoneWin(e, 585.0, 670.0)
                val mc = stoneMolten.cpy().lerp(Color.white, mp)
                mc.a = 0.62f * (1f - mp * 0.3f)
                updateMarker(moltenRimId, LMarkerControl.radius, (4f + 216f * (1f - stoneEaseIn(mp, 1.7f))).toDouble())
                updateMarker(moltenRimId, LMarkerControl.color, mc.toDoubleBits())
            }
        }
        val orbitPullR = 26f * Vars.tilesize * (1f - stoneEaseIn(p, 1.8f))
        val ringLightR = 2f + 34f * (1f - stoneEaseIn(p, 1.8f))
        val pullBaseAng = (e.toFloat() * 0.45f) + 60f * p
        for (i in 0 until 4) {
            val lid = ringLightIds[i]
            if (lid < 0) continue
            if (p >= 0.88f) {
                removeSingleMarker(lid)
                ringLightIds[i] = -1
            } else {
                val ang = pullBaseAng + i * 90f
                val lx = x + Mathf.cosDeg(ang) * orbitPullR
                val ly = y + Mathf.sinDeg(ang) * orbitPullR
                updateMarker(lid, LMarkerControl.pos, lx / 8.0, ly / 8.0)
                updateMarker(lid, LMarkerControl.radius, ringLightR.toDouble())
            }
        }

        val lightR = 4f + 80f * (1f - stoneEaseIn(p, 1.8f))
        val lightCol = stoneBlue.cpy().lerp(Color.white, p)
        updateMarker(lightMarkerId, LMarkerControl.radius, lightR.toDouble())
        updateMarker(lightMarkerId, LMarkerControl.color, lightCol.toDoubleBits())
    }

    // 反向壳层：由外（46 格）向内（6 格）步进，火花与光束向爆心收缩。
    if (e < 672.0) {
        val j = ((e - 36.0) / 6.0).toInt()
        if (j > shellStep) {
            shellStep = j
            val s = 3 - (j % 4)
            val r = when (s) {
                3 -> 46f * Vars.tilesize
                2 -> 32f * Vars.tilesize
                1 -> 18f * Vars.tilesize
                else -> 6f * Vars.tilesize
            }
            val off = ((j * 15) % 360).toFloat()
            ringFx(Fx.scatheLightSmall, 8, r, off, stoneCoreWhite, inward = true)
            if (s >= 2) {
                ringFx(Fx.colorSparkBig, 8, r, off + 22f, stonePlasma, inward = true)
            } else {
                ringFx(Fx.hitEmpSpark, 8, r, off + 22f, stoneCoreWhite, inward = true)
            }
            val spikeR = when (s) {
                3 -> 380f
                2 -> 240f
                1 -> 120f
                else -> 40f
            }
            Call.effect(Fx.dynamicSpikes, x, y, spikeR, stonePlasma)
        }
    }

    // 向内吸入气雾流（每 12 tick）。
    if (now >= nextHaloTick) {
        nextHaloTick = now + 12.0
        ringFx(Fx.vapor, 8, (STONE_RADIUS * (1f - p)).coerceAtLeast(12f), 0f, stoneBlue, inward = true)
    }
}

private fun StoneBurner.update(now: Double): Boolean {
    if (phase == StonePhase.BURNING) {
        val elapsed = (now - phaseStartTick).coerceAtLeast(0.0)
        updateBurningVisuals(now, elapsed)

        if (now < nextTick) return true
        nextTick += STONE_PULSE_TICKS
        strike(initial = false)
        // 脉冲 1..19 处于外涌燃烧期；脉冲 20..23 处于第三幕向内回缩期，仅结算伤害不再发外扩特效。
        if (pulses < 19) {
            Call.effect(Fx.dynamicWave, x, y, STONE_RADIUS * 1.22f, stoneBlue)
            Call.effect(Fx.pointShockwave, x, y, STONE_RADIUS * 1.08f, stoneCoreWhite)
            Call.effect(Fx.healWaveDynamic, x, y, STONE_RADIUS * 0.95f, stonePlasma)
            Call.effect(Fx.dynamicSpikes, x, y, STONE_RADIUS * 1.18f, stoneCoreWhite)
            Call.effect(Fx.scatheLight, x, y, 0f, stoneCoreWhite)
            Call.effect(Fx.scatheSlash, x, y, Random.nextFloat() * 180f, stonePlasma)
            Call.effect(Fx.upgradeCoreBloom, x, y, 0f, stoneBlue)
            ringFx(Fx.heatReactorSmoke, 3, STONE_RADIUS * 0.18f, Random.nextFloat() * 360f, stoneBlue)
            Call.effect(Fx.magmasmoke, x, y, 0f, stoneMolten)
            if (pulses % 2 == 0) {
                Call.soundAt(Sounds.shockwaveTower, x, y, 0.35f, 0.9f + Random.nextFloat() * 0.2f)
            }
        }
        if (++pulses < STONE_PULSES) return true
        return false
    }
    if (!owner.isAdded || owner.con == null || owner.team() != team || PlayerData[owner].id != uid) return false
    if (phase == StonePhase.INBOUND) {
        val remaining = (nextTick - now).coerceAtLeast(0.0)
        val progress = (1.0 - remaining / STONE_DELIVERY_TICKS).toFloat().coerceIn(0f, 1f)
        if (now >= nextVisualTick) {
            nextVisualTick = now + 6.0
            val reticleRadius = (12f - 10f * progress) * Vars.tilesize
            updateMarker(reticleMarkerId, LMarkerControl.radius, reticleRadius.toDouble())
            updateMarker(reticleMarkerId, LMarkerControl.rotation, (progress * 360f).toDouble())
            updateMarker(arcMarkerId, LMarkerControl.arc, 0.0, (360f * (1f - progress)).toDouble())
            val pulseRadius = 12f + 6f * (0.5f + 0.5f * Mathf.sin(now.toFloat() * 0.25f))
            updateMarker(lightMarkerId, LMarkerControl.radius, pulseRadius.toDouble())
            if (Mathf.floor(now.toFloat()) % 90 < 6) {
                Call.effect(Fx.dynamicWave, x, y, 10f * Vars.tilesize, stoneBlue)
                Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneCoreWhite)
            }
        }
        if (!finalDropCuePlayed && remaining <= 65.0) {
            finalDropCuePlayed = true
            Call.effect(Fx.greenLaserCharge, x, y, 0f, stoneBlue)
            updateMarker(beamOuterId, LMarkerControl.stroke, 14.0)
            updateMarker(beamCoreId, LMarkerControl.stroke, 4.5)
        }
        if (now >= nextTick) {
            putDown()
            Call.effect(Fx.podLandDust, x, y, 0f, stoneCoreWhite)
            Call.effect(Fx.coreLandDust, x, y, 0f, stoneBlue)
            Call.effect(Fx.dynamicWave, x, y, 14f * Vars.tilesize, stoneCoreWhite)
            Call.soundAt(Sounds.coreLand, x, y, 0.95f, 0.9f)
            Call.soundAt(Sounds.unitCreateBig, x, y, 0.9f, 0.9f)
            owner.sendMessage("[cyan]BOM-30 战略箱已空降至 $location[white]！靠近 3 格内使用 /skill 石焚器 拾取或就地武装。")
        }
    }
    if (phase == StonePhase.ARMED && now >= nextVisualTick) {
        nextVisualTick = now + 6.0
        val elapsed = (now - phaseStartTick).toFloat()
        updateMarker(reticleMarkerId, LMarkerControl.rotation, ((elapsed * 1.4f) % 360f).toDouble())
        updateMarker(arcAId, LMarkerControl.rotation, ((elapsed * 1.3f) % 360f).toDouble())
        updateMarker(arcBId, LMarkerControl.rotation, ((((180f - elapsed * 0.9f) % 360f) + 360f) % 360f).toDouble())
        val pulse = 15f + 6f * (0.5f + 0.5f * Mathf.sin(elapsed * 0.22f))
        updateMarker(lightMarkerId, LMarkerControl.radius, pulse.toDouble())
        if (Mathf.floor(elapsed) % 84 < 6) {
            Call.effect(Fx.shockwaveSmaller, x, y, 0f, stoneDanger)
            Call.effect(Fx.colorSparkBig, x, y, 0f, stoneDanger)
        }
    }
    if (!phase.carried && phase != StonePhase.ARMING) return true
    val unit = owner.unit()
    val canHandle = unit != null && unit.id == unitId && unit.isValid && !unit.dead && unit.tileOn() != null
    if (phase.carried) {
        if (!canHandle) {
            putDown()
            owner.sendMessage("[yellow]携行中断，石焚器已滚落至 $location——还好没把保险撞开。")
        } else {
            x = unit.x
            y = unit.y
            if (now >= nextLabelTick) {
                val label = if (phase == StonePhase.CARRIED_ARMED) "[scarlet]BOM-30 · 已武装（烫手！）" else "[cyan]BOM-30 携行中"
                Call.label(label, 0.8f, x, y + 24f)
                nextLabelTick = now + 90
            }
            if (now >= nextVisualTick) {
                nextVisualTick = now + 40.0
                Call.effect(Fx.colorSparkBig, x, y, 0f, if (phase == StonePhase.CARRIED_ARMED) stoneDanger else stoneBlue)
            }
            if (now >= nextTick) {
                // 短时续期，放下后自然消退，不清除单位原本的缴械或减速。
                unit.apply(StatusEffects.slow, 12f)
                unit.apply(StatusEffects.disarmed, 12f)
                nextTick = now + 6.0
            }
        }
    } else if (!canHandle || unit.dst(x, y) > STONE_INTERACT_RADIUS) {
        showPhase(StonePhase.GROUND)
        owner.sendMessage("[yellow]武装中止！请贴紧装置 3 格内重新输入激活码。")
    } else {
        if (now >= nextVisualTick) {
            nextVisualTick = now + 4.0
            val p = ((now - phaseStartTick) / STONE_ARM_TICKS).toFloat().coerceIn(0f, 1f)
            updateMarker(arcMarkerId, LMarkerControl.arc, 0.0, (360f * p).coerceAtLeast(1f).toDouble())
            updateMarker(reticleMarkerId, LMarkerControl.rotation, (p * 180f).toDouble())
            updateMarker(lightMarkerId, LMarkerControl.radius, (14f + 12f * p).toDouble())
            if (Mathf.floor((now - phaseStartTick).toFloat()) % 30 < 4) {
                Call.effect(Fx.lancerLaserCharge, x, y, 0f, stoneAmber)
            }
        }
        if (now >= nextTick) {
            showPhase(StonePhase.ARMED)
            Call.effect(Fx.shockwaveSmaller, x, y, 0f, stoneDanger)
            broadcast(
                "[scarlet]全员注意！{player.name}[white] 已在 $location 武装 BOM-30 石焚器！".with("player" to owner),
                quite = true
            )
            owner.sendMessage("[accent]保险已解除！快跑出安全距离，再用遥控器或 /skill 石焚器 引爆——向 MDT DO 致敬！")
        }
    }
    return true
}

private fun clearStoneBurners() {
    stoneBurners.values.forEach { it.clearMarkers() }
    stoneBurners.clear()
    stoneShockPushes.clear()
}

listen(EventType.Trigger.update) {
    if (stoneBurners.isEmpty() && stoneShockPushes.isEmpty()) return@listen
    if (Vars.state.gameOver || Vars.state.rules.pvp || Vars.state.rules.tags.getBool("@pureNoLevel3Skills")) {
        clearStoneBurners()
        return@listen
    }
    if (!Vars.state.isPlaying) return@listen
    val now = Vars.state.tick
    val devices = stoneBurners.values.iterator()
    while (devices.hasNext()) {
        val device = devices.next()
        if (!device.update(now)) {
            device.clearMarkers()
            devices.remove()
        }
    }
    updateStoneShockPushes()
}

listen<EventType.PlayerJoin> { event ->
    val con = event.player.con ?: return@listen
    stoneBurners.values.forEach { device ->
        device.markers.forEach { (id, marker) -> Call.createMarker(con, id, marker) }
    }
}
listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    stoneShockPushes.removeAll { push -> push.player === it.player }
    val device = stoneBurners[uuid] ?: return@listen
    if (device.owner === it.player && device.phase != StonePhase.BURNING) {
        stoneBurners.remove(uuid)
        device.clearMarkers()
    }
}
listen<EventType.WorldLoadEvent> { clearStoneBurners() }
listen<EventType.ResetEvent> { clearStoneBurners() }

private val antiArmorBarrageColor: Color = Color.valueOf("ffc22c")
private val ANTI_ARMOR_BARRAGE_RADIUS = 160f
private val ANTI_ARMOR_BARRAGE_DURATION_MILLIS = 30_000L
private val ANTI_ARMOR_BARRAGE_INTERVAL_MILLIS = 1_500L

private fun validAntiArmorTarget(
    target: mindustry.gen.Unit?,
    team: Team,
    x: Float,
    y: Float,
    radius: Float,
): Boolean {
    if (target == null || !target.isValid || target.dead) return false
    if (target.team == team || target.team == Team.derelict) return false
    return Mathf.dst(target.x, target.y, x, y) <= radius
}

private fun findAntiArmorTarget(
    team: Team,
    x: Float,
    y: Float,
    radius: Float,
    locked: mindustry.gen.Unit?,
): mindustry.gen.Unit? {
    if (validAntiArmorTarget(locked, team, x, y, radius)) return locked
    var best: mindustry.gen.Unit? = null
    var bestMaxHealth = -1f
    Groups.unit.forEach {
        if (validAntiArmorTarget(it, team, x, y, radius) && it.maxHealth > bestMaxHealth) {
            best = it
            bestMaxHealth = it.maxHealth
        }
    }
    return best
}

private fun showAntiArmorBarrageArea(x: Float, y: Float, radius: Float, label: String? = null) {
    Call.effect(Fx.dynamicWave, x, y, radius, antiArmorBarrageColor)
    if (label != null) Call.label(label, 2.2f, x, y)
}

private fun strikeAntiArmorTarget(team: Team, target: mindustry.gen.Unit) {
    val damage = target.maxHealth * 0.10f + 800f
    val x = target.x
    val y = target.y
    Call.effect(Fx.colorSparkBig, x, y, 1.5f, antiArmorBarrageColor)
    Call.effect(Fx.colorSparkBig, x, y, 1.5f, antiArmorBarrageColor)
    Call.effect(Fx.dynamicWave, x, y, 18f, antiArmorBarrageColor)
    Call.logicExplosion(team, x, y, 12f, 0f, true, true, false, true)
    target.damage(damage)
    Call.label("[orange]反装甲炮击\n[red]-${damage.roundToInt()}[white]", 1.15f, x, y)
}

private suspend fun runAntiArmorBarrage(team: Team, x: Float, y: Float) {
    showAntiArmorBarrageArea(x, y, ANTI_ARMOR_BARRAGE_RADIUS, "[acid]反装甲炮击[white]\n[yellow]锁定区域")
    repeat(4) {
        delay(180L)
        Call.effect(Fx.dynamicWave, x, y, ANTI_ARMOR_BARRAGE_RADIUS, antiArmorBarrageColor)
    }

    var locked: mindustry.gen.Unit? = null
    val endAt = System.currentTimeMillis() + ANTI_ARMOR_BARRAGE_DURATION_MILLIS
    while (System.currentTimeMillis() < endAt) {
        showAntiArmorBarrageArea(x, y, ANTI_ARMOR_BARRAGE_RADIUS)
        locked = findAntiArmorTarget(team, x, y, ANTI_ARMOR_BARRAGE_RADIUS, locked)
        locked?.takeIf { validAntiArmorTarget(it, team, x, y, ANTI_ARMOR_BARRAGE_RADIUS) }?.let {
            strikeAntiArmorTarget(team, it)
            if (!it.isValid || it.dead || it.health <= 0f) locked = null
        }
        delay(ANTI_ARMOR_BARRAGE_INTERVAL_MILLIS)
    }
    Call.label("[acid]反装甲炮击[white]\n[gray]炮击结束", 1.5f, x, y)
}

// 3级技能：不受 noskill 影响，但 PVP 禁用。
command("blitz", "3级技能：骇人空袭".with(), commands = SkillCommands) {
    aliases = listOf("骇人空袭")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        if (player.unit() == null) returnReply("[red]无法获取当前单位".with())
        spendOrAbort(player, 15, "blitz", "骇人空袭")
        val source = player.unit()!!
        val team = player.team()
        val target = clampedAimTarget(source, 360f)
        launch(Dispatchers.game) {
            team.rules().unitCrashDamageMultiplier *= 2f
            repeat(3) {
                spawnBlitzWave(player, 5, target)
                delay(200L)
            }
            delay(8_000L)
            team.rules().unitCrashDamageMultiplier /= 2f
        }
        broadcastSkill("骇人空袭")
    }
}

command("antiarmor", "3级技能：反装甲炮击".with(), commands = SkillCommands) {
    aliases = listOf("反装甲炮击", "反装甲集束炮击", "antiArmor", "antiArmorBarrage")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown(300_000))
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        val x = player.mouseX
        val y = player.mouseY
        spendOrAbort(player, 23, "antiarmor", "反装甲炮击")
        val team = player.team()
        val tileX = (x / Vars.tilesize).roundToInt()
        val tileY = (y / Vars.tilesize).roundToInt()
        launch(Dispatchers.game) {
            runAntiArmorBarrage(team, x, y)
        }
        broadcast(
            "[acid]{player.name}[white]呼叫了[acid]反装甲炮击[white]，坐标：[accent]{x}, {y}[white]，持续30秒！".with(
                "player" to player,
                "x" to tileX,
                "y" to tileY
            ),
            quite = true
        )
    }
}

command("pddCut", "3级技能：拼夕夕砍一刀".with(), commands = SkillCommands) {
    aliases = listOf("拼夕夕砍一刀", "砍一刀")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        spendOrAbort(player, 15, "pddCut", "拼夕夕砍一刀")
        damageAllUnits(0.9f)
        broadcastSkill("拼夕夕砍一刀")
    }
}

command("disaster", "3级技能：天灾".with(), commands = SkillCommands) {
    aliases = listOf("天灾")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        spendOrAbort(player, 15, "disaster", "天灾")
        val weather = randomWeather()
        Call.createWeather(weather, 1f, 120f * 60f, 0f, 0f)
        launch(Dispatchers.game) {
            repeat(12) {
                delay(10_000)
                damageAllUnits(0.05f)
            }
        }
        broadcastSkill("天灾")
    }
}

command("redLightGreenLight", "3级技能：123木头人".with(), commands = SkillCommands) {
    aliases = listOf("123木头人", "木头人")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        spendOrAbort(player, 15, "redLightGreenLight", "123木头人")
        Groups.unit.toList().forEach {
            it.apply(StatusEffects.disarmed, 5f * 60f)
            it.apply(StatusEffects.unmoving, 5f * 60f)
        }
        Groups.unit.toList().shuffled().take(10).forEach { it.kill() }
        broadcastSkill("123木头人")
    }
}

command("gaokao", "3级技能：参加高考".with(), commands = SkillCommands) {
    aliases = listOf("参加高考", "高考")
    attr(ClientOnly)
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        val uid = PlayerData[player].id
        val today = LocalDate.now().toString()
        val key = "skill.gaokao.$uid.lastDate"
        val alreadyTaken = withContext(Dispatchers.IO) { MdtStorage.getSetting(key) == today }
        if (alreadyTaken) {
            returnReply("[yellow]今天已经参加过高考了，明天再来吧。".with())
        }
        spendOrAbort(
            player, 30, "gaokao", "参加高考",
            requirePlaying = false,
            requireAliveUnit = false,
            requireSameTeam = false,
        )

        val score = Random.nextInt(0, 751)
        val reward = gaokaoReward(score)
        val granted = withContext(Dispatchers.IO) {
            MdtStorage.setSetting(key, today)
            if (score < 400) {
                with(trustPoint) { addTrustPoints(uid, -reward, "Skill:gaokao") }
                false
            } else {
                with(trustPoint) { addTrustPoints(uid, reward, "Skill:gaokao") }
                if (score >= 700) {
                    with(playerTitle) { grantTitle(uid, "gaokao_top", "[gold]高考状元", "高考技能奖励") }
                } else false
            }
        }
        if (score < 400) {
            broadcast(
                "[yellow]{player.name}[white]参加了高考并取得了[accent]{score}分[white]的傲人成绩！ta获得了：[gold]扣除{reward}MDC[white]的奖励！"
                    .with("player" to player, "score" to score, "reward" to reward),
                quite = true
            )
            return@skillBody
        }

        if (score >= 700) {
            broadcast(
                ("[yellow]{player.name}[white]参加了高考并取得了[accent]{score}分[white]的傲人成绩！" +
                        "ta获得了[gold]{reward}MDC[white]的奖励" +
                        (if (granted) "并取得了[gold][高考状元][white]称号！" else "并再次证明了[gold][高考状元][white]的实力！"))
                    .with("player" to player, "score" to score, "reward" to reward),
                quite = true
            )
        } else {
            broadcast(
                "[yellow]{player.name}[white]参加了高考并取得了[accent]{score}分[white]的成绩！ta获得了[gold]{reward}MDC[white]的奖励！"
                    .with("player" to player, "score" to score, "reward" to reward),
                quite = true
            )
        }
    }
}

command("firetruck", "3级技能：消防车".with(), commands = SkillCommands) {
    aliases = listOf("消防车")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown(300_000))
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        launch(Dispatchers.game) {
            repeat(6) {
                clearNearbyFires(player, 10)
                delay(1_000L)
            }
        }
        broadcastSkill("消防车")
    }
}

command("omg", "3级技能：omg".with(), commands = SkillCommands) {
    attr(ClientOnly)
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        if (!soundEffects.hasFixedSoundEffect("omg")) {
            returnReply("[red]未找到小音效 omg.ogg，请检查服务器 assets/sounds。".with())
        }
        spendOrAbort(
            player, 23, "omg", "omg",
            requirePlaying = false,
            requireAliveUnit = false,
            requireSameTeam = false,
        )
        val result = soundEffects.playFixedSoundEffect("omg", player.name, ignoreInterval = true)
        if (!result.startsWith("[green]")) player.sendMessage(result)
        broadcastSkill("omg")
    }
}

command("a", "3级技能：A！".with(), commands = SkillCommands) {
    aliases = listOf("A！", "a!")
    attr(ClientOnly)
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        if (!soundEffects.hasFixedSoundEffect("a")) {
            returnReply("[red]未找到小音效 a.ogg，请检查服务器 assets/sounds。".with())
        }
        spendOrAbort(
            player, 23, "a", "A！",
            requirePlaying = false,
            requireAliveUnit = false,
            requireSameTeam = false,
        )
        val result = soundEffects.playFixedSoundEffect("a", player.name, ignoreInterval = true)
        if (!result.startsWith("[green]")) player.sendMessage(result)
        broadcastSkill("A！")
    }
}

command("standarddefense", "3级技能：标准预制防线".with(), commands = SkillCommands) {
    aliases = listOf("标准预制防线", "标准防线", "standardDefense")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        prefabAreaError(player, -2..3, "标准预制防线")?.let { returnReply(it.with()) }
        // 出生点保护：防线会占位，盖在敌方出生点上会让敌人刷不出来。
        spawnOverlapError(player, -2..3, "标准预制防线")?.let { returnReply(it.with()) }
        spendOrAbort(player, 23, "standarddefense", "标准预制防线") {
            prefabAreaError(player, -2..3, "标准预制防线") ?: spawnOverlapError(player, -2..3, "标准预制防线")
        }
        launch(Dispatchers.game) { buildStandardPrefabDefense(player) }
        broadcastSkill("标准预制防线")
    }
}

command("ozonetank", "3级技能：臭氧罐罐！".with(), commands = SkillCommands) {
    aliases = listOf("臭氧罐罐！", "臭氧罐罐")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown(300_000))
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        val name = "臭氧罐罐！"
        val block = Blocks.reinforcedLiquidContainer
        val area = 0 until block.size
        fun placementError() = prefabAreaError(player, area, name) ?: spawnOverlapError(player, area, name)

        placementError()?.let { returnReply(it.with()) }
        spendOrAbort(player, 20, "ozonetank", name, extraError = ::placementError)
        val tile = player.unit().tileOn()!!
        tile.setNet(block, player.team(), 0)
        Call.setLiquid(tile.build, Liquids.ozone, block.liquidCapacity)
        Call.effect(Fx.placeBlock, tile.build.x, tile.build.y, block.size.toFloat(), block.mapColor)
        broadcastSkill(name)
    }
}

command("missileVolley", "3级技能：导弹齐射".with(), commands = SkillCommands) {
    aliases = listOf("导弹齐射", "导弹雨", "missilevolley")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        if (player.dead() || !player.unit().type.targetable) {
            returnReply("[red]当前单位无法使用导弹齐射；E星的 evoke/incite/emanate 三种核心机不可使用。".with())
        }
        val missileType = unitTypeByName("scathe-missile-surge")
            ?: returnReply("[red]未找到单位 scathe-missile-surge，无法释放导弹齐射".with())
        spendOrAbort(player, 15, "missilevolley", "导弹齐射") {
            if (player.unit()?.type?.targetable != true) "当前单位不支持导弹齐射" else null
        }
        spawnAround(missileType, player, 10, 24f) { it.rotation(Random.nextFloat() * 360f) }
        broadcastSkill("导弹齐射")
    }
}

command("supplyitem", "3级技能：物资补给".with(), commands = SkillCommands) {
    usage = "[物资英文名/本地名]"
    aliases = listOf("物资补给", "指定物资", "itemSupply", "supplyItem")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp)
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        if (arg.isEmpty()) {
            // 仅打开选单时不占用 skillBody 结算锁，避免选单点击回呼 /skill supplyitem 触发“技能正在结算”
            launch(Dispatchers.game) { openSupplyItemMenu(player) }
            CommandInfo.Return()
        }
        val itemText = arg.joinToString(" ")
        val item = resolveSupplyItem(itemText)
            ?: returnReply("[red]未找到物资：$itemText。请直接打开菜单选择当前可用物资。".with())
        if (player.team().core() == null) returnReply("[red]当前队伍没有核心，无法添加物资。".with())
        spendOrAbort(player, 15, "supplyitem", "物资补给") {
            if (player.team().core() == null) "当前队伍已没有核心" else null
        }
        val core = player.team().core()!!
        core.items.add(item, 100)
        player.sendMessage("[green]已为本队核心添加 ${item.emoji()} [white]${item.localizedName} [gold]x100[white]。")
        broadcastSkill("物资补给(${item.localizedName}x100)")
    }
}

command("randommaga", "3级技能：随机maga".with(), commands = SkillCommands) {
    aliases = listOf("随机maga", "随机mega", "随机载荷")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        val block = randomMegaPayloadBlock()
            ?: returnReply("[red]当前内容列表中没有有效建筑方块，无法召唤随机maga。".with())
        spendOrAbort(player, 30, "randommaga", "随机maga")
        summonPayloadMega(player, block)
        broadcast(
            "[cyan]{player.name}[white]召唤了随机maga，载荷为：[accent]{block}[white]！".with(
                "player" to player,
                "block" to block.localizedName
            ),
            quite = true
        )
    }
}

private suspend fun StoneBurner.openControls() {
    val stage = phase
    val revision = phaseRevision
    val distance = owner.unit().dst(x, y)
    fun riskBand(d: Float) = when {
        d <= STONE_RADIUS -> 0
        d < STONE_SHOCK_RADIUS -> 1
        d <= STONE_BLIND_RADIUS -> 2
        else -> 3
    }
    val near = distance <= STONE_INTERACT_RADIUS
    val tiles = kotlin.math.ceil(distance / Vars.tilesize).toInt()
    val hint = when (stage) {
        StonePhase.INBOUND -> "轨道投送已批准，战略箱正在突破大气层——去信标等着。"
        StonePhase.GROUND -> if (near) "就绪。扛起来送给敌人，或者就在这儿拔掉保险。" else "再靠近点，贴到 3 格内才能动手操作。"
        StonePhase.ARMING -> "稳住，别跑！离开 3 格武装就会中断。"
        StonePhase.CARRIED -> "正扛着民主的分量（减速且缴械），找个好位置放下。"
        StonePhase.CARRIED_ARMED -> "保险已经拔了！放下它，然后头也别回地跑。"
        StonePhase.ARMED -> when {
            distance <= STONE_RADIUS -> "[scarlet]你就在汽化区里！[] 除非想成为烈士壁画，否则快撤。"
            distance < STONE_SHOCK_RADIUS -> "[accent]还在冲击波内。[] 准备好被掀飞，并确认队友离远了。"
            distance <= STONE_BLIND_RADIUS -> "[gold]已脱离冲击波。[] 确认就位再按。"
            else -> "[green]已处于安全距离。[] 按下按钮，见证 MDT DO 的光辉。"
        }
        StonePhase.BURNING -> "J射线仍在咆哮，别往蓝光里走。"
    }
    MenuV4.openModal(owner, title = "BOM-30 · 石焚器", timeout = 30.seconds) {
        ui {
            val panel = this@openModal
            fun UiContainerScope.control(code: String, title: String, detail: String, icon: String) {
                row()
                actionRow(title, detail, icon = icon, action = action("stone_$code") {
                    if (panel.isClosed) return@action
                    panel.close()
                    if (!owner.isAdded || owner.con == null) return@action
                    if (stoneBurners[owner.uuid()] !== this@openControls || phaseRevision != revision) {
                        owner.sendMessage("[yellow]战术状态已变更，请重新打开引信面板。")
                        return@action
                    }
                    if (code == "fire" && (owner.dead() || riskBand(owner.unit().dst(x, y)) != riskBand(distance))) {
                        owner.sendMessage("[yellow]你的站位已跨出原危险区，请重新确认引爆。")
                        return@action
                    }
                    RootCommands.handleInput("/skill stonecontrol $code", owner, "/")
                })
            }
            responsiveModal(desktopWidth = 480f, compactWidth = 400f, margin = 14f) {
                label("[cyan]${stage.label}[]   $location   [lightgray]距离 $tiles 格[]", wrap = true, cell = { growX() })
                row()
                label(hint, wrap = true, cell = { growX(); padTop(6f); padBottom(10f) })
                if (near && (stage == StonePhase.GROUND || stage == StonePhase.ARMED)) {
                    control("carry", "扛起装置", "带它去更热闹的地方，保留武装状态", "up")
                }
                if (stage.carried) control("drop", "放下装置", "稳稳放在脚下", "down")
                if (near && stage == StonePhase.GROUND) control("arm", "[accent]解除保险[]", "贴紧 1.5 秒完成武装，等待你按下引信", "ok")
                if (stage == StonePhase.ARMED) control("fire", "[scarlet]自由开火 · 引爆[]", "无倒计时瞬爆，己方建筑获豁免", "warning")
                row()
                actionRow("收起引信", icon = "cancel", onClick = { panel.close() })
            }
        }
    }
}

private suspend fun CommandContext.controlStoneBurner() {
    val caller = player!!
    val operation = arg.singleOrNull()?.lowercase()
    // 搬运期间被降级也能放下或撤除，避免单位一直处于减速和缴械状态。
    if (operation !in listOf("放下", "放置", "drop", "撤除", "cancel")) {
        levelError(caller, "3")?.let { returnReply("[red]$it".with()) }
    }
    val device = stoneBurners[caller.uuid()]?.takeIf {
        it.owner === caller && it.uid == PlayerData[caller].id && it.team == caller.team()
    } ?: returnReply("[yellow]当前没有部署中的石焚器。输入 /skill 石焚器 呼叫轨道空投（$STONE_COST MDC）。".with())
    if (!Vars.state.isPlaying || Vars.state.gameOver) returnReply("[red]当前战局已结束，无法连线引信。".with())
    val unit = caller.unit()
    if (arg.isEmpty() || operation in listOf("状态", "status")) {
        device.openControls()
        return
    }
    val near = unit.dst(device.x, device.y) <= STONE_INTERACT_RADIUS
    val stage = device.phase
    when (operation) {
        "搬起", "拾取", "carry" -> {
            if (stage != StonePhase.GROUND && stage != StonePhase.ARMED) returnReply("[yellow]当前状态无法扛起装置。".with())
            if (!near) returnReply("[yellow]距离太远！靠近 ${device.location} 3 格内再扛。".with())
            if (unit is BlockUnitc) returnReply("[yellow]附身建筑时可搬不动战略箱。".with())
            device.unitId = unit.id
            device.nextTick = Vars.state.tick
            device.showPhase(if (stage == StonePhase.ARMED) StonePhase.CARRIED_ARMED else StonePhase.CARRIED)
            device.update(Vars.state.tick)
            caller.sendMessage("[cyan]已扛起 BOM-30，沉重减速且无法开火。再输入 /skill 石焚器 放下。")
        }
        "放下", "放置", "drop" -> {
            if (!stage.carried || unit.id != device.unitId || unit.tileOn() == null)
                returnReply("[yellow]当前无法放下装置。".with())
            device.x = unit.x
            device.y = unit.y
            device.putDown()
            val tip = if (device.phase == StonePhase.ARMED) "现在跑远点再引爆！" else "可继续 /skill 石焚器 布防。"
            caller.sendMessage("[cyan]装置已就位 ${device.location}，$tip")
        }
        "布防", "启动", "arm" -> {
            if (stage != StonePhase.GROUND) returnReply("[yellow]先把未武装的装置放到地上再拔保险。".with())
            if (!near) returnReply("[yellow]贴近 ${device.location} 3 格内才能操作引信。".with())
            if (unit is BlockUnitc) returnReply("[yellow]附身建筑时无法操作引信。".with())
            device.unitId = unit.id
            device.phaseStartTick = Vars.state.tick
            device.nextVisualTick = Vars.state.tick
            device.nextTick = Vars.state.tick + STONE_ARM_TICKS
            device.showPhase(StonePhase.ARMING)
            caller.sendMessage("[accent]正在输入激活码——原地站稳 1.5 秒！")
        }
        "引爆", "fire", "detonate" -> {
            if (stage != StonePhase.ARMED) returnReply("[yellow]只有已放下且武装就绪的石焚器才能引爆。".with())
            device.detonate()
        }
        "撤除", "cancel" -> {
            if (stage == StonePhase.BURNING) returnReply("[yellow]已经引爆，无法回收。".with())
            stoneBurners.remove(caller.uuid())
            device.clearMarkers()
            caller.sendMessage("[yellow]空投任务已中止，费用与冷却不予退还。")
        }
        else -> returnReply("[yellow]指令：/skill 石焚器 [状态|搬起|放下|布防|引爆|撤除]".with())
    }
}

command("stonecontrol", "3级技能：石焚器遥控器".with(), commands = SkillCommands) {
    aliases = listOf("石焚器遥控器")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp)
    body { controlStoneBurner() }
}

command("stoneburner", "3级技能：BOM-30 石焚器".with(), commands = SkillCommands) {
    aliases = listOf("石焚器", "bom30", "bom-30")
    usage = "[状态|搬起|放下|布防|引爆|撤除]"
    attr(SkillPrecheckLevel3); attr(SkillNoPvp)
    // 在呼叫冷却之前分流遥控指令，不能重新扣款，也不能把操作时间算成下一次呼叫的起点。
    attr {
        if (arg.isNotEmpty() || stoneBurners.containsKey(player!!.uuid())) {
            controlStoneBurner()
            CommandInfo.Return()
        }
    }
    attr(SkillCooldown(STONE_COOLDOWN_MS))
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        val unit = player.unit()
        if (unit is BlockUnitc || unit.tileOn() == null) returnReply("[red]请先切到战场上的移动单位再呼叫空投。".with())
        val device = StoneBurner(player, PlayerData[player].id, player.team(), unit.x, unit.y)
        spendOrAbort(player, STONE_COST, "stoneburner", "石焚器") {
            when {
                Vars.state.gameOver || Vars.state.rules.pvp || Vars.state.rules.tags.getBool("@pureNoLevel3Skills") ->
                    "当前对局已结束或禁用该战略配置"
                player.unit() !== unit -> "附身单位已变更"
                else -> levelError(player, "3")
            }
        }
        stoneBurners[player.uuid()] = device
        device.nextTick = Vars.state.tick + STONE_DELIVERY_TICKS
        device.showPhase(StonePhase.INBOUND)
        Call.soundAt(Sounds.waveSpawn, device.x, device.y, 0.8f, 1.25f)
        player.sendMessage("[cyan]轨道空投已获批！BOM-30 将在 9.75 秒后砸向 ${device.location}。再输 /skill 石焚器 查看引信。")
        broadcastSkill("BOM-30 石焚器")
    }
}

onEnable {
    skillsCore.registerSkillMenu(
        "stoneburner", "BOM-30 石焚器", SkillMenuCategory.Level3,
        "轨道空投石焚战略箱：可搬运武装、遥控瞬爆；消耗${STONE_COST} MDC，冷却180秒"
    ) { it.uuid() !in stoneBurners }
    skillsCore.registerSkillMenu(
        "stonecontrol", "石焚器 · 引信遥控", SkillMenuCategory.Level3,
        "查看状态、扛起搬运或遥控引爆已武装装置。"
    ) { it.uuid() in stoneBurners }
}

onDisable {
    cleanupAllBuzzardState()
    cleanupAllEagleState()
    clearStoneBurners()
    SkillMenuRegistry.unregister("stoneburner")
    SkillMenuRegistry.unregister("stonecontrol")
}

command("nuke", "3级技能：核弹打击".with(), commands = SkillCommands) {
    aliases = listOf("核弹打击", "核弹", "nuclear")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown())
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        val x = player.mouseX
        val y = player.mouseY
        spendOrAbort(player, 60, "nuke", "核弹打击")
        val tileX = (x / Vars.tilesize).roundToInt()
        val tileY = (y / Vars.tilesize).roundToInt()
        broadcast(
            "[red]{player.name}[white]呼叫了[red]核弹打击[white]，坐标：[accent]{x}, {y}[white]，5秒后命中目标区域！".with(
                "player" to player,
                "x" to tileX,
                "y" to tileY
            ),
            quite = true
        )
        launch(Dispatchers.game) {
            delay(5_000L)
            triggerThoriumExplosion(x, y)
            broadcast("[red]核打击已经抵达！".with(), quite = true)
        }
    }
}

command("refreshskills", "3级技能：刷新技能".with(), commands = SkillCommands) {
    aliases = listOf("刷新技能", "刷新cd", "refreshSkills")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown(300_000))
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        spendOrAbort(player, 150, "refreshskills", "刷新技能")
        SkillCommands.allCooldown.forEach { it.reset(player) }
        skillsCore.refreshFlyBy(PlayerData[player].id)
        broadcastSkill("刷新技能")
    }
}

command("tietie", "3级技能：贴贴".with(), commands = SkillCommands) {
    usage = "[目标3位ID/uuid/名字]"
    aliases = listOf("贴贴")
    attr(SkillPrecheckLevel3); attr(SkillNoPvp)
    skillBody {
        levelError(player, "3")?.let { returnReply("[red]$it".with()) }
        if (arg.isEmpty()) {
            // 仅打开选单时不占用 skillBody 结算锁，避免选单点击回呼 /skill tietie 触发“技能正在结算”
            launch(Dispatchers.game) { openTietieTargetMenu(player) }
            CommandInfo.Return()
        }
        val target = resolveOnlinePlayer(arg.joinToString(" "))
            ?: returnReply("[red]未找到在线目标，请使用目标3位ID/uuid/名字，或直接在菜单中选择。".with())
        if (target === player || PlayerData[target].id == PlayerData[player].id) {
            returnReply("[yellow]贴贴至少需要两个人，不能只和自己贴贴。".with())
        }
        if (target.dead()) returnReply("[red]目标处于死亡状态，无法贴贴。".with())
        spendOrAbort(player, 150, "tietie", "贴贴") {
            if (!Groups.player.contains(target) || target.con == null || target.dead() || target.unit() == null) {
                "目标玩家已离线或死亡"
            } else null
        }
        broadcast("[pink]{caster.name}[white]向[pink]{target.name}[white]发送了贴贴请求！".with("caster" to player, "target" to target), quite = true)
        val accepted = askTietieAccept(player, target)
        if (accepted == true) startTietieSuccess(player, target) else startTietieFailure(player, target)
    }
}

// 3级技能：秃鹫支援
private data class BuzzardStrike(
    val code: String, val title: String, val cooldownMs: Int, val callInMs: Long,
    val approachDist: Float, val exitMs: Long, val exitDist: Float, val aliases: List<String>,
    val cost: Int = 150,
    val pathTiles: Int = 150,
)
private val gasStrike = BuzzardStrike("buzzardgas", "秃鹫毒气轰炸", 60_000, 11_000L, 1400f, 3_000L, 1800f,
    listOf("秃鹫毒气轰炸", "秃鹫毒气地毯式轰炸", "秃鹫毒气", "gas"), cost = 300)
private val carpetStrike = BuzzardStrike("buzzard200kg", "秃鹫200KG轰炸", 60_000, 11_000L, 1400f, 3_000L, 1800f,
    listOf("秃鹫200KG轰炸", "秃鹫200kg轰炸", "秃鹫200kg", "buzzard200", "200kg"), cost = 300)
private val strafeStrike = BuzzardStrike("buzzardstrafe", "秃鹫重火力扫射", 60_000, 7_000L, 1400f, 3_000L, 1800f,
    listOf("秃鹫重火力扫射", "秃鹫扫射", "buzzardstrafing"), cost = 300, pathTiles = 180)
private val pursuitStrike = BuzzardStrike("buzzardpursuit", "秃鹫追踪导弹打击", 60_000, 10_000L, 1400f, 3_000L, 1800f,
    listOf("秃鹫追踪导弹打击", "秃鹫追踪导弹", "buzzardmissile"), cost = 300)
private val heavyStrike = BuzzardStrike("buzzard500kg", "秃鹫500KG轰炸", 60_000, 11_000L, 1400f, 3_000L, 1800f,
    listOf("秃鹫500KG轰炸", "秃鹫500kg轰炸", "秃鹫500kg", "buzzard500", "500kg"), cost = 300)
private val napalmStrike = BuzzardStrike("buzzardnapalm", "秃鹫凝固汽油弹", 60_000, 11_000L, 1400f, 3_000L, 1800f,
    listOf("秃鹫凝固汽油弹", "秃鹫燃烧弹", "napalm"))
private val hellbombStrike = BuzzardStrike("buzzardhellbomb", "秃鹫空投地狱火", 180_000, 10_000L, 520f, 2_500L, 380f,
    listOf("秃鹫空投地狱火", "秃鹫迷你核", "秃鹫地狱火", "地狱火", "迷你核", "hellbomb", "mininuke", "buzzardHellbomb"))
private val buzzardSettling = ConcurrentHashMap.newKeySet<String>()

private val BUZZARD_AIM_TIMEOUT_MS = 20_000L
private val BUZZARD_AIM_RELEASE_MAX_MS = 1_200L
private val BUZZARD_AIM_SYNC_INTERVAL_MS = 120L
private val BUZZARD_THROW_RANGE = 20f * Vars.tilesize // 20 格 = 160f

private val BUZZARD_APPROACH_MS = 3_500L
private val BUZZARD_FUSE_MS = 800L
private val buzzardWhiteHot = Color.valueOf("fff4cc")
// 精确伤害与半径参数（1 格 = 1 米 = 8f）
private val BUZZARD_DIRECT_HIT_DAMAGE = 2_000f
private val BUZZARD_DIRECT_HIT_RADIUS = 1.5f * Vars.tilesize // 12f

private val BUZZARD_IMPACT_BLAST_DAMAGE = 100f
private val BUZZARD_IMPACT_INNER_RADIUS = 1f * Vars.tilesize // 8f
private val BUZZARD_IMPACT_OUTER_RADIUS = 3f * Vars.tilesize // 24f
private val BUZZARD_IMPACT_SHOCK_RADIUS = 6f * Vars.tilesize // 48f

private val BUZZARD_NUKE_DAMAGE = 10_000f
private val BUZZARD_NUKE_INNER_RADIUS = 17f * Vars.tilesize // 136f
private val BUZZARD_NUKE_OUTER_RADIUS = 25f * Vars.tilesize // 200f
private val BUZZARD_NUKE_SHOCK_RADIUS = 45f * Vars.tilesize // 360f

private val BUZZARD_BOMBER_TICK_MS = 40L
private val BUZZARD_BOMBER_SIZE = 90f
private val BUZZARD_BOMBER_SHADOW_OFFSET_X = 28f
private val BUZZARD_BOMBER_SHADOW_OFFSET_Y = -28f
private val BUZZARD_BEACON_BEAM_HEIGHT = 480f

private val BUZZARD_MARKER_ID_MIN = 950_000
private val BUZZARD_MARKER_ID_MAX = 969_000
private val BUZZARD_LABEL_ID_MIN = 970_000
private val BUZZARD_LABEL_ID_MAX = 979_000

// Main-thread allocation, with bounded wrap and a live-ID check.
private fun allocStratagemId(counter: AtomicInteger, min: Int, max: Int, inUse: (Int) -> Boolean): Int {
    repeat(max - min + 1) {
        val id = counter.getAndUpdate { cur -> if (cur >= max || cur < min) min else cur + 1 }
        if (id in min..max && !inUse(id)) return id
    }
    error("战略配备标记容量已用尽")
}

private val buzzardMarkerIdCounter = AtomicInteger(BUZZARD_MARKER_ID_MIN)
private val buzzardLabelIdCounter = AtomicInteger(BUZZARD_LABEL_ID_MIN)
private val buzzardSessionEpoch = AtomicInteger(0)

private val activeBuzzardGlobalMarkers = ConcurrentHashMap.newKeySet<Int>()
private val activeBuzzardGlobalLabels = ConcurrentHashMap.newKeySet<Int>()
private val activeBuzzardPersonalMarkers = ConcurrentHashMap<Int, NetConnection>()
private val activeBuzzardPersonalLabels = ConcurrentHashMap<Int, NetConnection>()
private val activeBuzzardJobs = ConcurrentHashMap.newKeySet<Job>()
private class StratagemAimState(val title: String) {
    @Volatile var cancelReason: String? = null
    @Volatile var tapPending: Boolean = false
    var tapDistance = Float.NaN
    var tapAngle = Float.NaN
    @Volatile var tappedWorldX: Float = Float.NaN
    @Volatile var tappedWorldY: Float = Float.NaN
    @Volatile var ignoreInitialRelease: Boolean = true
}

private val buzzardAimStates = ConcurrentHashMap<String, StratagemAimState>()
private val EAGLE_MIN_DIR_DIST = 0.001f
private val eagleAimStates = ConcurrentHashMap<String, StratagemAimState>()
private val buzzardRed = Color.valueOf("ff2e2e")
private val buzzardOrange = Color.valueOf("ff882b")
private val buzzardGold = Color.valueOf("ffd45c")
private val buzzardSmoke = Color.valueOf("665c57")

// 按中配字幕的语境分配。进场和离场各播一句，受损、维修等未发生的事件不播报。
private class BuzzardRadio(val approach: List<String>, val departure: List<String>)

private val buzzardRadio = mapOf(
    // 凝固汽油弹
    napalmStrike to BuzzardRadio(
        approach = listOf(
            "随时准备投下正义的炮火。",
            "“秃鹫”1号已升空，随时准备播撒正义。",
            "“秃鹫”1号随时待命。正义的炮火，你要多少，我有多少。",
            "别担心，我这手里的火力，管够。",
            "都坐稳喽，正义的炮火马上就到。",
            "让那些MDT之敌搞清楚谁才是老大。",
        ),
        departure = listOf(
            "前进的步伐就是这么势不可挡。",
            "机翼越大，火力越足。",
            "世界上又少了几个MDT之敌——这感觉谁不爱啊？",
            "为MDT扫清道路。",
        ),
    ),
    // 空投地狱火
    hellbombStrike to BuzzardRadio(
        approach = listOf(
            "“秃鹫”1号就位，敌方已经进入视野。谁想先来送死？",
            "那群敌人马上就会明白，它们今天犯了个大错…",
            "得嘞——今天要把谁轰成渣？",
            "炸弹已经上路。要么赶紧躲开，要么留下来看飞天表演。",
            "今天的高光时刻。一样包你爽，等着吧。",
            "呵。底下的当心了。",
        ),
        departure = listOf(
            "一发搞定。",
            "开大飞机最爽的就是，敌人大老远就能看到我来了。",
            "只能说还是宝刀未老。",
            "这才叫大场面。",
            "真想瞅瞅它们见到我后的那副怂样。",
        ),
    ),
    // 500KG 轰炸
    heavyStrike to BuzzardRadio(
        approach = listOf(
            "“秃鹫”1号上线。你说炸哪儿就炸哪儿。",
            "“秃鹫”1号，准备好丢雷了。丢的是正义的雷。",
            "在正义的高处感受火力的加速度。",
            "炸弹来了，前面的都往后稍。",
            "女士们先生们，本次航班的娱乐节目即将开始。",
            "你要给MDT之敌点一份“秃鹫”套餐？看来它们是真把你惹毛了。",
        ),
        departure = listOf(
            "看看什么叫做排场。",
            "这下地可都推平咯。",
            "跟MDT作对，就是这个下场。",
            "以前的敌人，可比现在这些硬多了。",
        ),
    ),
    // 200KG 轰炸
    carpetStrike to BuzzardRadio(
        approach = listOf(
            "都有“秃鹫”罩着你了，哪里还需要考虑什么退路。",
            "“秃鹫”1号在此，来看看我们的传统手艺。",
            "这里是“秃鹫”1号。今天咱们就按这老规矩来。",
            "请了“秃鹫”1号，那你算是请对人了。我们开干吧。",
            "呵。给你们上上课。",
            "呼叫“秃鹫”是吧？早该我出场了。",
        ),
        departure = listOf(
            "跟大锅下饺子似的。",
            "这下看它们拿什么得瑟…",
            "这敌人啊，总归是收拾完了看着最顺眼。",
            "这场面回回都新鲜。不像我这老骨头。",
            "跟笸箩滚元宵似的。",
            "真想瞅瞅它们见到我后的那副怂样。",
        ),
    ),
    // 重火力扫射
    strafeStrike to BuzzardRadio(
        approach = listOf(
            "这里是“秃鹫”1号。速战速决吧，岁月它不等人啊。",
            "“秃鹫”1号前来报到。小菜一碟，赶紧解决。",
            "“秃鹫”1号就位，让你们瞧瞧什么叫老当益壮。",
            "呜呼，火力全开。",
            "这里是“秃鹫”1号，准备就绪。动作都麻利点儿。别耽误我回去吃饭。",
            "永远可以相信“秃鹫”。开干吧。",
        ),
        departure = listOf(
            "哇哦！这可够它们喝上一壶了。",
            "要说我这老骨头打不动啊…我自己都不信。",
            "对喽。就这么打。",
            "嚯！现在的敌人还不如当年。",
        ),
    ),
    // 追踪导弹打击
    pursuitStrike to BuzzardRadio(
        approach = listOf(
            "“秃鹫”1号飞得稳，瞄得准，打得狠。",
            "“秃鹫”1号就位，让这天上也热闹下。",
            "“秃鹫”1号报到。遇到碍事的家伙了？找我就对了。",
            "让它们瞧瞧你们把哪位大爷请来了…",
            "你要真想做出点成就，还得找我老“秃鹫”。",
            "有你的快递！",
        ),
        departure = listOf(
            "废品回收的生意可以准备张罗起来了…",
            "正义从不失手。",
            "都是份内的事儿。",
            "正义从不迟到！",
        ),
    ),
    // 毒气轰炸
    gasStrike to BuzzardRadio(
        approach = listOf(
            "这里是“秃鹫”1号。哪里需要正义，我就送去火力的温暖。",
            "“秃鹫”已升空…那些爱闹腾的也该消停了。",
            "今儿就让他们都长长记性。",
            "MDT的敌人…从来都不长记性。",
            "十分乐意效劳。",
            "看来这次任务附赠空中支援，“秃鹫”特供。",
        ),
        departure = listOf(
            "祸害就该老实呆在家里。",
            "看你们还还嘴不？",
            "嗨，这日子真就一点儿没变。",
            "都是份内的事儿。",
        ),
    ),
)

private val buzzardReturnLines = listOf(
    "猜猜谁回来了？来…谁想第一个迎接解放？",
    "“秃鹫”归队，这就叫老当益壮。呃…至少占个“老”字。",
    "“秃鹫”回来了，嚯，你们可真没闲着啊。",
    "现在打到哪儿了？",
    "“秃鹫”1号回来了宝贝儿。想我了吗？",
    "“秃鹫”1号归队，咱们好好算算账。",
    "“秃鹫”1号，回来讨债了。",
    "“秃鹫”1号，重新开张，准备大干一场。",
    "“秃鹫”1号，全副武装。",
    "“秃鹫”重返战场。谢谢你给我留了点儿乐子。",
)

private val buzzardPatrolLines = listOf(
    "我就喜欢舒展一下老骨头。有需要就叫我。",
    "你可别把风头全抢了。需要我就吱一声。",
    "暂时先这样。呼叫支援，一句话的事。",
    "现在轮到你大显身手啦。需要支援就叫我。",
    "进入巡逻航线——有活儿记得叫我。",
)

// B513 的定向与广播 createMarker 均先写入服务端 Vars.state.markers，瞄准期间新进服玩家传图也会同步到个人红圈，
// 因此移除时统一广播 Call.removeMarker(id) 以彻底同步清理服务端与所有客户端，防止新进玩家残留红圈。
private fun removeStratagemMarker(id: Int, con: NetConnection? = null) {
    runCatching {
        Call.removeMarker(id)
    }.onFailure { failure ->
        // 网络发送异常不得妨碍服务端标记的回收。
        runCatching { mindustry.logic.LExecutor.removeMarker(id) }
        runCatching { logger.warning("战略配备标记 $id 回收通知失败：${failure.message}") }
    }
}

private fun createStratagemGlobalMarker(active: MutableSet<Int>, id: Int, marker: MapObjectives.ObjectiveMarker): Int {
    check(active.add(id))
    try {
        Call.createMarker(id, marker)
        return id
    } catch (failure: Throwable) {
        active.remove(id)
        removeStratagemMarker(id)
        throw failure
    }
}

private fun createStratagemPersonalMarker(active: ConcurrentHashMap<Int, NetConnection>, con: NetConnection, id: Int, marker: MapObjectives.ObjectiveMarker): Int {
    check(active.putIfAbsent(id, con) == null)
    try {
        Call.createMarker(con, id, marker)
        return id
    } catch (failure: Throwable) {
        active.remove(id, con)
        removeStratagemMarker(id, con)
        throw failure
    }
}

private fun allocBuzzardMarkerId(): Int = allocStratagemId(buzzardMarkerIdCounter, BUZZARD_MARKER_ID_MIN, BUZZARD_MARKER_ID_MAX) { id ->
    id in activeBuzzardGlobalMarkers || activeBuzzardPersonalMarkers.containsKey(id)
}

private fun allocBuzzardLabelId(): Int = allocStratagemId(buzzardLabelIdCounter, BUZZARD_LABEL_ID_MIN, BUZZARD_LABEL_ID_MAX) { id ->
    id in activeBuzzardGlobalLabels || activeBuzzardPersonalLabels.containsKey(id)
}

private fun buzzardCreateGlobalLine(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    stroke: Float,
    color1: Color,
    color2: Color,
    drawLayer: Float = Layer.effect,
    withLight: Boolean = true,
): Int {
    val id = allocBuzzardMarkerId()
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
    return createStratagemGlobalMarker(activeBuzzardGlobalMarkers, id, marker)
}

private fun buzzardCreateGlobalLight(x: Float, y: Float, tileRadius: Float, color: Color): Int {
    val id = allocBuzzardMarkerId()
    val marker = MapObjectives.LightMarker(x.toInt(), y.toInt(), tileRadius, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = -1
        this.light = 1
        this.autoscale = false
    }
    return createStratagemGlobalMarker(activeBuzzardGlobalMarkers, id, marker)
}

private fun buzzardCreateGlobalMinimapPulse(x: Float, y: Float, tileRadius: Float, stroke: Float, color: Color): Int {
    val id = allocBuzzardMarkerId()
    val marker = MapObjectives.PointMarker(x.toInt(), y.toInt(), tileRadius, stroke, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = 1
        this.light = -1
        this.autoscale = false
    }
    return createStratagemGlobalMarker(activeBuzzardGlobalMarkers, id, marker)
}

private fun buzzardCreateGlobalTexture(
    content: Any,
    x: Float,
    y: Float,
    size: Float,
    rotation: Float,
    color: Color,
    drawLayer: Float,
): Int {
    val id = allocBuzzardMarkerId()
    val marker = MapObjectives.TextureMarker(content, x, y, size, size).apply {
        this.rotation = rotation
        this.color = color.cpy()
        this.world = 1
        this.minimap = -1
        this.light = -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    return createStratagemGlobalMarker(activeBuzzardGlobalMarkers, id, marker)
}

private fun buzzardMoveGlobalMarker(id: Int, x: Float, y: Float) {
    if (id < 0) return
    runCatching { Call.updateMarker(id, LMarkerControl.pos, x / 8.0, y / 8.0, Double.NaN) }
}

private fun buzzardRemoveGlobalMarker(id: Int) {
    if (id < 0 || !activeBuzzardGlobalMarkers.remove(id)) return
    removeStratagemMarker(id)
}

private fun buzzardRemoveGlobalLabel(id: Int) {
    if (id < 0 || !activeBuzzardGlobalLabels.remove(id)) return
    runCatching { Call.removeWorldLabel(id) }.onFailure { failure ->
        runCatching { logger.warning("战略配备标签 $id 回收通知失败：${failure.message}") }
    }
}

private fun buzzardCreatePersonalShape(
    con: NetConnection,
    x: Float,
    y: Float,
    radius: Float,
    sides: Int,
    stroke: Float,
    color: Color,
    drawLayer: Float = Layer.effect,
): Int {
    val id = allocBuzzardMarkerId()
    val marker = MapObjectives.ShapeMarker(x, y, radius, 0f).apply {
        this.sides = sides
        this.stroke = stroke
        this.color = color.cpy()
        this.fill = false
        this.outline = false
        this.world = 1
        this.minimap = -1
        this.light = -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    return createStratagemPersonalMarker(activeBuzzardPersonalMarkers, con, id, marker)
}

private fun buzzardMovePersonalMarker(con: NetConnection, id: Int, x: Float, y: Float) {
    if (id < 0 || !con.isConnected) return
    runCatching { Call.updateMarker(con, id, LMarkerControl.pos, x / 8.0, y / 8.0, Double.NaN) }
}

private fun buzzardRemovePersonalMarker(con: NetConnection, id: Int) {
    if (id < 0 || !activeBuzzardPersonalMarkers.remove(id, con)) return
    removeStratagemMarker(id, con)
}

private fun buzzardRemovePersonalLabel(con: NetConnection, id: Int) {
    if (id < 0 || !activeBuzzardPersonalLabels.remove(id, con)) return
    if (con.isConnected) runCatching { Call.removeWorldLabel(con, id) }.onFailure { failure ->
        runCatching { logger.warning("战略配备个人标签 $id 回收通知失败：${failure.message}") }
    }
}

// 1 格 = 1 m。伤害与投弹间距参照 https://helldiversotl.com/research/buzzard#napalm-barrage
// 相邻弹最远横差 32.5 格、纵差 10.25 格，中心距约 34.1 格。
private val napalmRadius = 18f * Vars.tilesize
private val napalmLifetime = 12.8f
private val napalmFadeSeconds = 2.8f

// 秃鹫共用建筑判定，废弃阵营的可破坏建筑也可受伤。
private fun buzzardCanDamageBuilding(team: Team, build: Building): Boolean =
    build.team != team && build.block.destructible

private fun lightNapalmTile(team: Team, x: Float, y: Float, protectDerelict: Boolean) {
    val tile = Vars.world.tileWorld(x, y) ?: return
    val build = tile.build
    if (build != null && (!buzzardCanDamageBuilding(team, build) || (protectDerelict && build.team == Team.derelict))) return
    if (build == null && tile.solid()) return
    // 由引擎判断地图是否允许起火。已有火焰不重置寿命。
    if (Fires.get(tile) == null) Fires.create(tile)
}

private val napalmDistances = FloatArray(32) { napalmRadius * kotlin.math.sqrt(it / 32f) }

private class NapalmPatch(val x: Float, val y: Float, val markerId: Int, val team: Team, var life: Float, val protectDerelict: Boolean, val orbital: Boolean) {
    val angle = Random.nextFloat() * 360f
    // 只缓存坐标，每次补火仍按当前地块及阵营检查。
    val points = FloatArray(napalmDistances.size * 2)
    init {
        for (i in napalmDistances.indices) {
            val a = angle + i * 137.508f
            points[2 * i] = x + Mathf.cosDeg(a) * napalmDistances[i]
            points[2 * i + 1] = y + Mathf.sinDeg(a) * napalmDistances[i]
        }
    }
}

// 固定在爆点周围的落火位置，半径缩小时停止补充外围火焰。
private fun igniteNapalmGround(patch: NapalmPatch, radius: Float) {
    if (!Vars.state.rules.fire || patch.life < 1f) return
    for (i in napalmDistances.indices step (if (patch.orbital) 4 else 1)) {
        if (napalmDistances[i] > radius) break
        lightNapalmTile(patch.team, patch.points[2 * i], patch.points[2 * i + 1], patch.protectDerelict)
    }
}

private class NapalmBurn(val unit: mindustry.gen.Unit, var ordinary: Float = 3f, var heavy: Float = 0f)
private val napalmPatches = mutableListOf<NapalmPatch>()
private val napalmBurns = mutableMapOf<Int, NapalmBurn>()
private var napalmElapsed = 0f
private var napalmFxTick = 0

private fun igniteNapalm(u: mindustry.gen.Unit, heavy: Boolean) {
    // 当前高度决定能否刷新，攀爬、步行和已降落的单位一视同仁。
    if (!u.isValid || u.dead || !u.isGrounded) return
    val burn = napalmBurns[u.id]?.takeIf { it.unit === u } ?: NapalmBurn(u).also { napalmBurns[u.id] = it }
    burn.ordinary = 3f
    if (heavy) burn.heavy = 1f
}

listen(EventType.Trigger.update) {
    if (napalmPatches.isEmpty() && napalmBurns.isEmpty()) return@listen
    if (!Vars.state.isPlaying || Vars.state.isPaused) return@listen
    napalmElapsed += arc.util.Time.delta / 60f
    if (napalmElapsed < 0.2f) return@listen
    val dt = napalmElapsed
    napalmElapsed = 0f
    napalmFxTick++
    // 同一个单位只结算一次。起飞、离开火场后照常消耗剩余时间。
    val burns = napalmBurns.entries.iterator()
    while (burns.hasNext()) {
        val (id, burn) = burns.next()
        val u = burn.unit
        if (!u.isValid || u.dead || u.id != id) {
            burns.remove()
            continue
        }
        val damage = 100f * minOf(dt, burn.ordinary) + 200f * minOf(dt, burn.heavy)
        u.damagePierce(damage)
        if (napalmFxTick % 3 == 0 && u.isValid) Call.effect(Fx.burning, u.x, u.y, 0f, buzzardOrange)
        burn.ordinary -= dt
        burn.heavy = (burn.heavy - dt).coerceAtLeast(0f)
        if (!u.isValid || u.dead || burn.ordinary <= 0f) burns.remove()
    }
    napalmPatches.removeAll { patch ->
        patch.life -= dt
        if (patch.life > 0f) {
            val r = napalmRadius * kotlin.math.sqrt((patch.life / napalmFadeSeconds).coerceAtMost(1f))
            Groups.unit.intersect(patch.x - r, patch.y - r, 2f * r, 2f * r, arc.func.Cons<mindustry.gen.Unit> { u ->
                if (u.within(patch.x, patch.y, r)) igniteNapalm(u, false)
            })
            // 轨道有25片火场，错开补火与视觉更新，伤害仍按统一的0.2秒节拍计算。
            val refresh = if (patch.orbital) (napalmFxTick + patch.markerId) % 6 == 0 else napalmFxTick % 3 == 0
            if (refresh) {
                igniteNapalmGround(patch, r)
                if (patch.life < napalmFadeSeconds) {
                    Call.updateMarker(patch.markerId, LMarkerControl.radius, r.toDouble(), Double.NaN, Double.NaN)
                }
                Call.effect(Fx.fire, patch.x, patch.y, 0f, buzzardOrange)
                val a = Random.nextFloat() * 360f
                Call.effect(if (napalmFxTick % 9 == 0) Fx.fireSmoke else Fx.fire, patch.x + Mathf.cosDeg(a) * r * 0.7f,
                    patch.y + Mathf.sinDeg(a) * r * 0.7f, 0f, buzzardSmoke)
            }
        }
        if (patch.life <= 0f) buzzardRemoveGlobalMarker(patch.markerId)
        patch.life <= 0f
    }
}

private fun napalmExplosionDamage(distance: Float): Float {
    val fraction = ((distance / Vars.tilesize - 1.6f) / (8f - 1.6f)).coerceIn(0f, 1f)
    return 250f * (1f - kotlin.math.sqrt(fraction))
}

private fun createNapalmPatch(team: Team, x: Float, y: Float, protectDerelict: Boolean, orbital: Boolean): NapalmPatch {
    val id = allocBuzzardMarkerId()
    val patch = NapalmPatch(x, y, id, team, napalmLifetime, protectDerelict, orbital)
    createStratagemGlobalMarker(activeBuzzardGlobalMarkers, id,
        stoneDisc(x, y, napalmRadius, buzzardOrange.cpy().a(0.12f), Layer.groundUnit - 1f, 24))
    try {
        napalmPatches.add(patch)
    } catch (failure: Throwable) {
        buzzardRemoveGlobalMarker(id)
        throw failure
    }
    // 白热闪光、橙色火球和向外喷射的燃料，边缘落火后留下黑烟。
    Call.effect(Fx.scatheLight, x, y, 0f, buzzardWhiteHot)
    Call.effect(Fx.titanExplosionLarge, x, y, 0f, buzzardOrange)
    val jets = if (orbital) 2 else 6
    repeat(jets) { i ->
        val angle = patch.angle + i * (360f / jets) + Mathf.range(10f)
        val distance = napalmRadius * (0.45f + Random.nextFloat() * 0.4f)
        val fx = x + Mathf.cosDeg(angle) * distance
        val fy = y + Mathf.sinDeg(angle) * distance
        Call.effect(Fx.shootPyraFlame, x, y, angle, buzzardOrange)
        Call.effect(Fx.fireHit, fx, fy, angle, buzzardGold)
        lightNapalmTile(team, fx, fy, patch.protectDerelict)
        if (i % 2 == 0) Call.effect(Fx.fireSmoke, fx, fy, 0f, buzzardSmoke)
    }
    Call.effect(Fx.titanSmokeLarge, x, y, 0f, buzzardSmoke)
    igniteNapalmGround(patch, napalmRadius)
    return patch
}

private fun dropNapalm(team: Team, x: Float, y: Float,
    targets: MutableList<mindustry.gen.Unit>, buildings: MutableSet<Building>, eagleAircraft: Int? = null) {
    val patch = createNapalmPatch(team, x, y, eagleAircraft != null, orbital = false)
    val radius = 10f * Vars.tilesize
    targets.clear()
    buildings.clear()
    Groups.unit.intersect(x - radius, y - radius, 2f * radius, 2f * radius,
        arc.func.Cons<mindustry.gen.Unit> { if (it.id != eagleAircraft) targets.add(it) })
    // 单枚弹至多直击一个目标，重叠时优先命中单位，再考虑落点建筑。
    var direct: mindustry.gen.Unit? = null
    var nearest = Float.POSITIVE_INFINITY
    for (u in targets) {
        if (!u.isValid || !u.within(x, y, u.hitSize / 2f)) continue
        val d2 = u.dst2(x, y)
        if (d2 < nearest) {
            direct = u
            nearest = d2
        }
    }
    for (u in targets) {
        if (!u.isValid || u.dead) continue
        val d = u.dst(x, y)
        val damage = napalmExplosionDamage(d) + if (u === direct) 1500f else 0f
        if (damage > 0f) u.damagePierce(damage)
        if (!u.isValid || u.dead) continue
        if (d < 8f * Vars.tilesize) igniteNapalm(u, true)
        if (d > 0f && d < radius) {
            val impulseMag = 14f * (1f - d / radius).coerceIn(0.08f, 1f) * u.mass().coerceIn(20f, 600f)
            u.impulse((u.x - x) / d * impulseMag, (u.y - y) / d * impulseMag)
        }
    }
    val hit = if (direct == null) Vars.world.buildWorld(x, y) else null
    Vars.indexer.allBuildings(x, y, 8f * Vars.tilesize + 64f) { b ->
        if (buzzardCanDamageBuilding(team, b) && !(patch.protectDerelict && b.team == Team.derelict)) buildings.add(b)
    }
    for (b in buildings) {
        if (!b.isValid || b.dead) continue
        val half = b.block.size * Vars.tilesize * 0.5f
        val dx = (kotlin.math.abs(b.x - x) - half).coerceAtLeast(0f)
        val dy = (kotlin.math.abs(b.y - y) - half).coerceAtLeast(0f)
        val damage = napalmExplosionDamage(Mathf.len(dx, dy)) + if (b === hit) 1500f else 0f
        if (damage > 0f) b.damage(team, damage)
    }
}
private fun launchBuzzardBomberFlyover(
    tx: Float,
    ty: Float,
    epoch: Int,
    flightAngle: Float,
    strike: BuzzardStrike,
): Job {
    // Mindustry 单位贴图默认朝向正上方（+90°），因此贴图旋转角为 flightAngle - 90f
    val markerRot = flightAngle - 90f
    val dirX = Mathf.cosDeg(flightAngle)
    val dirY = Mathf.sinDeg(flightAngle)
    val perpX = -dirY
    val perpY = dirX
    val startX = tx - dirX * strike.approachDist
    val startY = ty - dirY * strike.approachDist
    val exitX = tx + dirX * strike.exitDist
    val exitY = ty + dirY * strike.exitDist

    val approachMs = BUZZARD_APPROACH_MS.toFloat()
    val totalMs = approachMs + strike.exitMs.toFloat()

    val job = launch(Dispatchers.game) {
        var shadowMarkerId = -1
        var bodyMarkerId = -1
        var lastSmokeAt = 0L
        var passSoundPlayed = false
        try {
            if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch
            // 采用原生 TextureMarker(UnitTypes.quad, ...) 渲染高空雷霆轰炸机与地面阴影：
            // 只发送标记，不生成可被索敌的实体。
            shadowMarkerId = buzzardCreateGlobalTexture(
                content = UnitTypes.quad,
                x = startX + BUZZARD_BOMBER_SHADOW_OFFSET_X,
                y = startY + BUZZARD_BOMBER_SHADOW_OFFSET_Y,
                size = BUZZARD_BOMBER_SIZE * 0.92f,
                rotation = markerRot,
                color = Color(0f, 0f, 0f, 0.30f),
                drawLayer = Layer.flyingUnitLow - 1f,
            )
            bodyMarkerId = buzzardCreateGlobalTexture(
                content = UnitTypes.quad,
                x = startX,
                y = startY,
                size = BUZZARD_BOMBER_SIZE,
                rotation = markerRot,
                color = Color.white,
                drawLayer = Layer.flyingUnit + 8f,
            )
            val startedAt = System.currentTimeMillis()
            Call.soundAt(Sounds.windHowl, tx, ty, 0.45f, 0.85f)

            while (buzzardSessionEpoch.get() == epoch && Vars.state.isPlaying) {
                val now = System.currentTimeMillis()
                val elapsed = (now - startedAt).toFloat()
                if (elapsed >= totalMs) break

                val curX: Float
                val curY: Float
                if (elapsed <= approachMs) {
                    val p = (elapsed / approachMs).coerceIn(0f, 1f)
                    curX = Mathf.lerp(startX, tx, p)
                    curY = Mathf.lerp(startY, ty, p)
                } else {
                    val p = ((elapsed - approachMs) / strike.exitMs.toFloat()).coerceIn(0f, 1f)
                    curX = Mathf.lerp(tx, exitX, p)
                    curY = Mathf.lerp(ty, exitY, p)
                }

                buzzardMoveGlobalMarker(bodyMarkerId, curX, curY)
                buzzardMoveGlobalMarker(
                    shadowMarkerId,
                    curX + BUZZARD_BOMBER_SHADOW_OFFSET_X,
                    curY + BUZZARD_BOMBER_SHADOW_OFFSET_Y,
                )

                if (now - lastSmokeAt >= 110L) {
                    lastSmokeAt = now
                    val tailBaseX = curX - dirX * 26f
                    val tailBaseY = curY - dirY * 26f
                    Call.effect(Fx.rocketSmokeLarge, tailBaseX + perpX * 14f, tailBaseY + perpY * 14f, flightAngle + 180f, buzzardSmoke)
                    Call.effect(Fx.rocketSmokeLarge, tailBaseX - perpX * 14f, tailBaseY - perpY * 14f, flightAngle + 180f, buzzardSmoke)
                    Call.effect(Fx.missileTrailSmoke, tailBaseX, tailBaseY, flightAngle + 180f, buzzardOrange)
                }
                if (!passSoundPlayed && elapsed >= 2_700f) {
                    passSoundPlayed = true
                    Call.soundAt(Sounds.windHowl, tx, ty, 0.50f, 0.78f)
                }
                delay(BUZZARD_BOMBER_TICK_MS)
            }
        } finally {
            buzzardRemoveGlobalMarker(bodyMarkerId)
            buzzardRemoveGlobalMarker(shadowMarkerId)
        }
    }
    activeBuzzardJobs.add(job)
    job.invokeOnCompletion { activeBuzzardJobs.remove(job) }
    return job
}

private fun buzzardComputeFalloffDamage(dist: Float, maxDamage: Float, innerRadius: Float, outerRadius: Float): Float {
    if (dist <= innerRadius) return maxDamage
    if (dist >= outerRadius || outerRadius <= innerRadius) return 0f
    return maxDamage * (1f - (dist - innerRadius) / (outerRadius - innerRadius))
}

private fun buzzardApplyBlast(
    casterTeam: Team,
    x: Float,
    y: Float,
    maxDamage: Float,
    innerRadius: Float,
    outerRadius: Float,
    shockRadius: Float,
    knockbackStrength: Float,
    applyNukeStatuses: Boolean,
) {
    // 仅收集本阶段爆炸与冲击波可触及的单位，离开索引回调后再施加伤害。
    val reach = maxOf(outerRadius, shockRadius)
    val unitsSnapshot = ArrayList<mindustry.gen.Unit>()
    Groups.unit.intersect(x - reach, y - reach, 2f * reach, 2f * reach,
        arc.func.Cons<mindustry.gen.Unit> { unitsSnapshot.add(it) })
    for (u in unitsSnapshot) {
        if (!u.isValid || u.dead) continue
        val dist = Mathf.dst(x, y, u.x, u.y)
        if (dist <= outerRadius && maxDamage > 0f) {
            val dmg = buzzardComputeFalloffDamage(dist, maxDamage, innerRadius, outerRadius)
            if (dmg > 0f) {
                // 满穿甲 AP 10：敌方与友方单位均吃无视护甲伤害
                u.damagePierce(dmg)
            }
            if (applyNukeStatuses && u.isValid && !u.dead) {
                u.apply(StatusEffects.burning, 6f * 60f)
                u.apply(StatusEffects.blasted, 4f * 60f)
            }
        }
        if (shockRadius > 0f && knockbackStrength > 0f && dist <= shockRadius && u.isValid && !u.dead) {
            val falloff = (1f - dist / shockRadius).coerceIn(0.08f, 1f)
            val dx = u.x - x
            val dy = u.y - y
            val nx = if (dist > 0.001f) dx / dist else Mathf.cosDeg(Random.nextFloat() * 360f)
            val ny = if (dist > 0.001f) dy / dist else Mathf.sinDeg(Random.nextFloat() * 360f)
            val impulseMag = knockbackStrength * falloff * u.mass().coerceIn(20f, 600f)
            u.impulse(nx * impulseMag, ny * impulseMag)
        }
    }

    if (maxDamage <= 0f || outerRadius <= 0f) return
    val seenBuilds = LinkedHashSet<Building>()
    Vars.indexer.allBuildings(x, y, outerRadius + 64f) { b ->
        seenBuilds.add(b)
    }
    for (b in seenBuilds) {
        if (!b.isValid || b.dead) continue
        if (!buzzardCanDamageBuilding(casterTeam, b)) continue
        val halfSpan = ((b.block.size - 1).coerceAtLeast(0) * Vars.tilesize) * 0.5f
        val dist = (Mathf.dst(x, y, b.x, b.y) - halfSpan).coerceAtLeast(0f)
        if (dist >= outerRadius) continue
        val dmg = buzzardComputeFalloffDamage(dist, maxDamage, innerRadius, outerRadius)
        if (dmg > 0f) {
            b.damage(casterTeam, dmg)
        }
    }
}

private fun buzzardSpawnSafeEmbers(casterTeam: Team, x: Float, y: Float) {
    val maxTileX = Vars.world.width() - 1
    val maxTileY = Vars.world.height() - 1
    if (maxTileX < 0 || maxTileY < 0) return
    val centerTx = (x / Vars.tilesize).roundToInt()
    val centerTy = (y / Vars.tilesize).roundToInt()
    repeat(26) {
        val angle = Random.nextFloat() * 360f
        val distTiles = 1f + Random.nextFloat() * 15f
        val tx = (centerTx + Mathf.cosDeg(angle) * distTiles).roundToInt().coerceIn(0, maxTileX)
        val ty = (centerTy + Mathf.sinDeg(angle) * distTiles).roundToInt().coerceIn(0, maxTileY)
        val tile = Vars.world.tile(tx, ty) ?: return@repeat
        if (tile.solid()) return@repeat
        val build = tile.build
        if (build != null && !buzzardCanDamageBuilding(casterTeam, build)) return@repeat
        Fires.create(tile)
    }
}

private suspend fun dropBuzzardHellbomb(
    casterTeam: Team, tx: Float, ty: Float, epoch: Int, countdownLabelId: Int, departureLine: String,
) {
    Call.effect(Fx.unitDrop, tx, ty, 0f, buzzardRed)
    Call.effect(Fx.landShock, tx, ty, 0f, buzzardOrange)
    Call.effect(Fx.scatheSlash, tx, ty, 0f, buzzardGold)
    Call.effect(Fx.explosion, tx, ty, 0f, buzzardOrange)
    Call.soundAt(Sounds.explosionDull, tx, ty, 0.85f, 0.90f)

    // 直击伤害：1.5 格（12f）全额 2,000
    buzzardApplyBlast(
        casterTeam = casterTeam,
        x = tx,
        y = ty,
        maxDamage = BUZZARD_DIRECT_HIT_DAMAGE,
        innerRadius = BUZZARD_DIRECT_HIT_RADIUS,
        outerRadius = BUZZARD_DIRECT_HIT_RADIUS,
        shockRadius = 0f,
        knockbackStrength = 0f,
        applyNukeStatuses = false,
    )
    // 触地小爆：伤害 100，内圈 1 格（8f），外圈 3 格（24f），冲击波 6 格（48f）轻微击退
    buzzardApplyBlast(
        casterTeam = casterTeam,
        x = tx,
        y = ty,
        maxDamage = BUZZARD_IMPACT_BLAST_DAMAGE,
        innerRadius = BUZZARD_IMPACT_INNER_RADIUS,
        outerRadius = BUZZARD_IMPACT_OUTER_RADIUS,
        shockRadius = BUZZARD_IMPACT_SHOCK_RADIUS,
        knockbackStrength = 8f,
        applyNukeStatuses = false,
    )

    // T = 10.0s ~ 10.8s：0.8 秒嵌地引信（4 拍 × 200ms 闪光）
    for (step in 0 until 4) {
        if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
        val remainTenth = 8 - step * 2
        val labelText = if (step % 2 == 0) {
            "[red]弹头嵌地引爆中\n[white]☢ 0.${remainTenth}s ☢"
        } else {
            "[white]☢ 地狱火引信临界 ☢\n[gold]0.${remainTenth}s"
        }
        if (step == 0) {
            Call.soundAt(Sounds.uiNotify, tx, ty, 0.55f, 1.25f)
        }
        Call.label(labelText, countdownLabelId, 0.35f, tx, ty + 24f)
        Call.effect(Fx.scatheLight, tx, ty, 0f, buzzardWhiteHot)
        delay(BUZZARD_FUSE_MS / 4L)
    }

    if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return

    // 主核爆精准伤害 + 45 格强力冲击波
    buzzardApplyBlast(
        casterTeam = casterTeam,
        x = tx,
        y = ty,
        maxDamage = BUZZARD_NUKE_DAMAGE,
        innerRadius = BUZZARD_NUKE_INNER_RADIUS,
        outerRadius = BUZZARD_NUKE_OUTER_RADIUS,
        shockRadius = BUZZARD_NUKE_SHOCK_RADIUS,
        knockbackStrength = 34f,
        applyNukeStatuses = true,
    )

    // 干净厚重的核爆音效（去除机械感与刺耳高频叠音）
    Call.soundAt(Sounds.explosionReactor2, tx, ty, 1.15f, 0.78f)
    Call.soundAt(Sounds.explosionCore, tx, ty, 0.95f, 0.82f)
    Call.sound(Sounds.explosionReactor2, 0.32f, 0.78f, 0f)

    // 中心多重核爆特效
    Call.effect(Fx.impactReactorExplosion, tx, ty, 0f, buzzardWhiteHot)
    Call.effect(Fx.reactorExplosion, tx, ty, 0f, buzzardOrange)
    Call.effect(Fx.coreExplosion, tx, ty, 0f, buzzardGold)
    Call.effect(Fx.scatheExplosion, tx, ty, 0f, buzzardRed)
    Call.effect(Fx.titanExplosionLarge, tx, ty, 0f, buzzardOrange)

    // 余烬跳过友方建筑和不可破坏建筑。
    buzzardSpawnSafeEmbers(casterTeam, tx, ty)

    // 升腾蘑菇云演出
    delay(120L)
    if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
    Call.effect(Fx.titanSmokeLarge, tx, ty, 0f, buzzardOrange)

    delay(120L)
    if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
    Call.effect(Fx.smokeAoeCloud, tx, ty, 0f, buzzardSmoke)

    // 延迟 ~450ms（T = 11.25s）在公屏广播秃鹫1号离场台词
    delay(210L)
    if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
    broadcast(
        "[orange][秃鹫1号] [white]$departureLine".with(),
        quite = true,
    )

    // 蘑菇云分波升腾与辐射余尘（6 波）
    for (wave in 1..6) {
        delay(420L)
        if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) break
        val stemY = ty + wave * 18f
        Call.effect(Fx.titanSmokeLarge, tx, stemY, 0f, if (wave <= 2) buzzardOrange else buzzardSmoke)
        Call.effect(Fx.heatReactorSmoke, tx + Random.nextFloat() * 32f - 16f, ty + Random.nextFloat() * 32f - 16f, 0f, buzzardGold)
        if (wave >= 3) {
            val capSpread = (wave - 2) * 20f
            Call.effect(Fx.smokeAoeCloud, tx - capSpread, stemY + 12f, 0f, buzzardSmoke)
            Call.effect(Fx.smokeAoeCloud, tx + capSpread, stemY + 12f, 0f, buzzardSmoke)
            Call.effect(Fx.scatheLight, tx, stemY + 8f, 0f, buzzardGold)
        }
    }
}

// 1 格 = 1 米。单弹数据参考 https://helldiversotl.com/research/buzzard
private class BuzzardRound(
    val direct: Float, val blast: Float, val inner: Float, val outer: Float,
    val shock: Float, val push: Float, val slowFalloff: Boolean = false,
) {
    fun damage(distance: Float): Float {
        if (distance <= inner) return blast
        if (distance >= outer) return 0f
        val t = (distance - inner) / (outer - inner)
        return blast * (1f - if (slowFalloff) t * t else kotlin.math.sqrt(t))
    }
}

private val heavyImpact = BuzzardRound(BUZZARD_DIRECT_HIT_DAMAGE, BUZZARD_IMPACT_BLAST_DAMAGE,
    BUZZARD_IMPACT_INNER_RADIUS, BUZZARD_IMPACT_OUTER_RADIUS, BUZZARD_IMPACT_SHOCK_RADIUS, 40f)
private val heavyExplosion = BuzzardRound(0f, 1500f, 10f * Vars.tilesize, 25f * Vars.tilesize, 35f * Vars.tilesize, 40f, true)
private val carpetBomb = BuzzardRound(2000f, 1500f, 5.3f * Vars.tilesize, 16f * Vars.tilesize, 20f * Vars.tilesize, 40f)
private val cannonRound = BuzzardRound(600f, 300f, 2f * Vars.tilesize, 4f * Vars.tilesize, 5.5f * Vars.tilesize, 30f)
private val pursuitRound = BuzzardRound(200f, 600f, 2.5f * Vars.tilesize, 5f * Vars.tilesize, 7f * Vars.tilesize, 50f)
private val gasRound = BuzzardRound(1500f, 0f, 1f * Vars.tilesize, 12f * Vars.tilesize, 15f * Vars.tilesize, 40f)

// 先在单位索引里一次选出直击对象，同时收集冲击圈内单位。只在退出查询后结算。
private fun supportHit(team: Team, x: Float, y: Float, round: BuzzardRound,
    units: MutableList<mindustry.gen.Unit>, builds: MutableSet<Building>, eagleAircraft: Int? = null,
    protectDerelict: Boolean = eagleAircraft != null, preferred: mindustry.gen.Unit? = null,
    staggerTicks: Float = 0f) {
    val shock = round.shock
    val directOnly = round.blast == 0f && round.push == 0f
    units.clear()
    builds.clear()
    var direct: mindustry.gen.Unit? = null
    var nearest = Float.POSITIVE_INFINITY
    Groups.unit.intersect(x - shock, y - shock, shock * 2f, shock * 2f,
        arc.func.Cons<mindustry.gen.Unit> { u ->
            if (u.isValid && !u.dead && u.id != eagleAircraft) {
                if (!directOnly) units.add(u)
                if (round.direct > 0f) {
                    val d2 = u.dst2(x, y)
                    if ((u === preferred || d2 < nearest) && d2 <= u.hitSize * u.hitSize * 0.25f) {
                        direct = u
                        nearest = if (u === preferred) -1f else d2
                    }
                }
            }
        })
    val hit = if (direct == null && round.direct > 0f) Vars.world.buildWorld(x, y) else null
    // 机枪普通弹没有爆炸和击退，不走范围伤害、建筑收集及距离计算。
    if (directOnly) {
        direct?.damagePierce(round.direct)
        if (staggerTicks > 0f) direct?.takeIf { it.isValid && !it.dead }?.apply(StatusEffects.unmoving, staggerTicks)
        if (hit != null && hit.isValid && !hit.dead && buzzardCanDamageBuilding(team, hit) &&
            (!protectDerelict || hit.team != Team.derelict)) hit.damage(team, round.direct)
        return
    }
    if (hit != null && (protectDerelict || round.blast == 0f)) builds.add(hit)
    if (round.blast > 0f) {
        Vars.indexer.allBuildings(x, y, round.outer + 64f) { b ->
            // 大建筑仍按占地边缘测距。先剔除外接方框以外的候选，避免无效入集合。
            val reach = round.outer + b.block.size * Vars.tilesize * 0.5f
            if ((b === hit || (kotlin.math.abs(b.x - x) <= reach && kotlin.math.abs(b.y - y) <= reach)) &&
                buzzardCanDamageBuilding(team, b) && (!protectDerelict || b.team != Team.derelict)) builds.add(b)
        }
    }
    for (u in units) {
        if (!u.isValid || u.dead) continue
        val d = u.dst(x, y)
        if (d > shock && u !== direct) continue
        val splash = if (round.blast > 0f) round.damage(d) else 0f
        val damage = splash + if (u === direct) round.direct else 0f
        if (damage > 0f) u.damagePierce(damage)
        if (u.isValid && !u.dead && d > 0f && d < shock && round.push > 0f) {
            val impulse = round.push * (1f - d / shock) * u.mass().coerceIn(20f, 600f) / d
            u.impulse((u.x - x) * impulse, (u.y - y) * impulse)
        }
    }
    for (b in builds) {
        if (!b.isValid || b.dead || !buzzardCanDamageBuilding(team, b) ||
            (protectDerelict && b.team == Team.derelict)) continue
        val half = b.block.size * Vars.tilesize * 0.5f
        val dx = (kotlin.math.abs(b.x - x) - half).coerceAtLeast(0f)
        val dy = (kotlin.math.abs(b.y - y) - half).coerceAtLeast(0f)
        val damage = round.damage(Mathf.len(dx, dy)) + if (b === hit) round.direct else 0f
        if (damage > 0f) b.damage(team, damage)
    }
}

private fun eagleDropFx(x: Float, y: Float) {
    Call.effect(Fx.unitDrop, x, y, 0f, eagleGold)
    Call.soundAt(Sounds.explosionDull, x, y, 0.8f, 0.85f)
}

private fun heavyImpactFx(x: Float, y: Float) {
    eagleDropFx(x, y)
    Call.effect(Fx.landShock, x, y, 0f, eagleOrange)
    Call.effect(Fx.scatheSlash, x, y, 0f, buzzardWhiteHot)
}

private fun heavyExplosionFx(x: Float, y: Float) {
    Call.soundAt(Sounds.explosionReactor2, x, y, 1f, 0.9f)
    Call.effect(Fx.scatheLight, x, y, 0f, buzzardWhiteHot)
    Call.effect(Fx.titanExplosionLarge, x, y, 0f, eagleOrange)
    Call.effect(Fx.scatheExplosion, x, y, 0f, eagleGold)
    Call.effect(Fx.dynamicWave, x, y, heavyExplosion.shock, buzzardWhiteHot)
    Call.effect(Fx.titanSmokeLarge, x, y, 0f, eagleSmoke)
}

private suspend fun runHeavyBarrage(team: Team, tx: Float, ty: Float, dx: Float, dy: Float, epoch: Int) {
    val units = ArrayList<mindustry.gen.Unit>()
    val builds = LinkedHashSet<Building>()
    val spacing = 30f * Vars.tilesize
    val lights = IntArray(6) { -1 }
    // 轰炸机每 400 ms 前进 30 格。第 i 枚触地时第 i-2 枚引爆，越界弹不堆叠到边界。
    try {
        for (i in 0 until lights.size + 2) {
            if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
            val x = tx + dx * spacing * i
            val y = ty + dy * spacing * i
            if (i < lights.size && Vars.world.tileWorld(x, y) != null) {
                lights[i] = buzzardCreateGlobalLight(x, y, 5f, eagleRed)
                heavyImpactFx(x, y)
                supportHit(team, x, y, heavyImpact, units, builds)
            }
            val armed = i - 1
            if (armed in lights.indices && lights[armed] >= 0) {
                Call.effect(Fx.scatheLight, tx + dx * spacing * armed, ty + dy * spacing * armed, 0f, buzzardWhiteHot)
            }
            val det = i - 2
            if (det >= 0 && lights[det] >= 0) {
                val bx = tx + dx * spacing * det
                val by = ty + dy * spacing * det
                buzzardRemoveGlobalMarker(lights[det])
                lights[det] = -1
                supportHit(team, bx, by, heavyExplosion, units, builds)
                heavyExplosionFx(bx, by)
            }
            delay(BUZZARD_FUSE_MS / 2)
        }
    } finally {
        for (id in lights) buzzardRemoveGlobalMarker(id)
    }
}

// 每 40 ms 每侧打出三发，沿航线分开落点。只给中间一对绘制曳光，保持原有演出频率。
private suspend fun runBuzzardStrafe(team: Team, tx: Float, ty: Float, dx: Float, dy: Float, epoch: Int) {
    val units = ArrayList<mindustry.gen.Unit>()
    val builds = LinkedHashSet<Building>()
    val length = strafeStrike.pathTiles * Vars.tilesize.toFloat()
    val batches = 25
    val pairs = 3
    for (step in 0 until batches) {
        if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
        val plane = strafeStrike.exitDist * (step * 40f / strafeStrike.exitMs.toFloat())
        for (pair in 0 until pairs) for (barrel in 0..1) {
            val along = length * (step * pairs + pair) / (batches * pairs - 1)
            val side = if (barrel == 0) -1f else 1f
            val offset = (side * 1.5f + Mathf.range(0.75f)) * Vars.tilesize
            val x = tx + dx * along - dy * offset
            val y = ty + dy * along + dx * offset
            if (Vars.world.tileWorld(x, y) == null) continue
            val mx = tx + dx * plane - dy * side * 14f
            val my = ty + dy * plane + dx * side * 14f
            if (pair == 1) Call.effect(Fx.pointBeam, mx, my, 0f, buzzardGold, Vec2(x, y))
            Call.effect(Fx.explosion, x, y, 0f, buzzardOrange)
            if (pair == 1 && barrel == step % 2) {
                Call.effect(Fx.colorSparkBig, x, y, 0f, buzzardGold)
                if (step % 2 == 0) Call.soundAt(Sounds.shootDisperse, x, y, 0.8f, 0.84f)
            }
            supportHit(team, x, y, cannonRound, units, builds)
        }
        delay(40L)
    }
}

private class BuzzardMissile(
    var x: Float, var y: Float, var vx: Float, var vy: Float,
    var target: mindustry.gen.Unit?, val endTick: Int,
) {
    val targetId = target?.id()
    var trailX = x
    var trailY = y
}

// 每 180 ms 空爆一枚母弹。统一推进在途子弹，不给每枚导弹单独开协程或做全图寻敌。
private suspend fun runBuzzardPursuit(team: Team, tx: Float, ty: Float, dx: Float, dy: Float, epoch: Int) {
    val units = ArrayList<mindustry.gen.Unit>()
    val builds = LinkedHashSet<Building>()
    val candidates = ArrayList<mindustry.gen.Unit>(16)
    val missiles = ArrayList<BuzzardMissile>(16)
    val seek = 35f * Vars.tilesize
    val flightTicks = 8
    val lastRelease = (12 - 1) * 2
    for (tick in 0..(lastRelease + flightTicks)) {
        if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
        if (tick <= lastRelease && tick % 2 == 0) {
            val along = pursuitStrike.pathTiles * Vars.tilesize * (tick.toFloat() / lastRelease)
            val x = tx + dx * along
            val y = ty + dy * along
            if (Vars.world.tileWorld(x, y) != null) {
                Call.effect(Fx.flakExplosionBig, x, y, 0f, buzzardGold)
                Call.soundAt(Sounds.shootDisperse, x, y, 0.6f, 1.15f)
                candidates.clear()
                Groups.unit.intersect(x - seek, y - seek, seek * 2f, seek * 2f,
                    arc.func.Cons<mindustry.gen.Unit> { u ->
                        if (candidates.size < 16 && u.isValid && !u.dead && u.team != team &&
                            u.team != Team.derelict && u.within(x, y, seek)) candidates.add(u)
                    })
                candidates.shuffle()
                for (slot in 0 until 4) {
                    val lateral = (slot - 1.5f) * 7f * Vars.tilesize
                    val forward = (6f + Mathf.range(5f)) * Vars.tilesize
                    missiles.add(BuzzardMissile(x, y, (dx * forward - dy * lateral) / (flightTicks + 1),
                        (dy * forward + dx * lateral) / (flightTicks + 1), candidates.getOrNull(slot), tick + flightTicks))
                }
            }
        }
        for (i in missiles.lastIndex downTo 0) {
            val m = missiles[i]
            val remaining = m.endTick - tick + 1
            val target = m.target
            // 首拍扇形分离。失锁后沿最后航向飞行，不重新搜敌，爆炸仍可误伤友军。
            if (target != null && remaining <= flightTicks) {
                if (!target.isValid || target.dead || target.id() != m.targetId || target.team == team || target.team == Team.derelict) {
                    m.target = null
                } else {
                    m.vx = (target.x - m.x) / remaining
                    m.vy = (target.y - m.y) / remaining
                }
            }
            m.x += m.vx
            m.y += m.vy
            // 首次分离、每两拍和命中时同步轨迹，制导仍逐拍更新。
            if (remaining % 2 == 1) {
                Call.effect(Fx.pointBeam, m.trailX, m.trailY, 0f, buzzardOrange, Vec2(m.x, m.y))
                m.trailX = m.x
                m.trailY = m.y
            }
            if (remaining > 1) continue
            missiles.removeAt(i)
            if (Vars.world.tileWorld(m.x, m.y) == null) continue
            if (i == 0) Call.soundAt(Sounds.explosionDull, m.x, m.y, 0.6f, 1.1f)
            Call.effect(Fx.flakExplosionBig, m.x, m.y, 0f, buzzardOrange)
            supportHit(team, m.x, m.y, pursuitRound, units, builds)
        }
        delay(90L)
    }
}

private val gasColor = Color.valueOf("b5db55")
private val gasWeaknessTicks = 30f * 60f
private val gasPoisonSeconds = 6f
private val gasCloudSeconds = 15f
private class BuzzardGasCloud(val x: Float, val y: Float, val marker: Int, val radius: Float, val weakness: Float, var life: Float = gasCloudSeconds)
private class BuzzardExposure(val unit: mindustry.gen.Unit) {
    var lastContact = -1
    var weakness = 0f
    var poison = 0f
}
private val gasClouds = ArrayList<BuzzardGasCloud>()
private val gasExposures = HashMap<Int, BuzzardExposure>()
private var gasElapsed = 0f
private var gasTick = 0

private fun exposeToBuzzardGas(u: mindustry.gen.Unit, weakness: Float) {
    if (!u.isValid || u.dead) return
    val exposure = gasExposures[u.id]?.takeIf { it.unit === u }
        ?: BuzzardExposure(u).also { gasExposures[u.id] = it }
    if (exposure.lastContact == gasTick && exposure.weakness >= weakness) return
    exposure.lastContact = gasTick
    exposure.weakness = weakness
    u.apply(StatusEffects.sapped, exposure.weakness)
    exposure.poison = gasPoisonSeconds
}

// 各平台共用毒云、接触记录和余毒。直击先按各自的建筑保护规则结算。
private fun createGasCloud(x: Float, y: Float, units: List<mindustry.gen.Unit>, round: BuzzardRound = gasRound,
    weakness: Float = if (round === gasRound) gasWeaknessTicks else 5f * 60f) {
    val marker = allocBuzzardMarkerId()
    createStratagemGlobalMarker(activeBuzzardGlobalMarkers, marker,
        stoneDisc(x, y, round.outer, gasColor.cpy().a(0.19f), Layer.groundUnit - 1f, 32))
    gasClouds.add(BuzzardGasCloud(x, y, marker, round.outer, weakness))
    // 复用落地时的快照，首拍就挂上状态，避免单位被冲击波推出云区后漏算。
    for (u in units) if (u.within(x, y, round.outer)) exposeToBuzzardGas(u, weakness)
    Call.effect(Fx.dynamicWave, x, y, round.shock, gasColor)
    Call.effect(Fx.smokeAoeCloud, x, y, 0f, gasColor)
}

private fun updateBuzzardGas(dt: Float) {
    gasTick++
    // 每个单位独立记录是否仍在任一毒云内。多枚弹、不同玩家的毒云都只刷新一份中毒。
    gasClouds.removeAll { cloud ->
        val radius = cloud.radius
        cloud.life -= dt
        if (cloud.life <= 0f) {
            buzzardRemoveGlobalMarker(cloud.marker)
            true
        } else {
            Groups.unit.intersect(cloud.x - radius, cloud.y - radius, radius * 2f, radius * 2f,
                arc.func.Cons<mindustry.gen.Unit> { u ->
                    if (u.within(cloud.x, cloud.y, radius)) exposeToBuzzardGas(u, cloud.weakness)
                })
            if ((gasTick + cloud.marker) % 4 == 0) {
                val angle = Mathf.random(360f)
                Call.effect(Fx.smokeAoeCloud, cloud.x + Mathf.cosDeg(angle) * radius * 0.55f,
                    cloud.y + Mathf.sinDeg(angle) * radius * 0.55f, 0f, gasColor)
            }
            false
        }
    }
    val it = gasExposures.entries.iterator()
    while (it.hasNext()) {
        val (id, exposure) = it.next()
        val u = exposure.unit
        if (!u.isValid || u.dead || u.id != id) {
            it.remove()
            continue
        }
        u.damagePierce(25f * minOf(dt, exposure.poison))
        if (exposure.lastContact != gasTick) {
            // 离开最后一片毒云（含云消散）后按来源保留弱化，毒伤延续 6 秒。
            if (exposure.lastContact == gasTick - 1 && u.isValid && !u.dead) {
                u.apply(StatusEffects.sapped, exposure.weakness)
            }
            exposure.poison -= dt
        }
        if (exposure.poison <= 0f || !u.isValid || u.dead) it.remove()
    }
}

listen(EventType.Trigger.update) {
    if (gasClouds.isEmpty() && gasExposures.isEmpty()) return@listen
    if (!Vars.state.isPlaying || Vars.state.isPaused) return@listen
    gasElapsed += arc.util.Time.delta / 60f
    if (gasElapsed < 0.2f) return@listen
    updateBuzzardGas(gasElapsed)
    gasElapsed = 0f
}

private suspend fun runBuzzardCarpet(team: Team, tx: Float, ty: Float, dx: Float, dy: Float,
    epoch: Int, strike: BuzzardStrike) {
    // 首弹锚定信标，其余弹沿航向交错覆盖 30 格宽的投弹带，越界弹不堆积在地图边缘。
    val lanes = floatArrayOf(0f, -15f, 7.5f, -7.5f, 15f)
    val units = ArrayList<mindustry.gen.Unit>()
    val builds = LinkedHashSet<Building>()
    val gas = strike == gasStrike
    val count = if (gas) 12 else 25
    val spacing = strike.pathTiles.toFloat() / (count - 1)
    for (i in 0 until count) {
        if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return
        val along = if (i == 0) 0f else (i * spacing + Mathf.range(2f)) * Vars.tilesize
        val across = when {
            i == 0 -> 0f
            gas -> Mathf.range(5f) * Vars.tilesize
            else -> (lanes[i % lanes.size] + Mathf.range(5f)) * Vars.tilesize
        }
        val x = tx + dx * along - dy * across
        val y = ty + dy * along + dx * across
        if (Vars.world.tileWorld(x, y) != null) {
            if (i % 4 == 0) Call.soundAt(Sounds.explosionDull, x, y, 0.60f, 1.05f)
            if (gas) {
                supportHit(team, x, y, gasRound, units, builds)
                createGasCloud(x, y, units)
            } else if (strike == carpetStrike) {
                supportHit(team, x, y, carpetBomb, units, builds)
                Call.effect(Fx.titanExplosionLarge, x, y, 0f, buzzardOrange)
                Call.effect(Fx.dynamicWave, x, y, carpetBomb.shock, buzzardWhiteHot)
                Call.effect(Fx.titanSmokeLarge, x, y, 0f, buzzardSmoke)
            } else {
                dropNapalm(team, x, y, units, builds)
            }
        }
        delay(if (gas) 180L else 80L)
    }
    delay(450L)
}

private fun launchBuzzardStrike(
    casterTeam: Team,
    tx: Float,
    ty: Float,
    epoch: Int,
    flightAngle: Float,
    strike: BuzzardStrike,
    used: Int,
) {
    val radio = buzzardRadio.getValue(strike)
    // 只在同一玩家本局再次呼叫时穿插返场台词。末次不再提示玩家继续呼叫。
    val returning = used > 1 && Random.nextInt(3) == 0
    val approachLine = if (returning) buzzardReturnLines.random() else radio.approach.random()
    val departureLine = if (!returning && used < skillsCore.buzzardLimit(strike.code) && Random.nextInt(5) == 0) {
        buzzardPatrolLines.random()
    } else radio.departure.random()
    val job = launch(Dispatchers.game) {
        var beamCoreId = -1
        var beamHaloId = -1
        var minimapId = -1
        var beaconLightId = -1
        var countdownLabelId = -1
        var bomberJob: Job? = null
        var completedNormally = false
        var pathId = -1

        try {
            if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch

            Call.soundAt(Sounds.uiNotify, tx, ty, 0.8f, 1.1f)

            beamCoreId = buzzardCreateGlobalLine(
                tx, ty, tx, ty + BUZZARD_BEACON_BEAM_HEIGHT,
                stroke = 3.2f,
                color1 = buzzardRed,
                color2 = buzzardRed.cpy().a(0.15f),
                drawLayer = Layer.effect + 1f,
                withLight = true,
            )
            beamHaloId = buzzardCreateGlobalLine(
                tx, ty, tx, ty + BUZZARD_BEACON_BEAM_HEIGHT,
                stroke = 9.5f,
                color1 = buzzardRed.cpy().a(0.36f),
                color2 = buzzardRed.cpy().a(0.03f),
                drawLayer = Layer.effect,
                withLight = true,
            )
            minimapId = buzzardCreateGlobalMinimapPulse(tx, ty, 18f, 3.0f, buzzardRed)
            beaconLightId = buzzardCreateGlobalLight(tx, ty, 16f, buzzardRed.cpy().a(0.85f))
            countdownLabelId = allocBuzzardLabelId()
            activeBuzzardGlobalLabels.add(countdownLabelId)

            val dx = Mathf.cosDeg(flightAngle)
            val dy = Mathf.sinDeg(flightAngle)
            val path = strike.pathTiles * Vars.tilesize
            if (strike != hellbombStrike) pathId = buzzardCreateGlobalLine(tx, ty, tx + dx * path, ty + dy * path,
                1.5f, buzzardOrange, buzzardRed.cpy().a(0.4f), Layer.effect, false)
            val strikeStartAt = System.currentTimeMillis()
            var bomberSpawned = false
            var lastShownSec = -1

            while (buzzardSessionEpoch.get() == epoch && Vars.state.isPlaying) {
                val elapsed = System.currentTimeMillis() - strikeStartAt
                if (elapsed >= strike.callInMs) break

                val remainSec = ceil((strike.callInMs - elapsed) / 1000.0).toInt().coerceAtLeast(1)
                if (remainSec != lastShownSec) {
                    lastShownSec = remainSec
                    val titleLabel = if (strike == hellbombStrike) "☢ ${strike.title} ☢" else strike.title
                    val warnPrefix = if (remainSec <= 3) "[red]即将投弹" else "[red]$titleLabel"
                    Call.label(
                        "$warnPrefix\n[gold]倒计时: [white]${remainSec}s",
                        countdownLabelId,
                        1.4f,
                        tx,
                        ty + 28f,
                    )
                    if (remainSec <= 3) {
                        Call.soundAt(Sounds.uiNotify, tx, ty, 0.65f, 1.2f + (3 - remainSec) * 0.08f)
                    }
                }

                if (!bomberSpawned && elapsed >= strike.callInMs - BUZZARD_APPROACH_MS) {
                    bomberSpawned = true
                    broadcast(
                        "[orange][秃鹫1号] [white]$approachLine".with(),
                        quite = true,
                    )
                    bomberJob = launchBuzzardBomberFlyover(tx, ty, epoch, flightAngle, strike)
                }

                delay(100L)
            }

            if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch

            buzzardRemoveGlobalMarker(beamCoreId); beamCoreId = -1
            buzzardRemoveGlobalMarker(beamHaloId); beamHaloId = -1
            buzzardRemoveGlobalMarker(beaconLightId); beaconLightId = -1

            if (strike == hellbombStrike) {
                dropBuzzardHellbomb(casterTeam, tx, ty, epoch, countdownLabelId, departureLine)
                completedNormally = buzzardSessionEpoch.get() == epoch && Vars.state.isPlaying
                return@launch
            }
            buzzardRemoveGlobalLabel(countdownLabelId); countdownLabelId = -1
            when (strike) {
                heavyStrike -> runHeavyBarrage(casterTeam, tx, ty, dx, dy, epoch)
                strafeStrike -> runBuzzardStrafe(casterTeam, tx, ty, dx, dy, epoch)
                pursuitStrike -> runBuzzardPursuit(casterTeam, tx, ty, dx, dy, epoch)
                carpetStrike, napalmStrike, gasStrike -> {
                    buzzardRemoveGlobalMarker(pathId); pathId = -1
                    buzzardRemoveGlobalMarker(minimapId); minimapId = -1
                    runBuzzardCarpet(casterTeam, tx, ty, dx, dy, epoch, strike)
                }
                else -> error("未知秃鹫支援 ${strike.code}")
            }
            if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch
            broadcast("[orange][秃鹫1号] [white]$departureLine".with(), quite = true)
            completedNormally = true
        } finally {
            buzzardRemoveGlobalMarker(pathId)
            buzzardRemoveGlobalMarker(beamCoreId)
            buzzardRemoveGlobalMarker(beamHaloId)
            buzzardRemoveGlobalMarker(minimapId)
            buzzardRemoveGlobalMarker(beaconLightId)
            buzzardRemoveGlobalLabel(countdownLabelId)
            if (!completedNormally || buzzardSessionEpoch.get() != epoch) {
                bomberJob?.cancel()
            }
        }
    }
    activeBuzzardJobs.add(job)
    job.invokeOnCompletion { activeBuzzardJobs.remove(job) }
}

private fun cleanupAllBuzzardState() {
    buzzardSessionEpoch.incrementAndGet()

    buzzardAimStates.values.forEach { it.cancelReason = "对局重置或脚本卸载" }
    buzzardAimStates.clear()
    napalmPatches.clear()
    napalmBurns.clear()
    napalmElapsed = 0f
    gasClouds.clear()
    gasExposures.clear()
    gasElapsed = 0f
    gasTick = 0

    activeBuzzardJobs.toList().forEach { it.cancel() }
    activeBuzzardJobs.clear()

    activeBuzzardGlobalMarkers.toList().forEach { buzzardRemoveGlobalMarker(it) }
    activeBuzzardGlobalLabels.toList().forEach { buzzardRemoveGlobalLabel(it) }
    activeBuzzardPersonalMarkers.entries.toList().forEach { (id, con) -> buzzardRemovePersonalMarker(con, id) }
    activeBuzzardPersonalLabels.entries.toList().forEach { (id, con) -> buzzardRemovePersonalLabel(con, id) }
}

private fun registerBuzzard(strike: BuzzardStrike) {
    command(strike.code, "3级技能：${strike.title}".with(), commands = SkillCommands) {
        aliases = strike.aliases
        attr(SkillPrecheckLevel3); attr(SkillNoPvp); attr(SkillCooldown(strike.cooldownMs))
        skillBody {
            levelError(player, "3")?.let { returnReply("[red]$it".with()) }
            val uid = PlayerData[player].id
            skillsCore.buzzardBlockReason(uid, strike.code)?.let { returnReply("[red]$it".with()) }
            if (uid in buzzardSettling) returnReply("[yellow]秃鹫支援正在结算，请稍候。".with())
            if (!skillsCore.canAffordSkillCost(player, strike.cost)) {
                returnReply("[red]MDC不足：${strike.title}需要 ${strike.cost} MDC".with())
            }
            val con = player.con?.takeIf { it.isConnected }
                ?: returnReply("[red]无法获取玩家网络连接".with())
            val startUnit = player.unit()?.takeIf { it.isValid && !it.dead }
                ?: returnReply("[red]无法获取当前单位".with())


            val epoch = buzzardSessionEpoch.get()
            val aimKey = player.uuid()
            val aimState = StratagemAimState(strike.title)
            var previewRingId = -1
            var previewLabelId = -1
            var flightAngle = 0f
            var chosenTarget: Vec2? = null
            var abortMessage: String? = null
            buzzardAimStates.putIfAbsent(aimKey, aimState)?.let { existing ->
                returnReply("[yellow]你已处于【{title}】瞄准态，请左键点击 20 格内目标或发送 /n 取消。".with("title" to existing.title))
            }
            try {
                previewRingId = buzzardCreatePersonalShape(
                    con = con,
                    x = startUnit.x,
                    y = startUnit.y,
                    radius = BUZZARD_THROW_RANGE,
                    sides = 48,
                    stroke = 2.4f,
                    color = buzzardRed,
                    drawLayer = Layer.effect,
                )
                previewLabelId = allocBuzzardLabelId()
                activeBuzzardPersonalLabels[previewLabelId] = con

                val targeting = when (strike) {
                    hellbombStrike -> "确认空投落点"
                    strafeStrike -> "确认扫射起点，沿自身至落点方向向前扫射 ${strike.pathTiles} 格"
                    pursuitStrike -> "确认首枚母弹分离点，沿航线向前 ${strike.pathTiles} 格释放追踪导弹"
                    gasStrike -> "确认首弹落点，向前 ${strike.pathTiles} 格铺设毒云，离开后仍会弱化 30 秒"
                    else -> "确认首弹落点，沿自身至落点方向向前轰炸 ${strike.pathTiles} 格"
                }
                player.sendMessage(
                    "[red][${strike.title}] [yellow]请在 [white]20 秒[yellow] 内左键点击红圈（自身 20 格）内$targeting（友军单位也会受伤）。本局首次成功呼叫后不可更换秃鹫类型；左键点击圈外或聊天输入 [gold]/n[yellow] 可取消（不扣 MDC、不进冷却）。"
                )
                Call.soundAt(con, Sounds.uiNotify, startUnit.x, startUnit.y, 0.7f, 1.15f)

                // 若玩家刚点完技能菜单仍按住左键，先等待松手（最多 1.2s）防止误触
                var releaseWait = 0L
                while (releaseWait < BUZZARD_AIM_RELEASE_MAX_MS) {
                    if (aimState.cancelReason != null) {
                        abortMessage = "[yellow][${strike.title}] 已取消呼叫：${aimState.cancelReason}（未扣除 MDC，不进入冷却）。"
                        break
                    }
                    if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying || player.con !== con || !con.isConnected || player.dead()) {
                        abortMessage = "[yellow][${strike.title}] 瞄准态已中断，呼叫取消（未扣除 MDC，不进入冷却）。"
                        break
                    }
                    if (!player.shooting && player.unit()?.isShooting != true) break
                    delay(60L)
                    releaseWait += 60L
                }

                if (abortMessage == null && (player.shooting || player.unit()?.isShooting == true)) {
                    abortMessage = "[yellow]请松开左键后重新呼叫，未扣费。"
                }
                if (abortMessage == null) {
                    aimState.tapPending = false
                    aimState.ignoreInitialRelease = false

                    val deadline = System.currentTimeMillis() + BUZZARD_AIM_TIMEOUT_MS
                    var lastSyncAt = 0L
                    var lastLabelSec = -1

                    while (System.currentTimeMillis() < deadline) {
                        val cancel = aimState.cancelReason
                        if (cancel != null) {
                            abortMessage = "[yellow][${strike.title}] 已取消呼叫：$cancel（未扣除 MDC，不进入冷却）。"
                            break
                        }
                        if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) {
                            abortMessage = "[yellow][${strike.title}] 地图状态变化，已取消呼叫（未扣除 MDC，不进入冷却）。"
                            break
                        }
                        if (player.con !== con || !con.isConnected || player.dead()) {
                            abortMessage = "[yellow][${strike.title}] 单位失效或已断开连接，已取消呼叫（未扣除 MDC，不进入冷却）。"
                            break
                        }
                        val curUnit = player.unit()?.takeIf { it.isValid && !it.dead }
                        if (curUnit == null) {
                            abortMessage = "[yellow][${strike.title}] 无法获取当前单位，已取消呼叫（未扣除 MDC，不进入冷却）。"
                            break
                        }

                        val now = System.currentTimeMillis()
                        val remainSec = ceil((deadline - now) / 1000.0).toInt().coerceAtLeast(1)
                        if (now - lastSyncAt >= BUZZARD_AIM_SYNC_INTERVAL_MS) {
                            lastSyncAt = now
                            buzzardMovePersonalMarker(con, previewRingId, curUnit.x, curUnit.y)
                            if (remainSec != lastLabelSec) {
                                lastLabelSec = remainSec
                                runCatching {
                                    Call.label(
                                        con,
                                        "[red]${strike.title} 瞄准中 (${remainSec}s)\n[gold]左键圈内选点 ｜ 左键圈外或发送 /n 取消",
                                        previewLabelId,
                                        1.4f,
                                        curUnit.x,
                                        curUnit.y + BUZZARD_THROW_RANGE + 14f,
                                    )
                                }
                            }
                        }

                        var clickX = Float.NaN
                        var clickY = Float.NaN
                        if (aimState.tapPending) {
                            clickX = aimState.tappedWorldX
                            clickY = aimState.tappedWorldY
                            aimState.tapPending = false
                        } else if (player.shooting || curUnit.isShooting) {
                            clickX = if (player.mouseX != 0f || player.mouseY != 0f) player.mouseX else curUnit.aimX
                            clickY = if (player.mouseX != 0f || player.mouseY != 0f) player.mouseY else curUnit.aimY
                        }

                        if (!clickX.isNaN() && !clickY.isNaN()) {
                            val dist = Mathf.dst(curUnit.x, curUnit.y, clickX, clickY)
                            if (dist > BUZZARD_THROW_RANGE) {
                                abortMessage = "[yellow][${strike.title}] 点击位置超出自身 20 格范围，已取消呼叫（未扣除 MDC，不进入冷却）。"
                                break
                            }
                            if (Vars.world.tileWorld(clickX, clickY) == null) {
                                abortMessage = "[yellow]落点在地图外，已取消呼叫。"
                                break
                            }
                            flightAngle = if (Vars.world.tileWorld(clickX, clickY) === curUnit.tileOn()) curUnit.rotation else curUnit.angleTo(clickX, clickY)
                            chosenTarget = Vec2(clickX, clickY)
                            break
                        }

                        delay(50L)
                    }

                    if (chosenTarget == null && abortMessage == null) {
                        abortMessage = "[yellow][${strike.title}] 选点已超时（20 秒），已自动取消呼叫（未扣除 MDC，不进入冷却）。"
                    }
                }
            } finally {
                buzzardAimStates.remove(aimKey, aimState)
                buzzardRemovePersonalMarker(con, previewRingId)
                buzzardRemovePersonalLabel(con, previewLabelId)
            }

            val target = chosenTarget
                ?: returnReply("{msg}".with("msg" to (abortMessage ?: "[yellow][${strike.title}] 已取消呼叫（未扣除 MDC，不进入冷却）。")))

            if (buzzardSessionEpoch.get() != epoch || !Vars.state.isPlaying) {
                returnReply("[yellow][${strike.title}] 对局已切换，已取消呼叫（未扣除 MDC，不进入冷却）。".with())
            }
            // 各种秃鹫共享结算锁。异步扣费期间禁止另一个呼叫抢先锁定类型。
            if (PlayerData[player].id != uid) returnReply("[yellow]玩家身份已变更，请重新呼叫。".with())
            if (!buzzardSettling.add(uid)) returnReply("[yellow]秃鹫支援正在结算，请稍候。".with())
            try {
                skillsCore.buzzardBlockReason(uid, strike.code)?.let { returnReply("[red]$it".with()) }
                spendOrAbort(player, strike.cost, strike.code, strike.title) {
                    when {
                        epoch != buzzardSessionEpoch.get() || Vars.state.gameOver || Vars.state.rules.pvp || Vars.state.rules.tags.getBool("@pureNoLevel3Skills") ->
                            "对局已切换或已禁用该技能"
                        else -> skillsCore.buzzardBlockReason(uid, strike.code) ?: levelError(player, "3")
                    }
                }
                val used = skillsCore.recordBuzzardUse(uid, strike.code)
                val angle = if (strike != hellbombStrike) flightAngle else Random.nextFloat() * 360f
                launchBuzzardStrike(player.team(), target.x, target.y, epoch, angle, strike, used)
                runCatching {
                    player.sendMessage("[yellow][秃鹫支援] 本局已选 ${strike.title}，已使用 $used 次，上限 ${skillsCore.buzzardLimit(strike.code)} 次。")
                }.onFailure { failure -> runCatching { logger.warning("秃鹫支援已受理，提示发送失败：${failure.message}") } }
            } finally {
                buzzardSettling.remove(uid)
            }
            runCatching {
                broadcast(
                    "[yellow][秃鹫支援][green]{player.name}[white]使用了[green]${strike.title}[white]技能."
                        .with("player" to player),
                    quite = true,
                )
            }.onFailure { failure -> runCatching { logger.warning("秃鹫支援已受理，广播失败：${failure.message}") } }
        }
    }
}

registerBuzzard(napalmStrike)
registerBuzzard(hellbombStrike)
registerBuzzard(heavyStrike)
registerBuzzard(carpetStrike)
registerBuzzard(strafeStrike)
registerBuzzard(pursuitStrike)
registerBuzzard(gasStrike)

listenPacket2Server<SendChatMessageCallPacket> { con, packet ->
    val player = con.player ?: return@listenPacket2Server true
    val text = packet.message?.trim()?.lowercase() ?: return@listenPacket2Server true
    if (text == "/n" || text == "/cancel" || text == "取消") {
        val uuid = player.uuid()
        val aims = listOfNotNull(buzzardAimStates[uuid], eagleAimStates[uuid])
        if (aims.isNotEmpty()) {
            aims.forEach { it.cancelReason = "你主动取消了释放" }
            return@listenPacket2Server false
        }
    }
    true
}

listen<EventType.TapEvent> { event ->
    val player = event.player ?: return@listen
    val tile = event.tile ?: return@listen
    val uuid = player.uuid()
    // 飞鹰和轨道共用一个瞄准位，秃鹫保持独立。
    listOfNotNull(buzzardAimStates[uuid], eagleAimStates[uuid]).forEach { aimState ->
        if (!aimState.ignoreInitialRelease && !aimState.tapPending) {
            aimState.tappedWorldX = tile.worldx()
            aimState.tappedWorldY = tile.worldy()
            // 飞鹰和轨道按点击时的位置判定，避免轮询间隔内移动导致边界点被误判。
            if (aimState === eagleAimStates[uuid]) {
                val u = player.unit()
                if (u != null) {
                    val x = aimState.tappedWorldX
                    val y = aimState.tappedWorldY
                    aimState.tapDistance = u.dst(x, y)
                    aimState.tapAngle = if (aimState.tapDistance < EAGLE_MIN_DIR_DIST) u.rotation else u.angleTo(x, y)
                }
            }
            aimState.tapPending = true
        }
    }
}

listen<EventType.PlayerLeave> { event ->
    val uuid = event.player.uuid()
    buzzardAimStates.remove(uuid)?.let { it.cancelReason = "玩家已离开" }
    eagleAimStates.remove(uuid)?.let { it.cancelReason = "玩家已离开" }
}

listen<EventType.WorldLoadEvent> {
    cleanupAllBuzzardState()
}

listen<EventType.ResetEvent> {
    cleanupAllBuzzardState()
}

// =========================================================================
// 3级技能：飞鹰近距支援
// 独立 Marker ID 区间 980_000..989_000，Label ID 区间 990_000..999_000
// （与石焚器 910k、skillShop 860k..899k、skillsLotteryUnits 810k..858k 严格无重叠）
// =========================================================================

private val EAGLE_COST_MDC = 50
private val EAGLE_COOLDOWN_MS = 60_000
// 只有原机枪扫射按游戏 UUID 限次，其他载荷不占用扫射次数。
private val EAGLE_STRAFE_MAX_USES = 7
private val eagleStrafeUses = ConcurrentHashMap<String, Int>()
private val eagleStrafeSettling = ConcurrentHashMap.newKeySet<String>()
private fun strafeExhausted(uuid: String) = (eagleStrafeUses[uuid] ?: 0) >= EAGLE_STRAFE_MAX_USES

private val EAGLE_AIM_TIMEOUT_MS = 20_000L
private val EAGLE_AIM_RELEASE_MAX_MS = 1_200L
private val EAGLE_AIM_SYNC_INTERVAL_MS = 120L
private val EAGLE_THROW_RANGE = 20f * Vars.tilesize // 20 格 = 160f

private val EAGLE_APPROACH_MS = 1_450L
private val EAGLE_ROUNDS_PER_STEP = 2
private val EAGLE_EXIT_MS = 700L
private val EAGLE_EXIT_LINE_DELAY_MS = 400L
private val EAGLE_FLIGHT_TICK_MS = 30L
private val EAGLE_BEACON_BEAM_HEIGHT = 420f

// 真实星辉实体与航线参数（1 格 = 1 米 = 8f）
private val EAGLE_MAX_HEALTH = 10_000f
private val EAGLE_APPROACH_DIST = 420f
private val EAGLE_BODY_STRAFE_LEAD = 48f
private val EAGLE_EXIT_DIST = 560f

private val EAGLE_STRAFE_HALF_WIDTH = 3f * Vars.tilesize
private val EAGLE_HE_EVERY_N_SHOTS = 4

private val EAGLE_MARKER_ID_MIN = 980_000
private val EAGLE_MARKER_ID_MAX = 989_000
private val EAGLE_LABEL_ID_MIN = 990_000
private val EAGLE_LABEL_ID_MAX = 999_000

private val eagleMarkerIdCounter = AtomicInteger(EAGLE_MARKER_ID_MIN)
private val eagleLabelIdCounter = AtomicInteger(EAGLE_LABEL_ID_MIN)
private val eagleSessionEpoch = AtomicInteger(0)

private val activeEagleGlobalMarkers = ConcurrentHashMap.newKeySet<Int>()
private val activeEagleGlobalLabels = ConcurrentHashMap.newKeySet<Int>()
private val activeEaglePersonalMarkers = ConcurrentHashMap<Int, NetConnection>()
private val activeEaglePersonalLabels = ConcurrentHashMap<Int, NetConnection>()
private val activeEagleJobs = ConcurrentHashMap.newKeySet<Job>()
private val activeEagleUnits = ConcurrentHashMap<Int, mindustry.gen.Unit>()

private val eagleRed = Color.valueOf("ff2e2e")
private val eagleOrange = Color.valueOf("ff882b")
private val eagleGold = Color.valueOf("ffd45c")
private val eagleSmoke = Color.valueOf("665c57")

// 英文指令沿用原入口，战备方位相对玩家到信标的连线。间距与投放节拍为本服演出参数。
private open class SupportStrike(
    val code: String, val title: String, val callMs: Long, val effect: String,
    val cost: Int, val cooldownMs: Int, val aliases: List<String>,
)

private class EagleStrike(
    code: String, title: String, callMs: Long,
    val steps: Int, val stride: Int, val spacingTiles: Float,
    effect: String, val approach: List<String>, val departure: List<String>,
    aliases: List<String> = emptyList(),
) : SupportStrike(code, title, callMs, effect, EAGLE_COST_MDC, EAGLE_COOLDOWN_MS, aliases)

// 附件中的通用简中字幕按战备语境分配。离场不预报命中、击杀或补给。
private val eagleReady = listOf("“飞鹰”1号空中待命。", "“飞鹰”1号随时待命。", "“飞鹰”1号，时刻履行正义义务。")
private val eagleStrafe = EagleStrike("eaglestrafing", "飞鹰机枪扫射", 2400L, 50, 1, 1f,
    "↑ → → 从信标向前扫射50格，100发，每4发有1发高爆",
    listOf("火力全开！", "即将进攻。", "救兵来了！"), listOf("搞定！"),
    listOf("机枪扫射", "飞鹰扫射", "扫射", "strafing", "strafingrun", "eagleStrafing"))
private val eagleAirstrike = EagleStrike("eagleairstrike", "飞鹰空袭", 4100L, 6, 4, 8f,
    "以信标为中心横向投下6枚炸弹",
    listOf("火力送到家。", "释放正义之力！"), listOf("好好瞧瞧什么叫解放！", "搞定！"))
private val eagleCluster = EagleStrike("eaglecluster", "飞鹰集束炸弹", 4100L, 8, 3, 8f,
    "横向投下8枚集束弹，每枚在空中分出8枚子弹药",
    listOf("尝尝解放！", "火力送到家。"), listOf("传播解放！", "搞定！"))
private val eagleNapalm = EagleStrike("eaglenapalm", "飞鹰凝固汽油弹空袭", 4100L, 4, 6, 12f,
    "横向投下4枚燃烧弹，形成半径18格、持续12.8秒的火场",
    listOf("释放正义之力！", "火力马上就到！"), listOf("好好瞧瞧什么叫解放！", "传播解放！"),
    listOf("飞鹰凝固汽油弹", "飞鹰燃烧弹"))
private val eagleRockets = EagleStrike("eaglerockets", "飞鹰110mm火箭巢", 3400L, 3, 6, 0f,
    "发射3轮双联追踪火箭，优先锁定高T敌军",
    listOf("即将进攻。", "火力全开！"), listOf("搞定！"), listOf("飞鹰火箭巢", "eagle110mm"))
private val eagleHeavy = EagleStrike("eagle500kg", "飞鹰500KG炸弹", 3450L, 1, 1, 0f,
    "沿呼叫方向投下1枚炸弹，触地0.8秒后引爆，伤害半径25格",
    listOf("火力马上就到！", "火力送到家。"), listOf("传播解放！", "搞定！"), listOf("飞鹰500kg"))
private val eagleGas = EagleStrike("eaglegas", "飞鹰毒气空袭", 4100L, 3, 8, 16f,
    "横向投下3枚毒气弹，毒云持续15秒，离开后毒伤6秒、弱化30秒",
    listOf("火力送到家。", "释放正义之力！"), listOf("搞定！", "传播解放！"))
// 庆典飞行只显示飞机，不创建能吸引炮火、被接管或坠毁的战斗单位。
private val eagleFlyBy = SupportStrike(skillsCore.flyByCode, "飞鹰掠过", 2850L,
    "飞鹰掠过蓝色信标，不投弹。每${skillsCore.flyByCapacity}次重新武装${skillsCore.flyByRearmSeconds}秒",
    0, 15_000, listOf("飞鹰庆典飞越", "飞鹰飞越", "“飞鹰”掠过"))
private val eagleStrikes = listOf(eagleStrafe, eagleAirstrike, eagleCluster, eagleNapalm, eagleRockets, eagleHeavy, eagleGas, eagleFlyBy)

// 复用项目的单弹模型。下表依次为直击、爆炸、内圈、外缘、冲击圈和本服击退系数。
// 500KG 两段与毒气弹复用相同数据的 heavyImpact、heavyExplosion 和 gasRound。
private val eagleBullet = BuzzardRound(350f, 0f, 0f, 0f, Vars.tilesize.toFloat(), 0f)
private val eagleHE = BuzzardRound(350f, 350f, 2.5f * Vars.tilesize, 5f * Vars.tilesize, 6.5f * Vars.tilesize, 6f)
private val eagleBomb = BuzzardRound(1500f, 800f, 5f * Vars.tilesize, 10f * Vars.tilesize, 14f * Vars.tilesize, 30f)
private val eagleBomblet = BuzzardRound(20f, 350f, 3f * Vars.tilesize, 6f * Vars.tilesize, 8f * Vars.tilesize, 10f)
private val eagleRocket = BuzzardRound(600f, 300f, 1.6f * Vars.tilesize, 5f * Vars.tilesize, 8f * Vars.tilesize, 15f)

// 锁定星辉单位的 AI：屏蔽原生飞行寻路与武器索敌，仅由飞鹰协程统一维护航线、朝向与扫射
private class EagleLockedAI : CommandAI() {
    override fun updateUnit() {
        // 留空以彻底阻止原生 AI 干预位置、朝向或开火
    }
}

private fun allocEagleMarkerId(): Int = allocStratagemId(eagleMarkerIdCounter, EAGLE_MARKER_ID_MIN, EAGLE_MARKER_ID_MAX) { id ->
    id in activeEagleGlobalMarkers || activeEaglePersonalMarkers.containsKey(id)
}

private fun allocEagleLabelId(): Int = allocStratagemId(eagleLabelIdCounter, EAGLE_LABEL_ID_MIN, EAGLE_LABEL_ID_MAX) { id ->
    id in activeEagleGlobalLabels || activeEaglePersonalLabels.containsKey(id)
}

private fun eagleCreateGlobalLine(
    x1: Float,
    y1: Float,
    x2: Float,
    y2: Float,
    stroke: Float,
    color1: Color,
    color2: Color,
    drawLayer: Float = Layer.effect,
    withLight: Boolean = true,
): Int {
    val id = allocEagleMarkerId()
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
    return createStratagemGlobalMarker(activeEagleGlobalMarkers, id, marker)
}

private fun eagleCreateGlobalLight(x: Float, y: Float, tileRadius: Float, color: Color): Int {
    val id = allocEagleMarkerId()
    val marker = MapObjectives.LightMarker(x.toInt(), y.toInt(), tileRadius, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = -1
        this.light = 1
        this.autoscale = false
    }
    return createStratagemGlobalMarker(activeEagleGlobalMarkers, id, marker)
}

private fun eagleCreateGlobalMinimapPulse(x: Float, y: Float, tileRadius: Float, stroke: Float, color: Color): Int {
    val id = allocEagleMarkerId()
    val marker = MapObjectives.PointMarker(x.toInt(), y.toInt(), tileRadius, stroke, color.cpy()).apply {
        this.pos.set(x, y)
        this.world = -1
        this.minimap = 1
        this.light = -1
        this.autoscale = false
    }
    return createStratagemGlobalMarker(activeEagleGlobalMarkers, id, marker)
}

private fun eagleRemoveGlobalMarker(id: Int) {
    if (id < 0 || !activeEagleGlobalMarkers.remove(id)) return
    removeStratagemMarker(id)
}

private fun eagleRemoveGlobalLabel(id: Int) {
    if (id < 0 || !activeEagleGlobalLabels.remove(id)) return
    runCatching { Call.removeWorldLabel(id) }.onFailure { failure ->
        runCatching { logger.warning("战略配备标签 $id 回收通知失败：${failure.message}") }
    }
}

private fun eagleCreatePersonalShape(
    con: NetConnection,
    x: Float,
    y: Float,
    radius: Float,
    sides: Int,
    stroke: Float,
    color: Color,
    drawLayer: Float = Layer.effect,
): Int {
    val id = allocEagleMarkerId()
    val marker = MapObjectives.ShapeMarker(x, y, radius, 0f).apply {
        this.sides = sides
        this.stroke = stroke
        this.color = color.cpy()
        this.fill = false
        this.outline = false
        this.world = 1
        this.minimap = -1
        this.light = -1
        this.autoscale = false
        control(LMarkerControl.drawLayer, drawLayer.toDouble(), Double.NaN, Double.NaN)
    }
    return createStratagemPersonalMarker(activeEaglePersonalMarkers, con, id, marker)
}

private fun eagleMovePersonalMarker(con: NetConnection, id: Int, x: Float, y: Float) {
    if (id < 0 || !con.isConnected) return
    runCatching { Call.updateMarker(con, id, LMarkerControl.pos, x / 8.0, y / 8.0, Double.NaN) }
}

private fun eagleRemovePersonalMarker(con: NetConnection, id: Int) {
    if (id < 0 || !activeEaglePersonalMarkers.remove(id, con)) return
    removeStratagemMarker(id, con)
}

private fun eagleRemovePersonalLabel(con: NetConnection, id: Int) {
    if (id < 0 || !activeEaglePersonalLabels.remove(id, con)) return
    if (con.isConnected) runCatching { Call.removeWorldLabel(con, id) }.onFailure { failure ->
        runCatching { logger.warning("战略配备个人标签 $id 回收通知失败：${failure.message}") }
    }
}

// 计算从合法地图内起点 (ox, oy) 沿单位方向 (dx, dy) 抵达安全边界矩形的最大允许距离
private fun eagleMaxRayDistance(
    ox: Float,
    oy: Float,
    dx: Float,
    dy: Float,
    minX: Float,
    maxX: Float,
    minY: Float,
    maxY: Float,
): Float {
    var tMax = Float.POSITIVE_INFINITY
    if (dx > 1e-4f) {
        tMax = minOf(tMax, (maxX - ox) / dx)
    } else if (dx < -1e-4f) {
        tMax = minOf(tMax, (minX - ox) / dx)
    }
    if (dy > 1e-4f) {
        tMax = minOf(tMax, (maxY - oy) / dy)
    } else if (dy < -1e-4f) {
        tMax = minOf(tMax, (minY - oy) / dy)
    }
    return if (tMax.isFinite()) tMax.coerceAtLeast(0f) else 0f
}

// 每次出动复用本地查询容器。只读空间索引，退出回调后再伤害，避免实体死亡使迭代失效。
private class EaglePass(val team: Team, val aircraft: Int, val epoch: Int, val storm: Boolean) {
    val units = ArrayList<mindustry.gen.Unit>()
    val builds = LinkedHashSet<Building>()
}

private fun eagleHit(pass: EaglePass, x: Float, y: Float, round: BuzzardRound) =
    supportHit(pass.team, x, y, round, pass.units, pass.builds, pass.aircraft)

// 已有 T1–T4 单位表和地图压力系统的 T5、未知类型估级规则。
private val eagleTargetTiers = buildMap<UnitType, Int> {
    randomT1Units.forEach { put(it, 1) }
    randomT2Units.forEach { put(it, 2) }
    randomT3Units.forEach { put(it, 3) }
    randomT4Units.forEach { put(it, 4) }
    put(UnitTypes.evoke, 1)
    put(UnitTypes.alpha, 1)
    put(UnitTypes.incite, 2)
    put(UnitTypes.beta, 2)
    put(UnitTypes.emanate, 3)
    put(UnitTypes.gamma, 3)
    listOf(UnitTypes.reign, UnitTypes.toxopid, UnitTypes.corvus, UnitTypes.eclipse,
        UnitTypes.oct, UnitTypes.omura, UnitTypes.navanax, UnitTypes.conquer, UnitTypes.collaris,
        UnitTypes.disrupt).forEach { put(it, 5) }
}

private fun eagleTargetTier(type: UnitType): Int = eagleTargetTiers[type] ?: when {
    !type.useUnitCap || (type.health <= 800f && type.hitSize <= 12f) -> 1
    type.health <= 2500f && type.hitSize <= 22f -> 2
    type.health <= 9000f && type.hitSize <= 36f -> 3
    type.health <= 30000f -> 4
    else -> 5
}

private class RocketLock(var x: Float, var y: Float, var target: mindustry.gen.Unit?) {
    val id = target?.id
    fun follow(team: Team) {
        val u = target ?: return
        if (!u.isValid || u.dead || u.id != id || u.team == team || u.team == Team.derelict) {
            target = null // 失锁后沿用最后一次有效坐标，不追踪被复用的实体。
            return
        }
        x = u.x
        y = u.y
    }
}

private fun supportAim(team: Team, x: Float, y: Float, rangeTiles: Float = 12f,
    targetBuildings: Boolean = true): RocketLock {
    val r = rangeTiles * Vars.tilesize
    var best: mindustry.gen.Unit? = null
    var tier = 0
    var largest = 0f
    var nearest = Float.POSITIVE_INFINITY
    Groups.unit.intersect(x - r, y - r, 2f * r, 2f * r, arc.func.Cons<mindustry.gen.Unit> { u ->
        if (u.isValid && !u.dead && u.team != team && u.team != Team.derelict && u.within(x, y, r)) {
            val t = eagleTargetTier(u.type)
            val d = u.dst2(x, y)
            if (t > tier || (t == tier && (u.hitSize > largest || (u.hitSize == largest && d < nearest)))) {
                best = u
                tier = t
                largest = u.hitSize
                nearest = d
            }
        }
    })
    best?.let { return RocketLock(it.x, it.y, it) }
    val aim = RocketLock(x, y, null)
    if (!targetBuildings) return aim
    Vars.indexer.allBuildings(x, y, r) { b ->
        if (b.isValid && !b.dead && b.team != team && b.team != Team.derelict && b.block.destructible) {
            val size = (b.block.size * Vars.tilesize).toFloat()
            val d = Mathf.dst(x, y, b.x, b.y)
            if (d <= r && (size > largest || (size == largest && d < nearest))) {
                largest = size
                nearest = d
                aim.x = b.x
                aim.y = b.y
            }
        }
    }
    return aim
}

private fun trackEagleJob(job: Job) {
    activeEagleJobs.add(job)
    job.invokeOnCompletion { activeEagleJobs.remove(job) }
}

// 已投放的弹药独立于机体存活，换图或卸载仍统一撤销。
private fun eagleDelayed(pass: EaglePass, ms: Long, impact: () -> Unit) {
    trackEagleJob(launch(Dispatchers.game) {
        delay(ms)
        if (eagleSessionEpoch.get() == pass.epoch && Vars.state.isPlaying) impact()
    })
}

private fun eagleDrop(pass: EaglePass, strike: EagleStrike, x: Float, y: Float,
    planeX: Float, planeY: Float, dx: Float, dy: Float) {
    if (strike == eagleRockets) {
        val aim = supportAim(pass.team, x, y)
        for (barrel in 0..1) {
            val side = if (barrel == 0) -1f else 1f
            val offset = side * 0.55f * Vars.tilesize
            val ox = -dy * offset + Mathf.range(0.65f * Vars.tilesize)
            val oy = dx * offset + Mathf.range(0.65f * Vars.tilesize)
            trackEagleJob(launch(Dispatchers.game) {
                var rx = planeX - dy * side * 7f
                var ry = planeY + dx * side * 7f
                // 保留 150 ms 飞行时间，双弹跟踪同一目标，各自保留散布。
                for (remaining in 3 downTo 1) {
                    delay(50L)
                    if (eagleSessionEpoch.get() != pass.epoch || !Vars.state.isPlaying) return@launch
                    aim.follow(pass.team)
                    val nx = rx + (aim.x + ox - rx) / remaining
                    val ny = ry + (aim.y + oy - ry) / remaining
                    Call.effect(Fx.pointBeam, rx, ry, 0f, eagleOrange, Vec2(nx, ny))
                    rx = nx
                    ry = ny
                }
                if (Vars.world.tileWorld(rx, ry) != null) {
                    eagleHit(pass, rx, ry, eagleRocket)
                    Call.effect(Fx.explosion, rx, ry, 0f, eagleOrange)
                    Call.soundAt(Sounds.explosionDull, rx, ry, 0.55f, 1.1f)
                }
            })
        }
        Call.soundAt(Sounds.shootDisperse, planeX, planeY, 0.75f, 0.9f)
        return
    }
    if (strike == eagleCluster) {
        // 母弹在空中散开，不给地面追加母弹直击或中心爆炸。边界逐颗裁掉。
        val angle = Mathf.random(360f)
        val drops = Array(8) { i ->
            val a = angle + i * 45f + Mathf.range(10f)
            val r = (2f + Random.nextFloat() * 5f) * Vars.tilesize
            Vec2(x + Mathf.cosDeg(a) * r, y + Mathf.sinDeg(a) * r)
        }
        Call.effect(Fx.colorSparkBig, x, y + 40f, 0f, eagleGold)
        Call.soundAt(Sounds.explosionDull, x, y, 0.5f, 1.3f)
        for (p in drops) Call.effect(Fx.pointBeam, x, y + 40f, 0f, eagleGold, p)
        eagleDelayed(pass, 180L) {
            for (p in drops) {
                if (Vars.world.tileWorld(p.x, p.y) == null) continue
                eagleHit(pass, p.x, p.y, eagleBomblet)
                Call.effect(Fx.explosion, p.x, p.y, 0f, eagleOrange)
            }
        }
        return
    }
    if (Vars.world.tileWorld(x, y) == null) return
    if (strike == eagleHeavy) heavyImpactFx(x, y) else eagleDropFx(x, y)
    when (strike) {
        eagleAirstrike -> {
            eagleHit(pass, x, y, eagleBomb)
            Call.effect(Fx.scatheExplosion, x, y, 0f, eagleOrange)
            Call.effect(Fx.dynamicWave, x, y, eagleBomb.shock, eagleGold)
            Call.effect(Fx.titanSmokeLarge, x, y, 0f, eagleSmoke)
        }
        eagleNapalm -> dropNapalm(pass.team, x, y, pass.units, pass.builds, pass.aircraft)
        eagleGas -> {
            eagleHit(pass, x, y, gasRound)
            createGasCloud(x, y, pass.units, weakness = if (pass.storm) 5f * 60f else gasWeaknessTicks)
        }
        eagleHeavy -> {
            eagleHit(pass, x, y, heavyImpact)
            val light = eagleCreateGlobalLight(x, y, 5f, eagleRed)
            eagleDelayed(pass, BUZZARD_FUSE_MS / 2) { Call.effect(Fx.scatheLight, x, y, 0f, buzzardWhiteHot) }
            eagleDelayed(pass, BUZZARD_FUSE_MS) {
                eagleRemoveGlobalMarker(light)
                eagleHit(pass, x, y, heavyExplosion)
                heavyExplosionFx(x, y)
            }
        }
    }
}

private fun eagleTriggerCrashEffects(x: Float, y: Float) {
    Call.effect(Fx.massiveExplosion, x, y, 0f, eagleOrange)
    Call.effect(Fx.scatheExplosion, x, y, 0f, eagleRed)
    Call.effect(Fx.smokeAoeCloud, x, y, 0f, eagleSmoke)
    Call.soundAt(Sounds.explosionDull, x, y, 0.95f, 0.85f)
    Call.soundAt(Sounds.explosion, x, y, 0.85f, 0.90f)
}

private fun eagleDespawnUnit(unit: mindustry.gen.Unit) {
    if (unit.isPlayer) runCatching { unit.player?.clearUnit() }
    runCatching { Call.unitDespawn(unit) }
    if (unit.isValid) runCatching { unit.remove() }
}

private fun eagleMaintainUnitControl(
    eagleUnit: mindustry.gen.Unit,
    lockedAi: EagleLockedAI,
    x: Float,
    y: Float,
    vx: Float,
    vy: Float,
    flightAngle: Float,
) {
    if (eagleUnit.isPlayer) {
        runCatching { eagleUnit.player?.clearUnit() }
        eagleUnit.controller(lockedAi)
    } else if (eagleUnit.controller() !== lockedAi) {
        eagleUnit.controller(lockedAi)
    }
    eagleUnit.set(x, y)
    eagleUnit.vel.set(vx, vy)
    eagleUnit.elevation = 1f
    eagleUnit.rotation(flightAngle)
}

private fun launchEagleStrike(
    strike: EagleStrike,
    casterTeam: Team,
    tx: Float,
    ty: Float,
    flightAngle: Float,
    epoch: Int,
    storm: Boolean = false,
) {
    val job = launch(Dispatchers.game) {
        var beamCoreId = -1
        var beamHaloId = -1
        var minimapId = -1
        var beaconLightId = -1
        var countdownLabelId = -1
        var eagleUnit: mindustry.gen.Unit? = null

        // 风暴机群已经在空中，直接切入，不重复呼叫、投放信标或播报无线电。
        val callMs = if (storm) EAGLE_APPROACH_MS else strike.callMs
        val enterAt = callMs - EAGLE_APPROACH_MS
        val dirX = Mathf.cosDeg(flightAngle)
        val dirY = Mathf.sinDeg(flightAngle)
        val perpX = -dirY
        val perpY = dirX

        val worldW = Vars.world.unitWidth().toFloat()
        val worldH = Vars.world.unitHeight().toFloat()
        val margin = minOf(24f, worldW * 0.25f, worldH * 0.25f).coerceAtLeast(8f)
        val minBoundX = margin
        val maxBoundX = (worldW - margin).coerceAtLeast(minBoundX)
        val minBoundY = margin
        val maxBoundY = (worldH - margin).coerceAtLeast(minBoundY)

        val originX = tx.coerceIn(minBoundX, maxBoundX)
        val originY = ty.coerceIn(minBoundY, maxBoundY)
        val maxBackDist = eagleMaxRayDistance(originX, originY, -dirX, -dirY, minBoundX, maxBoundX, minBoundY, maxBoundY)
        val maxFwdDist = eagleMaxRayDistance(originX, originY, dirX, dirY, minBoundX, maxBoundX, minBoundY, maxBoundY)

        val actualApproachDist = minOf(EAGLE_APPROACH_DIST, maxBackDist)
        val passLength = strike.steps * strike.spacingTiles * Vars.tilesize
        val halfRun = (strike.steps - 1) * strike.spacingTiles * Vars.tilesize * 0.5f
        val runStart = when (strike) {
            eagleStrafe -> -EAGLE_BODY_STRAFE_LEAD
            eagleRockets -> -24f * Vars.tilesize
            else -> -halfRun
        }.coerceAtLeast(-actualApproachDist)
        val runEnd = when (strike) {
            eagleStrafe -> passLength - EAGLE_BODY_STRAFE_LEAD
            else -> halfRun
        }.coerceAtMost(maxFwdDist)
        val exitDist = minOf(EAGLE_EXIT_DIST, maxFwdDist)

        var lastEagleX = (originX - dirX * actualApproachDist).coerceIn(minBoundX, maxBoundX)
        var lastEagleY = (originY - dirY * actualApproachDist).coerceIn(minBoundY, maxBoundY)

        try {
            if (eagleSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch

            if (storm) {
                // 只提示即将扫过的航线，无需玩家逐架选点。
                val start = if (strike == eagleStrafe) 0f else -halfRun
                val end = if (strike == eagleStrafe) passLength else halfRun
                beamCoreId = eagleCreateGlobalLine(tx + dirX * start, ty + dirY * start,
                    tx + dirX * end, ty + dirY * end, 1.6f, eagleRed.cpy().a(0.4f), eagleRed)
            } else {
                Call.soundAt(Sounds.uiNotify, tx, ty, 0.8f, 1.15f)

                beamCoreId = eagleCreateGlobalLine(
                    tx, ty, tx, ty + EAGLE_BEACON_BEAM_HEIGHT,
                    stroke = 3.0f,
                    color1 = eagleRed,
                    color2 = eagleRed.cpy().a(0.15f),
                    drawLayer = Layer.effect + 1f,
                    withLight = true,
                )
                beamHaloId = eagleCreateGlobalLine(
                    tx, ty, tx, ty + EAGLE_BEACON_BEAM_HEIGHT,
                    stroke = 8.5f,
                    color1 = eagleRed.cpy().a(0.35f),
                    color2 = eagleRed.cpy().a(0.03f),
                    drawLayer = Layer.effect,
                    withLight = true,
                )
                minimapId = eagleCreateGlobalMinimapPulse(tx, ty, 16f, 2.8f, eagleRed)
                beaconLightId = eagleCreateGlobalLight(tx, ty, 14f, eagleRed.cpy().a(0.85f))
                countdownLabelId = allocEagleLabelId()
                activeEagleGlobalLabels.add(countdownLabelId)
            }

            val strikeStartAt = System.currentTimeMillis()
            var lastShownTenth = -1
            var lastBeepSec = -1

            fun refreshBeaconCountdown(elapsedMs: Long) {
                if (storm) return
                val remainMs = (strike.callMs - elapsedMs).coerceAtLeast(100L)
                val remainTenth = ceil(remainMs / 100.0).toInt().coerceAtLeast(1)
                if (remainTenth != lastShownTenth && (lastShownTenth < 0 || lastShownTenth - remainTenth >= 3 || remainTenth <= 5)) {
                    lastShownTenth = remainTenth
                    val secWhole = remainTenth / 10
                    val secFrac = remainTenth % 10
                    val title = if (strike == eagleStrafe) "[red]↑ → → ${strike.title}" else "[red]${strike.title}"
                    Call.label(
                        "$title\n[gold]倒计时: [white]$secWhole.${secFrac}s",
                        countdownLabelId,
                        0.45f,
                        tx,
                        ty + 26f,
                    )
                }
                val secInt = ceil(remainMs / 1000.0).toInt()
                if (secInt != lastBeepSec && secInt in 1..2) {
                    lastBeepSec = secInt
                    Call.soundAt(Sounds.uiNotify, tx, ty, 0.55f, 1.2f + (2 - secInt) * 0.1f)
                }
            }

            // 各战备按自己的到达时间倒计时，最后 1.45 秒由星辉切入。
            while (eagleSessionEpoch.get() == epoch && Vars.state.isPlaying) {
                val elapsed = System.currentTimeMillis() - strikeStartAt
                if (elapsed >= enterAt) break
                refreshBeaconCountdown(elapsed)
                delay(minOf(50L, enterAt - elapsed))
            }
            if (eagleSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch

            // 真实星辉可被击落，尚未投放的载荷随之中止。
            if (!storm) broadcast(
                "[orange][飞鹰1号] [white]${strike.approach.random()}".with(),
                quite = true,
            )
            Call.soundAt(Sounds.windHowl, tx, ty, 0.50f, 1.05f)

            val lockedAi = EagleLockedAI()
            val spawned = UnitTypes.flare.create(casterTeam).apply {
                set(lastEagleX, lastEagleY)
                elevation = 1f
                rotation(flightAngle)
                maxHealth = EAGLE_MAX_HEALTH
                health = EAGLE_MAX_HEALTH
                apply(StatusEffects.disarmed, 60f * 60f)
                controller(lockedAi)
                add()
                snapInterpolation()
            }
            eagleUnit = spawned
            val pass = EaglePass(casterTeam, spawned.id(), epoch, storm)
            activeEagleUnits[pass.aircraft] = spawned

            val approachDurationMs = EAGLE_APPROACH_MS.toFloat()
            val approachSpan = (runStart + actualApproachDist).coerceAtLeast(0f)
            val approachSpeedPerTick = (approachSpan / (approachDurationMs / 1000f)) / 60f
            var lastTrailAt = 0L

            while (eagleSessionEpoch.get() == epoch && Vars.state.isPlaying) {
                val now = System.currentTimeMillis()
                val elapsed = now - strikeStartAt
                if (elapsed >= callMs) break

                if (!spawned.isValid || spawned.dead || spawned.health <= 0f) {
                    val cx = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.x else lastEagleX
                    val cy = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.y else lastEagleY
                    eagleTriggerCrashEffects(cx, cy)
                    return@launch
                }

                val p = ((elapsed - enterAt) / approachDurationMs).coerceIn(0f, 1f)
                val bodyDist = Mathf.lerp(-actualApproachDist, runStart, p)
                val curX = (originX + dirX * bodyDist).coerceIn(minBoundX, maxBoundX)
                val curY = (originY + dirY * bodyDist).coerceIn(minBoundY, maxBoundY)
                lastEagleX = curX
                lastEagleY = curY

                eagleMaintainUnitControl(
                    eagleUnit = spawned,
                    lockedAi = lockedAi,
                    x = curX,
                    y = curY,
                    vx = dirX * approachSpeedPerTick,
                    vy = dirY * approachSpeedPerTick,
                    flightAngle = flightAngle,
                )

                if (now - lastTrailAt >= 100L) {
                    lastTrailAt = now
                    Call.effect(Fx.missileTrailSmoke, curX - dirX * 10f, curY - dirY * 10f, flightAngle + 180f, eagleOrange)
                }
                refreshBeaconCountdown(elapsed)
                delay(minOf(EAGLE_FLIGHT_TICK_MS, callMs - elapsed))
            }
            if (eagleSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch

            // 抵达起射点前最后一次存活校验
            if (!spawned.isValid || spawned.dead || spawned.health <= 0f) {
                val cx = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.x else lastEagleX
                val cy = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.y else lastEagleY
                eagleTriggerCrashEffects(cx, cy)
                return@launch
            }

            // 到达第一处投放位置，撤掉信标后沿航向依次释放。
            eagleRemoveGlobalMarker(beamCoreId); beamCoreId = -1
            eagleRemoveGlobalMarker(beamHaloId); beamHaloId = -1
            eagleRemoveGlobalMarker(beaconLightId); beaconLightId = -1
            eagleRemoveGlobalMarker(minimapId); minimapId = -1
            eagleRemoveGlobalLabel(countdownLabelId); countdownLabelId = -1

            Call.soundAt(Sounds.windHowl, tx, ty, 0.55f, 0.92f)

            val lastStep = (strike.steps - 1) * strike.stride
            val speed = (runEnd - runStart) / (lastStep.coerceAtLeast(1) * EAGLE_FLIGHT_TICK_MS / 1000f) / 60f
            for (step in 0..lastStep) {
                if (eagleSessionEpoch.get() != epoch || !Vars.state.isPlaying) return@launch

                if (!spawned.isValid || spawned.dead || spawned.health <= 0f) {
                    val cx = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.x else lastEagleX
                    val cy = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.y else lastEagleY
                    eagleTriggerCrashEffects(cx, cy)
                    return@launch
                }

                val stepProgress = step / lastStep.coerceAtLeast(1).toFloat()
                val bodyDist = Mathf.lerp(runStart, runEnd, stepProgress)
                val curX = (originX + dirX * bodyDist).coerceIn(minBoundX, maxBoundX)
                val curY = (originY + dirY * bodyDist).coerceIn(minBoundY, maxBoundY)
                lastEagleX = curX
                lastEagleY = curY

                eagleMaintainUnitControl(
                    eagleUnit = spawned,
                    lockedAi = lockedAi,
                    x = curX,
                    y = curY,
                    vx = dirX * speed,
                    vy = dirY * speed,
                    flightAngle = flightAngle,
                )

                if (step % 3 == 0) {
                    Call.effect(Fx.missileTrailSmoke, curX - dirX * 10f, curY - dirY * 10f, flightAngle + 180f, eagleOrange)
                }

                if (strike != eagleStrafe) {
                    if (step % strike.stride == 0) {
                        val along = step / strike.stride * strike.spacingTiles * Vars.tilesize - halfRun
                        eagleDrop(pass, strike, tx + dirX * along, ty + dirY * along, curX, curY, dirX, dirY)
                    }
                    delay(EAGLE_FLIGHT_TICK_MS)
                    continue
                }

                for (barrel in 0 until EAGLE_ROUNDS_PER_STEP) {
                    val shotIdx = step * EAGLE_ROUNDS_PER_STEP + barrel
                    val totalRounds = (strike.steps * EAGLE_ROUNDS_PER_STEP).toFloat()
                    val alongT = ((shotIdx + Random.nextFloat() * 0.6f) / totalRounds).coerceIn(0f, 1f)
                    val alongDist = alongT * passLength

                    val barrelSign = if (barrel == 0) -1f else 1f
                    val baseLane = barrelSign * (1.0f * Vars.tilesize)
                    val jitter = (Random.nextFloat() * 3.5f - 1.75f) * Vars.tilesize
                    val lateralOffset = (baseLane + jitter).coerceIn(-EAGLE_STRAFE_HALF_WIDTH, EAGLE_STRAFE_HALF_WIDTH)

                    val impactX = tx + dirX * alongDist + perpX * lateralOffset
                    val impactY = ty + dirY * alongDist + perpY * lateralOffset
                    if (Vars.world.tileWorld(impactX, impactY) == null) continue

                    val isHeRound = (shotIdx % EAGLE_HE_EVERY_N_SHOTS) == (EAGLE_HE_EVERY_N_SHOTS - 1)
                    eagleHit(pass, impactX, impactY, if (isHeRound) eagleHE else eagleBullet)

                    // 双联机炮曳光弹线（每步 1 条交替左右炮口）与弹着/高爆特效，控制服务端包量
                    if (barrel == (step % EAGLE_ROUNDS_PER_STEP)) {
                        val muzzleX = curX + dirX * 8f + perpX * (barrelSign * 6f)
                        val muzzleY = curY + dirY * 8f + perpY * (barrelSign * 6f)
                        Call.effect(Fx.pointBeam, muzzleX, muzzleY, 0f, eagleGold, Vec2(impactX, impactY))
                        if (step % 2 == 0) {
                            Call.effect(Fx.shootBigColor, muzzleX, muzzleY, flightAngle, eagleOrange)
                        }
                    }

                    if (isHeRound) {
                        Call.effect(Fx.explosion, impactX, impactY, 0f, eagleOrange)
                        if (shotIdx % 8 == 7) {
                            Call.effect(Fx.colorSparkBig, impactX, impactY, 0f, eagleGold)
                        }
                    } else if (barrel == 0 && step % 2 == 0) {
                        Call.effect(Fx.pointHit, impactX, impactY, 0f, eagleGold)
                    }

                    if (barrel == 0 && step % 2 == 0) {
                        Call.soundAt(Sounds.shootDisperse, impactX, impactY, 0.72f, 1.15f + Random.nextFloat() * 0.16f)
                    } else if (barrel == 1 && step % 6 == 3) {
                        Call.soundAt(Sounds.explosionDull, impactX, impactY, 0.48f, 1.12f + Random.nextFloat() * 0.12f)
                    }
                }

                delay(EAGLE_FLIGHT_TICK_MS)
            }

            // 投放完成，拉升离场并在约 400ms 后播报纯中文离场台词；若拉升途中被击落则坠毁且不播报离场台词
            val exitStartAt = System.currentTimeMillis()
            val exitSpan = (exitDist - runEnd).coerceAtLeast(0f)
            val exitSpeedPerTick = (exitSpan / (EAGLE_EXIT_MS / 1000f)) / 60f
            var exitLineSpoken = storm
            var lastExitTrailAt = 0L

            while (eagleSessionEpoch.get() == epoch && Vars.state.isPlaying) {
                val now = System.currentTimeMillis()
                val exitElapsed = now - exitStartAt
                if (exitElapsed >= EAGLE_EXIT_MS) break

                if (!spawned.isValid || spawned.dead || spawned.health <= 0f) {
                    val cx = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.x else lastEagleX
                    val cy = if (spawned.x.isFinite() && spawned.y.isFinite()) spawned.y else lastEagleY
                    eagleTriggerCrashEffects(cx, cy)
                    return@launch
                }

                val exitP = (exitElapsed / EAGLE_EXIT_MS.toFloat()).coerceIn(0f, 1f)
                val bodyDist = Mathf.lerp(runEnd, exitDist, exitP)
                val curX = (originX + dirX * bodyDist).coerceIn(minBoundX, maxBoundX)
                val curY = (originY + dirY * bodyDist).coerceIn(minBoundY, maxBoundY)
                lastEagleX = curX
                lastEagleY = curY

                eagleMaintainUnitControl(
                    eagleUnit = spawned,
                    lockedAi = lockedAi,
                    x = curX,
                    y = curY,
                    vx = dirX * exitSpeedPerTick,
                    vy = dirY * exitSpeedPerTick,
                    flightAngle = flightAngle,
                )

                if (now - lastExitTrailAt >= 90L) {
                    lastExitTrailAt = now
                    Call.effect(Fx.missileTrailSmoke, curX - dirX * 10f, curY - dirY * 10f, flightAngle + 180f, eagleOrange)
                }

                if (!exitLineSpoken && exitElapsed >= EAGLE_EXIT_LINE_DELAY_MS) {
                    exitLineSpoken = true
                    broadcast(
                        "[orange][飞鹰1号] [white]${strike.departure.random()}".with(),
                        quite = true,
                    )
                }

                delay(EAGLE_FLIGHT_TICK_MS)
            }

            if (eagleSessionEpoch.get() == epoch && Vars.state.isPlaying && spawned.isValid && !spawned.dead && spawned.health > 0f) {
                if (!exitLineSpoken) {
                    broadcast(
                        "[orange][飞鹰1号] [white]${strike.departure.random()}".with(),
                        quite = true,
                    )
                }
                Call.effect(Fx.rocketSmokeLarge, lastEagleX, lastEagleY, flightAngle + 180f, eagleSmoke)
            }
        } finally {
            eagleRemoveGlobalMarker(beamCoreId)
            eagleRemoveGlobalMarker(beamHaloId)
            eagleRemoveGlobalMarker(minimapId)
            eagleRemoveGlobalMarker(beaconLightId)
            eagleRemoveGlobalLabel(countdownLabelId)
            val unit = eagleUnit
            if (unit != null) {
                activeEagleUnits.remove(unit.id())
                if (unit.isValid && !unit.dead) {
                    eagleDespawnUnit(unit)
                }
            }
        }
    }
    trackEagleJob(job)
}

private fun cleanupAllEagleState() {
    eagleSessionEpoch.incrementAndGet()

    eagleAimStates.values.forEach { it.cancelReason = "对局重置或脚本卸载" }
    eagleAimStates.clear()
    eagleStrafeUses.clear()

    activeEagleJobs.toList().forEach { it.cancel() }
    activeEagleJobs.clear()

    val units = activeEagleUnits.values.toList()
    activeEagleUnits.clear()
    units.forEach { u ->
        runCatching {
            if (u.isValid && !u.dead) eagleDespawnUnit(u)
        }.onFailure { failure -> runCatching { logger.warning("飞鹰实体回收失败：${failure.message}") } }
    }

    activeEagleGlobalMarkers.toList().forEach { eagleRemoveGlobalMarker(it) }
    activeEagleGlobalLabels.toList().forEach { eagleRemoveGlobalLabel(it) }
    activeEaglePersonalMarkers.entries.toList().forEach { (id, con) -> eagleRemovePersonalMarker(con, id) }
    activeEaglePersonalLabels.entries.toList().forEach { (id, con) -> eagleRemovePersonalLabel(con, id) }
}

// 轨道战备沿用飞鹰的瞄准、结算锁、协程和标记回收。炮击参数采用未升级舰船，距离单位为格。
// pauseMs 从上一轮末弹计到下一轮首弹。每次呼叫只有一个任务，弹体不生成单位或子协程。
private class OrbitalStrike(
    code: String, title: String, callMs: Long, cooldownSec: Int, effect: String,
    val salvos: Int = 1, val shells: Int = 1, val intervalMs: Long = 0L, val pauseMs: Long = 0L,
    val spread: Float = 0f, aliases: List<String> = emptyList(),
    cost: Int = 200,
) : SupportStrike(code, title, callMs, effect, cost, cooldownSec * 1000, aliases)

private val orbitalPrecision = OrbitalStrike("orbitalprecision", "轨道精准攻击", 4450, 80,
    "向信标发射一枚重型高爆弹，爆炸半径12格", aliases = listOf("轨道精准打击"))
private val orbitalGatling = OrbitalStrike("orbitalgatling", "轨道加特林火力网", 3050, 70,
    "连续倾泻240发机炮弹，每4发含1发高爆弹", 4, 60, 45, 45, 7f)
private val orbitalAirburst = OrbitalStrike("orbitalairburst", "轨道空爆攻击", 4450, 90,
    "实施4轮空爆，每轮抛射12枚爆炸破片", 4, 1, 0, 4000, 2f)
private val orbital120 = OrbitalStrike("orbital120", "轨道120MM高爆弹火力网", 7450, 180,
    "在54×54格内轰炸5轮，每轮3发，立即撤离", 5, 3, 750, 2000, 27f, listOf("轨道120", "orbital120mm"))
private val orbital380 = OrbitalStrike("orbital380", "轨道380MM高爆弹火力网", 8450, 240,
    "在72×72格内轰炸5轮，每轮3发，立即撤离", 5, 3, 1500, 3000, 36f, listOf("轨道380", "orbital380mm"))
private val orbitalWalking = OrbitalStrike("orbitalwalking", "轨道游走火力网", 5450, 240,
    "沿投掷方向轰炸5轮，每轮3发，向前推进约100格", 5, 3, 1500, 3000, 25f)
private val orbitalNapalm = OrbitalStrike("orbitalnapalm", "轨道凝固汽油弹火力网", 7450, 240,
    "在50×50格内投下5轮共25枚燃烧弹，立即撤离", 5, 5, 500, 2000, 25f, listOf("轨道凝固汽油弹"))
private val orbitalLaser = OrbitalStrike(skillsCore.orbitalLaserCode, "轨道激光炮", 2000, 300,
    "持续25秒追击信标50格内敌军并引燃地面，每局限${skillsCore.orbitalLaserLimit}次", aliases = listOf("轨道激光"))
private val orbitalRail = OrbitalStrike("orbitalrailcannon", "轨道炮攻击", 0, 180,
    "信标30格内大型敌军，2秒后电磁炮贯穿打击", aliases = listOf("轨道电磁炮"))
private val orbitalGas = OrbitalStrike("orbitalgas", "轨道毒气攻击", 4450, 75,
    "释放半径15格的腐蚀毒云，持续15秒")
private val orbitalEms = OrbitalStrike("orbitalems", "轨道电磁冲击波攻击", 4450, 75,
    "释放半径13格的电磁场，持续15秒，限制移动与开火", aliases = listOf("轨道电磁冲击波"))
private val orbital120Ems = OrbitalStrike("orbital120ems", "轨道120MM高爆/电磁弹火力网", orbital120.callMs, 180,
    "在半径20格内轰炸6轮，每轮先电磁压制，再落下6发高爆弹",
    6, 7, orbital120.intervalMs, orbital120.pauseMs, 20f, listOf("轨道120电磁", "轨道120MM高爆电磁弹火力网"),
    cost = orbital120.cost + 200)
private val orbitalFireGatling = OrbitalStrike("orbitalincendiarygatling", "燃烧加特林火力网", orbitalGatling.callMs, 70,
    "倾泻240发燃烧弹，直击造成硬直，落点引燃地面",
    orbitalGatling.salvos, orbitalGatling.shells, orbitalGatling.intervalMs, orbitalGatling.pauseMs, orbitalGatling.spread,
    listOf("轨道燃烧加特林火力网", "燃烧加特林"), cost = orbitalGatling.cost + 50)
private val orbitalConfetti = OrbitalStrike(skillsCore.confettiCode, "轨道彩纸秀", 6000, 80,
    "在空中撒下金色彩纸和蓝黄闪光，鼓舞民主士气", cost = 0)
private val orbitalStrikes = listOf(orbitalPrecision, orbitalGatling, orbitalAirburst, orbital120, orbital380,
    orbitalWalking, orbitalNapalm, orbitalLaser, orbitalRail, orbitalGas, orbitalEms,
    orbital120Ems, orbitalFireGatling, orbitalConfetti)

private fun orbitalRound(direct: Float, blast: Float, inner: Float, outer: Float, shock: Float, push: Float) =
    BuzzardRound(direct, blast, inner * Vars.tilesize, outer * Vars.tilesize, shock * Vars.tilesize, push)

private val orbitalHeavyShell = orbitalRound(4000f, 1500f, 4f, 12f, 18f, 60f)
private val orbitalMediumShell = orbitalRound(3500f, 1200f, 3.3f, 10f, 11f, 40f)
private val orbitalIncendiary = orbitalRound(500f, 350f, 3.3f, 10f, 11f, 15f)
private val orbitalFlak = orbitalRound(350f, 350f, 1.5f, 4.5f, 6.5f, 5f)
private val orbitalFragment = orbitalRound(300f, 350f, 3f, 6f, 8f, 40f)
private val orbitalRailShell = orbitalRound(10000f, 1000f, 2.5f, 2.5f, 10f, 50f)
private val orbitalGasShell = orbitalRound(300f, 0f, 1f, 15f, 20f, 40f)
private val orbitalEmsShell = orbitalRound(300f, 0f, 1f, 13f, 20f, 0f)
private val orbitalBlue = Color.valueOf("83dbff")

private class OrbitalPass(val team: Team, val at: Vec2, val angle: Float, val epoch: Int) {
    val units = ArrayList<mindustry.gen.Unit>()
    val builds = LinkedHashSet<Building>()
}

private fun OrbitalPass.hit(x: Float, y: Float, round: BuzzardRound) =
    supportHit(team, x, y, round, units, builds, protectDerelict = true)

private fun OrbitalPass.active() = epoch == eagleSessionEpoch.get() && Vars.state.isGame && !Vars.state.gameOver

// 以模拟时间调度，暂停不消耗持续时间；低帧率时保留余量，避免同一帧追补整轮弹药。
private var orbitalTimeMs = 0.0
listen(EventType.Trigger.update) {
    if (Vars.state.isPlaying) orbitalTimeMs += arc.util.Time.delta * (1000.0 / 60.0)
}

private val orbitalLaserTicks = 250
private val orbitalRailTicks = 20
private val orbitalTrackingStepMs = 100L
private val orbitalEmsDurationMs = 15_000L
private val orbitalFragmentStepMs = 45L
private val orbitalFragmentGroups = 3

// 光柱始终留在投掷点。按实际射击节拍推算末弹时间，轮间停火也显示剩余时间。
private class OrbitalClock(val start: Double, val strike: SupportStrike, val label: Int) {
    var phase = "距抵达"
    var deadline = strike.callMs
    var lastSecond = -1
    var lastSent = 0L
    var lastFireEnd = 0L

    fun begin(text: String, end: Long) {
        phase = text
        deadline = end
        lastSecond = -1
    }
}

private fun OrbitalClock.refresh(pass: OrbitalPass, elapsed: Double) {
    val left = deadline - elapsed
    if (left <= 0.0) return
    val seconds = ceil(left / 1000.0).toInt()
    val now = System.nanoTime()
    // 暂停或低帧率时续期同一标签，不逐弹广播，也不重复播放提示音。
    if (seconds == lastSecond && now - lastSent < 1_000_000_000L) return
    val x = pass.at.x
    val y = pass.at.y
    val color = if (strike === eagleFlyBy) "[sky]" else "[red]"
    Call.label("$color${strike.title}\n[gold]$phase [white]${seconds} 秒", label, 1.6f, x, y + 26f)
    if (seconds != lastSecond && seconds <= 2 && phase == "距抵达") {
        Call.soundAt(Sounds.uiNotify, x, y, 0.55f, 1.4f)
    }
    lastSecond = seconds
    lastSent = now
}

private suspend fun OrbitalClock.untilMs(target: Long, pass: OrbitalPass): Boolean {
    while (pass.active()) {
        val elapsed = orbitalTimeMs - start
        refresh(pass, elapsed)
        val left = target - elapsed
        if (!Vars.state.isPaused && left <= 0.0) return true
        delay(if (Vars.state.isPaused) 100L else left.toLong().coerceIn(12L, 100L))
    }
    return false
}

private suspend fun runOrbitalWithBeacon(pass: OrbitalPass, strike: SupportStrike) {
    val x = pass.at.x
    val y = pass.at.y
    val top = y + EAGLE_BEACON_BEAM_HEIGHT
    val markers = ArrayList<Int>(3)
    val label = allocEagleLabelId()
    activeEagleGlobalLabels.add(label)
    try {
        val color = if (strike === eagleFlyBy) orbitalBlue else eagleRed
        markers.add(eagleCreateGlobalLine(x, y, x, top, 3f, color, color.cpy().a(0.12f)))
        markers.add(eagleCreateGlobalLine(x, y, x, top, 10f, color.cpy().a(0.28f), Color.clear))
        markers.add(eagleCreateGlobalMinimapPulse(x, y, 16f, 2.8f, color))
        val clock = OrbitalClock(orbitalTimeMs, strike, label)
        if (strike.callMs > 0L) {
            Call.soundAt(Sounds.uiNotify, x, y, 0.8f, 1.15f)
            if (strike === eagleFlyBy) {
                festivalFlyBy(pass, clock, markers)
                return
            }
            if (!clock.untilMs(strike.callMs, pass)) return
        }
        if (strike !is OrbitalStrike) return
        if (strike === orbitalConfetti) {
            festivalConfetti(pass, clock)
            return
        }
        if (strike === orbitalLaser || strike === orbitalRail) {
            orbitalTracking(pass, strike, clock)
        } else {
            val lastShell = strike.callMs + strike.salvos * (strike.shells - 1) * strike.intervalMs +
                (strike.salvos - 1) * strike.pauseMs
            val tail = if (strike === orbitalAirburst) orbitalFragmentGroups * orbitalFragmentStepMs else 0L
            clock.begin("轰炸剩余", lastShell + tail)
            if (strike === orbital120Ems) {
                // 各轮的电磁场同心且重叠，维持一个场至最后一次冲击后15秒。
                val lastPulse = lastShell - (strike.shells - 1) * strike.intervalMs
                kotlinx.coroutines.coroutineScope {
                    launch { orbitalEmsField(pass, clock, lastPulse + orbitalEmsDurationMs) }
                    orbitalBarrage(pass, strike, clock)
                    clock.begin("电磁场剩余", lastPulse + orbitalEmsDurationMs)
                }
            } else orbitalBarrage(pass, strike, clock)
            if (clock.lastFireEnd > 0L) {
                clock.begin("火场剩余", clock.lastFireEnd)
                clock.untilMs(clock.deadline, pass)
            }
        }
    } finally {
        markers.forEach { eagleRemoveGlobalMarker(it) }
        eagleRemoveGlobalLabel(label)
    }
}

private suspend fun festivalFlyBy(pass: OrbitalPass, clock: OrbitalClock, markers: MutableList<Int>) {
    val dx = Mathf.cosDeg(pass.angle)
    val dy = Mathf.sinDeg(pass.angle)
    val arrival = clock.strike.callMs
    val enter = arrival - EAGLE_APPROACH_MS
    if (!clock.untilMs(enter, pass)) return
    val x = pass.at.x
    val y = pass.at.y
    val startX = x - dx * EAGLE_APPROACH_DIST
    val startY = y - dy * EAGLE_APPROACH_DIST
    var body = -1
    var shadow = -1
    try {
        shadow = buzzardCreateGlobalTexture(UnitTypes.flare, startX + 16f, startY - 16f, 36f,
            pass.angle - 90f, Color(0f, 0f, 0f, 0.3f), Layer.flyingUnitLow - 1f)
        body = buzzardCreateGlobalTexture(UnitTypes.flare, startX, startY, 40f,
            pass.angle - 90f, Color.white, Layer.flyingUnit + 8f)
        Call.soundAt(Sounds.windHowl, x, y, 0.5f, 1.05f)
        var next = enter
        while (clock.untilMs(next, pass)) {
            val elapsed = (orbitalTimeMs - clock.start).toLong()
            if (elapsed >= arrival && markers.isNotEmpty()) {
                markers.forEach { eagleRemoveGlobalMarker(it) }
                markers.clear()
                eagleRemoveGlobalLabel(clock.label)
                Call.soundAt(Sounds.windHowl, x, y, 0.65f, 0.92f)
            }
            if (elapsed >= arrival + EAGLE_EXIT_MS) break
            val distance = if (elapsed < arrival) EAGLE_APPROACH_DIST * (elapsed - arrival) / EAGLE_APPROACH_MS
                else EAGLE_EXIT_DIST * (elapsed - arrival) / EAGLE_EXIT_MS
            val px = x + dx * distance
            val py = y + dy * distance
            buzzardMoveGlobalMarker(body, px, py)
            buzzardMoveGlobalMarker(shadow, px + 16f, py - 16f)
            Call.effect(Fx.colorTrail, px - dx * 12f, py - dy * 12f, 2.5f, orbitalBlue)
            next = elapsed + EAGLE_FLIGHT_TICK_MS
        }
    } finally {
        buzzardRemoveGlobalMarker(body)
        buzzardRemoveGlobalMarker(shadow)
    }
}

private suspend fun festivalConfetti(pass: OrbitalPass, clock: OrbitalClock) {
    val x = pass.at.x
    val y = pass.at.y + 96f
    orbitalTracer(x, y, eagleGold)
    Call.soundAt(Sounds.shootDisperse, x, y, 0.65f, 1.3f)
    Call.effect(Fx.circleColorSpark, x, y, 0f, eagleGold)
    // 分批发射客户端方形粒子，先向外抛散，再随高度下降飘落，不创建弹体或伤害判定。
    repeat(16) { tick ->
        if (!clock.untilMs(clock.strike.callMs + tick * 125L, pass)) return
        val t = tick / 15f
        val width = 100f * (1f - (1f - t) * (1f - t))
        val height = y + t * (100f - 196f * t)
        repeat(4) { i ->
            val color = when ((tick * 4 + i) % 10) {
                0 -> orbitalBlue
                5 -> Color.yellow
                else -> eagleGold
            }
            val px = x + width * (i - 1.5f + Mathf.range(0.5f)) * 0.5f
            val py = height + Mathf.range(16f)
            Call.effect(Fx.mineImpact, px, py, 0f, color)
            if (color !== eagleGold) Call.effect(Fx.colorSparkBig, px, py, 0f, color)
        }
    }
}

private fun orbitalTracer(x: Float, y: Float, color: Color) {
    Call.effect(Fx.pointBeam, x - 96f, y + 420f, 0f, color, Vec2(x, y))
}

private fun orbitalBlastFx(x: Float, y: Float, round: BuzzardRound) {
    val heavy = round === orbitalHeavyShell
    Call.soundAt(if (heavy) Sounds.explosionReactor2 else Sounds.explosionDull, x, y, 0.95f, if (heavy) 0.85f else 1.05f)
    Call.effect(Fx.scatheLight, x, y, 0f, buzzardWhiteHot)
    Call.effect(Fx.dynamicWave, x, y, round.shock, eagleGold)
    Call.effect(if (heavy) Fx.titanExplosionLarge else Fx.flakExplosionBig, x, y, 0f, eagleOrange)
    if (heavy) Call.effect(Fx.scatheExplosion, x, y, 0f, eagleGold)
    Call.effect(Fx.titanSmokeLarge, x, y, 0f, eagleSmoke)
}

private suspend fun orbitalEmsField(pass: OrbitalPass, clock: OrbitalClock, end: Long) {
    val x = pass.at.x
    val y = pass.at.y
    val r = orbitalEmsShell.outer
    val marker = allocEagleMarkerId()
    createStratagemGlobalMarker(activeEagleGlobalMarkers, marker,
        stoneDisc(x, y, r, orbitalBlue.cpy().a(0.18f), Layer.groundUnit - 1f, 32))
    try {
        for (i in 0 until ((end - clock.strike.callMs) / 250L).toInt()) {
            if (!clock.untilMs(clock.strike.callMs + i * 250L, pass)) return
            Groups.unit.intersect(x - r, y - r, 2f * r, 2f * r, arc.func.Cons<mindustry.gen.Unit> { u ->
                if (u.isValid && !u.dead && u.within(x, y, r)) {
                    u.apply(StatusEffects.unmoving, 180f)
                    u.apply(StatusEffects.disarmed, 180f)
                }
            })
            if (i % 3 == 0) {
                val a = Mathf.random(360f)
                val end = Vec2(x + Mathf.cosDeg(a) * r, y + Mathf.sinDeg(a) * r)
                Call.effect(Fx.pointBeam, x, y, 0f, orbitalBlue, end)
                Call.effect(Fx.colorSparkBig, end.x, end.y, 0f, orbitalBlue)
                Call.effect(Fx.smokeAoeCloud, x, y, 0f, orbitalBlue)
            }
        }
        clock.untilMs(end, pass)
    } finally {
        eagleRemoveGlobalMarker(marker)
    }
}

// 空爆母弹在空中解体，地面只受破片伤害。三个批次错开结算，避免一帧内连续查询12次建筑索引。
private suspend fun orbitalAirburstAt(pass: OrbitalPass, clock: OrbitalClock, due: Long, x: Float, y: Float) {
    val height = 96f
    orbitalTracer(x, y + height, eagleGold)
    Call.effect(Fx.flakExplosionBig, x, y + height, 0f, eagleGold)
    Call.soundAt(Sounds.shootDisperse, x, y, 0.9f, 0.85f)
    val phase = Mathf.random(360f)
    repeat(orbitalFragmentGroups) { group ->
        if (!clock.untilMs(due + orbitalFragmentStepMs * (group + 1), pass)) return
        repeat(4) { j ->
            val a = phase + (j * orbitalFragmentGroups + group) * 30f + Mathf.range(15f)
            val r = kotlin.math.sqrt(Random.nextFloat()) * Vars.tilesize
            val px = x + Mathf.cosDeg(a) * r * 20f
            val py = y + Mathf.sinDeg(a) * r * 14f
            if (Vars.world.tileWorld(px, py) != null) {
                pass.hit(px, py, orbitalFragment)
                Call.effect(Fx.pointBeam, x, y + height, 0f, eagleGold, Vec2(px, py))
                Call.effect(Fx.explosion, px, py, 0f, eagleOrange)
            }
        }
    }
}

private suspend fun orbitalBarrage(pass: OrbitalPass, strike: OrbitalStrike, clock: OrbitalClock) {
    var due = strike.callMs
    val spread = strike.spread * Vars.tilesize
    for (salvo in 0 until strike.salvos) {
        val forward = if (strike === orbitalWalking) salvo * 25f * Vars.tilesize else 0f
        var cx = pass.at.x + Mathf.cosDeg(pass.angle) * forward
        var cy = pass.at.y + Mathf.sinDeg(pass.angle) * forward
        for (shell in 0 until strike.shells) {
            if (shell != 0) due += strike.intervalMs else if (salvo != 0) due += strike.pauseMs
            if (!clock.untilMs(due, pass)) return
            if ((strike === orbitalGatling || strike === orbitalFireGatling) && shell > 0) {
                val a = Mathf.random(360f)
                val step = Mathf.random(1f, 2f) * Vars.tilesize
                cx += Mathf.cosDeg(a) * step
                cy += Mathf.sinDeg(a) * step
            }
            val emsPulse = strike === orbital120Ems && shell == 0
            val x: Float
            val y: Float
            if (strike === orbital120Ems) {
                val a = Mathf.random(360f)
                val r = if (emsPulse) 0f else spread * kotlin.math.sqrt(Mathf.random())
                x = cx + Mathf.cosDeg(a) * r
                y = cy + Mathf.sinDeg(a) * r
            } else {
                x = cx + Mathf.range(spread)
                y = cy + Mathf.range(spread)
            }
            // 越界弹自然落空，不能堆到地图边缘。
            if (Vars.world.tileWorld(x, y) == null) continue
            when (strike) {
                orbitalFireGatling -> {
                    supportHit(pass.team, x, y, eagleBullet, pass.units, pass.builds,
                        protectDerelict = true, staggerTicks = 6f)
                    val r = 1.5f * Vars.tilesize
                    Groups.unit.intersect(x - r, y - r, r * 2f, r * 2f, arc.func.Cons<mindustry.gen.Unit> { u ->
                        if (u.within(x, y, r + u.hitSize * 0.5f)) igniteNapalm(u, false)
                    })
                    if (Vars.state.rules.fire) lightNapalmTile(pass.team, x, y, true)
                    Call.effect(Fx.fireHit, x, y, 0f, eagleOrange)
                    if (shell % 4 == 0) orbitalTracer(x, y, eagleOrange)
                    if (shell % 8 == 0) Call.soundAt(Sounds.shootDisperse, x, y, 0.5f, 1.25f)
                }
                orbitalGatling -> {
                    val he = shell % 4 == 3
                    pass.hit(x, y, if (he) orbitalFlak else eagleBullet)
                    if (he) {
                        orbitalTracer(x, y, eagleGold)
                        Call.effect(Fx.explosion, x, y, 0f, eagleOrange)
                    }
                    if (shell % 8 == 0) Call.soundAt(Sounds.shootDisperse, x, y, 0.5f, 1.25f)
                }
                orbitalAirburst -> orbitalAirburstAt(pass, clock, due, x, y)
                orbitalNapalm -> {
                    orbitalTracer(x, y, eagleOrange)
                    pass.hit(x, y, orbitalIncendiary)
                    val patch = createNapalmPatch(pass.team, x, y, protectDerelict = true, orbital = true)
                    clock.lastFireEnd = (orbitalTimeMs - clock.start).toLong() + (patch.life * 1000f).toLong()
                    Call.soundAt(Sounds.explosionDull, x, y, 0.75f, 0.95f)
                }
                orbitalGas -> {
                    orbitalTracer(x, y, gasColor)
                    pass.hit(x, y, orbitalGasShell)
                    createGasCloud(x, y, pass.units, orbitalGasShell)
                    Call.soundAt(Sounds.explosionDull, x, y, 0.75f, 0.7f)
                    clock.begin("毒云剩余", (orbitalTimeMs - clock.start).toLong() + (gasCloudSeconds * 1000f).toLong())
                    clock.untilMs(clock.deadline, pass)
                }
                else -> {
                    if (strike === orbitalEms || emsPulse) {
                        orbitalTracer(x, y, orbitalBlue)
                        pass.hit(x, y, orbitalEmsShell)
                        Call.effect(Fx.dynamicWave, x, y, orbitalEmsShell.shock, orbitalBlue)
                        Call.effect(Fx.lightningCharge, x, y, 0f, orbitalBlue)
                        if (strike === orbitalEms) {
                            clock.begin("电磁场剩余", due + orbitalEmsDurationMs)
                            orbitalEmsField(pass, clock, clock.deadline)
                        }
                    } else {
                        val round = if (strike === orbital120 || strike === orbital120Ems) orbitalMediumShell else orbitalHeavyShell
                        orbitalTracer(x, y, buzzardWhiteHot)
                        pass.hit(x, y, round)
                        orbitalBlastFx(x, y, round)
                    }
                }
            }
            // 即使服务器短时卡顿，也不在同一帧内追补多个落点。
            if (strike.shells > 1 && orbitalTimeMs - clock.start >= due + strike.intervalMs) delay(16L)
        }
    }
}

// 每100ms结算一次束心接触，地面余火与凝固汽油弹共享普通灼烧，不叠加同类状态。
private fun orbitalLaserContact(pass: OrbitalPass, x: Float, y: Float, tick: Int) {
    val r = 1.5f * Vars.tilesize
    val targets = pass.units
    targets.clear()
    Groups.unit.intersect(x - r, y - r, 2f * r, 2f * r, arc.func.Cons<mindustry.gen.Unit> { u ->
        if (u.isValid && !u.dead && u.within(x, y, r + u.hitSize * 0.5f)) targets.add(u)
    })
    for (u in targets) {
        if (!u.isValid || u.dead) continue
        u.damagePierce(60f)
        igniteNapalm(u, false)
    }
    val build = Vars.world.buildWorld(x, y)
    if (build != null && build.isValid && !build.dead && build.team != Team.derelict &&
        buzzardCanDamageBuilding(pass.team, build)) build.damage(pass.team, 60f)
    if (tick % 3 == 0) {
        if (Vars.state.rules.fire) lightNapalmTile(pass.team, x, y, true)
        Call.effect(Fx.fireHit, x, y, 0f, eagleGold)
        Call.effect(Fx.fireSmoke, x, y, 0f, eagleSmoke)
    }
}

private suspend fun orbitalTracking(pass: OrbitalPass, strike: OrbitalStrike, clock: OrbitalClock) {
    val laser = strike === orbitalLaser
    val range = if (laser) 50f else 30f
    val step = (if (laser) 1f else 9f) * Vars.tilesize
    val x = pass.at.x
    val y = pass.at.y
    val tip = Vec2(x, y)
    val color = if (laser) eagleGold else eagleRed
    val ids = ArrayList<Int>(2)
    val ticks = if (laser) orbitalLaserTicks else orbitalRailTicks
    clock.begin(if (laser) "照射剩余" else "距开火", strike.callMs + ticks * orbitalTrackingStepMs)
    var lock = supportAim(pass.team, x, y, range, laser)
    try {
        ids.add(eagleCreateGlobalLine(x, y, x - 96f, y + 640f, if (laser) 22f else 5f,
            color.cpy().a(0.6f), color.cpy().a(0.15f)))
        ids.add(eagleCreateGlobalLine(x, y, x - 96f, y + 640f, if (laser) 7f else 1.6f,
            if (laser) buzzardWhiteHot else eagleRed, color, Layer.effect + 1f))
        Call.soundAt(Sounds.uiNotify, x, y, 0.85f, if (laser) 0.7f else 1.4f)
        for (tick in 0 until ticks) {
            if (!clock.untilMs(strike.callMs + tick * orbitalTrackingStepMs, pass)) return
            // 束心每拍跟随已锁定实体，每半秒才重新比较目标。轨道炮无目标时原地开火。
            if (laser && tick > 0 && tick % 5 == 0) lock = supportAim(pass.team, x, y, range)
            lock.follow(pass.team)
            val d = tip.dst(lock.x, lock.y)
            if (d > 0.01f) {
                val t = minOf(1f, step / d)
                tip.add((lock.x - tip.x) * t, (lock.y - tip.y) * t)
                for (id in ids) Call.updateMarker(id, LMarkerControl.pos,
                    tip.x.toDouble() / Vars.tilesize, tip.y.toDouble() / Vars.tilesize, Double.NaN)
            }
            if (laser) orbitalLaserContact(pass, tip.x, tip.y, tick)
            else if (tick % 5 == 0) Call.effect(Fx.lightningCharge, tip.x, tip.y, 0f, eagleRed)
        }
        if (!clock.untilMs(clock.deadline, pass)) return
        if (!laser) {
            lock.follow(pass.team)
            val unit = lock.target
            if (unit != null && tip.within(unit.x, unit.y, step)) tip.set(unit.x, unit.y)
            orbitalTracer(tip.x, tip.y, buzzardWhiteHot)
            supportHit(pass.team, tip.x, tip.y, orbitalRailShell, pass.units, pass.builds,
                protectDerelict = true, preferred = unit)
            Call.effect(Fx.scatheSlash, tip.x, tip.y, 0f, buzzardWhiteHot)
            orbitalBlastFx(tip.x, tip.y, orbitalRailShell)
        }
    } finally {
        ids.forEach { eagleRemoveGlobalMarker(it) }
    }
}

private fun launchOrbital(strike: SupportStrike, team: Team, target: Vec2, angle: Float, epoch: Int) {
    val pass = OrbitalPass(team, target, angle, epoch)
    trackEagleJob(launch(Dispatchers.game) {
        if (!pass.active()) return@launch
        runOrbitalWithBeacon(pass, strike)
    })
}

// 民主空间站近距支援。一次呼叫结算一次，出动不经过手动战备的选点、名额和扫射计数。
private val stormRadius = 200f * Vars.tilesize
private val stormIntervalMs = 3_000L
private val stormCost = 500
private val stormCooldownMs = 360_000
private class EagleStorm(val payload: EagleStrike, val title: String, val durationMs: Long, val effect: String) {
    val code = payload.code + "storm"
}
private val eagleStorms = listOf(
    EagleStorm(eagleStrafe, "飞鹰机枪风暴", 45_000L, "每架扫射50格，100发中含25发高爆弹"),
    EagleStorm(eagleGas, "飞鹰毒气风暴", 45_000L, "每架投下3枚毒气弹，毒云持续15秒"),
    EagleStorm(eagleAirstrike, "飞鹰空袭风暴", 30_000L, "每架沿直线投下6枚高爆炸弹"),
)

private fun stormTarget(team: Team, x: Float, y: Float): Vec2 {
    // 从圆内敌军等概率抽取一名，不为每架飞机构造全场目标列表。
    val r = stormRadius
    val point = Vec2()
    var count = 0
    Groups.unit.intersect(x - r, y - r, 2f * r, 2f * r, arc.func.Cons<mindustry.gen.Unit> { u ->
        if (u.isValid && !u.dead && u.team != team && u.team != Team.derelict && u.within(x, y, r)) {
            count++
            if (Random.nextInt(count) == 0) point.set(u.x, u.y)
        }
    })
    if (count > 0) return point

    // 空域内无敌军时在圈缘投放。小地图取可达的远端，避免越界或回落到呼叫者脚下。
    val maxX = (Vars.world.width() - 1) * Vars.tilesize.toFloat()
    val maxY = (Vars.world.height() - 1) * Vars.tilesize.toFloat()
    val ox = x.coerceIn(0f, maxX)
    val oy = y.coerceIn(0f, maxY)
    val bearing = Mathf.random(360f)
    var best = -1f
    for (i in 0 until 16) {
        val angle = bearing + i * 137.5f
        val dx = Mathf.cosDeg(angle)
        val dy = Mathf.sinDeg(angle)
        val distance = minOf(r, eagleMaxRayDistance(ox, oy, dx, dy, 0f, maxX, 0f, maxY))
        if (distance > best) {
            best = distance
            point.set(ox + dx * distance, oy + dy * distance)
            if (best >= r) break
        }
    }
    return point
}

private fun launchEagleStorm(storm: EagleStorm, player: Player, con: NetConnection, epoch: Int) {
    val team = player.team()
    val start = orbitalTimeMs
    trackEagleJob(launch(Dispatchers.game) {
        var next = 0L
        while (next < storm.durationMs && epoch == eagleSessionEpoch.get() && Vars.state.isGame &&
            !Vars.state.gameOver && player.con === con && con.isConnected && player.team() == team) {
            val elapsed = (orbitalTimeMs - start).toLong()
            if (elapsed >= storm.durationMs) break
            if (!Vars.state.isPlaying || elapsed < next) {
                delay((next - elapsed).coerceIn(50L, 250L))
                continue
            }
            // 暂停不走时，卡顿不瞬间补发。阵亡待重生时跳过本架。
            next = (elapsed / stormIntervalMs + 1) * stormIntervalMs
            val unit = player.unit()?.takeIf { it.isValid && !it.dead } ?: continue
            val target = stormTarget(team, unit.x, unit.y)
            val angle = Mathf.random(360f)
            // 手动扫射从信标向前，自动扫射让航线中点穿过锁定位置。
            if (storm.payload == eagleStrafe) {
                target.sub(Vec2().trns(angle, eagleStrafe.steps * eagleStrafe.spacingTiles * Vars.tilesize / 2f))
            }
            launchEagleStrike(storm.payload, team, target.x, target.y, angle, epoch, storm = true)
        }
    })
}

eagleStorms.forEach { storm ->
    command(storm.code, "3级技能：${storm.title}".with(), commands = SkillCommands) {
        aliases = listOf(storm.title)
        attr(SkillPrecheckLevel3)
        attr(SkillNoPvp)
        attr(SkillCooldown(stormCooldownMs))
        skillBody {
            levelError(player, "3")?.let { returnReply("[red]$it".with()) }
            val epoch = eagleSessionEpoch.get()
            val con = player.con?.takeIf { it.isConnected } ?: returnReply("[red]无法获取玩家网络连接".with())
            spendOrAbort(player, stormCost, storm.code, storm.title) {
                when {
                    epoch != eagleSessionEpoch.get() || Vars.state.gameOver || Vars.state.rules.pvp ||
                        Vars.state.rules.tags.getBool("@pureNoLevel3Skills") -> "对局已切换或已禁用该技能"
                    player.con !== con || !con.isConnected -> "连接已变更"
                    else -> levelError(player, "3")
                }
            }
            launchEagleStorm(storm, player, con, epoch)
            runCatching { broadcastSkill(storm.title) }.onFailure { failure ->
                logger.warning("飞鹰风暴已受理，提示发送失败：${failure.message}")
            }
        }
    }
}

private fun registerSupport(strike: SupportStrike) {
    command(strike.code, "3级技能：${strike.title}".with(), commands = SkillCommands) {
        aliases = listOf(strike.title) + strike.aliases
        attr(SkillPrecheckLevel3)
        attr(SkillNoPvp)
        attr(SkillCooldown(strike.cooldownMs))
        skillBody {
            levelError(player, "3")?.let { returnReply("[red]$it".with()) }
            val uid = PlayerData[player].id
            val aimKey = player.uuid()
            val isStrafe = strike == eagleStrafe
            val harmless = strike === eagleFlyBy || strike === orbitalConfetti
            val aimColor = if (strike === eagleFlyBy) orbitalBlue else eagleRed
            val titleColor = if (strike === eagleFlyBy) "[sky]" else "[red]"
            skillsCore.supportBlockReason(uid, strike.code)?.let { returnReply("[red]$it".with()) }
            if (isStrafe && aimKey in eagleStrafeSettling) returnReply("[yellow]战略配备正在结算，请稍候。".with())
            if (isStrafe && strafeExhausted(aimKey)) {
                returnReply("[red]飞鹰机枪扫射每局最多释放 $EAGLE_STRAFE_MAX_USES 次，本局次数已用尽。".with())
            }
            if (!canAffordSkillCost(player, strike.cost)) {
                returnReply("[red]MDC不足：${strike.title}需要 ${strike.cost} MDC".with())
            }
            val con = player.con?.takeIf { it.isConnected }
                ?: returnReply("[red]无法获取玩家网络连接".with())
            val startUnit = player.unit()?.takeIf { it.isValid && !it.dead }
                ?: returnReply("[red]无法获取当前单位".with())
            val epoch = eagleSessionEpoch.get()
            val aimState = StratagemAimState(strike.title)
            aimState.ignoreInitialRelease = false
            eagleAimStates.putIfAbsent(aimKey, aimState)?.let { existing ->
                returnReply("[yellow]你已处于【{title}】瞄准态，请左键点击 20 格内目标或发送 /n 取消。".with("title" to existing.title))
            }
            var previewRingId = -1
            var previewLabelId = -1
            var chosenTarget: Vec2? = null
            var chosenAngle = startUnit.rotation
            try {
                previewRingId = eagleCreatePersonalShape(con, startUnit.x, startUnit.y, EAGLE_THROW_RANGE, 48, 2.4f, aimColor)
                previewLabelId = allocEagleLabelId()
                activeEaglePersonalLabels[previewLabelId] = con
                val radio = if (strike is EagleStrike) "[orange][飞鹰1号] [white]${eagleReady.random()}\n" else ""
                val warning = if (harmless) "仅供庆典，无伤害" else "会误伤友军单位"
                player.sendMessage(radio +
                    "$titleColor[${strike.title}] [yellow]${strike.effect}。$warning。20 秒内左键点击自身 20 格内选点，圈外或 /n 取消，不扣费、不进冷却。")
                Call.soundAt(con, Sounds.uiNotify, startUnit.x, startUnit.y, 0.7f, 1.18f)
                val deadline = System.currentTimeMillis() + EAGLE_AIM_TIMEOUT_MS
                var lastSyncAt = 0L
                var lastLabelSec = -1
                // Tap 立即受理。仅射击轮询忽略打开菜单时残留的按住状态，不要求重新呼叫。
                var held = player.shooting || startUnit.isShooting
                val releaseUntil = System.currentTimeMillis() + EAGLE_AIM_RELEASE_MAX_MS
                while (System.currentTimeMillis() < deadline) {
                    aimState.cancelReason?.let { returnReply("[yellow]$it，已取消呼叫，未扣费。".with()) }
                    if (eagleSessionEpoch.get() != epoch || !Vars.state.isPlaying || player.con !== con ||
                        !con.isConnected || player.dead()) returnReply("[yellow]瞄准已中断，未扣费。".with())
                    val u = player.unit()?.takeIf { it.isValid && !it.dead }
                        ?: returnReply("[yellow]当前单位失效，未扣费。".with())
                    val now = System.currentTimeMillis()
                    val remainSec = ceil((deadline - now) / 1000.0).toInt().coerceAtLeast(1)
                    if (now - lastSyncAt >= EAGLE_AIM_SYNC_INTERVAL_MS) {
                        lastSyncAt = now
                        eagleMovePersonalMarker(con, previewRingId, u.x, u.y)
                        if (remainSec != lastLabelSec) {
                            lastLabelSec = remainSec
                            Call.label(con, "$titleColor${strike.title} 瞄准中 (${remainSec}s)\n[gold]左键圈内选点 ｜ 圈外或 /n 取消",
                                previewLabelId, 1.4f, u.x, u.y + EAGLE_THROW_RANGE + 14f)
                        }
                    }
                    val shooting = player.shooting || u.isShooting
                    if (!shooting || now >= releaseUntil) held = false
                    val tap = aimState.tapPending
                    if (tap || (shooting && !held)) {
                        val useMouse = player.mouseX != 0f || player.mouseY != 0f
                        val x = if (tap) aimState.tappedWorldX else if (useMouse) player.mouseX else u.aimX
                        val y = if (tap) aimState.tappedWorldY else if (useMouse) player.mouseY else u.aimY
                        val dist = if (tap) aimState.tapDistance else u.dst(x, y)
                        if (!dist.isFinite() || dist > EAGLE_THROW_RANGE || Vars.world.tileWorld(x, y) == null) {
                            returnReply("[yellow]落点在自身 20 格范围或地图外，已取消呼叫，未扣费、不进冷却。".with())
                        }
                        chosenTarget = Vec2(x, y)
                        chosenAngle = when {
                            tap -> aimState.tapAngle
                            dist < EAGLE_MIN_DIR_DIST -> u.rotation
                            else -> u.angleTo(x, y)
                        }
                        break
                    }
                    delay(50L)
                }
            } finally {
                eagleAimStates.remove(aimKey, aimState)
                eagleRemovePersonalMarker(con, previewRingId)
                eagleRemovePersonalLabel(con, previewLabelId)
            }
            val target = chosenTarget ?: returnReply("[yellow]选点超时，已取消呼叫，未扣费、不进冷却。".with())
            if (PlayerData[player].id != uid) returnReply("[yellow]玩家身份已变更，请重新呼叫。".with())
            if (!skillsCore.beginSupportUse(uid)) returnReply("[yellow]战略配备正在结算，请稍候。".with())
            var lockedStrafe = false
            try {
                skillsCore.supportBlockReason(uid, strike.code)?.let { returnReply("[red]$it".with()) }
                if (isStrafe) {
                    lockedStrafe = eagleStrafeSettling.add(aimKey)
                    if (!lockedStrafe) returnReply("[yellow]战略配备正在结算，请稍候。".with())
                }
                if (isStrafe && strafeExhausted(aimKey)) {
                    returnReply("[red]飞鹰机枪扫射每局最多释放 $EAGLE_STRAFE_MAX_USES 次，本局次数已用尽。".with())
                }
                spendOrAbort(player, strike.cost, strike.code, strike.title) {
                    when {
                        eagleSessionEpoch.get() != epoch || Vars.state.gameOver || Vars.state.rules.pvp ||
                            Vars.state.rules.tags.getBool("@pureNoLevel3Skills") -> "对局已切换或已禁用该技能"
                        player.con !== con || !con.isConnected -> "连接已变更"
                        isStrafe && strafeExhausted(aimKey) -> "本局飞鹰机枪扫射次数已用尽"
                        PlayerData[player].id != uid -> "玩家身份已变更"
                        else -> skillsCore.supportBlockReason(uid, strike.code) ?: levelError(player, "3")
                    }
                }
                val slots = skillsCore.recordSupportUse(uid, strike.code)
                val used = if (isStrafe) eagleStrafeUses.merge(aimKey, 1, Int::plus) else null
                when (strike) {
                    is EagleStrike -> {
                        val angle = if (isStrafe || strike == eagleHeavy) chosenAngle else chosenAngle + 90f
                        launchEagleStrike(strike, player.team(), target.x, target.y, angle, epoch)
                    }
                    else -> launchOrbital(strike, player.team(), target, chosenAngle, epoch)
                }
                runCatching {
                    if (strike == orbitalLaser) player.sendMessage("[yellow]轨道激光炮本局剩余 ${skillsCore.laserRemaining(uid)} 次。")
                    if (slots != null) player.sendMessage("[yellow]本局已选 ${strike.title}，飞鹰与轨道共用名额 [white]$slots / ${skillsCore.supportLimit}[]。")
                    if (used != null) {
                        val remaining = (EAGLE_STRAFE_MAX_USES - used).coerceAtLeast(0)
                        player.sendMessage("[yellow][飞鹰机枪扫射] 本局已使用 [white]$used / $EAGLE_STRAFE_MAX_USES[yellow] 次（剩余 [white]$remaining[yellow] 次）。")
                    }
                    broadcastSkill(strike.title)
                }.onFailure { failure ->
                    logger.warning("战备已受理，提示发送失败：${failure.message}")
                }
            } finally {
                if (lockedStrafe) eagleStrafeSettling.remove(aimKey)
                skillsCore.endSupportUse(uid)
            }
        }
    }
}

eagleStrikes.forEach { registerSupport(it) }
orbitalStrikes.forEach { registerSupport(it) }
onEnable {
    val celebration = "仅供庆典，无伤害。左键20格内选点，圈外或 /n 取消，不占名额"
    orbitalStrikes.forEach { strike ->
        val arrival = if (strike.callMs == 0L) "立即锁定" else "${strike.callMs / 1000.0}秒后"
        if (strike === orbitalConfetti) {
            skillsCore.registerSkillMenu(strike.code, strike.title, SkillMenuCategory.Orbital,
                "$arrival${strike.effect}。$celebration；消耗0 MDC，冷却${strike.cooldownMs / 1000}秒，需资历3级")
            return@forEach
        }
        skillsCore.registerSkillMenu(strike.code, strike.title, SkillMenuCategory.Orbital,
            "$arrival${strike.effect}，会误伤友军单位。左键20格内选点，圈外或 /n 取消；消耗${strike.cost} MDC，冷却${strike.cooldownMs / 1000}秒，需资历3级，飞鹰与轨道合计限选${skillsCore.supportLimit}种")
    }
    eagleStrikes.forEach { strike ->
        val time = strike.callMs / 1000.0
        if (strike === eagleFlyBy) {
            skillsCore.registerSkillMenu(strike.code, strike.title, SkillMenuCategory.Eagle,
                "${time}秒后${strike.effect}。$celebration；消耗0 MDC，冷却${strike.cooldownMs / 1000}秒，需资历3级")
            return@forEach
        }
        val limit = if (strike == eagleStrafe) "每局最多${EAGLE_STRAFE_MAX_USES}次，" else ""
        skillsCore.registerSkillMenu(strike.code, strike.title, SkillMenuCategory.Eagle,
            "需资历3级，每局飞鹰与轨道合计限选${skillsCore.supportLimit}种，${limit}左键20格内选点，圈外或 /n 取消。${time}秒后${strike.effect}，会误伤友军单位；消耗$EAGLE_COST_MDC MDC，冷却${EAGLE_COOLDOWN_MS / 1000}秒")
    }
    eagleStorms.forEach { storm ->
        skillsCore.registerSkillMenu(storm.code, storm.title, SkillMenuCategory.Eagle,
            "不占飞鹰与轨道名额。跟随你${storm.durationMs / 1000}秒，每${stormIntervalMs / 1000}秒在周围200格内自动索敌。${storm.effect}，会误伤友军单位；消耗$stormCost MDC，冷却${stormCooldownMs / 1000}秒，需资历3级")
    }
}
onDisable {
    eagleStorms.forEach { SkillMenuRegistry.unregister(it.code) }
    orbitalStrikes.forEach { SkillMenuRegistry.unregister(it.code) }
    eagleStrikes.forEach { SkillMenuRegistry.unregister(it.code) }
}

listenPacket2Server<UnitControlCallPacket> { con, packet ->
    val unit = packet.unit ?: return@listenPacket2Server true
    if (activeEagleUnits.containsKey(unit.id())) {
        Call.announce(con, "[yellow]飞鹰1号正在执行支援任务，无法附身接管。")
        return@listenPacket2Server false
    }
    true
}

listen<EventType.UnitDestroyEvent> { event ->
    activeEagleUnits.remove(event.unit.id())
}

listen<EventType.WorldLoadEvent> {
    cleanupAllEagleState()
}

listen<EventType.ResetEvent> {
    cleanupAllEagleState()
}
