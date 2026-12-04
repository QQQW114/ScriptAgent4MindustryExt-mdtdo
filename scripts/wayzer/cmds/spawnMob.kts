@file:Depends("wayzer/cmds/unitSelector", "目标选择器")

package wayzer.cmds
//WayZer 版权所有(请勿删除版权注解)
import coreMindustry.lib.SelectorSyntax
import coreMindustry.lib.SelectorSyntaxException
import mindustry.ctype.ContentType
import mindustry.game.Team
import mindustry.type.UnitType

name = "扩展功能: 召唤单位"

private val MAX_SPAWN_COUNT = 200

command("spawn", "召唤单位") {
    usage = "[类型ID/名称=列出] [队伍ID/名称=sharded] [数量=1] [armor=?] [@s|选择器坐标]"
    permission = id.replace("/", ".")
    aliases = listOf("召唤")
    body {
        val list = content.getBy<UnitType>(ContentType.unit).filterNot { it.internal }
        val rawInput = arg.joinToString(" ").trim()
        val tokens = try {
            if (rawInput.isEmpty()) emptyList() else SelectorSyntax.tokenize(rawInput)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "语法错误")))
        }
        val typeToken = tokens.getOrNull(0)
        if (typeToken == null) {
            returnReply(
                "[red]请输入类型ID或名称: {list}"
                    .with("list" to list.mapIndexed { i, type -> "[yellow]$i[green]($type)" }.joinToString())
            )
        }
        val type = typeToken.toIntOrNull()?.let { list.getOrNull(it) }
            ?: findUnitTypeBySelector(typeToken)?.takeIf { !it.internal }
            ?: returnReply(
                "[red]未知单位类型：[white]{type}[red]（支持序号、英文名或中文名；输入 /spawn 查看列表）".with("type" to typeToken)
            )

        val trailing = tokens.drop(1)
        val selectorTokens = trailing.filter { SelectorSyntax.isSelectorToken(it) }
        if (selectorTokens.size > 1) {
            returnReply("[red]只能指定一个位置选择器（例如 @s、@p 或 @e[team=2,limit=1]）。".with())
        }
        val locationToken = selectorTokens.firstOrNull()
        val positional = trailing.filterNot { SelectorSyntax.isSelectorToken(it) }
        if (positional.size > 3) {
            returnReply("[red]参数过多，用法：/spawn [类型ID/名称] [队伍ID/名称] [数量] [armor] [@s|选择器坐标]".with())
        }

        val team = positional.getOrNull(0)?.let { s ->
            findTeamBySelector(s) ?: returnReply(
                "[red]未知队伍：[white]{team}[red]。可用队伍: {list}"
                    .with("team" to s, "list" to Team.baseTeams.mapIndexed { i, t -> "[yellow]$i[green]($t)" }.joinToString())
            )
        } ?: Team.sharded

        val num = positional.getOrNull(1)?.let { s ->
            s.toIntOrNull()?.takeIf { it in 1..MAX_SPAWN_COUNT }
                ?: returnReply("[red]召唤数量必须是 1~$MAX_SPAWN_COUNT 的整数：[white]{val}".with("val" to s))
        } ?: 1

        val armor = positional.getOrNull(2)?.let { s ->
            s.toFloatOrNull()?.takeIf { it.isFinite() }
                ?: returnReply("[red]护甲值必须是有效数字：[white]{val}".with("val" to s))
        }

        val (spawnX, spawnY, locLabel) = if (locationToken != null) {
            val resolved = try {
                resolveSelectorWorldPoint(locationToken, player)
            } catch (e: SelectorSyntaxException) {
                returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
            } ?: returnReply("[yellow]位置选择器 [white]{loc}[yellow] 当前没有有效坐标。".with("loc" to locationToken))
            Triple(resolved.first.first, resolved.first.second, resolved.second)
        } else {
            val selfUnit = player?.let { safePlayerUnit(it) }
            if (selfUnit != null) {
                Triple(selfUnit.x, selfUnit.y, "自己当前单位")
            } else {
                val core = team.data().core()
                    ?: returnReply("[red]队伍 [white]${team.name}[red] 没有核心且未指定位置选择器（如 @s、@p），无法确定生成位置。".with())
                Triple(core.x, core.y, "${team.name}核心")
            }
        }

        repeat(num) {
            type.create(team).apply {
                this.armor = armor ?: this.armor
                set(spawnX, spawnY)
                add()
            }
        }
        reply("[green]成功在 [white]{loc} [green]为 {team} 生成 {num} 只 {type}".with("loc" to locLabel, "team" to team, "num" to num, "type" to type.name))
    }
}
