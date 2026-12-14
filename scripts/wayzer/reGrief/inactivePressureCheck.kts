@file:Depends("coreMindustry/menu", "菜单系统")
@file:Depends("wayzer/map/serverPressure", "服务器压力判断")
@file:Depends("wayzer/map/adaptivePlayerLimit", "自适应人数上限")
@file:Depends("wayzer/user/trustLevel", "信任等级与协管豁免")

package wayzer.reGrief

import arc.util.Scaling
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.actionRow
import coreMindustry.lib.divider
import coreMindustry.lib.responsiveModal
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.lib.TrustLevelChangedEvent
import wayzer.map.AdaptivePlayerLimit
import wayzer.map.ServerPressure
import wayzer.user.TrustLevel
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds

name = "上行超限挂机检测"

private val pressure = contextScript<ServerPressure>()
private val adaptiveLimit = contextScript<AdaptivePlayerLimit>()
private val trustLevel = contextScript<TrustLevel>()

private val checkIntervalMillis by config.key(5_000L, "挂机检测轮询间隔(ms)")
private val promptCooldownMillis by config.key(30 * 60 * 1000L, "上行超限挂机提示间隔(ms)")
private val responseTimeoutMillis by config.key(90 * 1000L, "挂机检测响应超时(ms)")
private val stalePressureMillis by config.key(30_000L, "压力快照过期后停止挂机检测(ms)")
private val exemptStaffEnabled by config.key(true, "是否豁免已登录3++/4级及双因子协管(3++/4)的挂机检测")

private data class PendingCheck(
    val playerName: String,
    val deadlineMillis: Long,
    var modal: MenuV4? = null,
)

private val pending = mutableMapOf<String, PendingCheck>()
private var lastPromptMillis = 0L

private data class MailStaffRecordMethods(
    val getEnabled: Method,
    val getUsid: Method,
    val getLevelCode: Method,
)

private val mailStaffCredCacheField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
    runCatching {
        trustLevel.javaClass.getDeclaredField("mailStaffCredCache").apply { isAccessible = true }
    }.getOrNull()
}

@Volatile
private var cachedMailStaffRecordMethods: Pair<Class<*>, MailStaffRecordMethods>? = null

private fun mailStaffRecordMethodsFor(recordClass: Class<*>): MailStaffRecordMethods? {
    cachedMailStaffRecordMethods?.let { (cls, methods) ->
        if (cls === recordClass) return methods
    }
    val resolved = runCatching {
        MailStaffRecordMethods(
            getEnabled = recordClass.getMethod("getEnabled"),
            getUsid = recordClass.getMethod("getUsid"),
            getLevelCode = recordClass.getMethod("getLevelCode"),
        )
    }.getOrNull() ?: return null
    cachedMailStaffRecordMethods = recordClass to resolved
    return resolved
}

/**
 * 兼容启用 /mailstaffbind 的分支：核验 UUID + USID 双因子缓存中的 3++/4 级凭据，
 * 且不无条件放行未登录、未绑定双因子凭据的原生 admin。
 */
private fun hasValidMailStaffCredential(player: Player): Boolean {
    val field = mailStaffCredCacheField ?: return false
    val uuid = runCatching { player.uuid() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false
    val usid = runCatching { player.usid() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false
    val cache = runCatching { field.get(trustLevel) as? Map<*, *> }.getOrNull() ?: return false
    val record = cache[uuid] ?: return false
    val methods = mailStaffRecordMethodsFor(record.javaClass) ?: return false
    return runCatching {
        val enabled = methods.getEnabled.invoke(record) as? Boolean == true
        val credUsid = methods.getUsid.invoke(record) as? String
        val levelCode = methods.getLevelCode.invoke(record) as? String
        enabled && credUsid == usid && (levelCode == "3++" || levelCode == "4-" || levelCode == "4")
    }.getOrDefault(false)
}

private fun isExemptFromInactiveCheck(player: Player): Boolean {
    if (!exemptStaffEnabled) return false
    return runCatching {
        with(trustLevel) { hasTrustLevel(player, "3++") } || hasValidMailStaffCredential(player)
    }.getOrElse { e ->
        logger.warning("判断挂机检测豁免失败(${player.name})：${e.message}")
        false
    }
}

private fun clearPendingByUuid(uuid: String, player: Player? = null, closeModal: Boolean = true): Boolean {
    val removed = pending.remove(uuid) ?: return false
    val modal = removed.modal
    removed.modal = null
    if (closeModal && modal != null) {
        val target = player ?: Groups.player.find { it.uuid() == uuid }
        if (target != null && target.con != null && Groups.player.contains(target)) {
            runCatching { modal.close() }
        }
    }
    return true
}

private fun clearAllPending() {
    pending.keys.toList().forEach { clearPendingByUuid(it) }
}

private fun pruneExemptPendingPlayers() {
    if (!exemptStaffEnabled || pending.isEmpty()) return
    pending.keys.toList().forEach { uuid ->
        val player = Groups.player.find { it.uuid() == uuid } ?: return@forEach
        if (isExemptFromInactiveCheck(player)) {
            clearPendingByUuid(uuid, player, closeModal = true)
        }
    }
}

private fun playerActive(player: Player, reason: String = "互动") {
    if (clearPendingByUuid(player.uuid(), player, closeModal = true)) {
        runCatching {
            player.sendMessage("[green][挂机检测] 已收到你的响应：$reason")
        }.onFailure {
            logger.warning("发送挂机检测响应确认失败(${player.name})：${it.message}")
        }
    }
}

private fun sendCheck(player: Player, deadline: Long) {
    if (isExemptFromInactiveCheck(player)) return
    val uuid = runCatching { player.uuid() }.getOrNull() ?: return
    clearPendingByUuid(uuid, player, closeModal = true)
    val entry = PendingCheck(player.name, deadline)
    pending[uuid] = entry
    runCatching {
        player.sendMessage("[yellow][挂机检测] 当前服务器上行压力过高，请在 ${responseTimeoutMillis / 1000} 秒内点击弹窗按钮、聊天或点击地图证明仍在游玩。")
    }.onFailure {
        logger.warning("发送挂机检测提示失败(${player.name})：${it.message}")
    }
    val timeout = responseTimeoutMillis.coerceAtLeast(15_000L).milliseconds
    launch(Dispatchers.game) {
        if (pending[uuid] !== entry || !Groups.player.contains(player)) return@launch
        try {
            MenuV4.openModal(
                player = player,
                title = "上行压力挂机检测",
                timeout = timeout,
                layer = MenuV4Layer.MODAL,
            ) {
                ui {
                    val selfMenu = this@openModal
                    entry.modal = selfMenu
                    val confirmAct = action("afk_check_confirm") {
                        selfMenu.close()
                        playerActive(player, "按钮确认")
                    }
                    responsiveModal(
                        desktopWidth = 500f,
                        compactWidth = 412f,
                        background = MenuV4Theme.SURFACE_TOOLBAR,
                        margin = 14f,
                    ) {
                        image(
                            region = "whiteui",
                            height = 3f,
                            scaling = Scaling.stretch,
                            color = MenuV4Theme.WARNING,
                            cell = { growX(); height(3f); padBottom(10f) },
                        )
                        row()
                        label(
                            """
                                |[yellow]服务器上行压力过高，正在清理挂机玩家。
                                |
                                |[white]请点击下方按钮证明你还在游玩。
                                |[lightgray]也可以通过聊天或点击地图解除本次检测。
                            """.trimMargin(),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(10f) },
                        )
                        row()
                        divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                        row()
                        actionRow(
                            title = "[green]我还在",
                            subtitle = "点击确认仍在游玩并解除本次检测",
                            icon = "ok",
                            iconColor = MenuV4Theme.SUCCESS,
                            action = confirmAct,
                            cell = { growX(); padBottom(0f) },
                        )
                    }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 菜单发送/玩家断线只影响本次提示，不能取消挂机检测主循环。
            logger.warning("挂机检测菜单发送失败(${player.name})：${e.message}")
        }
    }
}

private fun startPressureCheck(reason: String, requiredPlayers: Int) {
    val now = System.currentTimeMillis()
    if (now - lastPromptMillis < promptCooldownMillis.coerceAtLeast(60_000L)) return

    val deadline = now + responseTimeoutMillis.coerceAtLeast(15_000L)
    val players = Groups.player.toList()
    if (players.size < requiredPlayers.coerceAtLeast(1)) return
    val targets = mutableListOf<Player>()
    var exemptCount = 0
    players.forEach { player ->
        if (isExemptFromInactiveCheck(player)) {
            exemptCount++
        } else {
            targets += player
        }
    }
    if (targets.isEmpty()) {
        // 全服在线玩家均已豁免时不广播提示，也不消耗冷却窗口。
        return
    }
    // 只有真正发出本轮检测后才开始冷却；空服/人数不足/全员豁免或广播失败时不消耗冷却窗口。
    if (runCatching {
            broadcast("[yellow][上行优化] $reason，已发送挂机确认；无响应玩家将被移出服务器。".with())
        }.isFailure
    ) {
        logger.warning("发送挂机检测全服提示失败：$reason")
        return
    }
    lastPromptMillis = now
    if (exemptCount > 0) {
        logger.info("[挂机检测] 本轮发送 ${targets.size} 名玩家，静默豁免 $exemptCount 名 3++/4 级管理")
    }
    targets.forEach { player ->
        runCatching { sendCheck(player, deadline) }.onFailure {
            logger.warning("创建挂机检测失败(${player.name})：${it.message}")
        }
    }
}

private fun expireChecks() {
    val now = System.currentTimeMillis()
    val expired = pending.filterValues { it.deadlineMillis <= now }.keys.toList()
    expired.forEach { uuid ->
        val removed = pending.remove(uuid)
        val player = Groups.player.find { it.uuid() == uuid } ?: return@forEach
        if (isExemptFromInactiveCheck(player)) {
            removed?.modal?.let { modal ->
                if (player.con != null && Groups.player.contains(player)) {
                    runCatching { modal.close() }
                }
            }
            logger.info("[挂机检测] 玩家 ${player.name} 已满足 3++/4 级豁免条件，取消超时移出")
            return@forEach
        }
        val kicked = runCatching {
            player.kick("[yellow]上行压力挂机检测无响应，请稍后重新加入。")
        }.onFailure {
            logger.warning("移出无响应玩家失败(${player.name})：${it.message}")
        }.isSuccess
        if (kicked) runCatching {
            broadcast("[yellow][挂机检测] 已移出无响应玩家：[white]${player.name}".with())
        }.onFailure {
            logger.warning("播报挂机检测移出结果失败(${player.name})：${it.message}")
        }
    }
}

private fun tickInactiveCheck() {
    val s = with(pressure) { currentPressure() }
    val playerCount = Groups.player.size()
    val requiredPlayers = with(adaptiveLimit) { initialPlayerLimit() } ?: run {
        // 自适应人数脚本尚未完成启动接管时 fail-safe，不使用过小的固定人数误触发挂机检测。
        clearAllPending()
        return
    }
    val pressureFresh = System.currentTimeMillis() - s.updatedAtMillis <= stalePressureMillis.coerceAtLeast(5_000L)
    // 挂机检测跟随“同步限制”本身启用，并要求在线玩家达到自适应人数上限的初始/基础值才介入；
    // 同步限制自带滞回、检测又有长冷却，短暂压力波动不会反复弹窗踢人。
    // 压力采样过期时 fail-safe，不依据旧快照继续踢人。
    if (!pressureFresh || s.throttleLevel <= 0 || playerCount < requiredPlayers) {
        clearAllPending()
        return
    }
    pruneExemptPendingPlayers()
    // 同步限制自身已经有最短保持时间和恢复滞回；不再额外等待连续样本，
    // 满足“限制等级 + 人数”后本轮即可启用。
    startPressureCheck("上行超限，同步限制等级 ${s.throttleLevel}", requiredPlayers)
    expireChecks()
}

listen<EventType.PlayerChatEvent> { playerActive(it.player, "聊天") }
listen<EventType.TapEvent> { playerActive(it.player, "点击地图") }
listen<EventType.PlayerLeave> { clearPendingByUuid(it.player.uuid(), it.player, closeModal = false) }
listen<EventType.WorldLoadEvent> { clearAllPending() }
listen<EventType.ResetEvent> { clearAllPending() }
listenTo<TrustLevelChangedEvent> {
    launch(Dispatchers.game) {
        pruneExemptPendingPlayers()
    }
}

onEnable {
    launch(Dispatchers.game) {
        while (true) {
            delay(Duration.ofMillis(checkIntervalMillis.coerceAtLeast(1000L)).toMillis())
            try {
                tickInactiveCheck()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 挂机检测不能因一次菜单/玩家连接异常而永久停止。
                logger.warning("挂机检测轮询异常，下一轮将继续：${e.message}")
            }
        }
    }
}

onDisable {
    clearAllPending()
}
