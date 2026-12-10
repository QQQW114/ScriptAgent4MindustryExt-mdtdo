@file:Depends("coreLibrary/lang", "多语言支持-核心")
@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")

package wayzer.user

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import wayzer.lib.MdtStorage
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

name = "玩家语言设置"

private val NO_MANUAL_LANG = ""
private val accountLangCache: Cache<String, String> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .expireAfterAccess(Duration.ofHours(12))
    .build()
private val loadingLangUids = ConcurrentHashMap.newKeySet<String>()
private val guestLangSession = ConcurrentHashMap<String, String>()

fun preloadPlayerLang(uid: String): String? {
    if (!MdtStorage.isPersistentAccountUid(uid)) return guestLangSession[uid]
    accountLangCache.getIfPresent(uid)?.let { cached ->
        return cached.takeIf { it.isNotEmpty() }
    }
    val loaded = runCatching { MdtStorage.getPlayerLang(uid) }.getOrNull()
    accountLangCache.put(uid, loaded ?: NO_MANUAL_LANG)
    return loaded
}

private fun scheduleLangPreload(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid)) return
    if (accountLangCache.getIfPresent(uid) != null) return
    if (!loadingLangUids.add(uid)) return
    launch(Dispatchers.IO) {
        try {
            val loaded = runCatching { MdtStorage.getPlayerLang(uid) }.getOrNull()
            accountLangCache.put(uid, loaded ?: NO_MANUAL_LANG)
        } finally {
            loadingLangUids.remove(uid)
        }
    }
}

fun hasManualLangSetting(uid: String): Boolean {
    if (!MdtStorage.isPersistentAccountUid(uid)) {
        return guestLangSession.containsKey(uid)
    }
    accountLangCache.getIfPresent(uid)?.let { return it.isNotEmpty() }
    if (Thread.currentThread().name == "HeadlessApplication") {
        scheduleLangPreload(uid)
        return false
    }
    return preloadPlayerLang(uid) != null
}

var PlayerData.lang: String
    get() {
        val currentId = id
        if (!MdtStorage.isPersistentAccountUid(currentId)) {
            return guestLangSession[currentId] ?: player?.locale ?: "zh"
        }
        val cached = accountLangCache.getIfPresent(currentId)
        if (cached != null) {
            return cached.takeIf { it.isNotEmpty() } ?: player?.locale ?: "zh"
        }
        if (Thread.currentThread().name == "HeadlessApplication") {
            scheduleLangPreload(currentId)
            return player?.locale ?: "zh"
        }
        return preloadPlayerLang(currentId) ?: player?.locale ?: "zh"
    }
    set(v) {
        val currentId = id
        val target = v.trim()
        if (target.isEmpty() || lang == target) return
        val resetToDefault = target == (player?.locale ?: "zh")
        if (!MdtStorage.isPersistentAccountUid(currentId)) {
            if (resetToDefault) guestLangSession.remove(currentId)
            else guestLangSession[currentId] = target
            return
        }
        val stored = if (resetToDefault) null else target
        accountLangCache.put(currentId, stored ?: NO_MANUAL_LANG)
        launch(Dispatchers.IO) {
            runCatching { MdtStorage.setPlayerLang(currentId, stored) }
                .onFailure { logger.warning("[语言设置] 异步持久化失败 uid=$currentId: ${it.message}") }
        }
    }

listen<EventType.PlayerJoin> {
    val uid = PlayerData[it.player].id
    if (MdtStorage.isPersistentAccountUid(uid)) {
        scheduleLangPreload(uid)
    }
}

listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    guestLangSession.remove(uuid)
    val currentId = PlayerData[it.player].id
    if (!MdtStorage.isPersistentAccountUid(currentId)) {
        guestLangSession.remove(currentId)
    }
}

registerVarForType<Player>()
    .registerChild("lang", "多语言支持", {
        kotlin.runCatching { PlayerData[it].lang }.getOrNull()
    })

command("lang", "设置语言") {
    permission = "wayzer.lang.set"
    type = CommandType.Client
    body {
        if (arg.isEmpty()) returnReply("[yellow]你的当前语言是: {receiver.lang}".with())
        val data = PlayerData[player!!]
        data.lang = arg[0]
        reply("[green]你的语言已设为 {v}".with("v" to data.lang))
    }
}

PermissionApi.registerDefault("wayzer.lang.set")
