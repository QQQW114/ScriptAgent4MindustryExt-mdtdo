package wayzer.lib

import com.google.common.cache.CacheBuilder
import coreLibrary.lib.util.ServiceRegistry
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.net.Packets.ConnectPacket
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

class PlayerData(val name: String, val uuid: String, val ids: Set<String> = mutableSetOf(uuid)) {
    var player: Player? = null
    var id: String = uuid
        private set
    val authed get() = id != uuid

    fun addId(id: String, asPrimary: Boolean) {
        (ids as MutableSet).add(id)
        if (asPrimary) this.id = id
    }

    fun removeId(id: String) {
        if (id == uuid) return
        (ids as MutableSet).remove(id)
        if (this.id == id) this.id = uuid
    }

    fun resetToGuest() {
        val mutableIds = ids as MutableSet
        mutableIds.clear()
        mutableIds.add(uuid)
        this.id = uuid
    }

    val shortId: String get() = IGetUidByShortId.getOrNull()?.getShortId(this) ?: id

    override fun toString(): String {
        return "PlayerData(id='$id', name='$name', authed=$authed)"
    }


    interface IGetUidByShortId {
        fun getShortId(data: PlayerData): String
        fun getUidByShortId(id: String): String?

        companion object : ServiceRegistry<IGetUidByShortId>()
    }

    companion object {
        val history = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofDays(1))
            .build<String, PlayerData>()!!
        private val preOnline = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(60))
            .build<String, PlayerData>()!!
        private val online = ConcurrentHashMap<Player, PlayerData>()

        fun clearPreOnline(usid: String) {
            preOnline.invalidate(usid)
        }

        fun findOnlineById(id: String): Player? =
            online.entries.firstOrNull { it.value.id == id }?.key

        fun forAuth(packet: ConnectPacket): PlayerData {
            val map = preOnline.asMap()
            return map.compute(packet.usid) { _, existing ->
                if (existing != null && existing.uuid == packet.uuid) existing
                else PlayerData(packet.name, packet.uuid)
            }!!
        }

        operator fun get(player: Player): PlayerData = online.getOrPut(player) {
            if (player.con == null) error("player is not online")
            val cached = preOnline.asMap().remove(player.usid())
            val data = if (cached != null && cached.uuid == player.uuid()) cached
            else PlayerData(player.plainName(), player.uuid())
            data.also { it.player = player }
        }

        fun onLeave(player: Player) {
            val data = get(player)
            online.remove(player)
            val existing = history.getIfPresent(player.uuid())
            // 不允许未登录游客覆写同 UUID 下已登录账号的历史缓存，防止冒充者离线污染离线查询与封禁解析。
            if (existing == null || data.authed || !existing.authed) {
                history.put(player.uuid(), data)
            }
            data.player = null
        }

        fun findByShortId(id: String): PlayerData? {
            val uuid = IGetUidByShortId.getOrNull()?.getUidByShortId(id) ?: id
            return Groups.player.find { it.uuid() == uuid }?.let { PlayerData[it] }
                ?: history.getIfPresent(uuid)
        }
    }
}
