package wayzer.cmds

import mindustry.Vars

command("js", "UNSAFE: 仅限服务器控制台运行js") {
    permission = dotId
    body {
        if (player != null) {
            returnReply("[red]安全合规限制：/js 仅允许服务器控制台执行，已禁止游戏内使用。".with())
        }
        val js = arg.joinToString(" ")
        reply("[red]JS> []{cmd}".with("cmd" to js))
        Vars.player = player
        try {
            reply(mods.scripts.runConsole(js).asPlaceHoldString())
        } finally {
            Vars.player = null
        }
    }
}