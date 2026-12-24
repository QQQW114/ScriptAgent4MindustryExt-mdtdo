@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/menu", "账号菜单")
@file:Depends("wayzer/user/accountPassword", "账号密码哈希")
@file:Depends("wayzer/user/accountIpGuard", "账号IP防熊")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("wayzer/user/trustPromotion", "信任晋升检测")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能设置")
@file:Depends("wayzer/user/emailBind", "QQ邮箱绑定验证")
@file:Depends("wayzer/user/trustPoint", "MDC")

package wayzer.user

import coreLibrary.lib.MdtDeploymentRole

import coreLibrary.lib.event.RequestPermissionEvent
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.accentGroupHeading
import coreMindustry.lib.actionRow
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveModal
import kotlin.time.Duration.Companion.seconds
import wayzer.lib.AccountSessionAuthedEvent
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.ServerFeatureSettings
import java.util.concurrent.ConcurrentHashMap

private val passwordTool = contextScript<AccountPassword>()
private val emailBind = contextScript<wayzer.user.EmailBind>()
private val ipGuard = contextScript<AccountIpGuard>()
private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val trustPromotion = contextScript<TrustPromotion>()
private val trustPoint = contextScript<TrustPoint>()
private val activeAuthFlows = ConcurrentHashMap<String, Boolean>()

private val QQ_MIN_LENGTH = 5
private val QQ_MAX_LENGTH = 12
private val PASSWORD_MAX_LENGTH = 64
private val LOGIN_FAIL_LIMIT = 5
private val LOGIN_BLOCK_MILLIS = 60_000L
private val LOGIN_QQ_FAIL_THRESHOLD = 5
private val LOGIN_QQ_MAX_BLOCK_MILLIS = 180_000L
private val LOGIN_FAIL_DECAY_MILLIS = 15 * 60_000L
private val REGISTER_ONLINE_HOURS_KEY = "serverFeatures.registrationOnlineRequirementHours"

private val minPasswordLength by config.key(6, "账号密码最小长度")
private val sessionOnlineCacheMaxEntries by config.key(5_000, "本次启动注册在线时长缓存最大离线UUID数")

private data class LoginFailState(
    var count: Int = 0,
    var totalFails: Int = 0,
    var blockedUntil: Long = 0,
    var lastFailAt: Long = 0,
)

private data class AccountLookupResult(
    val account: MdtStorage.AccountRecord,
    val input: String,
    val targetName: String?,
    val gameUuid: String?,
    val subjectUid: String,
)

private val loginFails = mutableMapOf<String, LoginFailState>()
private val sessionOnlineMillis = mutableMapOf<String, Long>()
private val sessionJoinAtMillis = mutableMapOf<String, Long>()
private val sessionLastSeenAtMillis = mutableMapOf<String, Long>()
private val ipv4Regex = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")

private suspend fun registrationOnlineRequirementHours(): Int = withContext(Dispatchers.IO) {
    MdtStorage.getSetting(REGISTER_ONLINE_HOURS_KEY)?.toIntOrNull()?.coerceIn(0, 72)
        ?: if (ServerFeatureSettings.getOrNull()?.registrationOnlineRequirementEnabled() == false) 0 else 1
}

private fun registrationOnlineRequirementMillis(hours: Int): Long =
    hours.toLong() * 60L * 60L * 1000L

private fun defaultBoundTrustLevelCode(): String =
    ServerFeatureSettings.getOrNull()?.defaultBoundTrustLevelCode()?.takeIf { it in setOf("1", "2", "3") } ?: "1"

private suspend fun canManageAccount(operator: Player?): Boolean =
    operator == null || operator.hasPermission("wayzer.admin.account")

private fun denyAccountAdmin(operator: Player?): Boolean {
    val message = "[red]权限不足：需要账号管理权限 wayzer.admin.account"
    operator?.sendMessage(message) ?: logger.warning(message)
    return false
}

private fun isProtectedLevel4Account(accountId: Int, onlineHolder: Player?): Boolean {
    if (onlineHolder?.admin == true) return true
    val uid = MdtStorage.accountSubjectUid(accountId)
    return with(trustLevel) { getTrustLevelOrder(uid, onlineHolder) >= trustLevelOrder("4") }
}

private fun denySeniorAdminOnLevel4(operator: Player?, actionLabel: String): Boolean {
    val message = "[red]权限受限：常务管理（4-）无权${actionLabel} 4 级管理员的账号。"
    operator?.sendMessage(message) ?: logger.warning(message)
    return false
}

private suspend fun confirmRegistrationCommunityNotice(player: Player): Boolean {
    val notice = buildString {
        appendLine(if (MdtDeploymentRole.isMain) "[gold]欢迎加入 MDT DO 开源社区服！注册前请先了解：[]" else "[gold]欢迎加入 MDC DO 开源社区服！注册前请先了解：[]")
        appendLine("[white]1. 非盈利开源社区：[]本服由个人兴趣免费维护，不收费、无任何充值入口。")
        appendLine("[white]2. 虚拟积分约定：[]服内 MDC 等均为纯虚拟娱乐积分，无现实价值，严禁私下拿现金/红包/实物买卖。")
        appendLine(if (MdtDeploymentRole.isMain) "[white]3. 社区氛围与隐私：[]仅用 QQ 邮箱验证防多号防熊；请友善交流，禁止发布违法或违规像素画/帖子。" else "[white]3. 社区氛围与隐私：[]仅记录 QQ 号防多号防熊；请友善交流，禁止发布违法或违规像素画/帖子。")
        append("[lightgray]完整规则可随时在游戏内输入 [gold]/wiki[] 或 [gold]/agreement[] 查看。")
    }
    return MenuV4.confirm(
        player = player,
        title = "注册前社区须知",
        message = notice,
        confirmText = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已知晓，继续注册"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
        confirmIcon = "ok",
        timeout = 90.seconds,
    ) == true
}

private val registerWarning = if (MdtDeploymentRole.isMain) """
    请务必加入QQ群并牢记账号密码。
    注册必须验证 QQ 邮箱（只允许 数字@qq.com），邮箱前缀就是你的 QQ 号。
    请不要使用他人的 QQ 或 QQ 邮箱注册。
""".trimIndent() else """
    请务必加入QQ群并牢记账号密码。
    请使用本人的真实 QQ 号注册，不要使用他人 QQ 号。
""".trimIndent()

private fun normalizeQq(input: String): String? {
    val qq = input.trim()
    if (!Regex("\\d{$QQ_MIN_LENGTH,$QQ_MAX_LENGTH}").matches(qq)) return null
    return qq
}

private fun passwordError(password: String): String? = when {
    password.length < minPasswordLength -> "密码至少需要 ${minPasswordLength} 位"
    password.length > PASSWORD_MAX_LENGTH -> "密码不能超过 ${PASSWORD_MAX_LENGTH} 位"
    password.any { it.isWhitespace() } -> "密码暂不允许包含空格或换行"
    else -> null
}

private fun normalizeIp(raw: String?): String =
    raw?.let { ipv4Regex.find(it)?.value ?: it.trim().substringBefore('%') }
        ?.takeIf { it.isNotBlank() }
        ?: "unknown"

private fun playerIp(player: Player): String =
    normalizeIp(player.con?.address ?: player.ip())

private fun loginFailKeys(player: Player): List<String> =
    mutableListOf<String>().apply {
        add("uuid:${player.uuid()}")
        val ip = playerIp(player)
        if (ip != "unknown") add("ip:$ip")
    }

private fun pruneLoginFailures(now: Long = System.currentTimeMillis()) {
    loginFails.entries.removeIf { (_, state) ->
        state.blockedUntil <= now && now - state.lastFailAt > LOGIN_FAIL_DECAY_MILLIS
    }
}

private fun sessionKey(player: Player): String = player.uuid()

private fun currentSessionOnlineMillis(player: Player): Long {
    val key = sessionKey(player)
    val base = sessionOnlineMillis[key] ?: 0L
    val joinedAt = sessionJoinAtMillis[key] ?: return base
    return base + (System.currentTimeMillis() - joinedAt).coerceAtLeast(0L)
}

private fun pruneSessionOnlineCache(now: Long = System.currentTimeMillis()) {
    val limit = sessionOnlineCacheMaxEntries.coerceAtLeast(100)
    if (sessionOnlineMillis.size <= limit) return
    val online = sessionJoinAtMillis.keys
    val removable = sessionOnlineMillis.keys
        .asSequence()
        .filter { it !in online }
        .sortedBy { sessionLastSeenAtMillis[it] ?: 0L }
        .toList()
    var removeCount = sessionOnlineMillis.size - limit
    for (key in removable) {
        if (removeCount <= 0) break
        sessionOnlineMillis.remove(key)
        sessionLastSeenAtMillis.remove(key)
        removeCount--
    }
    if (removeCount > 0) {
        // 理论上只会在在线人数超过限制时出现；不移除在线玩家，避免破坏注册在线时长统计。
        logger.warning("账号注册在线时长缓存超过限制且在线玩家过多，当前=${sessionOnlineMillis.size}, limit=$limit, now=$now")
    }
}

private fun formatSessionOnlineDuration(millis: Long, roundUp: Boolean = false): String {
    val safe = millis.coerceAtLeast(0L)
    val seconds = if (roundUp) ((safe + 999L) / 1000L).coerceAtLeast(1L) else safe / 1000L
    val hours = seconds / 3600L
    val minutes = (seconds % 3600L) / 60L
    val sec = seconds % 60L
    val parts = mutableListOf<String>()
    if (hours > 0) parts += "${hours}小时"
    if (minutes > 0) parts += "${minutes}分"
    if (sec > 0 || parts.isEmpty()) parts += "${sec}秒"
    return parts.joinToString("")
}

private fun registrationOnlineStatusText(player: Player, hours: Int, prefix: String = "[yellow]注册在线时长要求："): String {
    if (hours <= 0) {
        return "$prefix [green]管理员已关闭注册在线时长要求，可直接输入 [gold]/register[green] 注册。"
    }
    val online = currentSessionOnlineMillis(player).coerceAtLeast(0L)
    val required = registrationOnlineRequirementMillis(hours)
    val left = (required - online).coerceAtLeast(0L)
    val onlineText = formatSessionOnlineDuration(online)
    val progress = if (left > 0) {
        val leftText = formatSessionOnlineDuration(left, roundUp = true)
        "[gray]你当前累计在线：[white]$onlineText[gray] / [white]${hours}小时[gray]；还需要继续在线：[gold]$leftText[gray]。"
    } else {
        "[green]你已满足注册在线条件：[white]$onlineText[green] / ${hours}小时；现在可以输入 [gold]/register[green] 注册。"
    }
    return "$prefix 本次服务器启动内累计在线满 [gold]${hours}小时[yellow]。\n" +
            "$progress\n" +
            "[gray]该时长只在本次服务端启动内统计；已有账号可直接使用 [gold]/login[] 登录（登录不受此限制）。"
}

private suspend fun registrationOnlineRequirementError(player: Player): String? {
    val hours = registrationOnlineRequirementHours()
    if (hours <= 0) return null
    val online = currentSessionOnlineMillis(player)
    if (online >= registrationOnlineRequirementMillis(hours)) return null
    return "[yellow]注册需要本次启动累计在线满 ${hours} 小时。\n" +
            registrationOnlineStatusText(player, hours)
}

private fun checkLoginCooldown(player: Player, targetQq: String? = null): Boolean {
    val now = System.currentTimeMillis()
    pruneLoginFailures(now)
    val keys = buildList {
        addAll(loginFailKeys(player))
        targetQq?.takeIf { it.isNotBlank() }?.let { add("qq:$it") }
    }
    keys.forEach { key ->
        val state = loginFails[key] ?: return@forEach
        if (state.blockedUntil > now) {
            val left = ((state.blockedUntil - now) / 1000).coerceAtLeast(1)
            val reason = if (key.startsWith("qq:")) "目标账号登录尝试过于频繁" else "登录失败次数过多"
            player.sendMessage("[red]$reason，请 ${left}s 后再试")
            return false
        }
        if (now - state.lastFailAt > LOGIN_FAIL_DECAY_MILLIS) {
            loginFails.remove(key)
        }
    }
    return true
}

private fun recordLoginFailure(player: Player, targetQq: String? = null) {
    val now = System.currentTimeMillis()
    pruneLoginFailures(now)
    var blockedSeconds = 0L
    loginFailKeys(player).forEach { key ->
        val state = loginFails.getOrPut(key) { LoginFailState() }
        if (now - state.lastFailAt > LOGIN_FAIL_DECAY_MILLIS) {
            state.count = 0
            state.totalFails = 0
        }
        state.count += 1
        state.totalFails += 1
        state.lastFailAt = now
        if (state.count >= LOGIN_FAIL_LIMIT) {
            state.blockedUntil = now + LOGIN_BLOCK_MILLIS
            state.count = 0
            blockedSeconds = maxOf(blockedSeconds, LOGIN_BLOCK_MILLIS / 1000L)
        }
    }
    val cleanQq = targetQq?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanQq != null) {
        val qqKey = "qq:$cleanQq"
        val state = loginFails.getOrPut(qqKey) { LoginFailState() }
        if (now - state.lastFailAt > LOGIN_FAIL_DECAY_MILLIS) {
            state.count = 0
            state.totalFails = 0
        }
        state.count += 1
        state.totalFails += 1
        state.lastFailAt = now
        if (state.count >= LOGIN_QQ_FAIL_THRESHOLD) {
            val step = ((state.totalFails / LOGIN_QQ_FAIL_THRESHOLD).coerceAtLeast(1) - 1).coerceAtMost(3)
            val blockMs = (30_000L shl step).coerceAtMost(LOGIN_QQ_MAX_BLOCK_MILLIS)
            state.blockedUntil = now + blockMs
            state.count = 0
            blockedSeconds = maxOf(blockedSeconds, blockMs / 1000L)
            logger.warning(
                "[账号防爆破] 目标QQ $cleanQq 连续登录失败累计 ${state.totalFails} 次，" +
                        "已触发 ${blockMs / 1000}s 账号级退避；来源 ip=${playerIp(player)} uuid=${player.uuid()}"
            )
        }
    }
    if (blockedSeconds > 0L) {
        player.sendMessage("[red]登录失败次数过多，账号登录已临时冷却 ${blockedSeconds} 秒")
    }
}

private fun clearLoginFailure(player: Player, targetQq: String? = null) {
    loginFailKeys(player).forEach { loginFails.remove(it) }
    targetQq?.trim()?.takeIf { it.isNotEmpty() }?.let { loginFails.remove("qq:$it") }
}

private suspend fun resetGhostAuthedSession(player: Player) {
    val data = PlayerData[player]
    if (!data.authed) return
    val oldUid = data.id
    val oldLevel = with(trustLevel) { getTrustLevelCode(oldUid, player) }
    val oldSeniorityLevel = with(seniorityLevel) { getSeniorityLevelCode(oldUid, player) }
    data.resetToGuest()
    val newLevel = with(trustLevel) { getTrustLevelCode(data.id, player) }
    val newSeniorityLevel = with(seniorityLevel) { getSeniorityLevelCode(data.id, player) }
    if (oldLevel != newLevel) {
        with(trustLevel) { emitTrustLevelChanged(data.id, oldLevel, newLevel) }
    }
    if (oldSeniorityLevel != newSeniorityLevel) {
        with(seniorityLevel) { emitSeniorityLevelChanged(data.id, oldSeniorityLevel, newSeniorityLevel) }
    }
    with(trustPromotion) { checkTrustLevelAsync(data.id) }
    logger.warning("检测到异常已登录会话(账号不存在或状态异常)，已自动重置为未登录态: player=${player.plainName()} uuid=${player.uuid()} staleId=$oldUid")
}

// 校验当前会话的已登录态是否对应有效账号（仅校验当前会话绑定的 account:<id>）。
// 若出现 PlayerData.authed 为 true 但账号不存在或状态异常的幽灵登录态，自动重置为未登录游客，避免死锁。
private suspend fun reconcileAuthedAccount(player: Player, notifyIfReset: Boolean = true): MdtStorage.AccountRecord? {
    if (!Groups.player.contains(player) || player.con == null) return null
    val data = PlayerData[player]
    if (!data.authed) return null
    val uid = data.id
    val accountId = if (uid.startsWith("account:")) uid.substringAfter("account:").toIntOrNull() else null
    val account = if (accountId != null) {
        withContext(Dispatchers.IO) { MdtStorage.findAccountById(accountId) }
    } else null
    if (!Groups.player.contains(player) || player.con == null) return null
    if (account != null && account.status == "normal") return account
    if (PlayerData[player].id == uid) {
        resetGhostAuthedSession(player)
        if (notifyIfReset) {
            player.sendMessage("[yellow]检测到当前账号会话状态异常，已自动重置为未登录状态；请重新使用 [gold]/login[] 登录。")
        }
    }
    return null
}

private fun resolveAccountRef(input: String): AccountLookupResult? {
    val text = input.trim()
    if (text.isEmpty()) return null

    normalizeQq(text)?.let { qq ->
        MdtStorage.findAccountByQq(qq)?.let { account ->
            return AccountLookupResult(
                account = account,
                input = text,
                targetName = null,
                gameUuid = null,
                subjectUid = MdtStorage.accountSubjectUid(account.id),
            )
        }
    }

    PlayerData.findByShortId(text)?.let { data ->
        val account = if (data.id.startsWith("account:")) {
            data.id.substringAfter("account:").toIntOrNull()?.let { MdtStorage.findAccountById(it) }
        } else null
            ?: MdtStorage.getAccountForGameUuid(data.uuid)
        if (account != null) {
            return AccountLookupResult(
                account = account,
                input = text,
                targetName = data.name,
                gameUuid = data.uuid,
                subjectUid = MdtStorage.accountSubjectUid(account.id),
            )
        }
    }

    if (text.startsWith("account:")) {
        text.substringAfter("account:").toIntOrNull()?.let { id ->
            MdtStorage.findAccountById(id)?.let { account ->
                return AccountLookupResult(account, text, null, null, text)
            }
        }
    }

    MdtStorage.getAccountForGameUuid(text)?.let { account ->
        return AccountLookupResult(
            account = account,
            input = text,
            targetName = null,
            gameUuid = text,
            subjectUid = MdtStorage.accountSubjectUid(account.id),
        )
    }

    MdtStorage.getAccountForSubjectUid(text)?.let { account ->
        return AccountLookupResult(
            account = account,
            input = text,
            targetName = null,
            gameUuid = null,
            subjectUid = text,
        )
    }

    return null
}

private fun accountLookupText(result: AccountLookupResult): String = """
    |[cyan]查询输入：[white]${result.input}
    |[cyan]玩家名：[white]${result.targetName ?: "未知/离线"}
    |[cyan]游戏UUID：[white]${result.gameUuid ?: "未知"}
    |[cyan]主体UID：[white]${result.subjectUid}
    |[cyan]QQ账号：[white]${result.account.qq}
    |[cyan]账号ID：[white]${result.account.id}
    |[cyan]账号状态：[white]${result.account.status}
""".trimMargin()

private fun onlinePlayerBySubject(subjectUid: String, except: Player? = null): Player? =
    Groups.player.find { it !== except && PlayerData[it].id == subjectUid }

private suspend fun ensureAccountCanLoginHere(player: Player, account: MdtStorage.AccountRecord): Boolean {
    if (account.status != "normal") {
        player.sendMessage("[red]此账号状态异常，无法登录，请联系管理")
        return false
    }
    val linked = withContext(Dispatchers.IO) { MdtStorage.getAccountForGameUuid(player.uuid()) }
    if (linked != null && linked.id != account.id) {
        player.sendMessage("[red]此客户端已绑定到另一个账号，不能直接切换账号；如需处理请联系管理员")
        return false
    }
    val subjectUid = MdtStorage.accountSubjectUid(account.id)
    val online = onlinePlayerBySubject(subjectUid, player)
    if (online != null) {
        player.sendMessage("[red]该账号当前已在线：[white]${online.name}[]，不能重复登录")
        return false
    }
    return true
}

private suspend fun finishLogin(
    player: Player,
    account: MdtStorage.AccountRecord,
    action: String,
): Boolean {
    if (!Groups.player.contains(player) || player.con == null) return false
    val targetSubjectUid = MdtStorage.accountSubjectUid(account.id)
    if (MdtStorage.activeBanEnforcer?.invoke(player, listOf(targetSubjectUid)) == true) return false
    if (!ensureAccountCanLoginHere(player, account)) return false
    if (!with(ipGuard) { allowAccountLogin(player, account) }) return false

    val data = PlayerData[player]
    val oldLevel = with(trustLevel) { getTrustLevelCode(data.id, player) }
    val oldSeniorityLevel = with(seniorityLevel) { getSeniorityLevelCode(data.id, player) }
    val defaultLevel = defaultBoundTrustLevelCode()
    val uuid = player.uuid()
    val address = player.con?.address ?: return false
    val usid = player.usid()
    val plainName = player.plainName()
    // 必须在 recordAccountLogin 写入绑定前读取旧绑定状态：
    // 只有原本就已绑定到此账号的设备 UUID 才允许并回历史残留 MDC，
    // 绝不允许新绑定/未绑定 UUID 在 /login 或 /register 时把历史游客 MDC 并入当前账号。
    val (previouslyBoundSameAccount, subjectUid) = withContext(Dispatchers.IO) {
        val prev = MdtStorage.getAccountForGameUuid(uuid)?.id == account.id
        val uid = MdtStorage.recordAccountLogin(
            uuid,
            account.id,
            address,
            usid,
            plainName,
            minimumTrustLevelCode = defaultLevel,
            minimumSeniorityLevelCode = defaultLevel,
        )
        prev to uid
    }
    if (!Groups.player.contains(player) || player.con == null) return false
    // recordAccountLogin 可能刚把旧账号的信任/资历抬到新默认等级；
    // 清掉该主体的旧缓存，避免同一进程内显示迁移前等级。
    with(trustLevel) { invalidateTrustLevelCache(subjectUid) }
    with(seniorityLevel) { invalidateSeniorityLevelCache(subjectUid) }
    data.addId(subjectUid, asPrimary = true)
    with(ipGuard) { onAccountAuthed(player) }
    val migratedMdc = if (previouslyBoundSameAccount) {
        withContext(Dispatchers.IO) {
            runCatching { with(trustPoint) { migrateBoundUuidMdcToAccount(uuid, subjectUid) } }
                .onFailure { e -> logger.warning("登录时并回旧设备残留MDC失败: uuid=$uuid account=$subjectUid error=${e.message}") }
                .getOrNull()
        }
    } else null
    val effectiveUid = PlayerData[player].id
    val newLevel = with(trustLevel) { getTrustLevelCode(effectiveUid, player) }
    val newSeniorityLevel = with(seniorityLevel) { getSeniorityLevelCode(effectiveUid, player) }
    if (oldLevel != newLevel) {
        with(trustLevel) { emitTrustLevelChanged(effectiveUid, oldLevel, newLevel) }
    }
    if (oldSeniorityLevel != newSeniorityLevel) {
        with(seniorityLevel) { emitSeniorityLevelChanged(effectiveUid, oldSeniorityLevel, newSeniorityLevel) }
    }
    with(trustPromotion) { checkTrustLevelAsync(subjectUid) }
    player.sendMessage("[green]${action}成功，请退出重进改变登录态，已登录 QQ 账号：[white]${account.qq}[]")
    if (migratedMdc?.changed == true) {
        player.sendMessage(
            "[green]已将旧设备残留 MDC 并入账号：当前 +[white]${migratedMdc.migratedCurrent}[green]，累计 +[white]${migratedMdc.migratedTotal}[green]。" +
                    " 当前账号余额：[gold]${migratedMdc.targetCurrent} MDC"
        )
    }
    if (MdtDeploymentRole.isMain) {
        withContext(Dispatchers.IO) { with(emailBind) { onAccountLogin(account.id, subjectUid) } }
    }
    migrateVerifiedStaffAssetsIfEligible(player, uuid, subjectUid, plainName)
    clearLoginFailure(player, account.qq)
    launch { AccountSessionAuthedEvent(player, subjectUid, action).emitAsync() }
    return true
}

private suspend fun migrateVerifiedStaffAssetsIfEligible(
    player: Player,
    uuid: String,
    targetSubjectUid: String,
    actorName: String,
) {
    if (!with(trustLevel) { canMigrateStaffSubject(player) }) return
    val result = withContext(Dispatchers.IO) {
        with(trustPoint) { migrateStaffMdcAndMailToAccount(uuid, targetSubjectUid, actorName) }
    } ?: return
    with(trustLevel) { invalidateMailStaffCache(uuid) }
    if (result.changed && Groups.player.contains(player) && PlayerData[player].id == targetSubjectUid) {
        val parts = mutableListOf<String>()
        if (result.mdcMigration.changed) {
            parts += "MDC +${result.mdcMigration.migratedCurrent}(累计 +${result.mdcMigration.migratedTotal})"
        }
        if (result.migratedRecipients > 0) parts += "邮件 ${result.migratedRecipients} 封"
        if (result.migratedTicketLots > 0) parts += "抽奖券批次 ${result.migratedTicketLots} 批"
        if (parts.isNotEmpty()) {
            player.sendMessage("[green]已将未注册管理员资产迁入正式账号：[white]${parts.joinToString("、")}")
        }
    }
}

private suspend fun askPassword(
    player: Player,
    title: String,
    message: String,
    allowDuringGuestLock: Boolean = false,
): String? {
    var entered: String? = null
    MenuV4.openModal(
        player = player,
        title = title,
        timeout = 180.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        this.allowDuringGuestLock = allowDuringGuestLock
        var formError by state<String?>(null)
        val selfModal = this
        ui {
            val cancelAct = action("pwd_single_cancel") { selfModal.close() }
            val submitAct = action("pwd_single_submit") { res ->
                val raw = res.string("pwd_single")?.trim().orEmpty()
                if (raw.isEmpty()) {
                    formError = "请输入账号密码"
                    selfModal.refresh()
                    return@action
                }
                entered = raw
                selfModal.close()
            }
            responsiveModal(540f, 420f, background = null, margin = 0f) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    accentGroupHeading(
                        text = title,
                        accentColor = MenuV4Theme.ACCENT,
                        textColor = MenuV4Theme.TEXT_PRIMARY,
                        padTop = 0f,
                        padBottom = 4f,
                    )
                    row()
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                    row()
                    label(
                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, message),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    row()
                    accentGroupHeading(
                        text = "账号密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 3f,
                    )
                    row()
                    field(
                        id = "pwd_single",
                        text = "",
                        hint = "请输入账号密码（回车提交）",
                        maxLength = PASSWORD_MAX_LENGTH,
                        style = "defaultField",
                        onEnter = submitAct,
                        cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                    )
                    if (formError != null) {
                        row()
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padTop(4f) }) {
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.DANGER, formError!!),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                    row()
                    table(cell = { growX(); padTop(8f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认提交"),
                            icon = "ok",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.SUCCESS,
                            style = "flatBordert",
                            action = submitAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                            icon = "cancel",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = cancelAct,
                        )
                    }
                }
            }
        }
    }
    return entered
}

private suspend fun askNewPasswordTwice(player: Player, title: String): String? {
    var resultPassword: String? = null
    MenuV4.openModal(
        player = player,
        title = title,
        timeout = 180.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        var formError by state<String?>(null)
        val selfModal = this
        ui {
            val cancelAct = action("pwd2_cancel") { selfModal.close() }
            val submitAct = action("pwd2_submit") { res ->
                val password = res.string("pwd_new")?.trim().orEmpty()
                val confirm = res.string("pwd_confirm")?.trim().orEmpty()
                if (password.isEmpty()) {
                    formError = "请输入新密码"
                    selfModal.refresh()
                    return@action
                }
                val err = passwordError(password)
                if (err != null) {
                    formError = err
                    selfModal.refresh()
                    return@action
                }
                if (password != confirm) {
                    formError = "两次输入的密码不一致，请重新输入"
                    selfModal.refresh()
                    return@action
                }
                resultPassword = password
                selfModal.close()
            }
            responsiveModal(540f, 420f, background = null, margin = 0f) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    accentGroupHeading(
                        text = title,
                        accentColor = MenuV4Theme.ACCENT,
                        textColor = MenuV4Theme.TEXT_PRIMARY,
                        padTop = 0f,
                        padBottom = 4f,
                    )
                    row()
                    divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 4f)
                    row()
                    label(
                        text = MenuV4Theme.tint(
                            MenuV4Theme.TEXT_SECONDARY,
                            "要求：至少 ${minPasswordLength} 位，最多 ${PASSWORD_MAX_LENGTH} 位，不含空格。\n请勿将密码发送到聊天栏。",
                        ),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    row()
                    accentGroupHeading(
                        text = "新密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 3f,
                    )
                    row()
                    field(
                        id = "pwd_new",
                        text = "",
                        hint = "请输入新密码（${minPasswordLength}-${PASSWORD_MAX_LENGTH}位，不含空格）",
                        maxLength = PASSWORD_MAX_LENGTH,
                        style = "defaultField",
                        cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                    )
                    row()
                    accentGroupHeading(
                        text = "确认新密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 3f,
                    )
                    row()
                    field(
                        id = "pwd_confirm",
                        text = "",
                        hint = "请再次输入新密码（回车提交）",
                        maxLength = PASSWORD_MAX_LENGTH,
                        style = "defaultField",
                        onEnter = submitAct,
                        cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                    )
                    if (formError != null) {
                        row()
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padTop(4f) }) {
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.DANGER, formError!!),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                    row()
                    table(cell = { growX(); padTop(8f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认提交"),
                            icon = "ok",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.SUCCESS,
                            style = "flatBordert",
                            action = submitAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                            icon = "cancel",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = cancelAct,
                        )
                    }
                }
            }
        }
    }
    return resultPassword
}

suspend fun openAccountMenu(player: Player) {
    val account = reconcileAuthedAccount(player, notifyIfReset = true)
    val authed = account != null && PlayerData[player].authed
    val guestLocked = !authed && MdtStorage.guestLockdownEnabled
    val emailBound = if (MdtDeploymentRole.isMain && account != null) {
        withContext(Dispatchers.IO) { with(emailBind) { isEmailBound(account.id) } }
    } else false
    val registerRequirementText = if (guestLocked)
        "[yellow]当前已开启游客锁定，仅开放已有账号登录，暂不开放新账号注册。"
    else {
        val hours = registrationOnlineRequirementHours()
        if (hours > 0)
            "注册前需本次启动累计在线满 $hours 小时（管理员可调，0=关闭）。"
        else
            "管理员已关闭注册在线时长要求，可直接注册。"
    }
    val statusColor = if (authed) MenuV4Theme.SUCCESS else MenuV4Theme.INFO
    val hasBreadcrumb = MenuNav.peek(player) != null

    MenuV4.open(
        player = player,
        title = "MDT 账号中心",
        fillScreen = false,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        allowDuringGuestLock = true
        rootAlign = "center"
        val selfMenu = this
        ui {
            val loginAct = action("acct_login") {
                selfMenu.close()
                launch(Dispatchers.game) { loginFlow(player) }
            }
            val registerAct = action("acct_register") {
                selfMenu.close()
                launch(Dispatchers.game) { registerFlow(player) }
            }
            val changePwdAct = action("acct_chg_pwd") {
                selfMenu.close()
                launch(Dispatchers.game) { changePasswordFlow(player) }
            }
            val logoutAct = action("acct_logout") {
                selfMenu.close()
                launch(Dispatchers.game) { logoutAccountFlow(player) }
            }
            val bindEmailAct = if (MdtDeploymentRole.isMain && authed && !emailBound) {
                action("acct_bind_email") {
                    selfMenu.close()
                    launch(Dispatchers.game) { with(emailBind) { bindEmailFlow(player) } }
                }
            } else null
            val deleteAct = action("acct_delete") {
                selfMenu.close()
                launch(Dispatchers.game) { deleteOwnAccountFlow(player) }
            }

            responsiveModal(540f, 420f, background = null, margin = 0f) {
                if (hasBreadcrumb) {
                    breadcrumbBar(currentTitle = "MDT 账号中心", cell = { growX(); padBottom(6f) })
                    row()
                }
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    table(cell = { growX() }) {
                        accentGroupHeading(
                            text = "账号认证与安全管理",
                            accentColor = statusColor,
                            textColor = MenuV4Theme.TEXT_PRIMARY,
                            padTop = 0f,
                            padBottom = 0f,
                            cell = { growX() },
                        )
                        pillTag(
                            text = if (authed) {
                                MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已登录")
                            } else {
                                MenuV4Theme.tint(MenuV4Theme.WARNING, "未登录 · 游客")
                            },
                            bgColor = MenuV4Theme.BADGE_BG,
                            accentBarColor = if (authed) MenuV4Theme.SUCCESS else MenuV4Theme.WARNING,
                            cell = { padLeft(6f) },
                        )
                    }
                    row()
                    divider(color = statusColor, height = 2f, padV = 4f)
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX() }) {
                        table(align = "left", cell = { growX() }) {
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "当前绑定 QQ："),
                                align = "left",
                                cell = { padRight(6f) },
                            )
                            monoLabel(
                                text = account?.qq ?: "未登录",
                                color = if (authed) MenuV4Theme.TEXT_PRIMARY else MenuV4Theme.TEXT_MUTED,
                                align = "left",
                                cell = { growX() },
                            )
                        }
                        if (MdtDeploymentRole.isMain && authed) {
                            row()
                            table(align = "left", cell = { growX(); padTop(3f) }) {
                                label(
                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "QQ 邮箱绑定："),
                                    align = "left",
                                    cell = { padRight(6f) },
                                )
                                label(
                                    text = if (emailBound) {
                                        MenuV4Theme.tint(MenuV4Theme.SUCCESS, "已绑定")
                                    } else {
                                        MenuV4Theme.tint(MenuV4Theme.WARNING, "未绑定（信任等级上限 2 级）")
                                    },
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                        }
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "同一客户端通常会自动登录；登录账号不需要验证码。"),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(5f) },
                        )
                        row()
                        label(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, registerRequirementText),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padTop(2f) },
                        )
                    }
                    if (!guestLocked && !authed) {
                        row()
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 9f, cell = { growX(); padTop(6f) }) {
                            label(
                                text = "${MenuV4Theme.tint(MenuV4Theme.WARNING, "注册须知")}\n" +
                                    MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, registerWarning),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                    row()
                    if (!authed) {
                        if (guestLocked) {
                            actionRow(
                                title = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "登录账号"),
                                subtitle = "游客锁定期间仅开放已有账号登录",
                                icon = "ok",
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                action = loginAct,
                                cell = { growX(); padTop(8f) },
                            )
                        } else {
                            table(cell = { growX(); padTop(8f) }) {
                                defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "登录账号"),
                                    icon = "ok",
                                    iconSize = 18f,
                                    iconGap = 8f,
                                    iconColor = MenuV4Theme.SUCCESS,
                                    style = "flatBordert",
                                    action = loginAct,
                                )
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.INFO, "注册账号"),
                                    icon = "add",
                                    iconSize = 18f,
                                    iconGap = 8f,
                                    iconColor = MenuV4Theme.INFO,
                                    style = "flatBordert",
                                    action = registerAct,
                                )
                            }
                        }
                    } else {
                        table(cell = { growX(); padTop(8f) }) {
                            defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.INFO, "修改密码"),
                                icon = "lock",
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.INFO,
                                style = "flatBordert",
                                action = changePwdAct,
                            )
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.WARNING, "退出登录"),
                                icon = "exit",
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.WARNING,
                                style = "flatBordert",
                                action = logoutAct,
                            )
                        }
                        if (bindEmailAct != null) {
                            row()
                            actionRow(
                                title = MenuV4Theme.tint(MenuV4Theme.ACCENT, "绑定 QQ 邮箱"),
                                subtitle = "验证后恢复原信任等级并领取补绑奖励",
                                icon = "chat",
                                iconColor = MenuV4Theme.ACCENT,
                                style = "flatBordert",
                                action = bindEmailAct,
                                cell = { growX(); padTop(4f) },
                            )
                        }
                        row()
                        actionRow(
                            title = MenuV4Theme.tint(MenuV4Theme.DANGER, "注销账号（永久清空数据）"),
                            subtitle = "删除登录记录、解除设备绑定并清空关联数据",
                            icon = "trash",
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = deleteAct,
                            cell = { growX(); padTop(4f) },
                        )
                    }
                }
            }
        }
    }
}

// 注册成功后的欢迎页（仅注册流程显示；可随时关闭，不影响后续；登录/注册失败不显示）。
private suspend fun showRegisterWelcome(player: Player) {
    runCatching {
        MenuV4.open(
            player = player,
            title = "欢迎来到 MDTDO",
            fillScreen = false,
            timeout = 120.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            rootAlign = "center"
            ui {
                responsiveModal(540f, 420f, background = null, margin = 0f) {
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                        accentGroupHeading(
                            text = "注册完成 · 欢迎加入 MDTDO",
                            accentColor = MenuV4Theme.SUCCESS,
                            textColor = MenuV4Theme.TEXT_PRIMARY,
                            padTop = 0f,
                            padBottom = 4f,
                        )
                        row()
                        divider(color = MenuV4Theme.SUCCESS, height = 2f, padV = 4f)
                        row()
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 12f, cell = { growX() }) {
                            label(
                                text = """
                                    |[#38d667]恭喜你已经完成账号注册！[]
                                    |
                                    |[lightgray]请尽快加入服务器交流群，群号可输入 [white]/wiki[] 查看。
                                    |[lightgray]请常关注 [white]/wiki[] 和 [white]/post[]。
                                    |[lightgray]双击你或他人的核心机，可以快速打开玩家面板。
                                    |
                                    |[#ffd37f]欢迎来到 MDTDO！[]
                                """.trimMargin(),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                }
            }
        }
    }.onFailure {
        logger.warning("显示注册欢迎页失败 uuid=${player.uuid()}: ${it.message}")
    }
}

suspend fun registerFlow(player: Player) {
    if (MdtStorage.guestLockdownEnabled) {
        player.sendMessage("[red]服务器已开启游客锁定，暂不开放新账号注册；已有账号请使用 [gold]/login[] 登录。")
        return
    }
    val flowKey = player.uuid()
    if (activeAuthFlows.putIfAbsent(flowKey, true) != null) {
        player.sendMessage("[yellow]你已有一个正在进行的账号操作，请先完成或取消当前弹窗")
        return
    }
    try {
        if (reconcileAuthedAccount(player) != null) {
            player.sendMessage("[yellow]你已经登录账号，无需注册")
            return
        }
        withContext(Dispatchers.IO) { MdtStorage.getAccountForGameUuid(player.uuid()) }?.let {
            player.sendMessage("[yellow]此客户端已注册/绑定过 QQ 账号：[white]${it.qq}[]，请使用 /login 登录")
            return
        }
        if (!with(ipGuard) { allowAccountRegister(player) }) return
        registrationOnlineRequirementError(player)?.let { player.sendMessage(it); return }
        if (!confirmRegistrationCommunityNotice(player)) {
            player.sendMessage("[yellow]已取消账号注册。")
            return
        }
        if (MdtDeploymentRole.isMain) {
            val password = askNewPasswordTwice(player, "注册账号") ?: return
            val (qq, email) = with(emailBind) { verifyEmailForRegistration(player) } ?: return
            if (!Groups.player.contains(player) || player.con == null) return
            if (reconcileAuthedAccount(player) != null) {
                player.sendMessage("[yellow]你已经登录账号，无需注册")
                return
            }
            withContext(Dispatchers.IO) { MdtStorage.getAccountForGameUuid(player.uuid()) }?.let {
                player.sendMessage("[yellow]此客户端已注册/绑定过 QQ 账号：[white]${it.qq}[]，请使用 /login 登录")
                return
            }
            if (!with(ipGuard) { allowAccountRegister(player) }) return
            if (withContext(Dispatchers.IO) { MdtStorage.findAccountByQq(qq) } != null) {
                player.sendMessage("[red]此 QQ 已注册，请使用 /login 登录；如忘记密码请联系管理员")
                return
            }
            val passwordHash = withContext(Dispatchers.Default) {
                with(passwordTool) { hashPassword(password) }
            }
            val account = withContext(Dispatchers.IO) { MdtStorage.createAccount(qq, passwordHash) }
            if (account == null) {
                player.sendMessage("[red]注册失败：此 QQ 可能已被注册")
                return
            }
            val bindError = withContext(Dispatchers.IO) {
                with(emailBind) { bindEmail(account.id, email, qq, isNewAccount = true) }
            }
            if (bindError != null) {
                withContext(Dispatchers.IO) {
                    runCatching { MdtStorage.deleteAccount(account.id) }
                        .onFailure { logger.warning("注册绑定邮箱失败后回滚账号失败 account=${account.id}: ${it.message}") }
                }
                player.sendMessage("[red]注册失败：$bindError，请重试或联系管理员")
                return
            }
            if (finishLogin(player, account, "注册")) {
                showRegisterWelcome(player)
            }
        } else {
            var registeredAccount: MdtStorage.AccountRecord? = null
            MenuV4.open(
                player = player,
                title = "注册账号",
                fillScreen = false,
                timeout = 180.seconds,
                layer = MenuV4Layer.MAIN,
            ) {
                rootAlign = "center"
                var qqDraft by state("")
                var formError by state<String?>(null)
                val selfMenu = this
                ui {
                    val cancelAct = action("reg_cancel") { selfMenu.close() }
                    val submitAct = action("reg_submit") { res ->
                        val rawQq = res.string("reg_qq")?.trim().orEmpty()
                        val password = res.string("reg_pwd_new")?.trim().orEmpty()
                        val confirm = res.string("reg_pwd_confirm")?.trim().orEmpty()
                        qqDraft = rawQq
                        val qq = normalizeQq(rawQq)
                        if (qq == null) {
                            formError = "QQ号格式不正确，需要 ${QQ_MIN_LENGTH}-${QQ_MAX_LENGTH} 位数字"
                            selfMenu.refresh()
                            return@action
                        }
                        if (password.isEmpty()) {
                            formError = "请输入账号密码"
                            selfMenu.refresh()
                            return@action
                        }
                        val pwdErr = passwordError(password)
                        if (pwdErr != null) {
                            formError = pwdErr
                            selfMenu.refresh()
                            return@action
                        }
                        if (password != confirm) {
                            formError = "两次输入的密码不一致，请重新输入"
                            selfMenu.refresh()
                            return@action
                        }
                        if (!Groups.player.contains(player) || player.con == null) {
                            selfMenu.close()
                            return@action
                        }
                        if (reconcileAuthedAccount(player) != null) {
                            player.sendMessage("[yellow]你已经登录账号，无需注册")
                            selfMenu.close()
                            return@action
                        }
                        val existingDevice = withContext(Dispatchers.IO) { MdtStorage.getAccountForGameUuid(player.uuid()) }
                        if (existingDevice != null) {
                            player.sendMessage("[yellow]此客户端已注册/绑定过 QQ 账号：[white]${existingDevice.qq}[]，请使用 /login 登录")
                            selfMenu.close()
                            return@action
                        }
                        if (!with(ipGuard) { allowAccountRegister(player) }) {
                            selfMenu.close()
                            return@action
                        }
                        if (withContext(Dispatchers.IO) { MdtStorage.findAccountByQq(qq) } != null) {
                            formError = "此 QQ 已注册，请使用 /login 登录；如忘记密码请联系管理员"
                            selfMenu.refresh()
                            return@action
                        }
                        val passwordHash = withContext(Dispatchers.Default) {
                            with(passwordTool) { hashPassword(password) }
                        }
                        val account = withContext(Dispatchers.IO) { MdtStorage.createAccount(qq, passwordHash) }
                        if (account == null) {
                            formError = "注册失败：此 QQ 可能已被注册"
                            selfMenu.refresh()
                            return@action
                        }
                        registeredAccount = account
                        selfMenu.close()
                    }

                    responsiveModal(540f, 470f, background = null, margin = 0f) {
                        table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                            accentGroupHeading(
                                text = "注册账号",
                                accentColor = MenuV4Theme.INFO,
                                textColor = MenuV4Theme.TEXT_PRIMARY,
                                padTop = 0f,
                                padBottom = 4f,
                            )
                            row()
                            divider(color = MenuV4Theme.INFO, height = 2f, padV = 4f)
                            row()
                            label(
                                text = MenuV4Theme.tint(
                                    MenuV4Theme.TEXT_SECONDARY,
                                    "请使用本人的真实 QQ 号注册；密码至少 ${minPasswordLength} 位，不含空格，请勿发送至聊天栏。",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); padBottom(8f) },
                            )
                            row()
                            accentGroupHeading(
                                text = "QQ 号",
                                accentColor = MenuV4Theme.INFO,
                                textColor = MenuV4Theme.TEXT_SECONDARY,
                                padTop = 2f,
                                padBottom = 3f,
                            )
                            row()
                            field(
                                id = "reg_qq",
                                text = qqDraft,
                                hint = "请输入 ${QQ_MIN_LENGTH}-${QQ_MAX_LENGTH} 位 QQ 号",
                                maxLength = QQ_MAX_LENGTH,
                                style = "defaultField",
                                cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                            )
                            row()
                            accentGroupHeading(
                                text = "账号密码",
                                accentColor = MenuV4Theme.INFO,
                                textColor = MenuV4Theme.TEXT_SECONDARY,
                                padTop = 2f,
                                padBottom = 3f,
                            )
                            row()
                            field(
                                id = "reg_pwd_new",
                                text = "",
                                hint = "请输入密码（${minPasswordLength}-${PASSWORD_MAX_LENGTH}位，不含空格）",
                                maxLength = PASSWORD_MAX_LENGTH,
                                style = "defaultField",
                                cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                            )
                            row()
                            accentGroupHeading(
                                text = "确认密码",
                                accentColor = MenuV4Theme.INFO,
                                textColor = MenuV4Theme.TEXT_SECONDARY,
                                padTop = 2f,
                                padBottom = 3f,
                            )
                            row()
                            field(
                                id = "reg_pwd_confirm",
                                text = "",
                                hint = "请再次输入密码（回车提交）",
                                maxLength = PASSWORD_MAX_LENGTH,
                                style = "defaultField",
                                onEnter = submitAct,
                                cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                            )
                            if (formError != null) {
                                row()
                                table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padTop(4f) }) {
                                    label(
                                        text = MenuV4Theme.tint(MenuV4Theme.DANGER, formError!!),
                                        align = "left",
                                        wrap = true,
                                        cell = { growX() },
                                    )
                                }
                            }
                            row()
                            table(cell = { growX(); padTop(8f) }) {
                                defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认注册"),
                                    icon = "ok",
                                    iconSize = 18f,
                                    iconGap = 8f,
                                    iconColor = MenuV4Theme.SUCCESS,
                                    style = "flatBordert",
                                    action = submitAct,
                                )
                                iconTextButton(
                                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                                    icon = "cancel",
                                    iconSize = 18f,
                                    iconGap = 8f,
                                    iconColor = MenuV4Theme.TEXT_SECONDARY,
                                    style = "flatBordert",
                                    action = cancelAct,
                                )
                            }
                        }
                    }
                }
            }
            val account = registeredAccount ?: return
            if (finishLogin(player, account, "注册")) {
                showRegisterWelcome(player)
            }
        }
    } finally {
        activeAuthFlows.remove(flowKey)
    }
}

suspend fun loginFlow(player: Player) {
    val flowKey = player.uuid()
    if (activeAuthFlows.putIfAbsent(flowKey, true) != null) {
        player.sendMessage("[yellow]你已有一个正在进行的账号操作，请先完成或取消当前弹窗")
        return
    }
    try {
        if (reconcileAuthedAccount(player) != null) {
            player.sendMessage("[yellow]你已经登录账号")
            return
        }
        if (!checkLoginCooldown(player)) return

        MenuV4.open(
            player = player,
            title = "登录账号",
            fillScreen = false,
            timeout = 180.seconds,
            layer = MenuV4Layer.MAIN,
        ) {
            allowDuringGuestLock = true
            rootAlign = "center"
            var qqDraft by state("")
            var formError by state<String?>(null)
            val selfMenu = this
            ui {
                val cancelAct = action("login_cancel") { selfMenu.close() }
                val submitAct = action("login_submit") { res ->
                    val rawQq = res.string("login_qq")?.trim().orEmpty()
                    val password = res.string("login_password")?.trim().orEmpty()
                    qqDraft = rawQq
                    val qq = normalizeQq(rawQq)
                    if (qq == null) {
                        formError = "QQ号格式不正确，需要 ${QQ_MIN_LENGTH}-${QQ_MAX_LENGTH} 位数字"
                        selfMenu.refresh()
                        return@action
                    }
                    if (password.isEmpty()) {
                        formError = "请输入账号密码"
                        selfMenu.refresh()
                        return@action
                    }
                    if (!Groups.player.contains(player) || player.con == null) {
                        selfMenu.close()
                        return@action
                    }
                    if (reconcileAuthedAccount(player) != null) {
                        player.sendMessage("[yellow]你已经登录账号")
                        selfMenu.close()
                        return@action
                    }
                    if (!checkLoginCooldown(player, qq)) {
                        selfMenu.close()
                        return@action
                    }
                    val account = withContext(Dispatchers.IO) { MdtStorage.findAccountByQq(qq) }
                    val passwordOk = if (account != null) {
                        withContext(Dispatchers.Default) {
                            with(passwordTool) { verifyPassword(password, account.passwordHash) }
                        }
                    } else false
                    if (account == null || !passwordOk) {
                        recordLoginFailure(player, qq)
                        player.sendMessage("[red]账号或密码错误")
                        formError = "账号或密码错误，请核对后重试"
                        selfMenu.refresh()
                        return@action
                    }
                    finishLogin(player, account, "登录")
                    selfMenu.close()
                }

                responsiveModal(540f, 420f, background = null, margin = 0f) {
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                        accentGroupHeading(
                            text = "账号登录",
                            accentColor = MenuV4Theme.SUCCESS,
                            textColor = MenuV4Theme.TEXT_PRIMARY,
                            padTop = 0f,
                            padBottom = 4f,
                        )
                        row()
                        divider(color = MenuV4Theme.SUCCESS, height = 2f, padV = 4f)
                        row()
                        label(
                            text = MenuV4Theme.tint(
                                MenuV4Theme.TEXT_SECONDARY,
                                "请输入注册时的 QQ 号与密码。请勿将账号或密码发送到聊天栏。",
                            ),
                            align = "left",
                            wrap = true,
                            cell = { growX(); padBottom(8f) },
                        )
                        row()
                        accentGroupHeading(
                            text = "QQ 号",
                            accentColor = MenuV4Theme.INFO,
                            textColor = MenuV4Theme.TEXT_SECONDARY,
                            padTop = 2f,
                            padBottom = 3f,
                        )
                        row()
                        field(
                            id = "login_qq",
                            text = qqDraft,
                            hint = "请输入 ${QQ_MIN_LENGTH}-${QQ_MAX_LENGTH} 位 QQ 号",
                            maxLength = QQ_MAX_LENGTH,
                            style = "defaultField",
                            cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                        )
                        row()
                        accentGroupHeading(
                            text = "账号密码",
                            accentColor = MenuV4Theme.INFO,
                            textColor = MenuV4Theme.TEXT_SECONDARY,
                            padTop = 2f,
                            padBottom = 3f,
                        )
                        row()
                        field(
                            id = "login_password",
                            text = "",
                            hint = "请输入账号密码（回车提交）",
                            maxLength = PASSWORD_MAX_LENGTH,
                            style = "defaultField",
                            onEnter = submitAct,
                            cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                        )
                        if (formError != null) {
                            row()
                            table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padTop(4f) }) {
                                label(
                                    text = MenuV4Theme.tint(MenuV4Theme.DANGER, formError!!),
                                    align = "left",
                                    wrap = true,
                                    cell = { growX() },
                                )
                            }
                        }
                        row()
                        table(cell = { growX(); padTop(8f) }) {
                            defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "立即登录"),
                                icon = "ok",
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.SUCCESS,
                                style = "flatBordert",
                                action = submitAct,
                            )
                            iconTextButton(
                                text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                                icon = "cancel",
                                iconSize = 18f,
                                iconGap = 8f,
                                iconColor = MenuV4Theme.TEXT_SECONDARY,
                                style = "flatBordert",
                                action = cancelAct,
                            )
                        }
                    }
                }
            }
        }
    } finally {
        activeAuthFlows.remove(flowKey)
    }
}

suspend fun changePasswordFlow(player: Player) {
    val wasAuthed = PlayerData[player].authed
    val account = reconcileAuthedAccount(player)
    if (account == null) {
        if (!wasAuthed) player.sendMessage("[red]请先登录账号")
        return
    }
    MenuV4.open(
        player = player,
        title = "修改密码",
        fillScreen = false,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        rootAlign = "center"
        var formError by state<String?>(null)
        val selfMenu = this
        ui {
            val cancelAct = action("chg_cancel") { selfMenu.close() }
            val submitAct = action("chg_submit") { res ->
                val oldPassword = res.string("chg_old")?.trim().orEmpty()
                val newPassword = res.string("chg_new")?.trim().orEmpty()
                val confirm = res.string("chg_confirm")?.trim().orEmpty()
                if (oldPassword.isEmpty()) {
                    formError = "请输入当前密码"
                    selfMenu.refresh()
                    return@action
                }
                if (newPassword.isEmpty()) {
                    formError = "请输入新密码"
                    selfMenu.refresh()
                    return@action
                }
                val err = passwordError(newPassword)
                if (err != null) {
                    formError = err
                    selfMenu.refresh()
                    return@action
                }
                if (newPassword != confirm) {
                    formError = "两次输入的新密码不一致"
                    selfMenu.refresh()
                    return@action
                }
                val oldOk = withContext(Dispatchers.Default) {
                    with(passwordTool) { verifyPassword(oldPassword, account.passwordHash) }
                }
                if (!oldOk) {
                    formError = "当前密码错误"
                    selfMenu.refresh()
                    return@action
                }
                // 弹窗等待期间若会话已被强制退出或密码已被管理员重置，必须拒绝继续改密。
                val latestAccount = reconcileAuthedAccount(player, notifyIfReset = false)
                if (latestAccount == null || latestAccount.id != account.id) {
                    player.sendMessage("[red]登录状态已失效，请重新登录后再修改密码")
                    selfMenu.close()
                    return@action
                }
                val latestOldOk = withContext(Dispatchers.Default) {
                    with(passwordTool) { verifyPassword(oldPassword, latestAccount.passwordHash) }
                }
                if (!latestOldOk) {
                    player.sendMessage("[red]当前密码校验已失效，请确认账号密码后重试")
                    selfMenu.close()
                    return@action
                }
                val newHash = withContext(Dispatchers.Default) {
                    with(passwordTool) { hashPassword(newPassword) }
                }
                val revokedOthers = withContext(Dispatchers.IO) {
                    MdtStorage.resetAccountPasswordAndRevokeDeviceBindings(
                        latestAccount.id,
                        newHash,
                        keepGameUuid = player.uuid(),
                    )
                } ?: run {
                    player.sendMessage("[red]修改密码失败：账号不存在或已注销")
                    selfMenu.close()
                    return@action
                }
                logoutAccountSessions(
                    latestAccount.id,
                    "[yellow]QQ账号 [white]${latestAccount.qq}[yellow] 已修改密码，当前会话已退出登录；请使用新密码重新 [gold]/login[]",
                    except = player,
                )
                val revokedNote = if (revokedOthers > 0)
                    "；已吊销其他 [white]$revokedOthers[green] 台设备的自动登录（本机保留）"
                else ""
                player.sendMessage("[green]密码修改成功，请牢记新密码$revokedNote")
                selfMenu.close()
            }

            responsiveModal(540f, 420f, background = null, margin = 0f) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    accentGroupHeading(
                        text = "修改账号密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_PRIMARY,
                        padTop = 0f,
                        padBottom = 4f,
                    )
                    row()
                    divider(color = MenuV4Theme.INFO, height = 2f, padV = 4f)
                    row()
                    label(
                        text = MenuV4Theme.tint(
                            MenuV4Theme.TEXT_SECONDARY,
                            "新密码要求：至少 ${minPasswordLength} 位，最多 ${PASSWORD_MAX_LENGTH} 位，不含空格。修改后其他设备的自动登录将被吊销。",
                        ),
                        align = "left",
                        wrap = true,
                        cell = { growX(); padBottom(8f) },
                    )
                    row()
                    accentGroupHeading(
                        text = "当前密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 3f,
                    )
                    row()
                    field(
                        id = "chg_old",
                        text = "",
                        hint = "请输入当前密码",
                        maxLength = PASSWORD_MAX_LENGTH,
                        style = "defaultField",
                        cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                    )
                    row()
                    accentGroupHeading(
                        text = "新密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 3f,
                    )
                    row()
                    field(
                        id = "chg_new",
                        text = "",
                        hint = "请输入新密码（${minPasswordLength}-${PASSWORD_MAX_LENGTH}位，不含空格）",
                        maxLength = PASSWORD_MAX_LENGTH,
                        style = "defaultField",
                        cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(6f) },
                    )
                    row()
                    accentGroupHeading(
                        text = "确认新密码",
                        accentColor = MenuV4Theme.INFO,
                        textColor = MenuV4Theme.TEXT_SECONDARY,
                        padTop = 2f,
                        padBottom = 3f,
                    )
                    row()
                    field(
                        id = "chg_confirm",
                        text = "",
                        hint = "请再次输入新密码（回车提交）",
                        maxLength = PASSWORD_MAX_LENGTH,
                        style = "defaultField",
                        onEnter = submitAct,
                        cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(4f) },
                    )
                    if (formError != null) {
                        row()
                        table(background = MenuV4Theme.SURFACE_INSET, margin = 8f, cell = { growX(); padTop(4f) }) {
                            label(
                                text = MenuV4Theme.tint(MenuV4Theme.DANGER, formError!!),
                                align = "left",
                                wrap = true,
                                cell = { growX() },
                            )
                        }
                    }
                    row()
                    table(cell = { growX(); padTop(8f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "确认修改"),
                            icon = "ok",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.SUCCESS,
                            style = "flatBordert",
                            action = submitAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                            icon = "cancel",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = cancelAct,
                        )
                    }
                }
            }
        }
    }
}

private suspend fun confirmAdminPasswordReset(
    admin: Player,
    qq: String,
    passwordLength: Int,
    onlineHolderName: String? = null,
): Boolean {
    var confirmed = false
    val onlineNote = onlineHolderName?.let {
        "\n[yellow]当前在线会话：[white]$it[yellow]（重置后将立即退出登录，不踢出服务器）"
    }.orEmpty()
    MenuV4.openModal(
        player = admin,
        title = "确认重置密码",
        timeout = 60.seconds,
        layer = MenuV4Layer.CONFIRM,
    ) {
        val selfConfirm = this
        ui {
            val confirmAct = action("confirm_reset_ok") {
                confirmed = true
                selfConfirm.close()
            }
            val cancelAct = action("confirm_reset_cancel") { selfConfirm.close() }
            responsiveModal(540f, 420f, background = null, margin = 0f) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    accentGroupHeading(
                        text = "安全操作确认 · 重置密码",
                        accentColor = MenuV4Theme.DANGER,
                        textColor = MenuV4Theme.TEXT_PRIMARY,
                        padTop = 0f,
                        padBottom = 4f,
                    )
                    row()
                    divider(color = MenuV4Theme.DANGER, height = 2f, padV = 4f)
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX() }) {
                        label(
                            text = """
                                |[scarlet]确认要重置此账号密码吗？
                                |[cyan]QQ账号：[white]$qq  [lightgray]|  [cyan]新密码长度：[white]$passwordLength
                                |[yellow]密码将由脚本内部加密保存。
                                |[yellow]重置后该账号名下所有设备的自动登录都会失效，且当前在线会话会立即退出登录，需要重新用新密码 /login 一次。$onlineNote
                            """.trimMargin(),
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    table(cell = { growX(); padTop(8f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认重置"),
                            icon = "ok",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = confirmAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                            icon = "cancel",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = cancelAct,
                        )
                    }
                }
            }
        }
    }
    return confirmed
}

private suspend fun adminResetPassword(admin: Player?, qq: String, newPassword: String): Boolean {
    if (!canManageAccount(admin)) return denyAccountAdmin(admin)
    passwordError(newPassword)?.let {
        admin?.sendMessage("[red]$it") ?: logger.warning(it)
        return false
    }
    val account = withContext(Dispatchers.IO) { MdtStorage.findAccountByQq(qq) }
    if (account == null) {
        admin?.sendMessage("[red]账号不存在：$qq") ?: logger.warning("账号不存在：$qq")
        return false
    }
    val onlineHolder = onlinePlayerBySubject(MdtStorage.accountSubjectUid(account.id))
    if (admin != null && !with(trustLevel) { isTrustAdmin(admin) } &&
        withContext(Dispatchers.IO) { isProtectedLevel4Account(account.id, onlineHolder) }
    ) {
        return denySeniorAdminOnLevel4(admin, "重置密码")
    }
    if (admin != null && !confirmAdminPasswordReset(admin, qq, newPassword.length, onlineHolder?.plainName())) {
        admin.sendMessage("[yellow]已取消重置密码")
        return false
    }
    val newHash = withContext(Dispatchers.Default) { with(passwordTool) { hashPassword(newPassword) } }
    val revokedDevices = withContext(Dispatchers.IO) {
        MdtStorage.resetAccountPasswordAndRevokeDeviceBindings(account.id, newHash)
    } ?: run {
        admin?.sendMessage("[red]重置密码失败：账号不存在或写入失败：$qq")
            ?: logger.warning("重置密码失败：账号不存在或写入失败：$qq")
        return false
    }
    val loggedOutSessions = logoutAccountSessions(
        account.id,
        "[yellow]QQ账号 [white]$qq[yellow] 已被管理员重置密码，当前会话已退出登录；请使用新密码重新 [gold]/login[]",
    )
    val notes = buildList {
        if (revokedDevices > 0) add("已吊销 [white]$revokedDevices[green] 台设备的自动登录")
        if (loggedOutSessions > 0) add("已退出 [white]$loggedOutSessions[green] 个在线会话（未踢出服务器）")
    }
    val detailNote = if (notes.isNotEmpty()) {
        "，" + notes.joinToString("，") + "；相关设备需用新密码重新 /login"
    } else ""
    admin?.sendMessage("[green]已重置 QQ账号 [white]$qq[green] 的密码$detailNote")
        ?: logger.info("已重置 QQ账号 $qq 的密码；吊销设备自动登录 $revokedDevices 台，退出在线会话 $loggedOutSessions 个")
    return true
}

private suspend fun confirmAccountDeletion(operator: Player, qq: String, title: String = "确认删除账号"): Boolean {
    var confirmed = false
    MenuV4.openModal(
        player = operator,
        title = title,
        timeout = 60.seconds,
        layer = MenuV4Layer.CONFIRM,
    ) {
        val selfConfirm = this
        ui {
            val confirmAct = action("confirm_delete_ok") {
                confirmed = true
                selfConfirm.close()
            }
            val cancelAct = action("confirm_delete_cancel") { selfConfirm.close() }
            responsiveModal(540f, 420f, background = null, margin = 0f) {
                table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 12f, cell = { growX() }) {
                    accentGroupHeading(
                        text = title,
                        accentColor = MenuV4Theme.DANGER,
                        textColor = MenuV4Theme.TEXT_PRIMARY,
                        padTop = 0f,
                        padBottom = 4f,
                    )
                    row()
                    divider(color = MenuV4Theme.DANGER, height = 2f, padV = 4f)
                    row()
                    table(background = MenuV4Theme.SURFACE_INSET, margin = 10f, cell = { growX() }) {
                        label(
                            text = """
                                |[scarlet]此操作会删除账号登录记录、解除设备绑定，并清空该账号相关业务数据。
                                |[cyan]QQ账号：[white]$qq
                                |[yellow]将一并删除该账号主体及已绑定游戏UUID主体下的MDC、称号、赞踩、认可、成就、技能、随机形态、禁言、帖子/评论、红包记录等数据。
                            """.trimMargin(),
                            align = "left",
                            wrap = true,
                            cell = { growX() },
                        )
                    }
                    row()
                    table(cell = { growX(); padTop(8f) }) {
                        defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(3f); uniformX(); growX() }
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认删除"),
                            icon = "trash",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.DANGER,
                            style = "flatBordert",
                            action = confirmAct,
                        )
                        iconTextButton(
                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                            icon = "cancel",
                            iconSize = 18f,
                            iconGap = 8f,
                            iconColor = MenuV4Theme.TEXT_SECONDARY,
                            style = "flatBordert",
                            action = cancelAct,
                        )
                    }
                }
            }
        }
    }
    return confirmed
}

private suspend fun downgradeOnlineSessionToGuest(online: Player, subjectUid: String) {
    val data = PlayerData[online]
    val oldLevel = with(trustLevel) { getTrustLevelCode(data.id, online) }
    val oldSeniorityLevel = with(seniorityLevel) { getSeniorityLevelCode(data.id, online) }
    data.removeId(subjectUid)
    val newLevel = with(trustLevel) { getTrustLevelCode(data.id, online) }
    val newSeniorityLevel = with(seniorityLevel) { getSeniorityLevelCode(data.id, online) }
    if (oldLevel != newLevel) {
        with(trustLevel) { emitTrustLevelChanged(data.id, oldLevel, newLevel) }
    }
    if (oldSeniorityLevel != newSeniorityLevel) {
        with(seniorityLevel) { emitSeniorityLevelChanged(data.id, oldSeniorityLevel, newSeniorityLevel) }
    }
    with(trustPromotion) { checkTrustLevelAsync(data.id) }
}

private suspend fun logoutAccountSessions(
    accountId: Int,
    message: String,
    except: Player? = null,
): Int {
    val subjectUid = MdtStorage.accountSubjectUid(accountId)
    var loggedOut = 0
    for (online in Groups.player.toList()) {
        if (online === except) continue
        val data = PlayerData[online]
        if (data.id == subjectUid || subjectUid in data.ids) {
            downgradeOnlineSessionToGuest(online, subjectUid)
            online.sendMessage(message)
            loggedOut++
        }
    }
    return loggedOut
}

private suspend fun logoutDeletedAccount(accountId: Int, qq: String, reason: String) {
    logoutAccountSessions(accountId, "[yellow]QQ账号 [white]$qq[yellow] 已被${reason}，当前会话已退出登录")
}

private suspend fun adminDeleteAccount(operator: Player?, target: String, confirmedByConsole: Boolean = false): Boolean {
    if (!canManageAccount(operator)) return denyAccountAdmin(operator)
    if (operator != null && !with(trustLevel) { isTrustAdmin(operator) }) {
        operator.sendMessage("[red]权限受限：删除账号（/deleteaccount）仅限核心 4 级管理员或控制台执行。")
        return false
    }
    val lookup = withContext(Dispatchers.IO) { resolveAccountRef(target) }
    if (lookup == null) {
        operator?.sendMessage("[red]未找到账号：$target，可使用 QQ号、玩家3位ID、完整UUID 或 account:<id>") ?: logger.warning("未找到账号：$target")
        return false
    }
    val account = lookup.account
    val onlineHolder = onlinePlayerBySubject(MdtStorage.accountSubjectUid(account.id))
    if (operator != null && !with(trustLevel) { isTrustAdmin(operator) } &&
        withContext(Dispatchers.IO) { isProtectedLevel4Account(account.id, onlineHolder) }
    ) {
        return denySeniorAdminOnLevel4(operator, "删除")
    }
    val hasStock = withContext(Dispatchers.IO) {
        MdtStorage.hasActiveStockV2Commitments(MdtStorage.accountSubjectUid(account.id))
    }
    if (operator != null) {
        val promptTitle = if (hasStock) "确认管理删除账号（含模拟盘资产回收）" else "确认管理删除账号"
        if (!confirmAccountDeletion(operator, account.qq, promptTitle)) {
            operator.sendMessage("[yellow]已取消删除账号")
            return false
        }
    }
    if (operator == null && !confirmedByConsole) {
        logger.warning("控制台用法：deleteaccount <QQ账号/玩家UUID/account:id> confirm")
        return false
    }
    if (hasStock) {
        logger.warning("正在删除含活跃模拟盘资产账号 ${account.qq} (account:${account.id})，将清理该账号的模拟盘余额、持仓与未平倍率单。")
    }
    val deleted = withContext(Dispatchers.IO) { MdtStorage.deleteAccount(account.id) }
    if (!deleted) {
        operator?.sendMessage("[red]删除账号失败：${account.qq}") ?: logger.warning("删除账号失败：${account.qq}")
        return false
    }
    logoutDeletedAccount(account.id, account.qq, "删除")
    operator?.sendMessage("[green]已删除 QQ账号：[white]${account.qq}\n[gray]来源：${lookup.input}") ?: logger.info("已删除 QQ账号 ${account.qq} 来源 ${lookup.input}")
    return true
}

suspend fun deleteOwnAccountFlow(player: Player) {
    val wasAuthed = PlayerData[player].authed
    val account = reconcileAuthedAccount(player)
    if (account == null) {
        if (!wasAuthed) player.sendMessage("[red]请先登录账号")
        return
    }
    val hasStockCommitments = withContext(Dispatchers.IO) {
        MdtStorage.hasActiveStockV2Commitments(MdtStorage.accountSubjectUid(account.id))
    }
    if (hasStockCommitments) {
        player.sendMessage("[red]检测到你的模拟盘账户仍有未转出资金、持仓或未平倍率单，请先在 [gold]/stock[] 平仓、卖出并提现后再注销账号")
        return
    }
    val password = askPassword(player, "注销账号", "请输入当前密码以确认身份。\n此操作会删除账号登录记录并退出登录。") ?: return
    if (!with(passwordTool) { verifyPassword(password, account.passwordHash) }) {
        player.sendMessage("[red]当前密码错误，已取消注销")
        return
    }
    if (!confirmAccountDeletion(player, account.qq, "确认注销账号")) {
        player.sendMessage("[yellow]已取消注销账号")
        return
    }
    val latestAccount = reconcileAuthedAccount(player, notifyIfReset = false)
    if (latestAccount == null || latestAccount.id != account.id ||
        !with(passwordTool) { verifyPassword(password, latestAccount.passwordHash) }
    ) {
        player.sendMessage("[red]登录状态或密码校验已失效，请重新登录后再注销账号")
        return
    }
    val outcome = withContext(Dispatchers.IO) {
        MdtStorage.deleteAccountWithOutcome(latestAccount.id, rejectIfHasStockCommitments = true)
    }
    when (outcome) {
        MdtStorage.DeleteAccountOutcome.HAS_STOCK_COMMITMENTS -> {
            player.sendMessage("[red]检测到你的模拟盘账户仍有未转出资金、持仓或未平倍率单，请先在 [gold]/stock[] 平仓、卖出并提现后再注销账号")
            return
        }
        MdtStorage.DeleteAccountOutcome.NOT_FOUND -> {
            player.sendMessage("[red]注销账号失败，请联系管理员")
            return
        }
        MdtStorage.DeleteAccountOutcome.DELETED -> Unit
    }
    logoutDeletedAccount(latestAccount.id, latestAccount.qq, "注销")
}

suspend fun logoutAccountFlow(player: Player) {
    val wasAuthed = PlayerData[player].authed
    val account = reconcileAuthedAccount(player, notifyIfReset = false)
    if (!wasAuthed) {
        player.sendMessage("[red]你尚未登录账号，无需退出")
        return
    }
    if (account == null) {
        withContext(Dispatchers.IO) { MdtStorage.logoutDevice(player.uuid()) }
        player.sendMessage("[green]已清理异常登录态并重置为未登录状态，现在可以正常使用 [gold]/login[] 或 [gold]/register[]。".with())
        return
    }
    val subjectUid = MdtStorage.accountSubjectUid(account.id)
    downgradeOnlineSessionToGuest(player, subjectUid)
    withContext(Dispatchers.IO) { MdtStorage.logoutDevice(player.uuid()) }
    player.sendMessage(
        "[green]已退出登录 QQ 账号 [white]${account.qq}[green]。\n[gray]本机已解除自动登录，下次进服需手动 [gold]/login[gray]。".with()
    )
}

listenTo<ConnectAsyncEvent> {
    val data = PlayerData.forAuth(packet)
    if (data.authed) return@listenTo
    val defaultLevel = defaultBoundTrustLevelCode()
    val record = withContext(Dispatchers.IO) {
        MdtStorage.autoLoginByDevice(packet.uuid, packet.usid, normalizeIp(con.address))
    } ?: return@listenTo
    if (record.account.status == "normal") {
        val onlineHolder = PlayerData.findOnlineById(record.subjectUid)
        if (onlineHolder != null && onlineHolder.uuid() != packet.uuid) return@listenTo
        // 正常批量修改已覆盖既有账号；这里再做一次按账号兜底，兼容数据库恢复、
        // 并发注册/登录或旧版本留下的低等级资料，不扫描全库。
        withContext(Dispatchers.IO) {
            MdtStorage.ensureMinimumBoundPlayerLevels(record.subjectUid, defaultLevel)
        }
        with(trustLevel) { invalidateTrustLevelCache(record.subjectUid) }
        with(seniorityLevel) { invalidateSeniorityLevelCache(record.subjectUid) }
        data.addId(record.subjectUid, asPrimary = true)
    }
}

listen<EventType.PlayerJoin> {
    val player = it.player
    val now = System.currentTimeMillis()
    val key = sessionKey(player)
    sessionJoinAtMillis[key] = now
    sessionLastSeenAtMillis[key] = now
    pruneSessionOnlineCache(now)
    val data = PlayerData[player]
    if (data.authed) {
        // 入服后先校验会话账号有效性（拦截幽灵已登录态），再在 IO 协程一次性并回旧设备 UUID 历史上残留的 MDC。
        val uuid = player.uuid()
        val subjectUid = data.id
        launch(Dispatchers.game) {
            val verified = reconcileAuthedAccount(player, notifyIfReset = true) ?: return@launch
            val verifiedSubjectUid = MdtStorage.accountSubjectUid(verified.id)
            if (verifiedSubjectUid != subjectUid) return@launch
            val migrated = withContext(Dispatchers.IO) {
                with(trustPoint) { migrateBoundUuidMdcToAccount(uuid, verifiedSubjectUid) }
            }
            if (migrated?.changed == true && Groups.player.contains(player) && PlayerData[player].id == verifiedSubjectUid) {
                player.sendMessage(
                    "[green]已将旧设备残留 MDC 自动并入账号：当前 +[white]${migrated.migratedCurrent}[green]，累计 +[white]${migrated.migratedTotal}[green]。" +
                            " 当前账号余额：[gold]${migrated.targetCurrent} MDC"
                )
            }
            migrateVerifiedStaffAssetsIfEligible(player, uuid, verifiedSubjectUid, player.plainName())
            if (Groups.player.contains(player) && PlayerData[player].id == verifiedSubjectUid) {
                launch { AccountSessionAuthedEvent(player, verifiedSubjectUid, "autoLogin").emitAsync() }
            }
        }
    } else {
        launch(Dispatchers.game) {
            val hours = registrationOnlineRequirementHours()
            if (!Groups.player.contains(player) || PlayerData[player].authed) return@launch
            val registerText = if (hours > 0)
                "注册需本次启动累计在线满 $hours 小时后输入 /register。"
            else
                "管理员已关闭注册在线时长要求，可直接输入 /register 注册。"
            player.sendMessage("[yellow]你尚未登录账号。已有账号可直接输入 [gold]/login[] 登录；$registerText")
        }
    }
}

listenTo<RequestPermissionEvent> {
    val p = subject as? Player ?: return@listenTo
    if (PlayerData[p].authed && "@authed" !in group) group += "@authed"
}

listen<EventType.PlayerLeave> {
    val key = sessionKey(it.player)
    val now = System.currentTimeMillis()
    sessionJoinAtMillis.remove(key)?.let { joinedAt ->
        val added = (now - joinedAt).coerceAtLeast(0L)
        sessionOnlineMillis[key] = (sessionOnlineMillis[key] ?: 0L) + added
    }
    sessionLastSeenAtMillis[key] = now
    pruneSessionOnlineCache(now)
    // 不在离线时清空登录失败记录：否则批量尝试密码可通过重连绕过 UUID/IP 冷却。
    pruneLoginFailures()
}

listen<EventType.ResetEvent> {
    // 不清空登录失败与退避记录，防止攻击者借换图重置冷却；仅按 TTL 清理过期条目。
    pruneLoginFailures()
}

onEnable {
    logger.info("MDT deployment role: " + if (MdtDeploymentRole.isMain) "main" else "sub")
    val now = System.currentTimeMillis()
    Groups.player.forEach { player ->
        val key = sessionKey(player)
        sessionJoinAtMillis.putIfAbsent(key, now)
        sessionLastSeenAtMillis[key] = now
    }
    pruneSessionOnlineCache(now)
}

command("account", if (MdtDeploymentRole.isMain) "打开账号注册/登录菜单（注册需 QQ 邮箱验证码）" else "打开账号注册/登录菜单") {
    aliases = listOf("账号")
    attr(ClientOnly)
    body { openAccountMenu(player!!) }
}

command("register", if (MdtDeploymentRole.isMain) "注册 MDT 账号（需 QQ 邮箱验证码，注册后绑定并解锁完整功能）" else "注册 MDT 账号（注册后绑定并解锁完整功能）") {
    aliases = listOf("注册")
    attr(ClientOnly)
    body { registerFlow(player!!) }
}

command("login", "登录MDTDO账号") {
    aliases = listOf("登录")
    attr(ClientOnly)
    body { loginFlow(player!!) }
}

command("changepassword", "修改当前账号密码") {
    aliases = listOf("passwd", "改密", "修改密码")
    attr(ClientOnly)
    body { changePasswordFlow(player!!) }
}

command("deleteownaccount", "注销当前登录的MDT账号") {
    aliases = listOf("deleteaccountself", "cancelaccount", "注销账号", "账号注销")
    attr(ClientOnly)
    body { deleteOwnAccountFlow(player!!) }
}

command("logout", "退出登录当前账号") {
    aliases = listOf("logoff", "signout", "退出登录", "登出")
    attr(ClientOnly)
    body { logoutAccountFlow(player!!) }
}

command("setpassword", "管理指令：重置玩家账号密码") {
    usage = "<QQ账号> [新密码 confirm(仅控制台)]"
    permission = "wayzer.admin.account"
    aliases = listOf("resetpassword", "账号改密", "重置密码")
    body {
        if (!canManageAccount(player)) returnReply("[red]权限不足：需要账号管理权限".with())
        if (arg.isEmpty()) replyUsage()
        val qq = normalizeQq(arg[0]) ?: returnReply("[red]QQ号格式不正确，需要 ${QQ_MIN_LENGTH}-${QQ_MAX_LENGTH} 位数字".with())
        val operator = player
        val newPassword = when {
            operator != null -> {
                if (arg.size > 1) {
                    operator.sendMessage("[yellow]为避免新密码进入聊天日志，游戏内重置密码请只输入 [gold]/setpassword <QQ账号>[]，随后使用弹窗输入。")
                }
                askNewPasswordTwice(operator, "管理员重置密码") ?: return@body
            }
            arg.size == 3 && operator == null && arg[2].lowercase() == "confirm" -> arg[1]
            operator == null -> returnReply("[red]控制台用法：setpassword <QQ账号> <新密码> confirm".with())
            else -> replyUsage()
        }
        adminResetPassword(operator, qq, newPassword)
    }
}

command("deleteaccount", "管理指令：删除玩家账号") {
    usage = "<QQ账号/玩家3位ID/UUID/account:id> [confirm]"
    permission = "wayzer.admin.account"
    aliases = listOf("delaccount", "账号删除", "删除账号")
    body {
        if (!canManageAccount(player)) returnReply("[red]权限不足：需要账号管理权限".with())
        if (arg.isEmpty()) replyUsage()
        val target = arg[0]
        if (SelectorSyntax.isSelectorToken(target)) {
            returnReply("[red]账号删除指令禁止使用群体/目标选择器（{token}），请指定单个账号目标。".with("token" to target))
        }
        val operator = player
        val consoleConfirmed = operator == null && arg.getOrNull(1)?.lowercase() == "confirm"
        if (operator == null && !consoleConfirmed) {
            returnReply("[red]控制台用法：deleteaccount <QQ账号/玩家UUID/account:id> confirm".with())
        }
        adminDeleteAccount(operator, target, consoleConfirmed)
    }
}

command("accountqq", "管理指令：查询玩家对应QQ账号") {
    usage = "<玩家3位ID/UUID/account:id/QQ账号>"
    permission = "wayzer.admin.account"
    aliases = listOf("qqof", "查qq", "查询qq", "账号查询", "queryqq")
    body {
        if (!canManageAccount(player)) returnReply("[red]权限不足：需要账号管理权限".with())
        if (arg.isEmpty()) replyUsage()
        val lookup = withContext(Dispatchers.IO) { resolveAccountRef(arg[0]) }
            ?: returnReply("[red]未找到账号：{input}，可使用玩家3位ID、完整UUID、account:<id> 或 QQ账号".with("input" to arg[0]))
        reply("{text}".with("text" to accountLookupText(lookup)))
    }
}

PermissionApi.registerDefault("wayzer.admin.account", group = "@admin")
PermissionApi.registerDefault("wayzer.admin.account", group = "@seniorAdmin")
