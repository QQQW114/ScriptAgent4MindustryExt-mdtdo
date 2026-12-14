@file:Depends("wayzer/user/trustLevel", "MDT信任等级")

package wayzer.cmds

import mindustry.Vars

private val trustLevel = contextScript<wayzer.user.TrustLevel>()

command("js", "UNSAFE: 在服务器运行js") {
    permission = dotId
    body {
        if (player != null && !with(trustLevel) { isTrustAdmin(player!!) }) {
            returnReply("[red]权限不足：/js 仅限核心 4 级管理员或控制台执行（4- 常务管理不可使用）。".with())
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