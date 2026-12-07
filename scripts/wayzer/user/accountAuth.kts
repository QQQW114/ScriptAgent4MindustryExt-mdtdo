@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/menu", "账号菜单")
@file:Depends("coreMindustry/utilTextInput", "账号输入框")
@file:Depends("wayzer/user/accountPassword", "账号密码哈希")
@file:Depends("wayzer/user/accountIpGuard", "账号IP防熊")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("wayzer/user/trustPromotion", "信任晋升检测")
@file:Depends("wayzer/user/serverFeatureSettings", "服务器功能设置")
@file:Depends("wayzer/user/emailBind", "QQ邮箱绑定验证")
@file:Depends("wayzer/user/trustPoint", "MDC")

package wayzer.user

import coreMindustry.MenuV3
import coreMindustry.lib.MenuNav
import coreLibrary.lib.event.RequestPermissionEvent
import kotlin.time.Duration.Companion.seconds
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.ServerFeatureSettings
import java.util.concurrent.ConcurrentHashMap

private val passwordTool = contextScript<AccountPassword>()
private val emailBind = contextScript<wayzer.user.EmailBind>()
private val textInput = contextScript<coreMindustry.UtilTextInput>()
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

/** 注册前要求的“本次启动累计在线小时数”，0=关闭；旧版布尔开关自动兼容成 0/1 小时。 */
private fun registrationOnlineRequirementHours(): Int {
    MdtStorage.getSetting(REGISTER_ONLINE_HOURS_KEY)?.toIntOrNull()?.let { return it.coerceIn(0, 72) }
    val legacyEnabled = ServerFeatureSettings.getOrNull()?.registrationOnlineRequirementEnabled() ?: true
    return if (legacyEnabled) 1 else 0
}

private fun registrationOnlineRequirementMillis(): Long =
    registrationOnlineRequirementHours().toLong() * 60L * 60L * 1000L

private fun registrationOnlineRequirementEnabled(): Boolean =
    registrationOnlineRequirementHours() > 0

private fun defaultBoundTrustLevelCode(): String =
    ServerFeatureSettings.getOrNull()?.defaultBoundTrustLevelCode()?.takeIf { it in setOf("1", "2", "3") } ?: "1"

private suspend fun canManageAccount(operator: Player?): Boolean =
    operator == null || operator.hasPermission("wayzer.admin.account")

private fun denyAccountAdmin(operator: Player?): Boolean {
    val message = "[red]权限不足：需要账号管理权限 wayzer.admin.account"
    operator?.sendMessage(message) ?: logger.warning(message)
    return false
}

private val registerWarning = """
    请务必加入QQ群并牢记账号密码。
    注册必须验证 QQ 邮箱（只允许 数字@qq.com），邮箱前缀就是你的 QQ 号。
    请不要使用他人的 QQ 或 QQ 邮箱注册。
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

private fun registrationOnlineStatusText(player: Player, prefix: String = "[yellow]注册在线时长要求："): String {
    val hours = registrationOnlineRequirementHours()
    if (hours <= 0) {
        return "$prefix [green]管理员已关闭注册在线时长要求，可直接输入 [gold]/register[green] 注册。"
    }
    val online = currentSessionOnlineMillis(player).coerceAtLeast(0L)
    val required = registrationOnlineRequirementMillis()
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

private fun registrationOnlineRequirementError(player: Player): String? {
    val hours = registrationOnlineRequirementHours()
    if (hours <= 0) return null
    val online = currentSessionOnlineMillis(player)
    if (online >= registrationOnlineRequirementMillis()) return null
    return "[yellow]注册需要本次启动累计在线满 ${hours} 小时。\n" +
            registrationOnlineStatusText(player)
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

private fun currentAccount(player: Player): MdtStorage.AccountRecord? {
    val uid = PlayerData[player].id
    if (uid.startsWith("account:")) {
        uid.substringAfter("account:").toIntOrNull()?.let { id ->
            MdtStorage.findAccountById(id)?.let { return it }
        }
    }
    return MdtStorage.getAccountForGameUuid(player.uuid())
}

private fun resetGhostAuthedSession(player: Player) {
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
    with(trustPromotion) { checkTrustLevel(data.id) }
    logger.warning("检测到异常已登录会话(账号不存在或状态异常)，已自动重置为未登录态: player=${player.plainName()} uuid=${player.uuid()} staleId=$oldUid")
}

/**
 * 校验当前会话的已登录态是否对应有效账号（仅校验当前会话绑定的 account:<id>）。
 * 若出现 PlayerData.authed 为 true 但账号不存在或状态异常的幽灵登录态，自动重置为未登录游客，避免死锁。
 */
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

private fun ensureAccountCanLoginHere(player: Player, account: MdtStorage.AccountRecord): Boolean {
    if (account.status != "normal") {
        player.sendMessage("[red]此账号状态异常，无法登录，请联系管理")
        return false
    }
    val linked = MdtStorage.getAccountForGameUuid(player.uuid())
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
    with(trustPromotion) { checkTrustLevel(subjectUid) }
    player.sendMessage("[green]${action}成功，请退出重进改变登录态，已登录 QQ 账号：[white]${account.qq}[]")
    if (migratedMdc?.changed == true) {
        player.sendMessage(
            "[green]已将旧设备残留 MDC 并入账号：当前 +[white]${migratedMdc.migratedCurrent}[green]，累计 +[white]${migratedMdc.migratedTotal}[green]。" +
                    " 当前账号余额：[gold]${migratedMdc.targetCurrent} MDC"
        )
    }
    with(emailBind) { onAccountLogin(account.id, subjectUid) }
    clearLoginFailure(player, account.qq)
    return true
}

private suspend fun askQq(
    player: Player,
    title: String,
    message: String = "请输入 QQ 号",
    allowDuringGuestLock: Boolean = false,
): String? {
    val qqMaxLength = QQ_MAX_LENGTH
    val input = with(textInput) {
        textInput(
            player,
            title,
            message,
            lengthLimit = qqMaxLength,
            isNumeric = true,
            timeoutMillis = 60_000,
            allowDuringGuestLock = allowDuringGuestLock,
        )
    } ?: return null
    return normalizeQq(input).also {
        if (it == null) player.sendMessage("[red]QQ号格式不正确，需要 ${QQ_MIN_LENGTH}-${QQ_MAX_LENGTH} 位数字")
    }
}

private suspend fun askPassword(
    player: Player,
    title: String,
    message: String,
    allowDuringGuestLock: Boolean = false,
): String? {
    val passwordMaxLength = PASSWORD_MAX_LENGTH
    // 注册/登录输入放宽到 180 秒，避免玩家在密码框里思考时被 60 秒超时打断。
    return with(textInput) {
        textInput(
            player,
            title,
            message,
            lengthLimit = passwordMaxLength,
            timeoutMillis = 180_000,
            allowDuringGuestLock = allowDuringGuestLock,
        )
    }?.trim()?.takeIf { it.isNotEmpty() }
}

private suspend fun askNewPasswordTwice(player: Player, title: String): String? {
    val password = askPassword(
        player,
        title,
        "请输入新密码。\n要求：至少 ${minPasswordLength} 位，最多 ${PASSWORD_MAX_LENGTH} 位，不含空格。\n不要把密码发到聊天栏。",
    ) ?: return null
    passwordError(password)?.let {
        player.sendMessage("[red]$it")
        return null
    }
    val confirm = askPassword(player, "$title - 确认", "请再次输入新密码。") ?: return null
    if (password != confirm) {
        player.sendMessage("[red]两次输入的密码不一致，已取消")
        return null
    }
    return password
}

suspend fun openAccountMenu(player: Player) {
    val account = reconcileAuthedAccount(player, notifyIfReset = true)
    val authed = account != null && PlayerData[player].authed
    val guestLocked = !authed && MdtStorage.guestLockdownEnabled
    val registerRequirementText = if (guestLocked)
        "[yellow]当前已开启游客锁定，仅开放已有账号登录，暂不开放新账号注册。"
    else if (registrationOnlineRequirementEnabled())
        "注册前需本次启动累计在线满 ${registrationOnlineRequirementHours()} 小时（管理员可调，0=关闭）。"
    else
        "管理员已关闭注册在线时长要求，可直接注册。"
    MenuV3(player) {
        allowDuringGuestLock = true
        fillScreen = false
        wrapInPane = false
        rootWidth = 580f
        optionHeight = 50f
        cellPad = 4f

        title = "MDT 账号中心"
        panel("accountStatusCard", background = "pane-solid", margin = 8f) {
            val statusText = if (authed) "[green]已登录[]" else "[yellow]未登录（游客）[]"
            label(
                """
                    |[cyan]当前状态：$statusText  [gray]|  [cyan]当前账号：[white]${account?.qq ?: "无"}
                    |[lightgray]同一客户端通常会自动登录；登录账号不需要验证码。
                    |[lightgray]$registerRequirementText
                """.trimMargin(),
                align = "center",
                wrap = true,
            )
        }
        accentBar(if (authed) "#84f491" else "#5ce1e6", 3f)
        if (!guestLocked) {
            panel("accountRegisterTip", background = "pane-solid", margin = 6f) {
                label("[yellow]注册提示：\n$registerWarning", align = "center", wrap = true)
            }
        }

        if (!authed) {
            if (guestLocked) {
                option("[green]登录账号", icon = "ok") {
                    close()
                    launch(Dispatchers.game) { loginFlow(player) }
                }
            } else {
                column(2) {
                    option("[green]登录账号", icon = "ok") {
                        close()
                        launch(Dispatchers.game) { loginFlow(player) }
                    }
                    option("[cyan]注册账号", icon = "add") {
                        close()
                        launch(Dispatchers.game) { registerFlow(player) }
                    }
                }
            }
        } else {
            column(2) {
                option("[cyan]修改密码", icon = "lock") {
                    close()
                    launch(Dispatchers.game) { changePasswordFlow(player) }
                }
                option("[yellow]退出登录", icon = "exit") {
                    close()
                    launch(Dispatchers.game) { logoutAccountFlow(player) }
                }
            }
            option("[scarlet]注销账号（永久清空数据）", icon = "trash") {
                close()
                launch(Dispatchers.game) { deleteOwnAccountFlow(player) }
            }
        }

        if (MenuNav.peek(player) != null) {
            option("返回上一页", icon = "left") {
                val navTarget = MenuNav.take(player)
                close()
                if (navTarget != null) {
                    launch(Dispatchers.game) { runCatching { navTarget.action() } }
                }
            }
        }
    }.send().awaitWithTimeout(180.seconds)
}

/** 注册成功后的欢迎页（仅注册流程显示；可随时关闭，不影响后续；登录/注册失败不显示）。 */
private suspend fun showRegisterWelcome(player: Player) {
    runCatching {
        MenuV3(player) {
            title = "欢迎来到 MDTDO"
            onCancel = { close() }
            msg = """
                |[green]恭喜你已经完成账号注册！
                |
                |[gray]请尽快加入服务器交流群，群号可输入 [white]/wiki[] 查看。
                |[gray]请常关注 [white]/wiki[] 和 [white]/post[]。
                |[gray]双击你或他人的核心机，可以快速打开玩家面板。
                |
                |[gold]欢迎来到 MDTDO！
            """.trimMargin()
            option("[green]关闭") { close() }
        }.send()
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

        val qq = askQq(player, "登录账号", allowDuringGuestLock = true) ?: return
        if (!checkLoginCooldown(player, qq)) return
        val password = askPassword(
            player,
            "登录账号",
            "请输入账号密码。\n不要把密码或账号发到聊天栏(废话)。",
            allowDuringGuestLock = true,
        ) ?: return
        if (!Groups.player.contains(player) || player.con == null) return
        if (reconcileAuthedAccount(player) != null) {
            player.sendMessage("[yellow]你已经登录账号")
            return
        }
        if (!checkLoginCooldown(player, qq)) return
        val account = withContext(Dispatchers.IO) { MdtStorage.findAccountByQq(qq) }
        val passwordOk = if (account != null) {
            withContext(Dispatchers.Default) {
                with(passwordTool) { verifyPassword(password, account.passwordHash) }
            }
        } else false
        if (account == null || !passwordOk) {
            recordLoginFailure(player, qq)
            player.sendMessage("[red]账号或密码错误")
            return
        }
        finishLogin(player, account, "登录")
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
    val oldPassword = askPassword(player, "修改密码", "请输入当前密码。") ?: return
    val oldOk = withContext(Dispatchers.Default) {
        with(passwordTool) { verifyPassword(oldPassword, account.passwordHash) }
    }
    if (!oldOk) {
        player.sendMessage("[red]当前密码错误")
        return
    }
    val newPassword = askNewPasswordTwice(player, "修改密码") ?: return
    // 弹窗等待期间若会话已被强制退出或密码已被管理员重置，必须拒绝继续改密。
    val latestAccount = reconcileAuthedAccount(player, notifyIfReset = false)
    if (latestAccount == null || latestAccount.id != account.id) {
        player.sendMessage("[red]登录状态已失效，请重新登录后再修改密码")
        return
    }
    val latestOldOk = withContext(Dispatchers.Default) {
        with(passwordTool) { verifyPassword(oldPassword, latestAccount.passwordHash) }
    }
    if (!latestOldOk) {
        player.sendMessage("[red]当前密码校验已失效，请确认账号密码后重试")
        return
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
        return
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
    MenuV3(admin) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 560f
        optionHeight = 48f
        cellPad = 4f

        title = "确认重置密码"
        panel("confirmResetCard", background = "pane-solid", margin = 8f) {
            label(
                """
                    |[red]确认要重置此账号密码吗？
                    |[cyan]QQ账号：[white]$qq  [gray]|  [cyan]新密码长度：[white]$passwordLength
                    |[yellow]密码将由脚本内部加密保存。
                    |[yellow]重置后该账号名下所有设备的自动登录都会失效，且当前在线会话会立即退出登录，需要重新用新密码 /login 一次。$onlineNote
                """.trimMargin(),
                align = "center",
                wrap = true,
            )
        }
        accentBar("#ff6b6b", 3f)
        column(2) {
            option("[scarlet]确认重置", icon = "ok") {
                confirmed = true
                close()
            }
            option("[lightgray]取消", icon = "cancel") { close() }
        }
    }.send().awaitWithTimeout(60.seconds)
    return confirmed
}

private suspend fun adminResetPassword(admin: Player?, qq: String, newPassword: String): Boolean {
    if (!canManageAccount(admin)) return denyAccountAdmin(admin)
    passwordError(newPassword)?.let {
        admin?.sendMessage("[red]$it") ?: logger.warning(it)
        return false
    }
    val account = MdtStorage.findAccountByQq(qq)
    if (account == null) {
        admin?.sendMessage("[red]账号不存在：$qq") ?: logger.warning("账号不存在：$qq")
        return false
    }
    val onlineHolder = onlinePlayerBySubject(MdtStorage.accountSubjectUid(account.id))
    if (admin != null && !confirmAdminPasswordReset(admin, qq, newPassword.length, onlineHolder?.plainName())) {
        admin.sendMessage("[yellow]已取消重置密码")
        return false
    }
    val revokedDevices = MdtStorage.resetAccountPasswordAndRevokeDeviceBindings(
        account.id,
        with(passwordTool) { hashPassword(newPassword) },
    ) ?: run {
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
    MenuV3(operator) {
        fillScreen = false
        wrapInPane = false
        rootWidth = 560f
        optionHeight = 48f
        cellPad = 4f

        this.title = title
        panel("confirmDeleteCard", background = "pane-solid", margin = 8f) {
            label(
                """
                    |[red]此操作会删除账号登录记录、解除设备绑定，并清空该账号相关业务数据。
                    |[cyan]QQ账号：[white]$qq
                    |[yellow]将一并删除该账号主体及已绑定游戏UUID主体下的MDC、称号、赞踩、认可、成就、技能、随机形态、禁言、帖子/评论、红包记录等数据。
                """.trimMargin(),
                align = "center",
                wrap = true,
            )
        }
        accentBar("#ff6b6b", 3f)
        column(2) {
            option("[scarlet]确认删除", icon = "trash") {
                confirmed = true
                close()
            }
            option("[lightgray]取消", icon = "cancel") { close() }
        }
    }.send().awaitWithTimeout(60.seconds)
    return confirmed
}

private fun downgradeOnlineSessionToGuest(online: Player, subjectUid: String) {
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
    with(trustPromotion) { checkTrustLevel(data.id) }
}

private fun logoutAccountSessions(
    accountId: Int,
    message: String,
    except: Player? = null,
): Int {
    val subjectUid = MdtStorage.accountSubjectUid(accountId)
    var loggedOut = 0
    Groups.player.forEach { online ->
        if (online === except) return@forEach
        val data = PlayerData[online]
        if (data.id == subjectUid || subjectUid in data.ids) {
            downgradeOnlineSessionToGuest(online, subjectUid)
            online.sendMessage(message)
            loggedOut++
        }
    }
    return loggedOut
}

private fun logoutDeletedAccount(accountId: Int, qq: String, reason: String) {
    logoutAccountSessions(accountId, "[yellow]QQ账号 [white]$qq[yellow] 已被${reason}，当前会话已退出登录")
}

private suspend fun adminDeleteAccount(operator: Player?, target: String, confirmedByConsole: Boolean = false): Boolean {
    if (!canManageAccount(operator)) return denyAccountAdmin(operator)
    val lookup = resolveAccountRef(target)
    if (lookup == null) {
        operator?.sendMessage("[red]未找到账号：$target，可使用 QQ号、玩家3位ID、完整UUID 或 account:<id>") ?: logger.warning("未找到账号：$target")
        return false
    }
    val account = lookup.account
    if (operator != null && !confirmAccountDeletion(operator, account.qq, "确认管理删除账号")) {
        operator.sendMessage("[yellow]已取消删除账号")
        return false
    }
    if (operator == null && !confirmedByConsole) {
        logger.warning("控制台用法：deleteaccount <QQ账号/玩家UUID/account:id> confirm")
        return false
    }
    val deleted = MdtStorage.deleteAccount(account.id)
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
    val deleted = withContext(Dispatchers.IO) { MdtStorage.deleteAccount(latestAccount.id) }
    if (!deleted) {
        player.sendMessage("[red]注销账号失败，请联系管理员")
        return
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
    val record = MdtStorage.autoLoginByDevice(packet.uuid, packet.usid, normalizeIp(con.address)) ?: return@listenTo
    if (record.account.status == "normal") {
        val onlineHolder = PlayerData.findOnlineById(record.subjectUid)
        if (onlineHolder != null && onlineHolder.uuid() != packet.uuid) return@listenTo
        // 正常批量修改已覆盖既有账号；这里再做一次按账号兜底，兼容数据库恢复、
        // 并发注册/登录或旧版本留下的低等级资料，不扫描全库。
        MdtStorage.ensureMinimumBoundPlayerLevels(record.subjectUid, defaultBoundTrustLevelCode())
        // ConnectAsyncEvent 不在游戏线程；等级缓存仍由游戏线程维护，避免并发修改 mutableMap。
        Core.app.post {
            with(trustLevel) { invalidateTrustLevelCache(record.subjectUid) }
            with(seniorityLevel) { invalidateSeniorityLevelCache(record.subjectUid) }
        }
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
        }
    } else {
        launch(Dispatchers.IO) {
            val enabled = registrationOnlineRequirementEnabled()
            val hours = if (enabled) registrationOnlineRequirementHours() else 0
            launch(Dispatchers.game) {
                if (!Groups.player.contains(player) || PlayerData[player].authed) return@launch
                val registerText = if (enabled)
                    "注册需本次启动累计在线满 $hours 小时后输入 /register。"
                else
                    "管理员已关闭注册在线时长要求，可直接输入 /register 注册。"
                player.sendMessage("[yellow]你尚未登录账号。已有账号可直接输入 [gold]/login[] 登录；$registerText")
            }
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
    val now = System.currentTimeMillis()
    Groups.player.forEach { player ->
        val key = sessionKey(player)
        sessionJoinAtMillis.putIfAbsent(key, now)
        sessionLastSeenAtMillis[key] = now
    }
    pruneSessionOnlineCache(now)
}

command("account", "打开账号注册/登录菜单（注册需 QQ 邮箱验证码）") {
    aliases = listOf("账号")
    attr(ClientOnly)
    body { openAccountMenu(player!!) }
}

command("register", "注册 MDT 账号（需 QQ 邮箱验证码，注册后绑定并解锁完整功能）") {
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
        val lookup = resolveAccountRef(arg[0])
            ?: returnReply("[red]未找到账号：{input}，可使用玩家3位ID、完整UUID、account:<id> 或 QQ账号".with("input" to arg[0]))
        reply("{text}".with("text" to accountLookupText(lookup)))
    }
}

PermissionApi.registerDefault("wayzer.admin.account", group = "@admin")
