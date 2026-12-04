@file:Depends("wayzer/user/shortID", "三位ID")
@file:Depends("wayzer/cmds/unitSelector", "管理单位选择器")

package wayzer.cmds

import coreMindustry.lib.SelectorSyntax
import coreMindustry.lib.SelectorSyntaxException

name = "MDT管理员击杀玩家单位"

command("kill", "管理指令：击杀指定玩家/选择器单位") {
    usage = "<玩家UUID/三位UID/#游戏ID/名字|@e[...]/@a/@p/@r/@s>"
    permission = "wayzer.admin.kill"
    aliases = listOf("killplayer", "killunit", "击杀")
    body {
        val rawInput = arg.joinToString(" ").trim()
        if (rawInput.isBlank()) {
            returnReply("[red]用法：/kill <玩家UUID/三位UID/#游戏ID/名字|选择器>\n[gray]选择器：${unitSelectorHelpText()}\n[gray]示例：/kill @e[team=!1,type=!mono,distance=..20,limit=5,sort=nearest]、/kill @a[ob=false]".with())
        }
        val tokens = try {
            SelectorSyntax.tokenize(rawInput)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "语法错误")))
        }
        if (tokens.isEmpty()) {
            returnReply("[red]请输入击杀目标。".with())
        }
        val targetInput = when {
            tokens.size == 1 -> tokens[0]
            !SelectorSyntax.isSelectorToken(tokens[0]) && tokens.none { SelectorSyntax.isSelectorToken(it) } -> rawInput
            else -> returnReply("[red]参数过多：多余参数 [white]{extra}[red]（含空格的条件请放在 [...] 或引号内）".with("extra" to tokens.drop(1).joinToString(" ")))
        }
        val selection = try {
            resolveUnitSelection(targetInput, player)
        } catch (e: SelectorSyntaxException) {
            returnReply("[red]{msg}".with("msg" to (e.message ?: "选择器错误")))
        } ?: returnReply("[red]找不到在线玩家：[white]{target}[red]。\n[gray]选择器：{help}".with("target" to targetInput, "help" to unitSelectorHelpText()))

        val units = selection.units.filter { it.isValid && !it.dead }
        if (units.isEmpty()) {
            returnReply("[yellow]目标 [white]{label}[yellow] 当前没有可击杀的有效单位。".with("label" to selection.label))
        }
        units.forEach { it.kill() }
        reply("[green]已击杀 [white]{label}[green]，共 [gold]{count}[green] 个单位。".with("label" to selection.label, "count" to units.size))
        selection.directPlayer?.sendMessage("[scarlet]你的当前单位已被管理员击杀。")
        logger.info("${player?.plainName() ?: "Console"} killed ${units.size} unit(s) by selector '$targetInput' (${selection.label})")
    }
}

PermissionApi.registerDefault("wayzer.admin.kill", group = "@admin")
