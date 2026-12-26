@file:Depends("wayzer/user/ext/skills", "技能系统核心")
@file:Depends("wayzer/ext/soundEffectMenu", "服务器小音效菜单")

package wayzer.user.ext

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
import mindustry.gen.Payloadc
import mindustry.gen.Player
import mindustry.gen.Sounds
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
