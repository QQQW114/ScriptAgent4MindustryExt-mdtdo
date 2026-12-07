package coreMindustry

import coreLibrary.lib.util.ServiceRegistry
import mindustry.gen.Player
import java.util.concurrent.ConcurrentHashMap

interface IMenuOpenGuard {
    /**
     * @return null 表示允许打开菜单；非空字符串表示拒绝打开（非空白时提示给玩家，空字符串表示静默拦截）。
     */
    fun menuBlockReason(player: Player, title: String, msg: String, followup: Boolean): String?

    companion object : ServiceRegistry<IMenuOpenGuard>() {
        private val extraGuards = ConcurrentHashMap<String, IMenuOpenGuard>()

        fun registerGuard(id: String, guard: IMenuOpenGuard) {
            extraGuards[id] = guard
        }

        fun unregisterGuard(id: String) {
            extraGuards.remove(id)
        }

        fun checkBlocked(
            player: Player,
            title: String,
            msg: String,
            followup: Boolean,
            bypassGuestLock: Boolean = false,
        ): String? {
            if (!bypassGuestLock) {
                extraGuards.values.forEach { guard ->
                    guard.menuBlockReason(player, title, msg, followup)?.let { return it }
                }
            }
            return getOrNull()?.menuBlockReason(player, title, msg, followup)
        }
    }
}
