@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/trustPoint", "MDC")
@file:Depends("wayzer/ext/playerReputation", "玩家口碑/赞踩")
@file:Depends("wayzer/ext/playerRecognition", "玩家认可")

package wayzer.user

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerLikedEvent
import wayzer.lib.PlayerData
import wayzer.lib.PlayerRecognizedEvent
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

private val GG_POINTS = 3
private val RECEIVED_LIKE_POINTS = 5
private val RECEIVED_RECOGNITION_POINTS = 25
private val MIN_REWARD_GAME_TIME = Duration.ofMinutes(5)
private val LIKE_MDC_KEY_PREFIX = "reward:like_mdc:"

private val trustPoint = contextScript<TrustPoint>()

private val rewardFlushIntervalMillis by config.key(1000L, "MDC奖励批量写入间隔(ms)，用于GG/点赞/认可等奖励，避免游戏结束后多人同时写库卡顿")
private val dailyReceivedLikeMdcCap by config.key(
    500,
    "单个玩家每日通过获赞最多获得的 MDC 上限（默认 500；设为 0 表示不限制；超上限后口碑点赞仍正常累计）"
)
private val pendingRewards = mutableMapOf<String, Int>()
private val pendingRewardLock = Any()
private val likeCapMutex = Mutex()

private fun todayDateStr(): String = LocalDate.now(MdtStorage.SHANGHAI_ZONE).toString()

private fun likeCapExpireAt(): Instant =
    LocalDate.now(MdtStorage.SHANGHAI_ZONE).plusDays(2).atStartOfDay(MdtStorage.SHANGHAI_ZONE).toInstant()

fun getDailyReceivedLikeMdcStatus(uid: String): Pair<Int, Int> {
    val cap = dailyReceivedLikeMdcCap.coerceAtLeast(0)
    if (!uid.startsWith("account:")) return 0 to cap
    val key = "$LIKE_MDC_KEY_PREFIX${todayDateStr()}:$uid"
    val used = runCatching { MdtStorage.getExpirableKv(key)?.toIntOrNull() ?: 0 }.getOrDefault(0)
    return used to cap
}

private var ggRewardOpen = false
private val ggEligibleUids = mutableSetOf<String>()
private val ggRewardedUids = mutableSetOf<String>()

private fun playerUid(player: Player): String = PlayerData[player].id

private fun addRewardPoints(uid: String, amount: Int) {
    if (amount <= 0 || !uid.startsWith("account:")) return
    synchronized(pendingRewardLock) {
        pendingRewards[uid] = (pendingRewards[uid] ?: 0) + amount
    }
}

private fun drainPendingRewards(): Map<String, Int> = synchronized(pendingRewardLock) {
    val batch = pendingRewards.toMap()
    pendingRewards.clear()
    batch
}

private fun flushPendingRewards(reason: String = "auto") {
    val batch = drainPendingRewards().filterValues { it > 0 }
    if (batch.isEmpty()) return
    runCatching {
        val startedAt = System.currentTimeMillis()
        with(trustPoint) { addTrustPointsBatch(batch, "RewardBatch:$reason") }
        val cost = System.currentTimeMillis() - startedAt
        if (cost >= 200L) logger.warning("MDC奖励批量写入耗时 ${cost}ms(reason=$reason, size=${batch.size})")
    }.onFailure {
        synchronized(pendingRewardLock) {
            batch.forEach { (uid, amount) -> pendingRewards[uid] = (pendingRewards[uid] ?: 0) + amount }
        }
        logger.warning("MDC奖励批量写入失败(reason=$reason, size=${batch.size}): ${it.message}")
    }
}

listen<EventType.GameOverEvent> {
    val gameTime by PlaceHold.reference<Duration>("state.gameTime")
    if (gameTime < MIN_REWARD_GAME_TIME) {
        ggRewardOpen = false
        ggEligibleUids.clear()
        ggRewardedUids.clear()
        return@listen
    }

    ggRewardOpen = true
    Groups.player.forEach { player ->
        val data = PlayerData[player]
        if (data.authed && data.id.startsWith("account:")) {
            ggEligibleUids.add(data.id)
        }
    }
}

listen<EventType.PlayerChatEvent> {
    if (!ggRewardOpen || !it.message.equals("gg", ignoreCase = true)) return@listen

    val data = PlayerData[it.player]
    if (!data.authed || !data.id.startsWith("account:")) return@listen
    val uid = data.id
    if (uid !in ggEligibleUids || !ggRewardedUids.add(uid)) return@listen

    addRewardPoints(uid, GG_POINTS)
}

listen<EventType.ResetEvent> {
    ggRewardOpen = false
    ggEligibleUids.clear()
    ggRewardedUids.clear()
    launch(Dispatchers.IO) { flushPendingRewards("reset") }
}

onEnable {
    launch(Dispatchers.IO) {
        while (true) {
            delay(rewardFlushIntervalMillis.coerceAtLeast(250L))
            flushPendingRewards("periodic")
        }
    }
}

onDisable {
    withContext(NonCancellable + Dispatchers.IO) {
        flushPendingRewards("disable")
    }
}

listenTo<PlayerLikedEvent> {
    if (!targetUid.startsWith("account:")) return@listenTo
    val cap = dailyReceivedLikeMdcCap
    if (cap <= 0) {
        addRewardPoints(targetUid, RECEIVED_LIKE_POINTS)
        return@listenTo
    }
    launch(Dispatchers.IO) {
        val granted = likeCapMutex.withLock {
            val key = "$LIKE_MDC_KEY_PREFIX${todayDateStr()}:$targetUid"
            val used = runCatching { MdtStorage.getExpirableKv(key)?.toIntOrNull() ?: 0 }.getOrDefault(0)
            val remaining = (cap - used).coerceAtLeast(0)
            val delta = RECEIVED_LIKE_POINTS.coerceAtMost(remaining)
            if (delta > 0) {
                runCatching { MdtStorage.incrementExpirableIntCounter(key, likeCapExpireAt(), delta) }
            }
            delta
        }
        if (granted > 0) {
            addRewardPoints(targetUid, granted)
        }
    }
}

listenTo<PlayerRecognizedEvent> {
    addRewardPoints(targetUid, RECEIVED_RECOGNITION_POINTS)
}
