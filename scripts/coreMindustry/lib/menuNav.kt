package coreMindustry.lib

import mindustry.gen.Player
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * 跨菜单的轻量有界导航栈（支持多层面包屑返回，兼容原有单层 push/peek/take/clear API）。
 *
 * - 每玩家最多保留 [MAX_DEPTH] 层历史，超限时淘汰最早一层；
 * - 连续压入相同展示标题时覆盖栈顶，避免循环跳转把栈塞满；
 * - 带 [TTL_MILLIS] 过期时间，读写时惰性清理，内存上界 O(在线玩家 × MAX_DEPTH)。
 */
object MenuNav {
    /** 返回目标：显示用 [label] + 重新打开上一页的 [action] */
    class Target(val label: String, val expireAt: Long, val action: suspend () -> Unit)

    private const val MAX_DEPTH = 5
    private const val TTL_MILLIS = 3 * 60_000L
    private const val PURGE_THRESHOLD = 64

    private val stacks = ConcurrentHashMap<String, ArrayDeque<Target>>()

    private fun pruneStack(stack: ArrayDeque<Target>, now: Long) {
        val it = stack.iterator()
        while (it.hasNext()) {
            if (it.next().expireAt < now) it.remove()
        }
    }

    fun push(player: Player, label: String, action: suspend () -> Unit) {
        val now = System.currentTimeMillis()
        if (stacks.size > PURGE_THRESHOLD) purge(now)
        val uid = player.uuid()
        val stack = stacks.computeIfAbsent(uid) { ArrayDeque(MAX_DEPTH) }
        synchronized(stack) {
            pruneStack(stack, now)
            val top = stack.peekLast()
            if (top != null && top.label == label) {
                stack.removeLast()
            }
            while (stack.size >= MAX_DEPTH) {
                stack.removeFirst()
            }
            stack.addLast(Target(label, now + TTL_MILLIS, action))
        }
    }

    fun peek(player: Player): Target? {
        val uid = player.uuid()
        val stack = stacks[uid] ?: return null
        val now = System.currentTimeMillis()
        synchronized(stack) {
            pruneStack(stack, now)
            val top = stack.peekLast()
            if (top == null) stacks.remove(uid, stack)
            return top
        }
    }

    fun take(player: Player): Target? {
        val uid = player.uuid()
        val stack = stacks[uid] ?: return null
        val now = System.currentTimeMillis()
        synchronized(stack) {
            pruneStack(stack, now)
            val top = stack.pollLast()
            if (stack.isEmpty()) stacks.remove(uid, stack)
            return top
        }
    }

    /** 按从早到近顺序返回当前有效面包屑标题列表。 */
    fun trail(player: Player): List<String> {
        val uid = player.uuid()
        val stack = stacks[uid] ?: return emptyList()
        val now = System.currentTimeMillis()
        synchronized(stack) {
            pruneStack(stack, now)
            if (stack.isEmpty()) {
                stacks.remove(uid, stack)
                return emptyList()
            }
            return stack.map { it.label }
        }
    }

    /** 弹出至指定索引（0 为最早一层）并返回该层目标。 */
    fun popTo(player: Player, index: Int): Target? {
        if (index < 0) return null
        val uid = player.uuid()
        val stack = stacks[uid] ?: return null
        val now = System.currentTimeMillis()
        synchronized(stack) {
            pruneStack(stack, now)
            if (index >= stack.size) return null
            var target: Target? = null
            while (stack.size > index) {
                target = stack.pollLast()
            }
            if (stack.isEmpty()) stacks.remove(uid, stack)
            return target
        }
    }

    fun clear(player: Player) {
        stacks.remove(player.uuid())
    }

    private fun purge(now: Long) {
        val it = stacks.entries.iterator()
        while (it.hasNext()) {
            val stack = it.next().value
            synchronized(stack) {
                pruneStack(stack, now)
                if (stack.isEmpty()) it.remove()
            }
        }
    }
}
