@file:Depends("wayzer/mdtDatabase", "MDT数据库")
@file:Depends("wayzer/user/trustLevel", "信任等级")
@file:Depends("wayzer/user/seniorityLevel", "资历等级（仅清理旧版锁定快照）")
@file:Depends("wayzer/user/trustPoint", "MDC")
@file:Depends("wayzer/user/accountMigrate", "老账号补绑自动迁移 QQ")
@file:Depends("wayzer/user/accountPassword", "跨 QQ 迁移密码校验")
@file:Depends("coreMindustry/utilTextInput", "邮箱/验证码输入")
@file:Depends("coreMindustry/menu", "注册帮助页未绑定邮箱引导检查")

package wayzer.user

import coreLibrary.lib.MdtDeploymentRole

import arc.util.Log
import cf.wayzer.placehold.PlaceHoldApi.with
import coreMindustry.UtilTextInput
import coreMindustry.lib.game
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mindustry.game.EventType
import mindustry.gen.Groups
import mindustry.gen.Player
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

private val trustLevel = contextScript<wayzer.user.TrustLevel>()
private val seniorityLevel = contextScript<wayzer.user.SeniorityLevel>()
private val helpMenu = contextScript<coreMindustry.Menu>()
private val trustPoint = contextScript<wayzer.user.TrustPoint>()
private val accountMigrate = contextScript<wayzer.user.AccountMigrate>()
private val passwordTool = contextScript<wayzer.user.AccountPassword>()
private val textInput = contextScript<UtilTextInput>()

private val emailServiceUrl by config.key("http://127.0.0.1:40150/send", "邮箱验证码服务地址")
private val emailServiceToken by config.key("", "邮箱验证码服务 internalToken")
private val emailCodeTtlMinutes by config.key(20, "验证码有效期（分钟，最低 20）")
private val emailInputTimeoutSeconds by config.key(300, "邮箱/验证码输入超时（秒，最低 300）")
// 邮件可能被 QQ 邮箱/阿里云延迟投递；旧配置里的 10 分钟/180 秒仍按最低容忍度生效。
private val effectiveEmailCodeTtlMinutes = emailCodeTtlMinutes.coerceAtLeast(20)
private val effectiveEmailInputTimeoutSeconds = emailInputTimeoutSeconds.coerceAtLeast(300)
private val ipDailyRegisterLimit by config.key(3, "每 IP 每天成功注册上限")
private val bindRewardOld by config.key(1000, "老账号补绑奖励 MDC")
private val bindRewardNew by config.key(300, "新账号绑定奖励 MDC")
private val codeSendCooldownSeconds by config.key(60, "验证码发送冷却（秒，按账号/IP）")
private val codeSendDailyLimit by config.key(10, "每身份每日验证码发送上限")
private val ipHourlySendLimit by config.key(5, "每 IP 每小时验证码成功发送上限（滚动 1 小时，防换邮箱滥发）")
private val accountHourlySendLimit by config.key(3, "每账号每小时验证码成功发送上限（滚动 1 小时，防换邮箱滥发）")
private val registerEmailHourlyLimit by config.key(30, "新注册验证码每小时成功发送上限（滚动 1 小时，防刷注册邮件）")

private val REGISTER_SEND_WINDOW_KEY = "email.register.send.window"
private val HOUR_MILLIS = 60L * 60L * 1000L
private val registerWindowLock = Any()
private val sendHourWindowLock = Any()

private data class PendingCode(
    val email: String,
    val codeHash: String,
    val expiresAt: Long,
    var attempts: Int = 0,
)

private val pending = ConcurrentHashMap<String, PendingCode>()
private val sendingLocks = ConcurrentHashMap<String, Boolean>()
private val secureRandom = SecureRandom()

private fun sha256(value: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun normalizeEmail(email: String): String = email.trim().lowercase()

private fun isQqEmail(email: String): Boolean =
    Regex("^[1-9][0-9]{4,11}@qq\\.com$").matches(email)

private fun playerIp(player: Player): String {
    val raw = (player.con?.address ?: player.ip()).trim().substringBefore('%')
    if (raw.startsWith("[")) return raw.substringAfter('[').substringBefore(']')
    val firstColon = raw.indexOf(':')
    val lastColon = raw.lastIndexOf(':')
    return if (firstColon > 0 && firstColon == lastColon) raw.substring(0, firstColon) else raw
}

private fun accountIdOf(player: Player): Int? =
    PlayerData[player].id.substringAfter("account:", "").toIntOrNull()

private fun isAdminTier(uid: String): Boolean =
    with(trustLevel) { trustLevelOrder(getTrustLevelCode(uid)) >= trustLevelOrder("3++") }

private fun rewardOnce(accountId: Int, amount: Int, label: String) {
    val key = "email.reward.$accountId"
    if (MdtStorage.getSetting(key) == "done") return
    with(trustPoint) { addTrustPoints("account:$accountId", amount, label) }
    MdtStorage.setSetting(key, "done")
}

/** 未绑定邮箱：只把信任等级封顶到 2 级并锁定；资历等级完全不限制（用户 2026-11-02 口径）。 */
private fun lockForUnbound(accountId: Int, uid: String) {
    if (MdtStorage.getSetting("email.bind.$accountId") != null) return
    if (MdtStorage.getSetting("email.lock.$accountId") != null) return
    if (isAdminTier(uid)) return
    val trust = with(trustLevel) { getTrustLevelCode(uid) }
    val trustCapped = with(trustLevel) {
        if (trustLevelOrder(trust) > trustLevelOrder("2")) "2" else trust
    }
    // 兼容旧快照格式 "信任|资历"：新逻辑只保存信任等级，解绑时忽略旧资历部分。
    MdtStorage.setSetting("email.lock.$accountId", trust)
    with(trustLevel) {
        setTrustLevel(uid, trustCapped)
        setTrustLevelLocked(uid, true)
    }
    Log.info("[emailBind] 未绑定邮箱，信任等级封顶为 $trustCapped（原 $trust）uid=$uid")
}

private fun unlockAfterBind(accountId: Int, uid: String) {
    val snapshot = MdtStorage.getSetting("email.lock.$accountId") ?: return
    // 旧版本快照可能是 "trust|seniority"（协作者早期版本会锁资历）；资历等级已不参与限制，
    // 这里只在发现旧快照时顺手恢复/解锁一次，新快照只保存信任等级。
    val parts = snapshot.split('|', limit = 2)
    val trustCode = parts[0].ifBlank { "2" }
    with(trustLevel) {
        setTrustLevel(uid, trustCode)
        setTrustLevelLocked(uid, false)
    }
    if (parts.size == 2) {
        with(seniorityLevel) {
            setSeniorityLevel(uid, parts[1].ifBlank { "2" })
            setSeniorityLevelLocked(uid, false)
        }
    }
    MdtStorage.setSetting("email.lock.$accountId", null)
}

fun isEmailBound(accountId: Int): Boolean {
    check(MdtDeploymentRole.isMain) { "Email binding is main-server only" }
    return MdtStorage.getSetting("email.bind.$accountId") != null
}

/** 是否 3++/4 级工作人员（未绑定也不降信任等级，入服弹窗也不打扰）。 */
fun isStaffUid(uid: String): Boolean = isAdminTier(uid)

fun onAccountLogin(accountId: Int, uid: String) {
    check(MdtDeploymentRole.isMain) { "Email binding is main-server only" }
    val block = {
        runCatching {
            if (!isEmailBound(accountId)) lockForUnbound(accountId, uid)
            else unlockAfterBind(accountId, uid)
        }.onFailure {
            Log.err("[emailBind] 登录时同步邮箱绑定/信任状态失败 account=$accountId uid=$uid: ${it.message}")
        }
    }
    if (Thread.currentThread().name == "HeadlessApplication") {
        launch(Dispatchers.IO) { block() }
    } else {
        block()
    }
}

private fun canRegisterFromIp(ip: String): Boolean {
    val key = "email.ip.${sha256(ip)}"
    val today = java.time.LocalDate.now().toString()
    val raw = MdtStorage.getExpirableKv(key) ?: return true
    val parts = raw.split('|', limit = 2)
    if (parts.size != 2 || parts[0] != today) return true
    val count = parts[1].toIntOrNull() ?: 0
    return count < ipDailyRegisterLimit
}

private fun markRegisterFromIp(ip: String) {
    val key = "email.ip.${sha256(ip)}"
    val today = java.time.LocalDate.now().toString()
    val raw = MdtStorage.getExpirableKv(key)
    val parts = raw?.split('|', limit = 2).orEmpty()
    val count = if (parts.size == 2 && parts[0] == today) (parts[1].toIntOrNull() ?: 0) else 0
    MdtStorage.setExpirableKv(key, "$today|${count + 1}", Instant.now().plus(2, ChronoUnit.DAYS))
}

private fun mapEmailServiceError(status: Int, text: String): String {
    if (status == 0) return "邮件服务暂不可用，请稍后再试"
    val error = Regex("\"error\"\\s*:\\s*\"([^\"]+)\"").find(text)?.groupValues?.get(1)
    return when (error) {
        "SERVICE_DAILY_LIMIT", "QUOTA_EXCEEDED" -> "注册邮件已满，请隔天再尝试"
        "EMAIL_DAILY_LIMIT" -> "该邮箱今日验证码次数已达上限"
        "EMAIL_COOLDOWN" -> "发送太频繁，请稍后再试"
        "DOMAIN_NOT_ALLOWED", "INVALID_EMAIL" -> "只支持 QQ 邮箱（@qq.com）"
        "INVALID_CODE" -> "验证码格式错误"
        "EMAIL_SERVICE_CONFIG" -> "邮件服务配置异常，请联系管理员"
        else -> if (status == 429) "发送太频繁，请稍后再试" else "邮件发送失败，请稍后再试"
    }
}

/** 滚动 1 小时窗口内“新注册验证码成功发送”次数（绑定/补绑邮件不计入）。 */
private fun registerSendCountInWindow(now: Long): Int =
    (MdtStorage.getExpirableKv(REGISTER_SEND_WINDOW_KEY) ?: "")
        .split(',')
        .mapNotNull { it.toLongOrNull() }
        .count { now - it < HOUR_MILLIS }

/** 检查是否还能发送新注册验证码（只统计成功发送；绑定不受此限制）。 */
private fun checkRegisterHourlyLimit(): Boolean =
    synchronized(registerWindowLock) {
        registerSendCountInWindow(System.currentTimeMillis()) < registerEmailHourlyLimit
    }

/** 记录一次新注册验证码成功发送（只保留最近 1 小时的时间戳，防刷注册邮件）。 */
private fun recordRegisterSend() {
    synchronized(registerWindowLock) {
        val now = System.currentTimeMillis()
        val recent = (MdtStorage.getExpirableKv(REGISTER_SEND_WINDOW_KEY) ?: "")
            .split(',')
            .mapNotNull { it.toLongOrNull() }
            .filter { now - it < HOUR_MILLIS }
            .toMutableList()
        recent += now
        MdtStorage.setExpirableKv(REGISTER_SEND_WINDOW_KEY, recent.joinToString(","), Instant.now().plus(2, ChronoUnit.HOURS))
    }
}

private suspend fun sendCode(email: String, code: String, purpose: String): String? {
    if (emailServiceToken.isBlank()) return "邮件服务 token 未配置"
    val result = withContext(Dispatchers.IO) {
        runCatching {
            val conn = URL(emailServiceUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 5000
            conn.readTimeout = 10000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-Internal-Token", emailServiceToken)
            val body = """{"email":"$email","code":"$code","expireMinutes":$effectiveEmailCodeTtlMinutes,"purpose":"$purpose"}"""
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val text = (if (status == 200) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            status to text
        }.getOrElse { 0 to (it.message ?: "") }
    }
    return if (result.first == 200) null else mapEmailServiceError(result.first, result.second)
}

private suspend fun askEmail(player: Player, title: String, extraHint: String = ""): String? {
    val hintSuffix = if (extraHint.isNotBlank()) "\n$extraHint" else ""
    val raw = with(textInput) {
        textInput(
            player, title,
            "请输入 QQ 邮箱（例如 123456@qq.com）。只允许数字@qq.com。\n" +
                    "如果你有 QQ 账号，输入你的 QQ 号@qq.com 即为你的 QQ 邮箱（如 12345678@qq.com）。\n" +
                    "验证码发送后打开 QQ，在消息列表等待验证码邮件即可。$hintSuffix",
            lengthLimit = 64, timeoutMillis = effectiveEmailInputTimeoutSeconds * 1000
        )
    } ?: run {
        player.sendMessage("[yellow]邮箱输入已取消或超时；可重新输入 /bindemail 或 /register 重试".with())
        return null
    }
    val email = normalizeEmail(raw)
    if (!isQqEmail(email)) {
        player.sendMessage("[red]只允许 数字@qq.com，例如 123456@qq.com".with())
        return null
    }
    return email
}

private suspend fun askCode(player: Player): String? {
    val raw = with(textInput) {
        textInput(
            player, "输入验证码", "请输入邮箱收到的 6 位验证码（可等待邮件到达，最多 ${effectiveEmailInputTimeoutSeconds} 秒）。",
            lengthLimit = 6, isNumeric = true, timeoutMillis = effectiveEmailInputTimeoutSeconds * 1000
        )
    } ?: run {
        player.sendMessage("[yellow]验证码输入已取消或超时；可重新发送验证码后重试".with())
        return null
    }
    return raw.trim().takeIf { Regex("^\\d{6}$").matches(it) } ?: run {
        player.sendMessage("[red]验证码必须是 6 位数字".with())
        null
    }
}

private fun sendRateKeys(player: Player): List<String> {
    val keys = mutableListOf<String>()
    // 已登录账号按 account 计；未登录（注册流程）按客户端 UUID 作为账号身份，避免换邮箱绕过。
    keys += accountIdOf(player)?.let { "account:$it" } ?: "uuid:${player.uuid()}"
    keys += "ip:${sha256(playerIp(player))}"
    return keys
}

/** 发送验证码前的账号/IP 限流（邮件服务只按收件邮箱限流，防止换邮箱刷爆额度）。 */
private fun checkSendRateLimit(keys: List<String>): String? {
    val now = System.currentTimeMillis()
    val today = java.time.LocalDate.now().toString()
    for (key in keys) {
        val raw = MdtStorage.getExpirableKv("email.send.$key") ?: continue
        val parts = raw.split('|', limit = 3)
        if (parts.getOrNull(0) != today) continue
        val count = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val last = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        if (now - last < codeSendCooldownSeconds * 1000L) return "发送太频繁，请稍后再试"
        if (count >= codeSendDailyLimit) return "今日验证码发送次数已达上限"
    }
    return null
}

private fun markSendAttempt(keys: List<String>) {
    val now = System.currentTimeMillis()
    val expiresAt = Instant.now().plus(2, ChronoUnit.DAYS)
    val today = java.time.LocalDate.now().toString()
    for (key in keys) {
        val raw = MdtStorage.getExpirableKv("email.send.$key")
        val parts = raw?.split('|', limit = 3).orEmpty()
        val count = if (parts.getOrNull(0) == today) (parts.getOrNull(1)?.toIntOrNull() ?: 0) else 0
        MdtStorage.setExpirableKv("email.send.$key", "$today|${count + 1}|$now", expiresAt)
    }
}

private fun hourlySendLimitFor(key: String): Int =
    if (key.startsWith("ip:")) ipHourlySendLimit else accountHourlySendLimit

/** 每小时成功发送上限：IP=5、账号（未登录按客户端 UUID）=3，防止换收件邮箱绕过邮箱级限流。 */
private fun checkHourlySendLimit(keys: List<String>): String? {
    synchronized(sendHourWindowLock) {
        val now = System.currentTimeMillis()
        for (key in keys) {
            val recent = (MdtStorage.getExpirableKv("email.send.hour.$key") ?: "")
                .split(',')
                .mapNotNull { it.toLongOrNull() }
                .filter { now - it < HOUR_MILLIS }
            if (recent.size >= hourlySendLimitFor(key)) {
                return if (key.startsWith("ip:")) {
                    "当前 IP 每小时验证码发送次数已达上限，请稍后再试"
                } else {
                    "该账号每小时验证码发送次数已达上限，请稍后再试"
                }
            }
        }
    }
    return null
}

private fun recordHourlySend(keys: List<String>) {
    synchronized(sendHourWindowLock) {
        val now = System.currentTimeMillis()
        val expiresAt = Instant.now().plus(2, ChronoUnit.HOURS)
        for (key in keys) {
            val recent = (MdtStorage.getExpirableKv("email.send.hour.$key") ?: "")
                .split(',')
                .mapNotNull { it.toLongOrNull() }
                .filter { now - it < HOUR_MILLIS }
                .toMutableList()
            recent += now
            MdtStorage.setExpirableKv("email.send.hour.$key", recent.joinToString(","), expiresAt)
        }
    }
}

private suspend fun verifyEmailCode(player: Player, email: String, purpose: String): Boolean {
    val key = player.uuid()
    if (sendingLocks.putIfAbsent(key, true) != null) {
        player.sendMessage("[yellow]正在发送或等待邮箱验证码，请勿重复操作".with())
        return false
    }
    try {
        val rateKeys = sendRateKeys(player)
        val checkErr = withContext(Dispatchers.IO) {
            synchronized(sendHourWindowLock) {
                checkSendRateLimit(rateKeys)
                    ?: checkHourlySendLimit(rateKeys)
                    ?: if (purpose == "register" && !checkRegisterHourlyLimit()) "注册邮件发送过于频繁，请稍后再试" else null
            }?.also { return@withContext it }
            // 在外发前先占额度，防止并发绕过限流。
            markSendAttempt(rateKeys)
            runCatching { recordHourlySend(rateKeys) }.onFailure {
                Log.err("[emailBind] 记录账号/IP 每小时发送窗口失败: ${it.message}")
            }
            if (purpose == "register") {
                runCatching { recordRegisterSend() }.onFailure {
                    Log.err("[emailBind] 记录新注册验证码发送窗口失败: ${it.message}")
                }
            }
            null
        }
        if (checkErr != null) {
            player.sendMessage("[red]{msg}".with("msg" to checkErr))
            return false
        }
        val code = (100000 + secureRandom.nextInt(900000)).toString()
        val sendStartedAt = System.currentTimeMillis()
        val error = sendCode(email, code, purpose)
        val sendElapsedMs = System.currentTimeMillis() - sendStartedAt
        if (error != null) {
            Log.info("[emailBind] 邮件服务发送失败 purpose=$purpose elapsedMs=$sendElapsedMs error=$error")
            player.sendMessage("[red]{msg}".with("msg" to error))
            return false
        }
        Log.info("[emailBind] 邮件服务发送成功 purpose=$purpose elapsedMs=$sendElapsedMs")
        val expiresAt = System.currentTimeMillis() + effectiveEmailCodeTtlMinutes * 60_000L
        val rec = PendingCode(email, sha256("$email|$code"), expiresAt)
        pending[key] = rec
        player.sendMessage(
            "[green]验证码已发送到 {email}，请在 {min} 分钟内输入。"
                .with("email" to email, "min" to effectiveEmailCodeTtlMinutes)
        )
        player.sendMessage("[gray]请打开 QQ，在消息列表等待验证码邮件；收到后回到游戏输入验证码即可。".with())
        while (true) {
            val input = askCode(player) ?: run {
                pending.remove(key)
                player.sendMessage("[yellow]已取消邮箱验证".with())
                return false
            }
            val current = pending[key] ?: return false
            if (System.currentTimeMillis() > current.expiresAt) {
                pending.remove(key)
                player.sendMessage("[red]验证码已过期，请重新发送".with())
                return false
            }
            if (current.codeHash == sha256("$email|$input")) {
                pending.remove(key)
                return true
            }
            current.attempts++
            val left = 5 - current.attempts
            if (left <= 0) {
                pending.remove(key)
                player.sendMessage("[red]尝试次数过多，请重新发送".with())
                return false
            }
            player.sendMessage("[red]验证码错误，还可重试 [white]{left}[red] 次".with("left" to left))
        }
    } finally {
        sendingLocks.remove(key)
    }
}

/** 绑定邮箱；返回 null 表示成功，否则错误文案。 */
fun bindEmail(accountId: Int, emailRaw: String, qqRaw: String, isNewAccount: Boolean): String? {
    check(MdtDeploymentRole.isMain) { "Email binding is main-server only" }
    val email = normalizeEmail(emailRaw)
    val qq = qqRaw.trim()
    if (!isQqEmail(email)) return "只允许 数字@qq.com"
    if (email.substringBefore('@') != qq) return "邮箱前缀必须与 QQ 号一致"
    val emailHash = sha256(email)
    val emailOwner = MdtStorage.getSetting("email.index.$emailHash")?.toIntOrNull()
    if (emailOwner != null && emailOwner != accountId) return "该 QQ 邮箱已绑定其他账号"
    val qqOwner = MdtStorage.getSetting("qq.index.$qq")?.toIntOrNull()
    if (qqOwner != null && qqOwner != accountId) return "该 QQ 号已绑定其他账号"

    MdtStorage.setSettings(
        mapOf(
            "email.bind.$accountId" to email,
            "email.index.$emailHash" to accountId.toString(),
            "qq.index.$qq" to accountId.toString(),
        )
    )
    val uid = "account:$accountId"
    unlockAfterBind(accountId, uid)
    // 奖励失败不能影响绑定结果（兜底：只记日志，玩家稍后可找管理员补）。
    runCatching {
        rewardOnce(
            accountId,
            if (isNewAccount) bindRewardNew else bindRewardOld,
            if (isNewAccount) "新玩家邮箱绑定奖励" else "老玩家补绑奖励"
        )
    }.onFailure { Log.err("[emailBind] 发放绑定奖励失败 account=$accountId: ${it.message}") }
    return null
}

/** 注册流程：验证邮箱并返回 (QQ, 邮箱)。 */
suspend fun verifyEmailForRegistration(player: Player): Pair<String, String>? {
    check(MdtDeploymentRole.isMain) { "Email binding is main-server only" }
    val ip = playerIp(player)
    if (!withContext(Dispatchers.IO) { canRegisterFromIp(ip) }) {
        player.sendMessage("[red]该 IP 今日注册次数已达上限".with())
        return null
    }
    val email = askEmail(player, "注册账号") ?: return null
    val qq = email.substringBefore('@')
    val conflict = withContext(Dispatchers.IO) {
        when {
            MdtStorage.findAccountByQq(qq) != null -> "[red]该 QQ 已注册，请使用 /login 登录"
            MdtStorage.getSetting("email.index.${sha256(email)}") != null -> "[red]该邮箱已绑定其他账号"
            else -> null
        }
    }
    if (conflict != null) {
        player.sendMessage(conflict.with())
        return null
    }
    if (!verifyEmailCode(player, email, "register")) return null
    withContext(Dispatchers.IO) { markRegisterFromIp(ip) }
    return qq to email
}

private suspend fun bindExisting(player: Player) {
    val accountId = accountIdOf(player) ?: run {
        player.sendMessage("[red]请先登录账号".with())
        return
    }
    val (alreadyBound, account) = withContext(Dispatchers.IO) {
        (MdtStorage.getSetting("email.bind.$accountId") != null) to MdtStorage.findAccountById(accountId)
    }
    if (alreadyBound) {
        player.sendMessage("[yellow]该账号已经绑定邮箱".with())
        return
    }
    if (account == null) {
        player.sendMessage("[red]账号不存在或已注销，请重新登录".with())
        return
    }
    val oldQq = account.qq
    val email = askEmail(
        player,
        "绑定 QQ 邮箱",
        "若旧账号原 QQ 与你的真实 QQ 不同，验证通过后会自动将本账号登录 QQ 更新为新邮箱对应的 QQ。"
    ) ?: return
    val qq = email.substringBefore('@')

    // 发验证码前先做冲突预检查，避免白消耗邮件额度。
    val precheckError = withContext(Dispatchers.IO) {
        val emailOwner = MdtStorage.getSetting("email.index.${sha256(email)}")?.toIntOrNull()
        if (emailOwner != null && emailOwner != accountId) return@withContext "[red]该 QQ 邮箱已绑定其他账号"
        val qqOwner = MdtStorage.getSetting("qq.index.$qq")?.toIntOrNull()
        if (qqOwner != null && qqOwner != accountId) return@withContext "[red]该 QQ 号已绑定其他账号"
        if (oldQq != qq) {
            val existing = MdtStorage.findAccountByQq(qq)
            if (existing != null && existing.id != accountId) {
                return@withContext "[red]目标 QQ 号已被其他账号使用，请更换其他 QQ 邮箱或直接登录该账号"
            }
        }
        null
    }
    if (precheckError != null) {
        player.sendMessage(precheckError.with())
        return
    }
    if (oldQq != qq) {
        player.sendMessage(
            "[yellow]检测到新邮箱 QQ（[white]$qq[yellow]）与当前账号原 QQ（[white]$oldQq[yellow]）不同：验证通过后将自动把本账号的登录 QQ 迁移为 [white]$qq[yellow]，密码与所有账号数据保持不变；迁移前需先校验当前账号密码。".with()
        )
        val currentPassword = with(textInput) {
            textInput(
                player,
                "跨 QQ 迁移安全确认",
                "检测到邮箱 QQ（$qq）与原账号 QQ（$oldQq）不同。\n请输入当前账号密码以确认本人操作：",
                lengthLimit = 64,
                timeoutMillis = effectiveEmailInputTimeoutSeconds * 1000,
            )
        }?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            player.sendMessage("[yellow]已取消邮箱绑定与跨 QQ 迁移".with())
            return
        }
        val pwdOk = withContext(Dispatchers.Default) {
            with(passwordTool) { verifyPassword(currentPassword, account.passwordHash) }
        }
        if (!pwdOk) {
            player.sendMessage("[red]当前账号密码错误，已拒绝跨 QQ 迁移；请确认密码后重试。".with())
            return
        }
    }

    if (!verifyEmailCode(player, email, "bind")) return

    if (accountIdOf(player) != accountId) {
        player.sendMessage("[red]登录状态已变更，已取消邮箱绑定".with())
        return
    }
    val finalizeResult = withContext(Dispatchers.IO) {
        if (MdtStorage.getSetting("email.bind.$accountId") != null) {
            return@withContext Triple(false, false, "[yellow]该账号已经绑定邮箱")
        }
        val latestAccount = MdtStorage.findAccountById(accountId)
            ?: return@withContext Triple(false, false, "[red]账号不存在或已注销，已取消邮箱绑定")
        val latestOldQq = latestAccount.qq
        var migrated = false
        if (latestOldQq != qq) {
            val (ok, migrateMsg) = with(accountMigrate) { migrateAccountQq(accountId, qq, clearEmail = false) }
            if (!ok) {
                return@withContext Triple(false, false, "[red]自动迁移账号 QQ 失败：$migrateMsg")
            }
            migrated = true
        }
        val err = bindEmail(accountId, email, qq, isNewAccount = false)
        if (err != null) {
            return@withContext Triple(false, migrated, "[red]$err")
        }
        Triple(true, migrated, latestOldQq)
    }
    if (!finalizeResult.first) {
        player.sendMessage(finalizeResult.third.with())
        return
    }
    if (finalizeResult.second) {
        player.sendMessage(
            "[green]QQ 邮箱绑定成功！账号登录 QQ 已自动更新为 [white]$qq[green]（原 ${finalizeResult.third}），密码与所有账号数据保持不变；下次手动登录请使用新 QQ。".with()
        )
    } else {
        player.sendMessage("[green]QQ 邮箱绑定成功".with())
    }
}

/** 供入服弹窗“绑定邮箱”按钮/其它脚本复用的公开入口。 */
suspend fun bindEmailFlow(player: Player) {
    check(MdtDeploymentRole.isMain) { "Email binding is main-server only" }
    bindExisting(player)
}

if (MdtDeploymentRole.isMain) {
    command("bindemail", "绑定/补绑 QQ 邮箱（验证码，绑定后信任等级恢复并奖励 1000 MDC）") {
        aliases = listOf("绑定邮箱", "emailbindme")
        usage = "[无需参数，按提示输入 数字@qq.com 与验证码]"
        body {
            val p = player ?: returnReply("[red]仅限游戏内使用".with())
            bindExisting(p)
        }
    }

    command("emailbind", "管理指令：查询/清除玩家邮箱绑定") {
        usage = "<accountId> [reset]"
        permission = "wayzer.admin.account"
        body {
            val id = arg.getOrNull(0)?.toIntOrNull() ?: returnReply("[red]用法：/emailbind <accountId> [reset]".with())
            val isReset = arg.getOrNull(1) == "reset"
            val email = withContext(Dispatchers.IO) {
                val bound = MdtStorage.getSetting("email.bind.$id") ?: return@withContext null
                if (isReset) {
                    val boundQq = bound.substringBefore('@').trim()
                    val updates = linkedMapOf<String, String?>(
                        "email.bind.$id" to null,
                        "email.index.${sha256(bound)}" to null,
                    )
                    if (boundQq.isNotEmpty()) {
                        updates["qq.index.$boundQq"] = null
                    }
                    MdtStorage.setSettings(updates)
                }
                bound
            } ?: returnReply("[yellow]account:$id 未绑定邮箱".with())
            if (isReset) {
                returnReply("[green]已清除 account:{id} 的邮箱绑定".with("id" to id))
            }
            returnReply("[cyan]account:{id} 绑定邮箱：[white]{email}".with("id" to id, "email" to email))
        }
    }

    listen<EventType.PlayerLeave> { event ->
        val key = event.player.uuid()
        pending.remove(key)
        sendingLocks.remove(key)
    }

    onEnable {
        helpMenu.unboundEmailChecker = { p ->
            val accountId = withContext(Dispatchers.game) {
                if (!Groups.player.contains(p)) null
                else PlayerData[p].takeIf { it.authed }?.id?.substringAfter("account:", "")?.toIntOrNull()
            }
            accountId != null && withContext(Dispatchers.IO) { !isEmailBound(accountId) }
        }
    }

    onDisable {
        helpMenu.unboundEmailChecker = null
        pending.clear()
        sendingLocks.clear()
    }

    listen<EventType.PlayerJoin> { event ->
        val p = event.player
        launch(Dispatchers.IO) {
            delay(3_000L)
            val subjectUid = withContext(Dispatchers.game) {
                if (!Groups.player.contains(p) || !PlayerData[p].authed) null else PlayerData[p].id
            } ?: return@launch
            val id = subjectUid.substringAfter("account:", "").toIntOrNull() ?: return@launch
            runCatching {
                lockForUnbound(id, subjectUid)
            }.onFailure { Log.err("[emailBind] 离线/入服同步信任等级失败: ${it.message}") }
        }
    }
}
