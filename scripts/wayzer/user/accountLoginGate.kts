@file:Depends("wayzer/mdtDatabase", "账号绑定与登录状态查询")

package wayzer.user

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.gen.Groups
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.util.concurrent.ConcurrentHashMap

name = "已绑定账号未登录进服踢出"

/*
 * 进服登录窗口：把“设备已绑号却用游客身份游玩”的情况收口到登录态。
 * - 玩家进入服务器时，如果本机游戏 UUID 已经绑定过账号，但本次会话还没登录（含无法自动登录），
 *   则在允许停留时间（默认 60 秒）内未完成登录就踢出服务器；
 * - 从未绑定账号的新游客完全不在本功能范围内：不提示、不计时、不踢人；
 * - 已登录/自动登录的玩家与原生 admin 不受影响：
 *   前者本来就是登录态，后者作为管理入口必须随时能进服处置；
 * - 判定用“当前设备 UUID 是否绑定账号”，与账号系统的自动登录口径一致，不读 IP、不写数据库；
 * - 踢出前会重新确认一次：已登录、已在本机 /logout 解除绑定、或已经离线，都不会被踢；
 * - 每次进服重新计时（中途退出再进入会重新获得完整窗口），登录窗口时长与总开关由管理员指令调整。
 *
 * 已知边界：
 * - 踢出只作用于“本次进服后一直未登录”的已绑定设备；不封 IP、不改账号绑定，也拦不住换了另一台未绑定设备的情况；
 * - 计时任务只存在于内存：脚本热重载/重启时已开始的倒计时随旧实例丢弃，重载后只有新进服的玩家重新计时；
 * - 查询数据库失败时按“未绑定”放行，避免门控异常误伤正常玩家。
 */

private val MIN_GRACE_SECONDS = 5
private val DEFAULT_GRACE_SECONDS = 60
private val MAX_GRACE_SECONDS = 600

/** 到期前最后一次提醒的剩余秒数；窗口本身不超过该值时不再额外提醒。 */
private val WARN_LEFT_MILLIS = 15_000L

private val ADMIN_PERMISSION = "wayzer.admin.account"

/** 进服热路径与倒计时只读这个内存镜像，不触达配置文件。 */
@Volatile
private var runtimeEnabled = true

@Volatile
private var runtimeGraceSeconds = DEFAULT_GRACE_SECONDS

// 持久化开关：管理员指令写入，onChange 同步内存镜像；重启/热重载后继续生效。
private val enabledKey = config.key(
    "enabled",
    true,
    "是否对已绑定账号但未登录的玩家启用进服登录窗口（true=启用）；由 /boundlogin 切换，跨重启保留"
) { runtimeEnabled = it }

// 持久化窗口时长（秒）：管理员指令写入；改值只影响之后进服的计时。
private val graceSecondsKey = config.key(
    "graceSeconds",
    DEFAULT_GRACE_SECONDS,
    "已绑定账号未登录的允许停留秒数（$MIN_GRACE_SECONDS~$MAX_GRACE_SECONDS），到期仍未登录则踢出"
) { runtimeGraceSeconds = it.coerceIn(MIN_GRACE_SECONDS, MAX_GRACE_SECONDS) }

/** 正在倒计时的玩家 UUID 与对应计时任务；离服/换图/重复进服时取消，避免误踢或残留。 */
private val pendingChecks = ConcurrentHashMap<String, Job>()

/** PlayerData 取不到时按已登录处理：门控失败宁可放行，不能误伤正常玩家。 */
private fun isAuthed(player: Player): Boolean =
    runCatching { PlayerData[player].authed }.getOrDefault(true)

private fun isStillGuest(player: Player): Boolean =
    Groups.player.contains(player) && !isAuthed(player)

private fun Player.safeMessage(text: String) {
    runCatching { sendMessage(text.with()) }
        .onFailure { logger.warning("[进服登录] 提示发送失败（${plainName()}）：${it.message}") }
}

/** 本机游戏 UUID 是否绑定了账号；只在 Dispatchers.IO 上调用。查询异常按未绑定处理（放行）。 */
private suspend fun boundAccount(uuid: String): MdtStorage.AccountRecord? =
    try {
        MdtStorage.getAccountForGameUuid(uuid)
    } catch (e: Exception) {
        logger.warning("[进服登录] 查询设备绑定失败，本次按未绑定放行：uuid=$uuid error=${e.message}")
        null
    }

private fun graceMillis(): Long =
    runtimeGraceSeconds.coerceIn(MIN_GRACE_SECONDS, MAX_GRACE_SECONDS) * 1000L

private fun joinNoticeText(seconds: Long): String =
    "[yellow]检测到本设备已绑定账号，但本次进入服务器尚未登录。\n" +
            "[white]请在 [gold]${seconds}[white] 秒内输入 [gold]/login[] 登录账号，超时将被移出服务器。"

private fun warnText(seconds: Long): String =
    "[red]你仍未登录账号，[white]${seconds}[red] 秒后将被移出服务器。\n" +
            "[yellow]请立即输入 [gold]/login[] 登录。"

private fun kickText(): String =
    "[red]你已绑定账号，但进入服务器后一直未登录。\n" +
            "[yellow]请重新进入后使用 [gold]/login[] 登录；忘记密码可联系管理员重置。"

private fun operatorName(source: Player?): String = source?.plainName() ?: "控制台"

private fun cancelAllPending() {
    pendingChecks.values.forEach { it.cancel() }
    pendingChecks.clear()
}

private fun setEnabled(value: Boolean, source: String) {
    runCatching { enabledKey.set(value) }
        .onFailure { logger.warning("[进服登录] 持久化开关失败（本次运行期仍生效）：${it.message}") }
    runtimeEnabled = value
    // 关闭时立刻撤销已开始的倒计时：不允许关掉开关后还有人在后台被踢。
    if (!value) cancelAllPending()
    logger.info("[进服登录] 已由 $source ${if (value) "开启" else "关闭"}")
}

private fun statusText(): String {
    val grace = runtimeGraceSeconds.coerceIn(MIN_GRACE_SECONDS, MAX_GRACE_SECONDS)
    val state = if (runtimeEnabled) "[green]已启用[]" else "[yellow]未启用[]"
    return """
        |[cyan]已绑定账号未登录进服踢出
        |[white]状态：$state[white]  登录窗口：[yellow]${grace}[white] 秒
        |[white]正在倒计时：[yellow]${pendingChecks.size}[white] 人
        |[white]判定口径：进入服务器时本机游戏 UUID 已绑定账号，且本次会话未登录（含无法自动登录）
        |[white]不受影响：已登录/自动登录玩家、原生 admin；从未绑定账号的新游客不提示、不计时
        |[gray]到期后仍未登录才踢出；期间登录、本机 /logout 解除绑定、离线或换图都会让倒计时失效。
        |[gray]每次进服重新计时；不封 IP、不写数据库。管理指令：/boundlogin [status|on|off|seconds 秒]
    """.trimMargin()
}

onEnable {
    val stateText = if (runtimeEnabled) "启用，进服登录窗口 ${runtimeGraceSeconds} 秒" else "未启用"
    logger.info("[进服登录] 已加载：$stateText")
}

listen<EventType.PlayerJoin> {
    if (!runtimeEnabled) return@listen
    val player = it.player
    // 原生 admin 豁免：管理入口随时可用，避免锁死时无人能进服处置。
    if (player.admin) return@listen
    if (isAuthed(player)) return@listen
    val uuid = player.uuid()
    val totalMillis = graceMillis()
    // 同一 UUID 重复进服：先撤销上一轮倒计时，避免多次计时叠加。
    pendingChecks.remove(uuid)?.cancel()
    val job = launch(Dispatchers.IO) {
        // 从未绑定账号的新游客不在本功能范围内：不提示、不计时、不踢人。
        if (boundAccount(uuid) == null) return@launch
        withContext(Dispatchers.game) {
            if (!runtimeEnabled) return@withContext
            if (!isStillGuest(player)) return@withContext
            player.safeMessage(joinNoticeText(totalMillis / 1000L))
        }
        val warnDelay = totalMillis - WARN_LEFT_MILLIS
        if (warnDelay > 0L) {
            delay(warnDelay)
            withContext(Dispatchers.game) {
                if (!runtimeEnabled) return@withContext
                if (!isStillGuest(player)) return@withContext
                player.safeMessage(warnText(WARN_LEFT_MILLIS / 1000L))
            }
            delay(WARN_LEFT_MILLIS)
        } else {
            delay(totalMillis)
        }
        var shouldCheck = false
        withContext(Dispatchers.game) {
            if (!runtimeEnabled) return@withContext
            if (!isStillGuest(player)) return@withContext
            shouldCheck = true
        }
        if (!shouldCheck) return@launch
        // 登录后再 /logout 会解除本机绑定：此时玩家已是普通游客，不再踢出。
        if (boundAccount(uuid) == null) return@launch
        withContext(Dispatchers.game) {
            if (!runtimeEnabled) return@withContext
            if (!isStillGuest(player)) return@withContext
            logger.info("[进服登录] 已绑定账号未登录，踢出：player=${player.plainName()} uuid=$uuid")
            runCatching { player.kick(kickText(), 0) }
                .onFailure { logger.warning("[进服登录] 踢出失败（${player.plainName()}）：${it.message}") }
        }
    }
    pendingChecks[uuid] = job
    job.invokeOnCompletion { pendingChecks.remove(uuid, job) }
}

listen<EventType.PlayerLeave> {
    pendingChecks.remove(it.player.uuid())?.cancel()
}

listen<EventType.ResetEvent> {
    cancelAllPending()
}

command("boundlogin", "管理指令：已绑定账号未登录玩家的进服登录窗口") {
    usage = "[status|on|off|seconds <秒>]"
    aliases = listOf("登录窗口", "未登录踢出", "已绑定登录校验")
    requirePermission(ADMIN_PERMISSION)
    body {
        when (arg.getOrNull(0)?.trim()?.lowercase()) {
            null, "", "status", "状态" -> reply(statusText().with())

            "on", "true", "1", "enable", "开启", "启用" -> {
                setEnabled(true, operatorName(player))
                reply("[green]已开启「已绑定账号未登录进服踢出」（已持久化）。".with())
            }

            "off", "false", "0", "disable", "关闭", "解除" -> {
                setEnabled(false, operatorName(player))
                reply("[green]已关闭「已绑定账号未登录进服踢出」（已持久化），已开始的倒计时同步取消。".with())
            }

            "seconds", "second", "秒", "time", "window" -> {
                val seconds = arg.getOrNull(1)?.trim()?.toIntOrNull()
                if (seconds == null || seconds !in MIN_GRACE_SECONDS..MAX_GRACE_SECONDS) {
                    returnReply(
                        "[red]秒数必须是 $MIN_GRACE_SECONDS~$MAX_GRACE_SECONDS 的整数，例如：/boundlogin seconds 60".with()
                    )
                }
                runCatching { graceSecondsKey.set(seconds) }
                    .onFailure { logger.warning("[进服登录] 持久化窗口时长失败（本次运行期仍生效）：${it.message}") }
                runtimeGraceSeconds = seconds
                logger.info("[进服登录] 已由 ${operatorName(player)} 设置登录窗口 ${seconds} 秒")
                reply(
                    ("[green]已设置进服登录窗口为 [yellow]${seconds}[green] 秒（已持久化）。" +
                            "\n[gray]只影响之后进服的玩家，正在倒计时的按原窗口执行。").with()
                )
            }

            else -> replyUsage()
        }
    }
}
