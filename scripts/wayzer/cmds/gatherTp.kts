@file:Depends("wayzer/user/ext/skills", "Gather也算技能")
@file:Depends("wayzer/cmds/unitSelector", "管理单位选择器")

package wayzer.cmds

import arc.math.geom.Geometry
import cf.wayzer.placehold.PlaceHoldApi.with
import coreMindustry.lib.SelectorSyntax
import coreMindustry.lib.SelectorSyntaxException
import mindustry.Vars
import mindustry.entities.Units
import mindustry.gen.Player
import mindustry.gen.Unit
import mindustry.world.Tile
import wayzer.user.ext.SkillCooldown
import wayzer.user.ext.SkillNoPvp
import wayzer.user.ext.SkillPrecheck
import wayzer.user.ext.skillBody
import java.time.Duration
import java.time.Instant

PermissionApi.registerDefault("wayzer.ext.gather")
PermissionApi.registerDefault("wayzer.ext.tp", group = "@admin")

var lastPos: Tile? = null
var lastTime: Instant = Instant.MIN

private data class TeleportPoint(
    val x: Float,
    val y: Float,
    val label: String,
)

private fun resolveTeleportPoint(input: String, executor: Player?): TeleportPoint? {
    input.split(',', '，').takeIf { it.size == 2 }?.let { parts ->
        parseTeleportCoordinate(parts[0], parts[1], executor)?.let { return it }
    }
    val selection = resolveUnitSelection(input, executor) ?: return null
    val unit = selection.units.firstOrNull { it.isValid && !it.dead } ?: run {
        if (SelectorSyntax.isSelectorToken(input)) {
            throw SelectorSyntaxException("目标选择器 ${selection.label} 当前没有可传送到的有效单位")
        }
        return null
    }
    val suffix = if (selection.units.size > 1) "中的第一个单位" else ""
    return TeleportPoint(unit.x, unit.y, "${selection.label}$suffix")
}

private fun parseTeleportAxis(input: String, axis: Char, executor: Player?): Float? {
    val text = input.trim()
    if (text == "~") {
        val unit = executor?.let { safePlayerUnit(it) } ?: return null
        return (if (axis == 'x') unit.tileX() else unit.tileY()).toFloat()
    }
    return text.toFloatOrNull()?.takeIf { it.isFinite() }
}

private fun parseTeleportCoordinate(xText: String, yText: String, executor: Player?): TeleportPoint? {
    val tileX = parseTeleportAxis(xText, 'x', executor) ?: return null
    val tileY = parseTeleportAxis(yText, 'y', executor) ?: return null
    if (tileX < 0f || tileY < 0f || tileX >= Vars.world.width() || tileY >= Vars.world.height()) return null
    return TeleportPoint(
        tileX * Vars.tilesize,
        tileY * Vars.tilesize,
        "坐标(${tileX}, ${tileY})"
    )
}

private fun teleportUnits(units: List<Unit>, point: TeleportPoint): Int {
    var count = 0
    units.filter { it.isValid && !it.dead }.forEach {
        it.set(point.x, point.y)
        it.snapInterpolation()
        count++
    }
    return count
}

command("gather", "发出集合请求") {
    usage = "[可选说明]"
    aliases = listOf("集合")
    attr(SkillPrecheck)
    attr(SkillNoPvp)
    attr(SkillCooldown(30_000))
    requirePermission("wayzer.ext.gather")
    skillBody {
        if (player.dead() || !player.unit().type.targetable)
            returnReply("[red]当前单位无法使用 集合".with())
        if (Duration.between(lastTime, Instant.now()) < Duration.ofSeconds(10)) {
            returnReply("[red]刚刚有人发起请求,请稍等10s再试".with())
        }
        val message = "[white]\"${arg.firstOrNull() ?: ""}[white]\""
        val tile = player.tileOn() ?: returnReply("[red]请在地图内使用".with())
        lastPos = tile
        lastTime = Instant.now()
        broadcastSkill("集合(${tile.x},${tile.y})")
        broadcast("可输入\"[gold]go[white]\"前往：{message}".with("message" to message), quite = true)
    }
}

private fun teleportSelfToPoint(player: Player, point: TeleportPoint): Boolean {
    val unit = safePlayerUnit(player) ?: return false
    unit.set(point.x, point.y)
    unit.snapInterpolation()
    return true
}

command("tp", "传送到鼠标坐标/地图坐标/玩家/选择器") {
    usage = "空=传送自己到鼠标；<x> <y>=地图格坐标(~表示当前轴)；<玩家|选择器> [目标玩家/选择器|x y]；支持 @e/@a/@p/@r/@s"
    attr(ClientOnly)
    requirePermission("wayzer.ext.tp")
    body {
        val player = player!!
        val rawInput = arg.joinToString(" ").trim()
        val tokens = try {
            if (rawInput.isEmpty()) emptyList() else SelectorSyntax.tokenize(rawInput)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "语法错误")))
        }
        when (tokens.size) {
            0 -> {
                if (!teleportSelfToPoint(player, TeleportPoint(player.mouseX, player.mouseY, "鼠标位置"))) {
                    returnReply("[red]你当前没有可传送的有效单位。".with())
                }
                reply("[green]已将自己传送到鼠标位置。".with())
            }

            1 -> {
                val token = tokens[0].trim()
                token.split(',', '，').takeIf { it.size == 2 }?.let { parts ->
                    parseTeleportCoordinate(parts[0], parts[1], player)?.let { point ->
                        if (!teleportSelfToPoint(player, point)) {
                            returnReply("[red]你当前没有可传送的有效单位。".with())
                        }
                        reply("[green]已将自己传送到 [white]${point.label}[green]。".with())
                        return@body
                    }
                }
                if (SelectorSyntax.isSelectorToken(token)) {
                    val selection = try {
                        resolveUnitSelection(token, player)
                    } catch (e: SelectorSyntaxException) {
                        returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
                    } ?: returnReply("[red]找不到选择器目标：[white]{token}[red]。\n[gray]选择器：{help}".with("token" to token, "help" to unitSelectorHelpText()))
                    val point = TeleportPoint(player.mouseX, player.mouseY, "鼠标位置")
                    val count = teleportUnits(selection.units, point)
                    if (count == 0) returnReply("[yellow]目标 [white]{label}[yellow] 没有可传送的有效单位。".with("label" to selection.label))
                    reply("[green]已将 [white]{label}[green] 的 [gold]{count}[green] 个单位传送到鼠标位置。".with("label" to selection.label, "count" to count))
                } else {
                    val target = findOnlinePlayer(token)
                        ?: returnReply("[red]找不到在线玩家：[white]{token}[red]。".with("token" to token))
                    val targetUnit = safePlayerUnit(target)
                        ?: returnReply("[yellow]目标玩家 [white]{target.name}[yellow] 当前没有有效单位。".with("target" to target))
                    val selfUnit = safePlayerUnit(player) ?: returnReply("[red]你当前没有可传送的有效单位。".with())
                    selfUnit.set(targetUnit.x, targetUnit.y)
                    selfUnit.snapInterpolation()
                    reply("[green]已将自己传送到 [white]{target.name}[green] 身边。".with("target" to target))
                }
            }

            2 -> {
                parseTeleportCoordinate(tokens[0], tokens[1], player)?.let { point ->
                    if (!teleportSelfToPoint(player, point)) {
                        returnReply("[red]你当前没有可传送的有效单位。".with())
                    }
                    reply("[green]已将自己传送到 [white]${point.label}[green]。".with())
                    return@body
                }

                val sourceText = tokens[0].trim()
                val destText = tokens[1].trim()
                val source = try {
                    resolveUnitSelection(sourceText, player)
                } catch (e: SelectorSyntaxException) {
                    returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
                } ?: returnReply("[red]找不到传送对象：[white]{src}[red]。可用玩家UUID/三位ID/#游戏ID/名字或选择器。\n[gray]选择器：{help}".with("src" to sourceText, "help" to unitSelectorHelpText()))
                val point = try {
                    resolveTeleportPoint(destText, player)
                } catch (e: SelectorSyntaxException) {
                    returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
                } ?: returnReply("[red]找不到传送目标位置：[white]{dst}[red]。请使用在线玩家、坐标或选择器。".with("dst" to destText))
                val count = teleportUnits(source.units, point)
                if (count == 0) returnReply("[yellow]传送对象 [white]{label}[yellow] 没有可传送的有效单位。".with("label" to source.label))
                reply("[green]已将 [white]{label}[green] 的 [gold]{count}[green] 个单位传送到 [white]{point}[green]。".with("label" to source.label, "count" to count, "point" to point.label))
            }

            else -> {
                val point = parseTeleportCoordinate(tokens[tokens.size - 2], tokens[tokens.size - 1], player)
                    ?: returnReply("[red]无法解析坐标或参数：[white]{raw}[red]。坐标应为地图格坐标 x y，~ 表示自己当前单位所在轴（含空格的玩家名请加引号）。".with("raw" to tokens.takeLast(2).joinToString(" ")))
                if (tokens.size > 3 && SelectorSyntax.isSelectorToken(tokens[0])) {
                    returnReply("[red]源选择器后存在多余参数，格式：/tp <选择器> <x> <y>".with())
                }
                val sourceText = if (tokens.size == 3) tokens[0].trim() else tokens.dropLast(2).joinToString(" ").trim()
                val source = try {
                    resolveUnitSelection(sourceText, player)
                } catch (e: SelectorSyntaxException) {
                    returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
                } ?: returnReply("[red]找不到传送对象：[white]{src}[red]。可用玩家UUID/三位ID/#游戏ID/名字或选择器。\n[gray]选择器：{help}".with("src" to sourceText, "help" to unitSelectorHelpText()))
                val count = teleportUnits(source.units, point)
                if (count == 0) returnReply("[yellow]传送对象 [white]{label}[yellow] 没有可传送的有效单位。".with("label" to source.label))
                reply("[green]已将 [white]{label}[green] 的 [gold]{count}[green] 个单位传送到 [white]{point}[green]。".with("label" to source.label, "count" to count, "point" to point.label))
            }
        }
    }
}

private fun isSafeGatherTile(unit: Unit, tile: Tile): Boolean {
    if (unit.type.flying) return true
    return unit.canPass(tile.x.toInt(), tile.y.toInt()) &&
            Units.count(tile.worldx(), tile.worldy(), unit.physicSize()) { other ->
                other !== unit && other.isValid && !other.dead && other.isGrounded && other.hitSize > 14.0F
            } == 0
}

private fun findSafeGatherTile(unit: Unit, target: Tile): Tile? {
    if (isSafeGatherTile(unit, target)) return target
    if (unit.type.flying) return target

    var best: Tile? = null
    var bestDistance = Float.MAX_VALUE
    Geometry.circle(target.x.toInt(), target.y.toInt(), Vars.world.width(), Vars.world.height(), 6) { x, y ->
        val tile = Vars.world.tile(x, y) ?: return@circle
        if (!isSafeGatherTile(unit, tile)) return@circle
        val dx = x - target.x.toInt()
        val dy = y - target.y.toInt()
        val distance = (dx * dx + dy * dy).toFloat()
        if (distance < bestDistance) {
            best = tile
            bestDistance = distance
        }
    }
    return best
}

listen<EventType.PlayerChatEvent> {
    val tile = lastPos ?: return@listen
    if (it.message.equals("go", true)) {
        it.player.unit()?.apply {
            val target = findSafeGatherTile(this, tile)
            if (target == null) {
                it.player.sendMessage("[yellow]目标位置无法安全传送")
                return@listen
            }
            set(target)
            snapInterpolation()
        }
    }
}

listen<EventType.ResetEvent> {
    lastPos = null
}
