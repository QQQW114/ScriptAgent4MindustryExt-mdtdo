@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")

package wayzer.user

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import coreLibrary.lib.PermissionApi
import coreLibrary.lib.event.RequestPermissionEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.ServerFeatureSettings
import wayzer.lib.TrustLevelChangedEvent
import wayzer.lib.TrustLevelLockChangedEvent
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * MDT 信任等级系统。
 *
 * 当前基础规则：
 * - 0级：未绑定/游客
 * - 1级：已完成绑定的玩家
 * - 2级：有一定MDC与被认可度的玩家
 * - 3级：更高活跃度与认可度的玩家
 * - 3+级：位于 3 与 4 之间的高可信+层级
 * - 3++级：人工任命的插件协管，只获得明确白名单权限
 * - 4-级：人工任命的常务管理，保留日常高权（不限时长封禁/论坛Wiki管理/跳过投票/只读查账/非4级账号改密/自设MDC/无限点赞），
 *         硬禁用 /js、设等级、scriptAgent.*、修改他人 MDC 及修改 4 级账号密码
 * - 4级：核心 admin 层级（服主与极少数核心协作者）；在线 admin 永远视为 4 级
 */

private fun normalizeLevelCode(level: String): String? = when (level.trim().lowercase()) {
    "0" -> "0"
    "1" -> "1"
    "2" -> "2"
    "3" -> "3"
    "3+", "3p", "3plus" -> "3+"
    "3++", "3pp", "3plusplus" -> "3++"
    "4-", "4m", "4minus", "3+++" -> "4-"
    "4", "admin", "4+admin", "4admin" -> "4"
    else -> null
}

private val NO_MANUAL_LEVEL = ""
private val manualLevelCache: Cache<String, String> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val levelLockCache: Cache<String, Boolean> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val loadingTrustUids = ConcurrentHashMap.newKeySet<String>()

private fun preloadTrustLevelState(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid)) return
    val level = MdtStorage.getManualLevelCode(uid)?.let { normalizeLevelCode(it) }
    manualLevelCache.put(uid, level ?: NO_MANUAL_LEVEL)
    val locked = MdtStorage.isTrustLevelLocked(uid)
    levelLockCache.put(uid, locked)
}

private fun scheduleTrustPreload(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid)) return
    if (manualLevelCache.getIfPresent(uid) != null && levelLockCache.getIfPresent(uid) != null) return
    if (!loadingTrustUids.add(uid)) return
    launch(Dispatchers.IO) {
        try {
            preloadTrustLevelState(uid)
        } finally {
            loadingTrustUids.remove(uid)
        }
    }
}

private fun cachedManualLevelCode(uid: String): String? {
    if (!MdtStorage.isPersistentAccountUid(uid)) return null
    manualLevelCache.getIfPresent(uid)?.let { cached ->
        return cached.takeIf { it.isNotEmpty() }
    }
    if (Thread.currentThread().name == "HeadlessApplication") {
        scheduleTrustPreload(uid)
        return null
    }
    val loaded = MdtStorage.getManualLevelCode(uid)?.let { normalizeLevelCode(it) }
    manualLevelCache.put(uid, loaded ?: NO_MANUAL_LEVEL)
    return loaded
}

private fun defaultBoundTrustLevelCode(): String =
    ServerFeatureSettings.getOrNull()?.defaultBoundTrustLevelCode()?.let(::normalizeLevelCode)
        ?.takeIf { it in setOf("1", "2", "3") }
        ?: "1"

fun invalidateTrustLevelCache(uid: String) {
    manualLevelCache.invalidate(uid)
    levelLockCache.invalidate(uid)
}

fun invalidateTrustLevelCache(uids: Iterable<String>) {
    uids.forEach(::invalidateTrustLevelCache)
}

/** 服务器级默认等级批量调整后使用；避免生产库很大时携带全部变更UID回到游戏线程。 */
fun clearTrustLevelCache() {
    manualLevelCache.invalidateAll()
    levelLockCache.invalidateAll()
}

fun trustLevelOrder(levelCode: String): Int = when (normalizeLevelCode(levelCode) ?: "0") {
    "0" -> 0
    "1" -> 10
    "2" -> 20
    "3" -> 30
    "3+" -> 35
    "3++" -> 38
    "4-" -> 39
    "4" -> 40
    else -> 0
}

/** 用于赞踩额度等旧逻辑：3+/3++ 按 3 级处理，4-/4 级均保留管理员无限赞踩。 */
fun trustQuotaLevel(levelCode: String): Int = when (normalizeLevelCode(levelCode) ?: "0") {
    "0" -> 0
    "1" -> 1
    "2" -> 2
    "3", "3+", "3++" -> 3
    "4-", "4" -> 4
    else -> 0
}

fun isSessionAuthed(player: Player): Boolean = PlayerData[player].authed

fun getTrustLevelCode(uid: String, player: Player? = null): String {
    // 关键安全边界：只要传入了在线玩家对象，且当前会话没有完成账号认证，
    // 就一律视为 0 级游客。不要因为数据库里这个 UUID/UID 曾经有等级，
    // 也不要因为原生 admin 标记，就让未登录会话继承脚本侧权限。
    if (player != null && !isSessionAuthed(player)) return "0"
    if (player?.admin == true) return "4"
    cachedManualLevelCode(uid)?.let { return it }
    return if (player != null || uid.startsWith("account:")) defaultBoundTrustLevelCode() else "0"
}

fun getTrustLevelCode(player: Player): String = getTrustLevelCode(PlayerData[player].id, player)

fun getTrustLevelDisplayCode(uid: String, player: Player? = null): String =
    if (player?.admin == true && isSessionAuthed(player)) "4+admin" else getTrustLevelCode(uid, player)

fun getTrustLevelDisplayCode(player: Player): String = getTrustLevelDisplayCode(PlayerData[player].id, player)

fun getTrustLevel(uid: String, player: Player? = null): Int = trustQuotaLevel(getTrustLevelCode(uid, player))
fun getTrustLevel(player: Player): Int = getTrustLevel(PlayerData[player].id, player)
fun getTrustLevelOrder(uid: String, player: Player? = null): Int = trustLevelOrder(getTrustLevelCode(uid, player))
fun getTrustLevelOrder(player: Player): Int = getTrustLevelOrder(PlayerData[player].id, player)
fun hasTrustLevel(player: Player, requiredLevelCode: String): Boolean =
    getTrustLevelOrder(player) >= trustLevelOrder(requiredLevelCode)
fun isTrustAdmin(player: Player): Boolean = hasTrustLevel(player, "4")
fun isSeniorAdmin(player: Player): Boolean = getTrustLevelCode(player) == "4-"
fun isSeniorAdminOrHigher(player: Player): Boolean = hasTrustLevel(player, "4-")
fun isPluginAdmin(player: Player): Boolean = getTrustLevelCode(player) == "3++"
fun isPluginAdminOrHigher(levelCode: String): Boolean = trustLevelOrder(levelCode) >= trustLevelOrder("3++")
fun isPluginAdminOrHigher(player: Player): Boolean = isPluginAdminOrHigher(getTrustLevelCode(player))

/** For financial assignments: callers verify the live authenticated session and read on Dispatchers.IO.
 * The game-thread cache may still be loading. A storage error or unknown stored code must not imply ordinary membership. */
fun readAuthenticatedTrustLevelCode(uid: String, authenticatedNativeAdmin: Boolean): String? {
    if (!MdtStorage.isPersistentAccountUid(uid)) return null
    if (authenticatedNativeAdmin) return "4"
    return authenticatedTrustLevelFromStored(MdtStorage.getManualLevelCode(uid), false)
}

fun authenticatedTrustLevelFromStored(raw: String?, authenticatedNativeAdmin: Boolean): String? = when {
    authenticatedNativeAdmin -> "4"
    raw == null -> defaultBoundTrustLevelCode()
    else -> normalizeLevelCode(raw)
}

data class MailActorIdentity(
    val subjectUid: String,
    val trustLevelCode: String,
    val isStaffTemp: Boolean,
)

private val mailStaffCredCache = ConcurrentHashMap<String, MdtStorage.MailStaffCredentialRecord>()

fun invalidateMailStaffCache(uuid: String) {
    mailStaffCredCache.remove(uuid)
}

/**
 * 核验当前在线玩家是否同时满足 UUID + USID 双因子凭证，可作为未注册管理员主体 (staff:<uuid>) 迁回正式账号。
 */
fun canMigrateStaffSubject(player: Player): Boolean {
    if (player.admin) return true
    val cred = mailStaffCredCache[player.uuid()] ?: return false
    return cred.enabled && cred.usid == player.usid() && cred.levelCode in setOf("3++", "4-", "4")
}

/**
 * 邮件/领奖/抽奖专用双因子身份解析：
 * - 已登录账号 (account:<id>) 直接使用账号主体与现行信任等级；
 * - 未登录普通游客一律返回 null（绝不降级普通游客拦截）；
 * - 未注册 4 级 (player.admin == true) 与显式登记 UUID+USID 的未注册 3++/4 级，
 *   在线验证 UUID + USID 同时匹配后授予受控临时主体 staff:<uuid>（其中 3++ 仅限收件/领奖/抽奖，发信与管理仅限 4 级）。
 */
fun resolveMailActorIdentity(player: Player): MailActorIdentity? {
    val uid = PlayerData[player].id
    if (isSessionAuthed(player) && MdtStorage.isPersistentAccountUid(uid)) {
        return MailActorIdentity(uid, getTrustLevelCode(uid, player), isStaffTemp = false)
    }
    if (player.admin) {
        return MailActorIdentity(MdtStorage.staffSubjectUid(player.uuid()), "4", isStaffTemp = true)
    }
    val cred = mailStaffCredCache[player.uuid()] ?: return null
    if (!cred.enabled) return null
    if (cred.usid != player.usid()) return null
    if (cred.levelCode !in setOf("3++", "4-", "4")) return null
    return MailActorIdentity(MdtStorage.staffSubjectUid(player.uuid()), cred.levelCode, isStaffTemp = true)
}

suspend fun bindMailStaffCredential(
    uuid: String,
    usid: String,
    levelCode: String,
    boundByUid: String,
    boundByName: String,
): MdtStorage.MailStaffCredentialRecord? = withContext(Dispatchers.IO) {
    val saved = MdtStorage.upsertMailStaffCredential(uuid, usid, levelCode, boundByUid, boundByName)
    if (saved != null) {
        mailStaffCredCache[saved.uuid] = saved
    }
    saved
}

suspend fun unbindMailStaffCredential(
    uuid: String,
    actorUid: String,
    actorName: String,
    reason: String = "manual",
): Boolean = withContext(Dispatchers.IO) {
    val removed = MdtStorage.disableMailStaffCredential(uuid, actorUid, actorName, reason)
    if (removed) {
        mailStaffCredCache.remove(uuid)
    }
    removed
}

/**
 * 分层玩家管理边界：3+ 只能处理低于 3+，3++ 可处理低于 3++，4- 可处理低于 4-（不能动 4 级或同级 4-），4 级保留全局管理。
 */
fun canModerateTrustTarget(operator: Player, targetUid: String, target: Player? = null): Boolean {
    val operatorUid = PlayerData[operator].id
    if (operatorUid == targetUid || operator === target) return false
    val operatorOrder = getTrustLevelOrder(operatorUid, operator)
    val targetOrder = getTrustLevelOrder(targetUid, target)
    return when {
        operatorOrder >= trustLevelOrder("4") -> true
        operatorOrder >= trustLevelOrder("4-") -> targetOrder < trustLevelOrder("4-")
        operatorOrder >= trustLevelOrder("3++") -> targetOrder < trustLevelOrder("3++")
        operatorOrder >= trustLevelOrder("3+") -> targetOrder < trustLevelOrder("3+")
        else -> false
    }
}

fun canModerateTrustTarget(operator: Player, target: Player): Boolean =
    canModerateTrustTarget(operator, PlayerData[target].id, target)

/**
 * 直接强制观战/禁言/禁建的统一目标边界：
 * 3+ 只能处理 0/1/2 级，3++ 可处理低于 3++，4- 可处理低于 4-，4 级保留全局管理。
 */
fun canDirectRestrictTrustTarget(operator: Player, targetUid: String, target: Player? = null): Boolean {
    val operatorUid = PlayerData[operator].id
    if (operatorUid == targetUid || operator === target) return false
    val operatorOrder = getTrustLevelOrder(operatorUid, operator)
    val targetOrder = getTrustLevelOrder(targetUid, target)
    return when {
        operatorOrder >= trustLevelOrder("4") -> true
        operatorOrder >= trustLevelOrder("4-") -> targetOrder < trustLevelOrder("4-")
        operatorOrder >= trustLevelOrder("3++") -> targetOrder < trustLevelOrder("3++")
        operatorOrder >= trustLevelOrder("3+") -> targetOrder < trustLevelOrder("3")
        else -> false
    }
}

fun canDirectRestrictTrustTarget(operator: Player, target: Player): Boolean =
    canDirectRestrictTrustTarget(operator, PlayerData[target].id, target)

private val pluginAdminMaxBanMinutesConfig by config.key(7 * 24 * 60, "3++协管单次账号/IP封禁最长时间(分钟)")
fun pluginAdminMaxBanMinutes(): Int = pluginAdminMaxBanMinutesConfig.coerceAtLeast(1)

fun setTrustLevel(uid: String, levelCode: String): String {
    val normalized = normalizeLevelCode(levelCode) ?: error("Invalid trust level: $levelCode")
    if (MdtStorage.isPersistentAccountUid(uid)) {
        manualLevelCache.put(uid, normalized)
        if (Thread.currentThread().name == "HeadlessApplication") {
            launch(Dispatchers.IO) { runCatching { MdtStorage.setManualLevelCode(uid, normalized) } }
        } else {
            MdtStorage.setManualLevelCode(uid, normalized)
        }
    }
    return normalized
}

fun setTrustLevel(uid: String, level: Int): String = setTrustLevel(uid, level.toString())

fun emitTrustLevelChanged(uid: String, oldLevel: String, newLevel: String) {
    if (oldLevel == newLevel) return
    launch { TrustLevelChangedEvent(uid, oldLevel, newLevel).emitAsync() }
}

private fun emitTrustLevelDisplayChanged(uid: String, oldLevel: String, newLevel: String) {
    if (oldLevel == newLevel) return
    launch { TrustLevelChangedEvent(uid, oldLevel, newLevel).emitAsync() }
}

fun isTrustLevelLocked(uid: String): Boolean {
    if (!MdtStorage.isPersistentAccountUid(uid)) return false
    levelLockCache.getIfPresent(uid)?.let { return it }
    if (Thread.currentThread().name == "HeadlessApplication") {
        scheduleTrustPreload(uid)
        return false
    }
    val locked = MdtStorage.isTrustLevelLocked(uid)
    levelLockCache.put(uid, locked)
    return locked
}

fun setTrustLevelLocked(uid: String, locked: Boolean): Boolean {
    if (MdtStorage.isPersistentAccountUid(uid)) {
        levelLockCache.put(uid, locked)
        if (Thread.currentThread().name == "HeadlessApplication") {
            launch(Dispatchers.IO) { runCatching { MdtStorage.setTrustLevelLocked(uid, locked) } }
        } else {
            MdtStorage.setTrustLevelLocked(uid, locked)
        }
    }
    launch { TrustLevelLockChangedEvent(setOf(uid)).emitAsync() }
    return locked
}

fun toggleTrustLevelLocked(uid: String): Boolean = setTrustLevelLocked(uid, !isTrustLevelLocked(uid))

fun trustLevelName(levelCode: String): String = when (normalizeLevelCode(levelCode) ?: "0") {
    "0" -> "游客"
    "1" -> "已绑定"
    "2" -> "可信"
    "3" -> "高可信"
    "3+" -> "高可信+"
    "3++" -> "插件协管"
    "4-" -> "常务管理"
    "4" -> if (levelCode.trim().lowercase().contains("admin")) "管理员+admin" else "管理员"
    else -> "未知"
}

fun trustLevelName(level: Int): String = trustLevelName(level.toString())

private data class LevelTarget(
    val uid: String,
    val name: String,
    val player: Player?,
)

private fun resolveLevelTarget(text: String): LevelTarget {
    val data = PlayerData.findByShortId(text)
    val uid = data?.id ?: text
    val name = data?.player?.name ?: data?.name ?: text
    return LevelTarget(uid, name, data?.player)
}

private fun canSetLevel(operator: Player?): Boolean {
    if (operator == null) return true // 控制台
    return isTrustAdmin(operator)
}

private fun resolveOnlineLevelTarget(text: String): Player? {
    val fixed = text.trim()
    if (fixed.isEmpty()) return null
    PlayerData.findByShortId(fixed)?.player?.let { return it }
    if (fixed.startsWith("#")) {
        Groups.player.getByID(fixed.substring(1).toIntOrNull() ?: -1)?.let { return it }
    }
    val plain = fixed.replace(" ", "")
    return Groups.player.find {
        it.uuid() == fixed ||
                PlayerData[it].id == fixed ||
                PlayerData[it].shortId.equals(fixed, ignoreCase = true) ||
                it.name.equals(fixed, ignoreCase = true) ||
                it.plainName().equals(fixed, ignoreCase = true) ||
                it.name.replace(" ", "").equals(plain, ignoreCase = true)
    }
}

private fun setNativeAdmin(target: Player, admin: Boolean): Boolean {
    val uid = PlayerData[target].id
    val oldDisplay = getTrustLevelDisplayCode(uid, target)
    val oldNative = target.admin
    val changed = if (admin) {
        netServer.admins.adminPlayer(target.uuid(), target.usid())
    } else {
        netServer.admins.unAdminPlayer(target.uuid())
    }
    target.admin = admin
    netServer.admins.forceSave()
    val newDisplay = getTrustLevelDisplayCode(uid, target)
    emitTrustLevelDisplayChanged(uid, oldDisplay, newDisplay)
    return changed || oldNative != admin
}

// 4级玩家会在权限事件中加入 @admin。这里补齐 @admin 的通配权限，避免部分管理指令
// 只设置了 permission/requirePermission 但没有单独 registerDefault 时，4级仍无法使用。
PermissionApi.registerDefault(
    "scriptAgent.*",
    "coreLibrary.*",
    "coreMindustry.*",
    "wayzer.*",
    "mapScript.*",
    group = "@admin",
)

// 4- 常务管理：日常高权（不限时长封禁、论坛/Wiki 管理、跳过投票、只读查账、非4级账号改密、自设MDC），
// 显式不包含 scriptAgent.* 与 coreLibrary.*，且 /js、/setlevel、修改他人 MDC、修改 4 级账号密码均在指令侧硬拦截。
PermissionApi.registerDefault(
    "suffix.staffMark",
    "coreMindustry.*",
    "wayzer.*",
    "mapScript.*",
    group = "@seniorAdmin",
)

// 3++ 不进入 @admin，只获得这里明确列出的协管白名单。
PermissionApi.registerDefault(
    "suffix.staffMark",
    "wayzer.admin.skipKick",
    "wayzer.maps.host",
    "wayzer.maps.gameover",
    "wayzer.admin.ban",
    "wayzer.admin.unban",
    "wayzer.admin.banList",
    "wayzer.admin.banIp",
    "wayzer.admin.security",
    "wayzer.admin.forceOb",
    "wayzer.admin.recentPlayers",
    "wayzer.admin.forceObClean",
    "wayzer.admin.logicDraw",
    "wayzer.admin.blockBan",
    "wayzer.staff.musicControl",
    group = "@pluginAdmin",
)

listenTo<RequestPermissionEvent>(Event.Priority.After) {
    val p = subject as? Player ?: return@listenTo
    if (!isSessionAuthed(p)) {
        // coreMindustry 的 Player.hasPermission 默认会把 player.uuid() 与原生 @admin 放入权限组。
        // wayzer/module 还会把 PlayerData.ids 中的历史主体 id 加入权限组。
        // 账号系统上线后，未登录会话必须按游客处理，否则只要伪装/沿用相同 UUID 就可能继承脚本权限。
        val blockedGroups = PlayerData[p].ids + p.uuid() + "@admin"
        group = group.filterNot { it in blockedGroups }
        directReturn = null
        return@listenTo
    }
    val levelCode = getTrustLevelCode(p)
    if (levelCode == "3++" && "@pluginAdmin" !in group) {
        group += "@pluginAdmin"
    }
    if (levelCode == "4-" && "@seniorAdmin" !in group) {
        group += "@seniorAdmin"
    }
    if (levelCode == "4" && "@admin" !in group) {
        group += "@admin"
    }
    if (levelCode == "4") {
        directReturn = null
    }
}

listen<EventType.PlayerJoin> {
    val uid = PlayerData[it.player].id
    if (MdtStorage.isPersistentAccountUid(uid)) {
        scheduleTrustPreload(uid)
    }
}

command("setlevel", "管理指令：设置玩家信任等级") {
    usage = "<uuid/3位id> <0|1|2|3|3+|3++|4-|4>"
    permission = "wayzer.admin.trustLevel"
    body {
        if (!canSetLevel(player)) {
            returnReply("[red]权限不足：只有核心 4 级管理员或控制台可以修改玩家等级".with())
        }
        if (arg.size < 2) replyUsage()

        val target = resolveLevelTarget(arg[0])
        val level = normalizeLevelCode(arg[1]) ?: replyUsage()
        var clearedNativeAdmin = false
        val oldLevel = withContext(Dispatchers.IO) {
            getTrustLevelCode(target.uid, target.player)
        }
        if (trustLevelOrder(level) < trustLevelOrder("4") && target.player?.admin == true) {
            withContext(Dispatchers.game) {
                clearedNativeAdmin = setNativeAdmin(target.player, false)
            }
        }
        val newLevel = withContext(Dispatchers.IO) {
            setTrustLevel(target.uid, level)
            getTrustLevelCode(target.uid, target.player)
        }
        if (oldLevel != newLevel) {
            emitTrustLevelChanged(target.uid, oldLevel, newLevel)
            if (trustLevelOrder(newLevel) > trustLevelOrder(oldLevel)) {
                broadcast("[gold]恭喜[white]${target.name}[gold]升级到了[yellow]${newLevel}级[gold]！".with())
            } else {
                broadcast("[yellow]${target.name} 的等级降为了[orange]${newLevel}级[yellow]！".with())
            }
        }
        val nativeNote = if (clearedNativeAdmin) " [yellow](已同步取消原生 admin 以免被覆写为 4 级)" else ""

        reply(
            "[green]已设置 [white]{name}[green] 的信任等级：[yellow]{old}[green] -> [yellow]{new} [gray]({levelName})$nativeNote"
                .with(
                    "name" to target.name,
                    "old" to oldLevel,
                    "new" to newLevel,
                    "levelName" to trustLevelName(newLevel)
                )
        )
    }
}

command("locklevel", "管理指令：锁定/解除玩家信任等级自动调整") {
    usage = "<uuid/3位id> [on|off|toggle]"
    aliases = listOf("levellock", "等级锁", "锁等级")
    permission = "wayzer.admin.trustLevel"
    body {
        if (!canSetLevel(player)) {
            returnReply("[red]权限不足：只有4级用户或admin可以锁定玩家等级".with())
        }
        if (arg.isEmpty()) replyUsage()

        val target = resolveLevelTarget(arg[0])
        val (locked, currentLevel) = withContext(Dispatchers.IO) {
            val res = when (arg.getOrNull(1)?.lowercase()) {
                null, "toggle", "切换" -> toggleTrustLevelLocked(target.uid)
                "on", "true", "1", "lock", "locked", "开", "开启", "锁定" -> setTrustLevelLocked(target.uid, true)
                "off", "false", "0", "unlock", "unlocked", "关", "关闭", "解锁" -> setTrustLevelLocked(target.uid, false)
                else -> null
            }
            res to getTrustLevelCode(target.uid, target.player)
        }
        if (locked == null) replyUsage()

        reply(
            if (locked) {
                "[green]已锁定 [white]{name}[green] 的信任等级：[yellow]{level}[green]，晋升系统将不再调整此玩家等级"
            } else {
                "[green]已解除 [white]{name}[green] 的信任等级锁定，晋升系统将在下一次检测时恢复控制"
            }.with("name" to target.name, "level" to currentLevel)
        )
    }
}

command("setadmin", "管理指令：设置/取消玩家原生管理员") {
    usage = "<在线玩家id/3位id/#id/名字> [on|off|toggle]"
    aliases = listOf("adminplayer", "op", "设管理")
    permission = "wayzer.admin.trustLevel"
    body {
        if (!canSetLevel(player)) {
            returnReply("[red]权限不足：只有4级用户或admin可以设置原生管理员".with())
        }
        if (arg.isEmpty()) replyUsage()

        val target = resolveOnlineLevelTarget(arg[0])
            ?: returnReply("[red]未找到在线玩家；原生admin需要在线玩家的UUID与USID".with())
        val oldNative = target.admin
        val admin = when (arg.getOrNull(1)?.lowercase()) {
            null, "toggle", "切换" -> !oldNative
            "on", "true", "1", "admin", "op", "开", "开启", "设置" -> true
            "off", "false", "0", "unadmin", "deop", "关", "关闭", "取消" -> false
            else -> replyUsage()
        }

        val changed = setNativeAdmin(target, admin)
        val levelText = getTrustLevelDisplayCode(target)
        val message = (if (admin) "[green]已将 [white]{name}[green] 设为原生管理员"
        else "[green]已取消 [white]{name}[green] 的原生管理员") +
                " [gray](等级显示: [yellow]{level}[gray], changed={changed})"
        reply(message.with("name" to target.name, "level" to levelText, "changed" to changed))
        target.sendMessage(
            if (admin) "[green]你已被设置为原生管理员，等级显示为 [yellow]$levelText"
            else "[yellow]你的原生管理员已被取消，当前等级显示为 [yellow]$levelText"
        )
    }
}

onEnable {
    launch(Dispatchers.IO) {
        runCatching { MdtStorage.listEnabledMailStaffCredentials() }
            .onSuccess { list ->
                mailStaffCredCache.clear()
                list.forEach { mailStaffCredCache[it.uuid] = it }
            }
            .onFailure { logger.warning("[MailStaff] 加载双因子凭据缓存失败: ${it.message}") }
    }
}

command("mailstaffbind", "管理指令：为未注册3++/4-/4级管理员绑定邮件与抽奖双因子凭证(UUID+USID)") {
    usage = "<在线玩家/3位id/#id> [3++|4-|4]"
    aliases = listOf("邮件协管绑定")
    permission = "wayzer.admin.trustLevel"
    body {
        if (!canSetLevel(player)) {
            returnReply("[red]权限不足：只有核心 4 级管理员或控制台可以绑定邮件双因子凭证".with())
        }
        if (arg.isEmpty()) replyUsage()
        val target = resolveOnlineLevelTarget(arg[0])
            ?: returnReply("[red]未找到在线玩家；绑定双因子凭证需要读取在线玩家的 UUID 与 USID".with())
        val levelCode = normalizeLevelCode(arg.getOrNull(1) ?: "3++")
        if (levelCode !in setOf("3++", "4-", "4")) {
            returnReply("[red]仅支持绑定 3++、4- 或 4 级未注册管理员凭证".with())
        }
        val actorUid = player?.let { PlayerData[it].id } ?: "console"
        val actorName = player?.name ?: "console"
        val saved = bindMailStaffCredential(
            uuid = target.uuid(),
            usid = target.usid(),
            levelCode = levelCode!!,
            boundByUid = actorUid,
            boundByName = actorName,
        )
        if (saved == null) {
            reply("[red]绑定失败：UUID/USID 无效".with())
        } else {
            reply("[green]已为 [white]{name}[green] 绑定未注册邮件双因子凭证（等级：[yellow]{level}[green]）".with("name" to target.name, "level" to saved.levelCode))
            val capHint = if (saved.levelCode == "4") "可使用 /mail、邮件管理与 /lottery 功能。" else "可使用 /mail 收件/领奖及 /lottery 抽奖功能（发信与邮件管理仅限 4 级）。"
            target.sendMessage("[green]管理员已为你绑定未注册双因子凭证（等级：[yellow]${saved.levelCode}[green]），$capHint")
        }
    }
}

command("mailstaffunbind", "管理指令：解除未注册管理员邮件双因子凭证") {
    usage = "<在线玩家/3位id/#id/uuid>"
    aliases = listOf("邮件协管解绑")
    permission = "wayzer.admin.trustLevel"
    body {
        if (!canSetLevel(player)) {
            returnReply("[red]权限不足：只有4级用户或控制台可以解绑邮件双因子凭证".with())
        }
        if (arg.isEmpty()) replyUsage()
        val targetUuid = resolveOnlineLevelTarget(arg[0])?.uuid() ?: arg[0].trim()
        val actorUid = player?.let { PlayerData[it].id } ?: "console"
        val actorName = player?.name ?: "console"
        val ok = unbindMailStaffCredential(targetUuid, actorUid, actorName)
        if (ok) {
            reply("[green]已解除 [white]{uuid}[green] 的未注册邮件双因子凭证".with("uuid" to targetUuid))
        } else {
            reply("[yellow]未找到启用的双因子凭证：{uuid}".with("uuid" to targetUuid))
        }
    }
}

registerVarForType<Player>().apply {
    registerChild("trustLevel", "MDT信任等级") { getTrustLevelDisplayCode(it) }
    registerChild("trustLevelCode", "MDT信任等级代码(不含原生admin标记)") { getTrustLevelCode(it) }
    registerChild("trustLevelQuota", "MDT信任等级数值(3+/3++按3级处理)") { getTrustLevel(it) }
    registerChild("trustLevelName", "MDT信任等级名称") { trustLevelName(getTrustLevelDisplayCode(it)) }
    registerChild("trustLevelLocked", "MDT信任等级是否锁定") { isTrustLevelLocked(PlayerData[it].id) }
}

