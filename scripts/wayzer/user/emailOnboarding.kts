@file:Depends("coreMindustry/menu", "入服提醒弹窗")
@file:Depends("coreMindustry/utilTextInput", "输入框状态检测")
@file:Depends("wayzer/mdtDatabase", "MDT数据库")
@file:Depends("wayzer/user/accountAuth", "注册/登录菜单")
@file:Depends("wayzer/user/emailBind", "QQ邮箱绑定")

package wayzer.user

import coreLibrary.lib.MdtDeploymentRole

import arc.util.Log
import coreMindustry.UtilTextInput
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.actionRow
import coreMindustry.lib.divider
import coreMindustry.lib.responsiveModal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.time.Duration.Companion.seconds

private val emailBind = contextScript<wayzer.user.EmailBind>()
private val accountAuth = contextScript<wayzer.user.AccountAuth>()
private val textInput = contextScript<UtilTextInput>()

private val promptDelaySeconds by config.key(10, "进入服务器后等待多久弹窗提醒（秒）")

private fun accountIdOf(player: Player): Int? =
    PlayerData[player].id.substringAfter("account:", "").toIntOrNull()

// 玩家当前是否有任何弹窗/输入框（MenuV4、textInput）——有则不打扰。
private fun hasOpenPopup(player: Player): Boolean =
    MenuV4.isAnyMenuOpen(player) ||
        with(textInput) { hasActiveTextInput(player) }

private fun dismissKey(key: String, ttlDays: Long = 365L) {
    val expiresAt = Instant.now().plus(ttlDays.coerceAtLeast(1L), ChronoUnit.DAYS)
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.setExpirableKv(key, "1", expiresAt) }
            .onFailure { Log.err("[emailOnboarding] 保存“不再提示”失败 key=$key: ${it.message}") }
    }
}

private fun isDismissed(key: String): Boolean =
    runCatching { MdtStorage.getExpirableKv(key) == "1" }.getOrDefault(false)

private suspend fun showBindPrompt(player: Player, accountId: Int) {
    Log.info("[emailOnboarding] 显示绑定邮箱提醒 account=$accountId player=${player.plainName()}")
    runCatching {
        MenuV4.open(
            player = player,
            title = "QQ 邮箱绑定提醒",
            fillScreen = false,
            timeout = 120.seconds,
        ) {
            rootAlign = "center"
            ui {
                val selfMenu = this@open
                val bindAct = action("onboarding_bind_email") {
                    selfMenu.close()
                    try {
                        emailBind.bindEmailFlow(player)
                    } catch (t: Throwable) {
                        Log.err("[emailOnboarding] 绑定流程异常 account=$accountId: ${t.message}")
                        player.sendMessage("[red]绑定流程异常，请稍后重试或联系管理员。")
                    }
                }
                val dismissAct = action("onboarding_bind_dismiss") {
                    selfMenu.close()
                    dismissKey("email.prompt.bind.dismissed.$accountId", ttlDays = 365L)
                    player.sendMessage("[gray]已关闭邮箱绑定提醒；绑定邮箱可随时输入 /bindemail。")
                }
                responsiveModal(
                    desktopWidth = 500f,
                    compactWidth = 412f,
                    background = MenuV4Theme.SURFACE_TOOLBAR,
                    margin = 14f,
                ) {
                    label(
                        """
                            |[cyan]你的账号还没有绑定 QQ 邮箱。
                            |
                            |[lightgray]未绑定期间[white]信任等级最高 2 级[]（仍可正常游玩，[white]资历等级不受影响[]）。
                            |[lightgray]如果你有 QQ 账号，输入你的 QQ 号[white]@qq.com[] 即为你的 QQ 邮箱（如 [white]12345678@qq.com[]）。
                            |[lightgray]验证码发送后打开 QQ，在消息列表等待验证码邮件即可。
                            |[green]绑定后恢复原信任等级，并奖励 [gold]1000 MDC[]。
                            |[lightgray]也可以输入 [white]/bindemail[] 或查看 [white]/help[] 玩家指令。
                        """.trimMargin(),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(10f) },
                    )
                    row()
                    divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                    row()
                    actionRow(
                        title = "[green]立即绑定 QQ 邮箱",
                        subtitle = "绑定后恢复原信任等级，并奖励 1000 MDC",
                        icon = "ok",
                        iconColor = MenuV4Theme.SUCCESS,
                        action = bindAct,
                    )
                    row()
                    actionRow(
                        title = "[yellow]不再提示",
                        subtitle = "关闭此入服提醒，可随时使用 /bindemail",
                        icon = "cancel",
                        iconColor = MenuV4Theme.WARNING,
                        action = dismissAct,
                        cell = { growX(); padBottom(0f) },
                    )
                }
            }
        }
    }.onFailure {
        Log.err("[emailOnboarding] 打开绑定弹窗失败 account=$accountId: ${it.message}")
        // 兜底：弹窗不可用时用聊天提示（不阻塞游戏）
        player.sendMessage("[yellow]你的账号还没有绑定 QQ 邮箱（未绑定信任等级最高 2 级），输入 [white]/bindemail[] 可绑定并领取 1000 MDC。")
    }
}

private suspend fun showRegisterPrompt(player: Player) {
    Log.info("[emailOnboarding] 显示注册引导 player=${player.plainName()} uuid=${player.uuid()}")
    val key = "email.prompt.register.dismissed.${player.uuid()}"
    runCatching {
        MenuV4.open(
            player = player,
            title = "MDT 账号注册引导",
            fillScreen = false,
            timeout = 120.seconds,
        ) {
            rootAlign = "center"
            ui {
                val selfMenu = this@open
                val accountAct = action("onboarding_register_account") {
                    selfMenu.close()
                    try {
                        accountAuth.openAccountMenu(player)
                    } catch (t: Throwable) {
                        Log.err("[emailOnboarding] 打开账号菜单异常 uuid=${player.uuid()}: ${t.message}")
                        player.sendMessage("[red]账号菜单打开失败，请直接输入 [white]/register[] 或 [white]/account[]。")
                    }
                }
                val dismissAct = action("onboarding_register_dismiss") {
                    selfMenu.close()
                    dismissKey(key, ttlDays = 30L)
                    player.sendMessage("[gray]已关闭注册提醒；随时可输入 /register 或 /account 注册/登录。")
                }
                responsiveModal(
                    desktopWidth = 500f,
                    compactWidth = 412f,
                    background = MenuV4Theme.SURFACE_TOOLBAR,
                    margin = 14f,
                ) {
                    label(
                        """
                            |[cyan]你还没有注册 MDT 账号。
                            |
                            |[lightgray]注册后可解锁[white]完整服务器功能[]：等级提升、技能系统、MDC 经济、成就与更多玩法。
                            |[lightgray]注册必须绑定 [white]QQ 邮箱（邮箱验证码）[]，否则无法完成注册。
                            |[lightgray]基本流程：[white]/register[] → 输入密码、QQ 邮箱、邮箱验证码。
                            |[lightgray]若管理员开启了注册前在线时长要求，需要先挂机满足小时数（具体提示会显示在注册时）。
                            |[lightgray]已有账号可打开账号菜单后使用 [white]/login[]；也可随时输入 [white]/help[] 查看玩家指令。
                        """.trimMargin(),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(10f) },
                    )
                    row()
                    divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                    row()
                    actionRow(
                        title = "[green]注册 / 登录账号",
                        subtitle = "打开账号菜单进行注册或登录",
                        icon = "ok",
                        iconColor = MenuV4Theme.SUCCESS,
                        action = accountAct,
                    )
                    row()
                    actionRow(
                        title = "[yellow]不再提示",
                        subtitle = "关闭此入服提醒，可随时使用 /register 或 /account",
                        icon = "cancel",
                        iconColor = MenuV4Theme.WARNING,
                        action = dismissAct,
                        cell = { growX(); padBottom(0f) },
                    )
                }
            }
        }
    }.onFailure {
        Log.err("[emailOnboarding] 打开注册弹窗失败 uuid=${player.uuid()}: ${it.message}")
        player.sendMessage("[yellow]你还没有注册 MDT 账号：输入 [white]/register[] 注册（需 QQ 邮箱验证码），或 [white]/account[] 登录。")
    }
}

if (MdtDeploymentRole.isMain) {
    listen<EventType.PlayerJoin> { event ->
        val player = event.player
        launch(Dispatchers.game) {
            delay(promptDelaySeconds * 1000L)
            if (!Groups.player.contains(player)) return@launch
            try {
                if (hasOpenPopup(player)) return@launch
                val data = PlayerData[player]
                if (!data.authed) {
                    val key = "email.prompt.register.dismissed.${player.uuid()}"
                    val dismissed = withContext(Dispatchers.IO) { isDismissed(key) }
                    if (!dismissed && Groups.player.contains(player) && !hasOpenPopup(player)) {
                        showRegisterPrompt(player)
                    }
                } else {
                    val accountId = accountIdOf(player) ?: return@launch
                    if (with(emailBind) { isStaffUid(data.id) }) return@launch
                    val key = "email.prompt.bind.dismissed.$accountId"
                    val shouldShow = withContext(Dispatchers.IO) {
                        !with(emailBind) { isEmailBound(accountId) } && !isDismissed(key)
                    }
                    if (shouldShow && Groups.player.contains(player) && !hasOpenPopup(player)) {
                        showBindPrompt(player, accountId)
                    }
                }
            } catch (t: Throwable) {
                Log.err("[emailOnboarding] 入服提醒异常: ${t.message}")
            }
        }
    }

    listen<EventType.PlayerLeave> { event ->
        // 玩家离开时清理 MenuV4 会话，避免 activeSessions/弹窗状态残留。
        MenuV4.closeAll(event.player)
    }
}
