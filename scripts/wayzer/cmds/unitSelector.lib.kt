package wayzer.cmds

import coreMindustry.lib.ParsedSelector
import coreMindustry.lib.SelectorEntry
import coreMindustry.lib.SelectorRange
import coreMindustry.lib.SelectorSyntax
import coreMindustry.lib.SelectorSyntaxException
import mindustry.Vars
import mindustry.game.Team
import mindustry.gen.Groups
import mindustry.gen.Player
import mindustry.gen.Unit
import mindustry.type.UnitType
import wayzer.lib.PlayerData
import kotlin.math.hypot

const val DEFAULT_MAX_SELECTOR_TARGETS: Int = 2000

/** 单位选择器解析结果（沿用原有字段签名以保证全部现有调用方兼容）。 */
data class UnitSelection(
    val units: List<Unit>,
    val label: String,
    val directPlayer: Player? = null,
)

/** 玩家选择器解析结果（支持无单位玩家，如观察者或死亡等待重生玩家）。 */
data class PlayerSelection(
    val players: List<Player>,
    val label: String,
    val directPlayer: Player? = null,
)

private enum class SelectorBaseKind {
    ENTITIES,
    ALL_PLAYERS,
    NEAREST_PLAYER,
    RANDOM_TARGET,
    SELF,
}

private enum class SelectorSortMode(val code: String) {
    NEAREST("nearest"),
    FURTHEST("furthest"),
    RANDOM("random"),
    ARBITRARY("arbitrary"),
}

private data class TargetSelectorSpec(
    val baseKind: SelectorBaseKind,
    val rawTarget: String,
    val isBatchCapable: Boolean,
    val requireTeam: Team? = null,
    val excludeTeams: Set<Team> = emptySet(),
    val requireType: UnitType? = null,
    val excludeTypes: Set<UnitType> = emptySet(),
    val requireName: String? = null,
    val excludeNames: List<String> = emptyList(),
    val distanceTiles: SelectorRange? = null,
    val limit: Int? = null,
    val sort: SelectorSortMode = SelectorSortMode.ARBITRARY,
    val playerOnly: Boolean? = null,
    val obOnly: Boolean? = null,
    val guestOnly: Boolean? = null,
    val explicitUnitRandom: Boolean = false,
)

fun unitSelectorHelpText(): String =
    "@e、@a、@p、@r、@s（支持 team=/type=/unit=/name=/distance=/r=/rm=/limit=/c=/sort=/player=/ob=/guest= 及 ! 取反与引号）；兼容 @t[2]/@u[mono]/@t[2,mono]；也可直接输入玩家UUID/三位ID/#游戏ID/名字"

fun playerSelectorHelpText(): String =
    "@a、@p、@r、@s（支持 team=/name=/distance=/r=/rm=/limit=/c=/sort=/ob=/guest= 及 ! 取反与引号）；也可直接输入玩家UUID/三位ID/#游戏ID/名字"

fun safePlayerUnit(player: Player): Unit? =
    runCatching { player.unit() }.getOrNull()?.takeIf { it.isValid && !it.dead }

private fun spectateTeamOrNull(): Team? = Team.all.getOrNull(255)

private fun isPlayerObserver(player: Player): Boolean {
    val spectate = spectateTeamOrNull() ?: return false
    return player.team() == spectate
}

private fun isPlayerGuest(player: Player): Boolean = !PlayerData[player].authed

private fun unquoteOptional(input: String): String {
    val trimmed = input.trim()
    if (trimmed.length >= 2 && ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith('\'') && trimmed.endsWith('\'')))) {
        return runCatching { SelectorSyntax.unquote(trimmed).first }.getOrDefault(trimmed)
    }
    return trimmed
}

/**
 * 统一单在线玩家查找（支持 `#游戏ID`、三位短ID、UUID、账号UID 与玩家名）。
 * 不解析 `@...` 选择器；用于普通单玩家查找及惩罚/账户命令的安全复用。
 */
fun findOnlinePlayer(input: String, fuzzy: Boolean = true): Player? {
    val key = unquoteOptional(input)
    if (key.isBlank()) return null
    if (key.startsWith("#")) {
        key.removePrefix("#").toIntOrNull()?.let { id ->
            Groups.player.getByID(id)?.let { return it }
        }
    }
    PlayerData.findByShortId(key)?.player?.let { return it }
    val plain = key.replace(" ", "")
    val exact = Groups.player.find {
        it.uuid() == key ||
            PlayerData[it].id == key ||
            PlayerData[it].shortId.equals(key, ignoreCase = true) ||
            it.name.equals(key, ignoreCase = true) ||
            it.plainName().equals(key, ignoreCase = true) ||
            it.name.replace(" ", "").equals(plain, ignoreCase = true) ||
            it.plainName().replace(" ", "").equals(plain, ignoreCase = true)
    }
    if (exact != null || !fuzzy) return exact
    return Groups.player.find {
        it.name.contains(key, ignoreCase = true) || it.plainName().contains(key, ignoreCase = true)
    }
}

/**
 * 单玩家目标解析（高危惩罚/封禁/账户命令专用护栏）：
 * 默认明确拒绝任何 `@...` 选择器（防止 `@a`/`@e` 群选误伤），仅走统一单玩家查找。
 */
fun resolveSingleOnlinePlayer(
    input: String,
    fuzzy: Boolean = false,
    allowSelector: Boolean = false,
): Player? {
    val trimmed = input.trim()
    if (trimmed.isBlank()) return null
    if (!allowSelector && SelectorSyntax.isSelectorToken(trimmed)) {
        throw SelectorSyntaxException("该指令禁止使用群体/目标选择器（$trimmed），请指定单个玩家（三位ID/#游戏ID/UUID/名字）")
    }
    return findOnlinePlayer(trimmed, fuzzy = fuzzy)
}

fun findUnitTypeBySelector(input: String): UnitType? {
    val key = unquoteOptional(input).removePrefix("unit-")
    if (key.isBlank()) return null
    return Vars.content.units().find {
        it.name.equals(key, ignoreCase = true) || it.localizedName.equals(key, ignoreCase = true)
    }
}

fun findTeamBySelector(input: String): Team? {
    val key = unquoteOptional(input)
    if (key.isBlank()) return null
    key.toIntOrNull()?.let { id -> return Team.all.getOrNull(id) }
    if (key.equals("ob", ignoreCase = true) || key.equals("spectate", ignoreCase = true) || key == "观察者") {
        return spectateTeamOrNull()
    }
    return Team.all.filterNotNull().firstOrNull { it.name.equals(key, ignoreCase = true) }
}

private fun unitTypeLabel(type: UnitType): String = "${type.localizedName}(${type.name})"

private fun teamLabel(team: Team): String = "${team.id}(${team.name})"

private fun normalizeSelectorEntries(parsed: ParsedSelector): Pair<SelectorBaseKind, List<SelectorEntry>> {
    return when (parsed.targetLower) {
        "e" -> SelectorBaseKind.ENTITIES to parsed.entries
        "a" -> SelectorBaseKind.ALL_PLAYERS to parsed.entries
        "p" -> SelectorBaseKind.NEAREST_PLAYER to parsed.entries
        "r" -> SelectorBaseKind.RANDOM_TARGET to parsed.entries
        "s" -> SelectorBaseKind.SELF to parsed.entries
        "t" -> {
            if (!parsed.hasBrackets || parsed.entries.isEmpty()) {
                throw SelectorSyntaxException("旧版选择器 @t 必须指定队伍，例如 @t[2] 或改用 @e[team=2]")
            }
            val converted = mutableListOf<SelectorEntry>()
            var positionalIndex = 0
            for (entry in parsed.entries) {
                if (entry.value == null && !entry.negated) {
                    when (positionalIndex) {
                        0 -> converted.add(SelectorEntry("team", entry.key, negated = false, quoted = entry.quoted))
                        1 -> converted.add(SelectorEntry("type", entry.key, negated = false, quoted = entry.quoted))
                        else -> throw SelectorSyntaxException("旧版选择器 @t 最多只支持两个位置参数（队伍,单位类型）")
                    }
                    positionalIndex++
                } else {
                    converted.add(entry)
                }
            }
            SelectorBaseKind.ENTITIES to converted
        }
        "u", "unit", "type" -> {
            if (!parsed.hasBrackets || parsed.entries.isEmpty()) {
                throw SelectorSyntaxException("旧版选择器 @${parsed.target} 必须指定单位类型，例如 @u[mono] 或改用 @e[type=mono]")
            }
            val converted = mutableListOf<SelectorEntry>()
            var usedPositional = false
            for (entry in parsed.entries) {
                if (entry.value == null && !entry.negated && !usedPositional) {
                    converted.add(SelectorEntry("type", entry.key, negated = false, quoted = entry.quoted))
                    usedPositional = true
                } else {
                    converted.add(entry)
                }
            }
            SelectorBaseKind.ENTITIES to converted
        }
        else -> throw SelectorSyntaxException(
            "未知选择器变量 @${parsed.target}（支持：@e 所有单位、@a 所有玩家、@p 最近玩家、@r 随机目标、@s 自己；兼容 @t[...]/@u[...]）"
        )
    }
}

private fun parseSelectorSpec(rawToken: String): TargetSelectorSpec {
    val parsed = SelectorSyntax.parseSelector(rawToken)
    val (baseKind, entries) = normalizeSelectorEntries(parsed)

    var requireTeam: Team? = null
    val excludeTeams = linkedSetOf<Team>()
    var requireType: UnitType? = null
    val excludeTypes = linkedSetOf<UnitType>()
    var requireName: String? = null
    val excludeNames = mutableListOf<String>()
    var distanceRange: SelectorRange? = null
    var minRadius: Float? = null
    var maxRadius: Float? = null
    var limit: Int? = null
    var sort: SelectorSortMode? = null
    var playerOnly: Boolean? = null
    var obOnly: Boolean? = null
    var guestOnly: Boolean? = null
    var sawTypeFilter = false

    for (entry in entries) {
        val key = entry.keyLower
        when (key) {
            "team" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 team 必须指定值，例如 team=2 或 team=!1")
                val team = findTeamBySelector(rawVal)
                    ?: throw SelectorSyntaxException("未知队伍：$rawVal（请输入队伍ID 0~255 或队伍名如 sharded、crux）")
                if (entry.negated) {
                    excludeTeams.add(team)
                } else {
                    if (requireTeam != null && requireTeam != team) {
                        throw SelectorSyntaxException("不能同时指定多个不同的肯定队伍条件：${teamLabel(requireTeam)} 与 ${teamLabel(team)}")
                    }
                    requireTeam = team
                }
            }
            "type", "unit" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 ${entry.key} 必须指定单位类型，例如 ${entry.key}=mono")
                val unitType = findUnitTypeBySelector(rawVal)
                    ?: throw SelectorSyntaxException("未知单位类型：$rawVal")
                sawTypeFilter = true
                if (entry.negated) {
                    excludeTypes.add(unitType)
                } else {
                    if (requireType != null && requireType != unitType) {
                        throw SelectorSyntaxException("不能同时指定多个不同的肯定单位类型：${unitTypeLabel(requireType)} 与 ${unitTypeLabel(unitType)}")
                    }
                    requireType = unitType
                }
            }
            "name" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 name 必须指定玩家名，例如 name=\"Alice\"")
                if (entry.negated) {
                    excludeNames.add(rawVal)
                } else {
                    if (requireName != null && !requireName.equals(rawVal, ignoreCase = true)) {
                        throw SelectorSyntaxException("不能同时指定多个不同的肯定名称条件：$requireName 与 $rawVal")
                    }
                    requireName = rawVal
                }
            }
            "distance" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 distance 必须指定范围，例如 distance=..20 或 distance=5..20")
                if (entry.negated) throw SelectorSyntaxException("参数 distance 不支持 ! 取反")
                if (distanceRange != null) throw SelectorSyntaxException("参数 distance 重复指定")
                if (minRadius != null || maxRadius != null) throw SelectorSyntaxException("不能同时混用 distance= 与 r=/rm=")
                val range = SelectorSyntax.parseFloatRange(rawVal, "distance")
                val rMin = range.min
                val rMax = range.max
                if ((rMin != null && rMin < 0f) || (rMax != null && rMax < 0f)) {
                    throw SelectorSyntaxException("参数 distance 距离不能为负数：$rawVal")
                }
                distanceRange = range
            }
            "r" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 r 必须指定最大格数，例如 r=20")
                if (entry.negated) throw SelectorSyntaxException("参数 r 不支持 ! 取反")
                if (distanceRange != null) throw SelectorSyntaxException("不能同时混用 distance= 与 r=/rm=")
                if (maxRadius != null) throw SelectorSyntaxException("参数 r 重复指定")
                val v = rawVal.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }
                    ?: throw SelectorSyntaxException("参数 r 需要非负数字（单位：格），收到：$rawVal")
                maxRadius = v
            }
            "rm" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 rm 必须指定最小格数，例如 rm=5")
                if (entry.negated) throw SelectorSyntaxException("参数 rm 不支持 ! 取反")
                if (distanceRange != null) throw SelectorSyntaxException("不能同时混用 distance= 与 r=/rm=")
                if (minRadius != null) throw SelectorSyntaxException("参数 rm 重复指定")
                val v = rawVal.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }
                    ?: throw SelectorSyntaxException("参数 rm 需要非负数字（单位：格），收到：$rawVal")
                minRadius = v
            }
            "limit", "c" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 ${entry.key} 必须指定正整数，例如 ${entry.key}=5")
                if (entry.negated) throw SelectorSyntaxException("参数 ${entry.key} 不支持 ! 取反")
                if (limit != null) throw SelectorSyntaxException("参数 limit/c 重复指定")
                val parsedLimit = rawVal.toIntOrNull()?.takeIf { it > 0 }
                    ?: throw SelectorSyntaxException("参数 ${entry.key} 必须是正整数，收到：$rawVal")
                limit = parsedLimit
            }
            "sort" -> {
                val rawVal = entry.value ?: throw SelectorSyntaxException("筛选条件 sort 必须指定排序方式（nearest/furthest/random/arbitrary）")
                if (entry.negated) throw SelectorSyntaxException("参数 sort 不支持 ! 取反")
                if (sort != null) throw SelectorSyntaxException("参数 sort 重复指定")
                sort = when (rawVal.lowercase()) {
                    "nearest" -> SelectorSortMode.NEAREST
                    "furthest" -> SelectorSortMode.FURTHEST
                    "random" -> SelectorSortMode.RANDOM
                    "arbitrary" -> SelectorSortMode.ARBITRARY
                    else -> throw SelectorSyntaxException("未知排序方式：$rawVal（支持：nearest、furthest、random、arbitrary）")
                }
            }
            "player" -> {
                if (playerOnly != null) throw SelectorSyntaxException("参数 player 重复指定")
                playerOnly = SelectorSyntax.parseBoolean(entry)
            }
            "ob" -> {
                if (obOnly != null) throw SelectorSyntaxException("参数 ob 重复指定")
                obOnly = SelectorSyntax.parseBoolean(entry)
            }
            "guest" -> {
                if (guestOnly != null) throw SelectorSyntaxException("参数 guest 重复指定")
                guestOnly = SelectorSyntax.parseBoolean(entry)
            }
            else -> throw SelectorSyntaxException(
                "未知筛选条件：${entry.key}（支持：team、type/unit、name、distance/r/rm、limit/c、sort、player、ob、guest）"
            )
        }
    }

    val effectiveDistance = distanceRange ?: if (minRadius != null || maxRadius != null) {
        if (minRadius != null && maxRadius != null && minRadius > maxRadius) {
            throw SelectorSyntaxException("最小距离 rm($minRadius) 不能大于最大距离 r($maxRadius)")
        }
        SelectorRange(minRadius, maxRadius)
    } else null

    val defaultLimit = when (baseKind) {
        SelectorBaseKind.NEAREST_PLAYER, SelectorBaseKind.RANDOM_TARGET, SelectorBaseKind.SELF -> 1
        SelectorBaseKind.ENTITIES, SelectorBaseKind.ALL_PLAYERS -> null
    }
    val effectiveSort = sort ?: when (baseKind) {
        SelectorBaseKind.NEAREST_PLAYER -> SelectorSortMode.NEAREST
        SelectorBaseKind.RANDOM_TARGET -> SelectorSortMode.RANDOM
        else -> SelectorSortMode.ARBITRARY
    }
    val isBatchCapable = baseKind == SelectorBaseKind.ENTITIES || baseKind == SelectorBaseKind.ALL_PLAYERS
    val explicitUnitRandom = baseKind == SelectorBaseKind.RANDOM_TARGET &&
        (playerOnly == false || (playerOnly == null && sawTypeFilter))

    return TargetSelectorSpec(
        baseKind = baseKind,
        rawTarget = parsed.target,
        isBatchCapable = isBatchCapable,
        requireTeam = requireTeam,
        excludeTeams = excludeTeams,
        requireType = requireType,
        excludeTypes = excludeTypes,
        requireName = requireName,
        excludeNames = excludeNames,
        distanceTiles = effectiveDistance,
        limit = limit ?: defaultLimit,
        sort = effectiveSort,
        playerOnly = playerOnly,
        obOnly = obOnly,
        guestOnly = guestOnly,
        explicitUnitRandom = explicitUnitRandom,
    )
}

private fun validateGuardrails(spec: TargetSelectorSpec, allowMultiple: Boolean, maxLimit: Int) {
    if (!allowMultiple) {
        if (spec.isBatchCapable) {
            throw SelectorSyntaxException("当前指令只允许选择单个目标，禁止使用群选选择器 @${spec.rawTarget}")
        }
        if ((spec.limit ?: 1) > 1) {
            throw SelectorSyntaxException("当前指令只允许选择单个目标（limit 不能大于 1）")
        }
    }
    if (spec.limit != null && spec.limit > maxLimit) {
        throw SelectorSyntaxException("limit=${spec.limit} 超过单次安全上限 $maxLimit")
    }
}

private fun resolveOriginCoords(executor: Player?, reason: String): Pair<Float, Float> {
    val exec = executor ?: throw SelectorSyntaxException("控制台没有位置坐标，无法使用$reason")
    val unit = safePlayerUnit(exec)
    return if (unit != null) unit.x to unit.y else exec.x to exec.y
}

private fun playerMatchesName(player: Player, targetName: String): Boolean {
    val plainInput = targetName.replace(" ", "")
    return player.plainName().equals(targetName, ignoreCase = true) ||
        player.name.equals(targetName, ignoreCase = true) ||
        player.plainName().replace(" ", "").equals(plainInput, ignoreCase = true)
}

private fun matchesPlayerFilters(
    player: Player,
    spec: TargetSelectorSpec,
    origin: Pair<Float, Float>?,
): Boolean {
    val unit = safePlayerUnit(player)
    val team = player.team()
    spec.requireTeam?.let { if (team != it) return false }
    if (team in spec.excludeTeams) return false

    spec.requireType?.let { req -> if (unit?.type != req) return false }
    if (unit != null && unit.type in spec.excludeTypes) return false

    spec.requireName?.let { if (!playerMatchesName(player, it)) return false }
    if (spec.excludeNames.any { playerMatchesName(player, it) }) return false

    spec.obOnly?.let { wantOb -> if (isPlayerObserver(player) != wantOb) return false }
    spec.guestOnly?.let { wantGuest -> if (isPlayerGuest(player) != wantGuest) return false }
    spec.playerOnly?.let { wantPlayer -> if (!wantPlayer) return false }

    spec.distanceTiles?.let { range ->
        val (ox, oy) = origin ?: return false
        val px = unit?.x ?: player.x
        val py = unit?.y ?: player.y
        val tiles = hypot(px - ox, py - oy) / Vars.tilesize
        if (!range.contains(tiles)) return false
    }
    return true
}

private fun matchesUnitFilters(
    unit: Unit,
    spec: TargetSelectorSpec,
    origin: Pair<Float, Float>?,
): Boolean {
    if (!unit.isValid || unit.dead) return false
    val controller = if (unit.isPlayer) unit.player else null

    spec.requireTeam?.let { if (unit.team != it) return false }
    if (unit.team in spec.excludeTeams) return false

    spec.requireType?.let { if (unit.type != it) return false }
    if (unit.type in spec.excludeTypes) return false

    spec.playerOnly?.let { wantPlayer ->
        val hasPlayer = controller != null
        if (hasPlayer != wantPlayer) return false
    }

    spec.requireName?.let { reqName ->
        if (controller == null || !playerMatchesName(controller, reqName)) return false
    }
    if (controller != null && spec.excludeNames.any { playerMatchesName(controller, it) }) {
        return false
    }

    spec.obOnly?.let { wantOb ->
        val ob = controller != null && isPlayerObserver(controller)
        if (ob != wantOb) return false
    }

    spec.guestOnly?.let { wantGuest ->
        val isGuest = if (controller != null) isPlayerGuest(controller) else false
        if (wantGuest) {
            if (controller == null || !isGuest) return false
        } else {
            if (controller != null && isGuest) return false
        }
    }

    spec.distanceTiles?.let { range ->
        val (ox, oy) = origin ?: return false
        val tiles = hypot(unit.x - ox, unit.y - oy) / Vars.tilesize
        if (!range.contains(tiles)) return false
    }
    return true
}

private fun <T> applySortAndLimit(
    items: List<T>,
    spec: TargetSelectorSpec,
    origin: Pair<Float, Float>?,
    maxLimit: Int,
    posOf: (T) -> Pair<Float, Float>,
): List<T> {
    val sorted = when (spec.sort) {
        SelectorSortMode.RANDOM -> items.shuffled()
        SelectorSortMode.NEAREST, SelectorSortMode.FURTHEST -> {
            val (ox, oy) = origin!!
            val byDist = items.sortedBy {
                val (tx, ty) = posOf(it)
                val dx = tx - ox
                val dy = ty - oy
                dx * dx + dy * dy
            }
            if (spec.sort == SelectorSortMode.FURTHEST) byDist.asReversed() else byDist
        }
        SelectorSortMode.ARBITRARY -> items
    }
    val limited = spec.limit?.let { sorted.take(it) } ?: sorted
    if (limited.size > maxLimit) {
        throw SelectorSyntaxException("匹配目标过多（${limited.size} 个），超过单次安全上限 $maxLimit 个；请补充 team=/type=/distance=/limit= 缩小范围")
    }
    return limited
}

private fun buildSelectorLabel(base: String, spec: TargetSelectorSpec): String {
    val parts = mutableListOf<String>()
    spec.requireTeam?.let { parts += "队伍=${teamLabel(it)}" }
    if (spec.excludeTeams.isNotEmpty()) parts += "队伍!=${spec.excludeTeams.joinToString("/") { teamLabel(it) }}"
    spec.requireType?.let { parts += "类型=${unitTypeLabel(it)}" }
    if (spec.excludeTypes.isNotEmpty()) parts += "类型!=${spec.excludeTypes.joinToString("/") { unitTypeLabel(it) }}"
    spec.requireName?.let { parts += "名称=$it" }
    if (spec.excludeNames.isNotEmpty()) parts += "名称!=${spec.excludeNames.joinToString("/")}"
    spec.distanceTiles?.let { r ->
        val rMin = r.min
        val rMax = r.max
        val text = when {
            rMin != null && rMax != null && rMin == rMax -> "${rMin}格"
            rMin != null && rMax != null -> "${rMin}..${rMax}格"
            rMin != null -> "${rMin}..格"
            else -> "..${rMax}格"
        }
        parts += "距离$text"
    }
    spec.playerOnly?.let { parts += if (it) "仅玩家" else "仅非玩家单位" }
    spec.obOnly?.let { parts += if (it) "仅观战" else "未观战" }
    spec.guestOnly?.let { parts += if (it) "仅游客" else "已登录" }
    if (spec.sort != SelectorSortMode.ARBITRARY) parts += "排序:${spec.sort.code}"
    spec.limit?.let { parts += "最多${it}个" }
    return if (parts.isEmpty()) base else "$base（${parts.joinToString("，")}）"
}

private fun needOriginForSpec(spec: TargetSelectorSpec): String? = when {
    spec.distanceTiles != null -> " distance/r/rm 距离条件"
    spec.baseKind == SelectorBaseKind.NEAREST_PLAYER -> " @p 最近玩家"
    spec.sort == SelectorSortMode.NEAREST || spec.sort == SelectorSortMode.FURTHEST -> " sort=${spec.sort.code} 排序"
    else -> null
}

/**
 * 解析单位选择器或单个在线玩家：
 * - `@...` 语法或参数非法时抛出 [SelectorSyntaxException]（精准中文原因）；
 * - 非 `@` 普通玩家查找未命中时返回 `null`（便于 `/effect`、`/tp` 等区分“效果名/坐标”与“选择器报错”）。
 */
fun resolveUnitSelection(
    input: String,
    executor: Player?,
    allowFuzzyPlayer: Boolean = true,
    allowMultiple: Boolean = true,
    maxLimit: Int = DEFAULT_MAX_SELECTOR_TARGETS,
): UnitSelection? {
    val key = input.trim()
    if (key.isBlank()) return null

    if (!SelectorSyntax.isSelectorToken(key)) {
        val target = findOnlinePlayer(key, fuzzy = allowFuzzyPlayer) ?: return null
        return UnitSelection(listOfNotNull(safePlayerUnit(target)), target.name, target)
    }

    val spec = parseSelectorSpec(key)
    validateGuardrails(spec, allowMultiple, maxLimit)
    val origin = needOriginForSpec(spec)?.let { resolveOriginCoords(executor, it) }

    if (spec.baseKind == SelectorBaseKind.SELF) {
        val exec = executor ?: throw SelectorSyntaxException("控制台没有执行者本身，无法使用 @s")
        val unit = safePlayerUnit(exec)
        val filtered = if (unit != null && matchesUnitFilters(unit, spec, origin)) listOf(unit) else emptyList()
        return UnitSelection(filtered, buildSelectorLabel("自己", spec), exec)
    }

    val useUnitsDirectly = spec.baseKind == SelectorBaseKind.ENTITIES ||
        (spec.baseKind == SelectorBaseKind.RANDOM_TARGET && spec.explicitUnitRandom)

    if (useUnitsDirectly) {
        val matched = Groups.unit.toList().filter { matchesUnitFilters(it, spec, origin) }
        val finalUnits = applySortAndLimit(matched, spec, origin, maxLimit) { it.x to it.y }
        val base = if (spec.baseKind == SelectorBaseKind.RANDOM_TARGET) "随机单位" else "所有单位"
        return UnitSelection(finalUnits, buildSelectorLabel(base, spec), null)
    }

    // @a / @p / @r（玩家语义）映射为拥有有效单位的玩家单位；先按玩家条件筛，再按距离/随机排序取 limit
    if (spec.playerOnly == false) {
        val base = when (spec.baseKind) {
            SelectorBaseKind.ALL_PLAYERS -> "所有玩家附身单位"
            SelectorBaseKind.NEAREST_PLAYER -> "最近玩家"
            else -> "随机玩家"
        }
        return UnitSelection(emptyList(), buildSelectorLabel(base, spec), null)
    }

    val candidates = Groups.player.toList().mapNotNull { p ->
        val u = safePlayerUnit(p) ?: return@mapNotNull null
        if (!matchesPlayerFilters(p, spec, origin)) return@mapNotNull null
        p to u
    }
    val sorted = applySortAndLimit(candidates, spec, origin, maxLimit) { (_, u) -> u.x to u.y }
    val units = sorted.map { it.second }.distinctBy { it.id }
    val base = when (spec.baseKind) {
        SelectorBaseKind.ALL_PLAYERS -> "所有玩家附身单位"
        SelectorBaseKind.NEAREST_PLAYER -> "最近玩家单位"
        else -> "随机玩家单位"
    }
    val singlePlayer = if (sorted.size == 1 && (spec.baseKind == SelectorBaseKind.NEAREST_PLAYER || spec.baseKind == SelectorBaseKind.RANDOM_TARGET)) {
        sorted[0].first
    } else null
    return UnitSelection(units, buildSelectorLabel(base, spec), singlePlayer)
}

/**
 * 解析玩家选择器或单个在线玩家（保留无单位玩家，如观察者）：
 * - `@e` / `@t` / `@u` 默认拒绝，除非明确附带 `player=true`（只选取驾驶单位的玩家）；
 * - `@a` / `@p` / `@r` / `@s` 完整支持且保留无单位玩家。
 */
fun resolvePlayerSelection(
    input: String,
    executor: Player?,
    allowFuzzyPlayer: Boolean = true,
    allowMultiple: Boolean = true,
    maxLimit: Int = DEFAULT_MAX_SELECTOR_TARGETS,
): PlayerSelection? {
    val key = input.trim()
    if (key.isBlank()) return null

    if (!SelectorSyntax.isSelectorToken(key)) {
        val target = findOnlinePlayer(key, fuzzy = allowFuzzyPlayer) ?: return null
        return PlayerSelection(listOf(target), target.name, target)
    }

    val spec = parseSelectorSpec(key)
    validateGuardrails(spec, allowMultiple, maxLimit)
    if (spec.playerOnly == false) {
        throw SelectorSyntaxException("当前指令需要选择玩家，不能指定 player=false")
    }
    if (spec.baseKind == SelectorBaseKind.ENTITIES && spec.playerOnly != true) {
        throw SelectorSyntaxException("目标选择器 @${spec.rawTarget} 选择的是单位而非玩家；请选择玩家使用 @a[...] / @p / @r / @s（或加 player=true）")
    }

    val origin = needOriginForSpec(spec)?.let { resolveOriginCoords(executor, it) }

    if (spec.baseKind == SelectorBaseKind.SELF) {
        val exec = executor ?: throw SelectorSyntaxException("控制台没有执行者本身，无法使用 @s")
        val matched = if (matchesPlayerFilters(exec, spec, origin)) listOf(exec) else emptyList()
        return PlayerSelection(matched, buildSelectorLabel("自己", spec), exec)
    }

    if (spec.baseKind == SelectorBaseKind.ENTITIES) {
        // player=true 已校验：只取当前驾驶单位的玩家
        val matchedPlayers = Groups.unit.toList()
            .filter { matchesUnitFilters(it, spec, origin) }
            .mapNotNull { if (it.isPlayer) it.player else null }
            .distinctBy { it.uuid() }
        val finalPlayers = applySortAndLimit(matchedPlayers, spec, origin, maxLimit) { p ->
            val u = safePlayerUnit(p)
            if (u != null) u.x to u.y else p.x to p.y
        }
        return PlayerSelection(finalPlayers, buildSelectorLabel("驾驶单位的玩家", spec), finalPlayers.singleOrNull())
    }

    val matched = Groups.player.toList()
        .filter { matchesPlayerFilters(it, spec, origin) }
        .distinctBy { it.uuid() }
    val finalPlayers = applySortAndLimit(matched, spec, origin, maxLimit) { p ->
        val u = safePlayerUnit(p)
        if (u != null) u.x to u.y else p.x to p.y
    }
    val base = when (spec.baseKind) {
        SelectorBaseKind.ALL_PLAYERS -> "所有玩家"
        SelectorBaseKind.NEAREST_PLAYER -> "最近玩家"
        else -> "随机玩家"
    }
    return PlayerSelection(finalPlayers, buildSelectorLabel(base, spec), finalPlayers.singleOrNull())
}

/**
 * 解析单个坐标点（用于 `/spawn` 等可选坐标定位）：
 * 优先取匹配单位坐标；若仅匹配到无单位在线玩家（如 `@s` 观战），返回玩家当前坐标。
 */
fun resolveSelectorWorldPoint(input: String, executor: Player?): Pair<Pair<Float, Float>, String>? {
    val key = input.trim()
    if (key.isBlank()) return null

    if (!SelectorSyntax.isSelectorToken(key)) {
        val p = findOnlinePlayer(key, fuzzy = true) ?: return null
        val u = safePlayerUnit(p)
        val coords = if (u != null) u.x to u.y else p.x to p.y
        return coords to p.name
    }

    val spec = parseSelectorSpec(key)
    val useUnits = spec.baseKind == SelectorBaseKind.ENTITIES ||
        (spec.baseKind == SelectorBaseKind.RANDOM_TARGET && spec.explicitUnitRandom)
    if (useUnits) {
        val unitSel = resolveUnitSelection(key, executor, allowMultiple = true) ?: return null
        val first = unitSel.units.firstOrNull { it.isValid && !it.dead } ?: return null
        val suffix = if (unitSel.units.size > 1) "中的第一个单位" else ""
        return (first.x to first.y) to "${unitSel.label}$suffix"
    }

    val playerSel = resolvePlayerSelection(key, executor, allowMultiple = true) ?: return null
    val first = playerSel.players.firstOrNull() ?: return null
    val u = safePlayerUnit(first)
    val coords = if (u != null) u.x to u.y else first.x to first.y
    val suffix = if (playerSel.players.size > 1) "中的第一个玩家" else ""
    return coords to "${playerSel.label}$suffix"
}
