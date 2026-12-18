@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("wayzer/user/databaseFeatureSettings", "数据库业务功能开关")
@file:Depends("wayzer/user/trustLevel", "信任等级与4级权限")
@file:Depends("wayzer/user/seniorityLevel", "资历等级")
@file:Depends("coreMindustry/menu", "服务器功能设置菜单")
@file:Depends("wayzer/security/ipAccessGuard", "IP准入风控开关")

package wayzer.user

import arc.util.Scaling
import coreLibrary.lib.PermissionApi
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Action
import coreMindustry.lib.MenuV4Chip
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.UiContainerScope
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.divider
import coreMindustry.lib.emptyState
import coreMindustry.lib.filterChipBar
import coreMindustry.lib.pagerBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import coreMindustry.lib.responsiveModal
import kotlin.time.Duration.Companion.seconds
import wayzer.lib.DatabaseFeature
import wayzer.lib.DatabaseFeatureSettings
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.ServerFeatureSettings
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

name = "服务器功能设置"

private val KEY_MDC_MULTIPLIER = "serverFeatures.mdcSettlementMultiplier"
private val KEY_FORUM_ENABLED = "serverFeatures.forumEnabled"
private val KEY_REGISTER_ONLINE_REQUIREMENT = "serverFeatures.registrationOnlineRequirementEnabled"
private val KEY_REGISTER_ONLINE_REQUIREMENT_HOURS = "serverFeatures.registrationOnlineRequirementHours"
private val KEY_SOCIAL_ACTIONS_ENABLED = "serverFeatures.socialActionsEnabled"
private val KEY_DEFAULT_BOUND_LEVEL = "serverFeatures.defaultBoundTrustLevel"
private val KEY_DEFAULT_BOUND_LEVEL_SENIORITY_MIGRATED = "serverFeatures.defaultBoundLevelSeniorityMigrated"
private val LEGACY_TEST_MODE_KEY = "serverTestMode.enabled"
private val FEATURE_KEYS = listOf(
    KEY_MDC_MULTIPLIER,
    KEY_FORUM_ENABLED,
    KEY_REGISTER_ONLINE_REQUIREMENT,
    KEY_REGISTER_ONLINE_REQUIREMENT_HOURS,
    KEY_SOCIAL_ACTIONS_ENABLED,
    KEY_DEFAULT_BOUND_LEVEL,
    KEY_DEFAULT_BOUND_LEVEL_SENIORITY_MIGRATED,
    LEGACY_TEST_MODE_KEY,
)

/** 注册前在线时长（小时）显示文本；0 = 关闭。 */
private fun registrationHoursText(hours: Int): String =
    if (hours <= 0) "[yellow]关闭" else "[green]${hours}小时"

private val trustLevel = contextScript<TrustLevel>()
private val seniorityLevel = contextScript<SeniorityLevel>()
private val ipAccessGuard = contextScript<wayzer.security.IpAccessGuard>()

private data class FeatureSettingsLoadResult(
    val legacyTestModeWasEnabled: Boolean,
    val needsSeniorityMigration: Boolean,
)

private fun normalizeDefaultLevel(levelCode: String): String? = when (levelCode.trim().lowercase()) {
    "1" -> "1"
    "2" -> "2"
    "3" -> "3"
    else -> null
}

private fun defaultLevelOrder(levelCode: String): Int = when (normalizeDefaultLevel(levelCode)) {
    "1" -> 1
    "2" -> 2
    "3" -> 3
    else -> 1
}

private fun normalizeMultiplier(value: Double): Double {
    require(value.isFinite()) { "MDC结算倍率必须是有限数字" }
    return BigDecimal.valueOf(value.coerceIn(0.0, 20.0))
        .setScale(2, RoundingMode.HALF_UP)
        .toDouble()
}

private fun multiplierText(value: Double): String =
    BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

private class FeatureSettingsService : ServerFeatureSettings {
    @Volatile private var mdcMultiplier = 1.0
    @Volatile private var forum = true
    @Volatile private var registrationOnlineRequirementHours = 1
    @Volatile private var socialActions = true
    @Volatile private var defaultBoundLevel = "1"

    fun loadFromDatabase(): FeatureSettingsLoadResult {
        val values = MdtStorage.getSettings(FEATURE_KEYS)
        mdcMultiplier = values[KEY_MDC_MULTIPLIER]
            ?.toDoubleOrNull()
            ?.let(::normalizeMultiplier)
            ?: 1.0
        forum = values[KEY_FORUM_ENABLED]?.toBooleanStrictOrNull() ?: true
        // 新键优先；旧数据库只有布尔开关时迁移成 1/0 小时（false=关闭）。
        registrationOnlineRequirementHours = values[KEY_REGISTER_ONLINE_REQUIREMENT_HOURS]
            ?.toIntOrNull()
            ?.coerceIn(0, 72)
            ?: if (values[KEY_REGISTER_ONLINE_REQUIREMENT]?.toBooleanStrictOrNull() == false) 0 else 1
        socialActions = values[KEY_SOCIAL_ACTIONS_ENABLED]?.toBooleanStrictOrNull() ?: true
        defaultBoundLevel = values[KEY_DEFAULT_BOUND_LEVEL]
            ?.let(::normalizeDefaultLevel)
            ?: "1"

        val legacyWasEnabled = values[LEGACY_TEST_MODE_KEY]?.toBooleanStrictOrNull() == true
        val normalized = linkedMapOf<String, String?>(
            KEY_MDC_MULTIPLIER to multiplierText(mdcMultiplier),
            KEY_FORUM_ENABLED to forum.toString(),
            KEY_REGISTER_ONLINE_REQUIREMENT to (registrationOnlineRequirementHours > 0).toString(),
            KEY_REGISTER_ONLINE_REQUIREMENT_HOURS to registrationOnlineRequirementHours.toString(),
            KEY_SOCIAL_ACTIONS_ENABLED to socialActions.toString(),
            KEY_DEFAULT_BOUND_LEVEL to defaultBoundLevel,
            // 旧测试模式已彻底弃用；保留旧键并强制置 false，兼容旧数据库且阻止旧状态复活。
            LEGACY_TEST_MODE_KEY to "false",
        )
        if (normalized.any { (key, value) -> values[key] != value }) {
            MdtStorage.setSettings(normalized)
        }
        return FeatureSettingsLoadResult(
            legacyTestModeWasEnabled = legacyWasEnabled,
            needsSeniorityMigration = values[KEY_DEFAULT_BOUND_LEVEL_SENIORITY_MIGRATED]
                ?.toBooleanStrictOrNull() != true,
        )
    }

    override fun mdcSettlementMultiplier(): Double = mdcMultiplier
    override fun forumEnabled(): Boolean = forum
    override fun registrationOnlineRequirementEnabled(): Boolean = registrationOnlineRequirementHours > 0
    override fun socialActionsEnabled(): Boolean = socialActions
    override fun defaultBoundTrustLevelCode(): String = defaultBoundLevel

    /** 注册前在线时长（小时）；0=关闭。 */
    fun registrationOnlineRequirementHoursValue(): Int = registrationOnlineRequirementHours

    fun setRegistrationOnlineRequirementHours(hours: Int): Int {
        val fixed = hours.coerceIn(0, 72)
        MdtStorage.setSettings(
            mapOf(
                KEY_REGISTER_ONLINE_REQUIREMENT_HOURS to fixed.toString(),
                // 旧键保留同步，兼容仍读取布尔开关的旧逻辑/脚本。
                KEY_REGISTER_ONLINE_REQUIREMENT to (fixed > 0).toString(),
            )
        )
        registrationOnlineRequirementHours = fixed
        return fixed
    }

    override fun setMdcSettlementMultiplier(value: Double): Double {
        val fixed = normalizeMultiplier(value)
        MdtStorage.setSetting(KEY_MDC_MULTIPLIER, multiplierText(fixed))
        mdcMultiplier = fixed
        return fixed
    }

    override fun setForumEnabled(enabled: Boolean): Boolean {
        MdtStorage.setSetting(KEY_FORUM_ENABLED, enabled.toString())
        forum = enabled
        return enabled
    }

    override fun setRegistrationOnlineRequirementEnabled(enabled: Boolean): Boolean {
        // 开启时沿用原小时数（默认 1），关闭=0 小时。
        setRegistrationOnlineRequirementHours(if (enabled) registrationOnlineRequirementHours.coerceAtLeast(1) else 0)
        return enabled
    }

    override fun setSocialActionsEnabled(enabled: Boolean): Boolean {
        MdtStorage.setSetting(KEY_SOCIAL_ACTIONS_ENABLED, enabled.toString())
        socialActions = enabled
        return enabled
    }

    override fun setDefaultBoundTrustLevelCode(levelCode: String): MdtStorage.BoundTrustLevelUpgradeResult {
        val fixed = normalizeDefaultLevel(levelCode)
            ?: error("已绑定玩家默认等级只能是 1、2 或 3")
        val old = defaultBoundLevel
        if (fixed == old) return MdtStorage.BoundTrustLevelUpgradeResult(fixed)

        // 无论提高还是降低默认值，都确保现有账号至少达到“新的默认值”；存储层只抬升、不降级。
        val result = MdtStorage.setDefaultBoundPlayerLevelAndRaise(KEY_DEFAULT_BOUND_LEVEL, fixed)
        defaultBoundLevel = fixed
        return result
    }

    override fun statusText(): String = """
        |[cyan]结算MDC倍率：[white]×${multiplierText(mdcMultiplier)} [gray](范围0~20，仅4级可改)
        |[cyan]帖子系统：[white]${if (forum) "[green]开启" else "[red]关闭"}
        |[cyan]注册在线时长要求：[white]${registrationHoursText(registrationOnlineRequirementHours)} [gray](0=关闭，可在 /registerrequirement 修改)
        |[cyan]点赞/点踩/认可：[white]${if (socialActions) "[green]开启" else "[red]关闭"}
        |[cyan]已绑定玩家默认等级：[white]$defaultBoundLevel [gray](信任+资历，仅1~3，仅4级可改)
    """.trimMargin()
}

private val featureSettings = FeatureSettingsService()
private val databaseFeatureUpdateMutex = Mutex()

private fun databaseFeatures(): DatabaseFeatureSettings =
    DatabaseFeatureSettings.getOrNull() ?: error("数据库业务功能设置尚未就绪")

private fun canManageServerFeatures(player: Player?): Boolean =
    player == null || with(trustLevel) { isTrustAdmin(player) }

private data class OnlineLevelSnapshot(
    val trust: String,
    val seniority: String,
)

private fun currentOnlineLevelSnapshots(): Map<String, OnlineLevelSnapshot> =
    Groups.player.associate { online ->
        val uid = PlayerData[online].id
        uid to OnlineLevelSnapshot(
            trust = with(trustLevel) { getTrustLevelCode(uid, online) },
            seniority = with(seniorityLevel) { getSeniorityLevelCode(uid, online) },
        )
    }

private fun refreshPlayerLevelsAfterDefaultChange(oldOnlineLevels: Map<String, OnlineLevelSnapshot>) {
    // 清空当前进程内的信任/资历缓存即可；无需让存储层把生产库中可能很大的
    // 变更 UID 列表搬回游戏线程。在线玩家数量有界，只为实际发生显示变化的人发送事件。
    with(trustLevel) { clearTrustLevelCache() }
    with(seniorityLevel) { clearSeniorityLevelCache() }
    Groups.player.forEach { online ->
        val uid = PlayerData[online].id
        val old = oldOnlineLevels[uid] ?: return@forEach
        val newTrust = with(trustLevel) { getTrustLevelCode(uid, online) }
        val newSeniority = with(seniorityLevel) { getSeniorityLevelCode(uid, online) }
        if (old.trust != newTrust) with(trustLevel) { emitTrustLevelChanged(uid, old.trust, newTrust) }
        if (old.seniority != newSeniority) {
            with(seniorityLevel) { emitSeniorityLevelChanged(uid, old.seniority, newSeniority) }
        }
    }
}

private suspend fun changeDefaultBoundLevel(levelCode: String): MdtStorage.BoundTrustLevelUpgradeResult {
    val oldOnlineLevels = currentOnlineLevelSnapshots()
    val result = withContext(Dispatchers.IO) { featureSettings.setDefaultBoundTrustLevelCode(levelCode) }
    refreshPlayerLevelsAfterDefaultChange(oldOnlineLevels)
    return result
}

private fun defaultLevelChangeSummary(result: MdtStorage.BoundTrustLevelUpgradeResult): String =
    "扫描账号 ${result.scannedAccounts}；" +
            "信任资料新建 ${result.insertedProfiles}、提升 ${result.upgradedProfiles}；" +
            "资历资料新建 ${result.insertedSeniorityProfiles}、提升 ${result.upgradedSeniorityProfiles}。"

private val SFS_PAGE_SIZE = 10

private enum class FeatureCategory(val key: String, val label: String, val icon: String) {
    ALL("all", "全部", "menu"),
    CORE("core", "核心功能", "settings"),
    SECURITY("security", "风控准入", "lock"),
    DATABASE("database", "数据库业务", "list"),
}

private val featureCategoryChips = FeatureCategory.entries.map {
    MenuV4Chip(key = it.key, label = it.label, icon = it.icon)
}

private enum class FeatureBadgeTone {
    SUCCESS,
    WARNING,
    DANGER,
    ACCENT,
    MUTED,
}

private data class FeatureRowItem(
    val id: String,
    val category: FeatureCategory,
    val title: String,
    val subtitle: String,
    val statusText: String,
    val tone: FeatureBadgeTone,
    val onClick: suspend (MenuV4, Player) -> Unit,
)

private fun databaseFeatureDescription(feature: DatabaseFeature): String = when (feature) {
    DatabaseFeature.PlayTimeRecording -> "自动统计并累计玩家服务器在线时长"
    DatabaseFeature.Achievement -> "玩家成就检测、解锁与进度持久化"
    DatabaseFeature.Wiki -> "服务器内置百科词条查阅与编辑"
    DatabaseFeature.MdcTransferAndRedPacket -> "玩家间 MDC 转账与红包收发功能"
    DatabaseFeature.RecentPlayerRecording -> "记录最近离线玩家信息供离线管理查询"
    DatabaseFeature.TrustPromotion -> "按活跃与条件自动检测信任等级升降"
    DatabaseFeature.SeniorityPromotion -> "按在线与绑定情况自动检测资历等级晋升"
    DatabaseFeature.Leaderboard -> "全服玩家数据排行榜统计与展示"
    DatabaseFeature.PlayerProfileStats -> "玩家信息面板中的数据库战绩与统计展示"
    DatabaseFeature.Mail -> "游戏内邮件发送、领取与登录补发功能"
    DatabaseFeature.SignIn -> "每日签到（稳妥/赌狗/久留美）与3++/4级每周工资"
    DatabaseFeature.StockMarket -> "社区模拟盘（非盈利纯虚构娱乐积分，已登录即可，需 18+ 授权协议；4页签原生看盘、AI五档订阅、现货与双向倍率单，停用进入退场态）"
}

private suspend fun confirmDefaultLevelChange(player: Player, levelCode: String): Boolean {
    val old = featureSettings.defaultBoundTrustLevelCode()
    val msg = buildString {
        append("[yellow]已绑定玩家默认等级：[white]").append(old).append("[yellow] → [gold]").append(levelCode)
        append("\n\n")
        if (defaultLevelOrder(levelCode) > defaultLevelOrder(old)) {
            append("[red]提高默认等级会在单个数据库事务中扫描所有账号，并把低于新值的信任等级和资历等级一同提升到 ")
            append(levelCode)
            append(" 级。")
        } else {
            append("[lightgray]降低默认等级不会批量降级现有玩家；仍会把极少数低于新值的信任/资历资料抬到新默认等级。")
        }
        append("\n[lightgray]信任 3+、3++、4 级不会由此功能授予；资历 4 级也不会自动授予。")
    }
    return MenuV4.confirm(
        player = player,
        title = "确认修改默认等级",
        message = msg,
        confirmText = MenuV4Theme.tint(MenuV4Theme.DANGER, "确认修改"),
        cancelText = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
        confirmIcon = "ok",
        timeout = 60.seconds,
    )
}

private suspend fun openMdcMultiplierModal(player: Player) {
    val current = featureSettings.mdcSettlementMultiplier()
    val presets = listOf(0.0, 1.0, 1.5, 2.0)
    MenuV4.openModal(
        player = player,
        title = "修改结算MDC倍率",
        timeout = 90.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("sfs_mdc_submit") { res ->
                val input = res.string("sfs_mdc_input")?.trim()
                val value = input?.toDoubleOrNull()
                if (value == null || !value.isFinite() || value !in 0.0..20.0) {
                    MenuV4Toast.info(player, "[red]倍率格式错误，需要 0~20 之间的数字。", 3f)
                    return@action
                }
                val fixed = updateMdcMultiplier(value, player.name)
                MenuV4Toast.info(player, "[gold]结算MDC倍率已设为 ×${multiplierText(fixed)}", 3f)
                selfModal.close()
            }
            val presetActs = presets.mapIndexed { idx, preset ->
                action("sfs_mdc_preset_$idx") {
                    val fixed = updateMdcMultiplier(preset, player.name)
                    MenuV4Toast.info(player, "[gold]结算MDC倍率已设为 ×${multiplierText(fixed)}", 3f)
                    selfModal.close()
                }
            }
            val cancelAct = action("sfs_mdc_cancel") { selfModal.close() }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                margin = 14f,
            ) {
                label(
                    text = MenuV4Theme.tint(
                        MenuV4Theme.TEXT_SECONDARY,
                        "请输入 0~20 之间的倍率（最多保留两位小数）。\n0 表示本局结算不发放 MDC；管理员技能的本局翻倍会在此倍率上继续 ×2。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                field(
                    id = "sfs_mdc_input",
                    text = multiplierText(current),
                    hint = "输入 0~20 数字（回车保存）...",
                    maxLength = 8,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "快捷预设"),
                    align = "left",
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(cell = { growX(); padBottom(6f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                    presets.forEachIndexed { idx, preset ->
                        if (idx > 0 && idx % 2 == 0) row()
                        val text = when (preset) {
                            0.0 -> "×0 (暂停发放)"
                            1.0 -> "×1 (默认)"
                            else -> "×${multiplierText(preset)}"
                        }
                        button(
                            text = text,
                            style = "flatBordert",
                            checked = current == preset,
                            action = presetActs[idx],
                        )
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "确认保存"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "defaultt",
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

private suspend fun openRegistrationHoursModal(player: Player) {
    val current = featureSettings.registrationOnlineRequirementHoursValue()
    val presets = listOf(0, 1, 5, 10)
    MenuV4.openModal(
        player = player,
        title = "修改注册在线时长要求",
        timeout = 90.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val selfModal = this@openModal
            val submitAct = action("sfs_reg_submit") { res ->
                val raw = res.string("sfs_reg_input")?.trim()
                val hours = raw?.toIntOrNull()
                if (hours == null || hours !in 0..72) {
                    MenuV4Toast.info(player, "[red]请输入 0~72 之间的整数小时数。", 3f)
                    return@action
                }
                updateRegistrationRequirementHours(hours, player.name)
                val toastLabel = if (hours <= 0) "关闭" else "${hours}小时"
                MenuV4Toast.info(player, "[green]注册在线时长要求已设为 $toastLabel", 3f)
                selfModal.close()
            }
            val presetActs = presets.mapIndexed { idx, hours ->
                action("sfs_reg_preset_$idx") {
                    updateRegistrationRequirementHours(hours, player.name)
                    val toastLabel = if (hours <= 0) "关闭" else "${hours}小时"
                    MenuV4Toast.info(player, "[green]注册在线时长要求已设为 $toastLabel", 3f)
                    selfModal.close()
                }
            }
            val cancelAct = action("sfs_reg_cancel") { selfModal.close() }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                margin = 14f,
            ) {
                label(
                    text = MenuV4Theme.tint(
                        MenuV4Theme.TEXT_SECONDARY,
                        "设置新玩家注册/绑定账号前需累计的服务器在线时长（0~72 小时，0 表示关闭限制）。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                field(
                    id = "sfs_reg_input",
                    text = current.toString(),
                    hint = "输入 0~72 整数小时（回车保存）...",
                    maxLength = 4,
                    style = "defaultField",
                    onEnter = submitAct,
                    cell = { growX(); height(MenuV4Theme.FIELD_HEIGHT); padBottom(10f) },
                )
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "快捷预设"),
                    align = "left",
                    cell = { growX(); padBottom(4f) },
                )
                row()
                table(cell = { growX(); padBottom(6f) }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_COMPACT); pad(3f); uniformX(); growX() }
                    presets.forEachIndexed { idx, hours ->
                        if (idx > 0 && idx % 2 == 0) row()
                        val text = if (hours <= 0) "关闭 (0小时)" else if (hours == 1) "1小时 (默认)" else "${hours}小时"
                        button(
                            text = text,
                            style = "flatBordert",
                            checked = current == hours,
                            action = presetActs[idx],
                        )
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()
                table(cell = { growX() }) {
                    defaults { height(MenuV4Theme.ROW_HEIGHT_ACTION); pad(4f); uniformX(); growX() }
                    iconTextButton(
                        text = MenuV4Theme.tint(MenuV4Theme.ACCENT, "确认保存"),
                        icon = "ok",
                        iconSize = 18f,
                        iconGap = 8f,
                        iconColor = MenuV4Theme.ACCENT,
                        style = "defaultt",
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

private suspend fun openDefaultBoundLevelModal(player: Player): String? {
    val current = featureSettings.defaultBoundTrustLevelCode()
    val levels = listOf("1", "2", "3")
    var chosen: String? = null
    MenuV4.openModal(
        player = player,
        title = "修改已绑定玩家默认等级",
        timeout = 90.seconds,
        layer = MenuV4Layer.MODAL,
    ) {
        ui {
            val selfModal = this@openModal
            val levelActs = levels.map { lvl ->
                action("sfs_lvl_pick_$lvl") {
                    if (lvl == current) {
                        MenuV4Toast.info(player, "[yellow]当前默认等级已经是 ${lvl}级", 2.5f)
                        return@action
                    }
                    chosen = lvl
                    selfModal.close()
                }
            }
            val cancelAct = action("sfs_lvl_cancel") { selfModal.close() }

            responsiveModal(
                desktopWidth = MenuV4Theme.WIDTH_MODAL,
                compactWidth = MenuV4Theme.WIDTH_MODAL_COMPACT,
                breakpoint = MenuV4Theme.BP_COMPACT_MODAL,
                margin = 14f,
            ) {
                label(
                    text = MenuV4Theme.tint(
                        MenuV4Theme.TEXT_SECONDARY,
                        "选择已绑定玩家的默认信任与资历等级（1、2 或 3）。\n提高默认值会批量提升低于新值的账号；降低不会批量降级任何现有玩家。",
                    ),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padBottom(10f) },
                )
                row()
                levels.forEachIndexed { idx, lvl ->
                    if (idx > 0) row()
                    val isCurrent = lvl == current
                    val barColor = if (isCurrent) MenuV4Theme.ACCENT else MenuV4Theme.DIVIDER_SUBTLE
                    buttonTable(
                        style = "flatBordert",
                        margin = 0f,
                        disabled = isCurrent,
                        action = levelActs[idx],
                        cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT_COMPACT); padBottom(4f) },
                    ) {
                        image(
                            region = "whiteui",
                            width = 3f,
                            scaling = Scaling.stretch,
                            color = barColor,
                            cell = { fillY() },
                        )
                        table(align = "left", cell = { growX(); pad(8f, 10f); align("left") }) {
                            label(
                                text = if (isCurrent) "[gold]${lvl} 级（当前）" else "[white]设置为 ${lvl} 级",
                                align = "left",
                                cell = { growX() },
                            )
                        }
                    }
                }
                row()
                divider(color = MenuV4Theme.DIVIDER_SUBTLE, height = 1f, padV = 4f)
                row()
                iconTextButton(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, "取消"),
                    icon = "cancel",
                    iconSize = 18f,
                    iconGap = 8f,
                    iconColor = MenuV4Theme.TEXT_SECONDARY,
                    style = "flatBordert",
                    action = cancelAct,
                    cell = { growX(); height(MenuV4Theme.ROW_HEIGHT_ACTION) },
                )
            }
        }
    }
    return chosen
}

private fun buildFeatureRows(): List<FeatureRowItem> {
    val ipAccessOn = with(ipAccessGuard) { isIpAccessGuardEnabled() }
    val ipAccessMode = with(ipAccessGuard) { currentIpAccessGuardMode() }
    val dbSettings = databaseFeatures()
    val mdcMult = featureSettings.mdcSettlementMultiplier()
    val forumOn = featureSettings.forumEnabled()
    val regHours = featureSettings.registrationOnlineRequirementHoursValue()
    val socialOn = featureSettings.socialActionsEnabled()
    val defaultLevel = featureSettings.defaultBoundTrustLevelCode()
    val dbMasterOn = dbSettings.masterEnabled()

    val rows = mutableListOf<FeatureRowItem>()
    rows += FeatureRowItem(
        id = "mdc_mult",
        category = FeatureCategory.CORE,
        title = "结算 MDC 倍率",
        subtitle = "对局结算发放 MDC 的全局倍率（0~20，0=暂停发放，点击编辑）",
        statusText = "×${multiplierText(mdcMult)}",
        tone = if (mdcMult > 0.0) FeatureBadgeTone.ACCENT else FeatureBadgeTone.WARNING,
        onClick = { menu, p ->
            openMdcMultiplierModal(p)
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "forum_enabled",
        category = FeatureCategory.CORE,
        title = "帖子系统",
        subtitle = "控制玩家论坛发帖、浏览与帖子互动功能",
        statusText = if (forumOn) "已开启" else "已关闭",
        tone = if (forumOn) FeatureBadgeTone.SUCCESS else FeatureBadgeTone.DANGER,
        onClick = { menu, p ->
            val next = !featureSettings.forumEnabled()
            updateForumEnabled(next, p.name)
            MenuV4Toast.info(p, "[yellow]帖子系统已${if (next) "[green]开启" else "[red]关闭"}", 2.5f)
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "reg_hours",
        category = FeatureCategory.CORE,
        title = "注册在线时长要求",
        subtitle = "新玩家注册/绑定账号前需累计的服务器在线时长（0~72 小时，点击修改）",
        statusText = if (regHours <= 0) "已关闭 (0h)" else "${regHours}小时",
        tone = if (regHours > 0) FeatureBadgeTone.SUCCESS else FeatureBadgeTone.WARNING,
        onClick = { menu, p ->
            openRegistrationHoursModal(p)
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "social_actions",
        category = FeatureCategory.CORE,
        title = "点赞 / 点踩 / 认可",
        subtitle = "控制玩家个人主页与帖子中的点赞、点踩及认可互动",
        statusText = if (socialOn) "已开启" else "已关闭",
        tone = if (socialOn) FeatureBadgeTone.SUCCESS else FeatureBadgeTone.DANGER,
        onClick = { menu, p ->
            val next = !featureSettings.socialActionsEnabled()
            updateSocialActions(next, p.name)
            MenuV4Toast.info(p, "[yellow]点赞/点踩/认可已${if (next) "[green]开启" else "[red]关闭"}", 2.5f)
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "default_level",
        category = FeatureCategory.CORE,
        title = "已绑定玩家默认等级",
        subtitle = "已绑定玩家默认信任与资历等级（1~3级，只升不降，点击修改）",
        statusText = "${defaultLevel}级",
        tone = FeatureBadgeTone.ACCENT,
        onClick = { menu, p ->
            val chosen = openDefaultBoundLevelModal(p)
            if (chosen != null && chosen != featureSettings.defaultBoundTrustLevelCode()) {
                if (confirmDefaultLevelChange(p, chosen)) {
                    val result = updateDefaultBoundLevel(chosen, p.name)
                    if (result != null) {
                        MenuV4Toast.info(p, "[gold]已绑定玩家默认等级已设为 ${result.levelCode}级", 3f)
                    }
                }
            }
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "ip_guard",
        category = FeatureCategory.SECURITY,
        title = "IP 准入风控",
        subtitle = "拦截机房 / VPN / Tor 等高风险代理 IP 进服",
        statusText = if (ipAccessOn) "已开启" else "已关闭",
        tone = if (ipAccessOn) FeatureBadgeTone.SUCCESS else FeatureBadgeTone.DANGER,
        onClick = { menu, p ->
            val cur = with(ipAccessGuard) { isIpAccessGuardEnabled() }
            val next = with(ipAccessGuard) { setIpAccessGuardEnabled(!cur, p.name) }
            broadcast("[yellow]IP准入风控（机房/VPN/Tor拦截）已由 [white]${p.name}[yellow] ${if (next) "[green]开启" else "[red]关闭"}".with())
            MenuV4Toast.info(p, "[yellow]IP准入风控已${if (next) "[green]开启" else "[red]关闭"}", 2.5f)
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "ip_mode",
        category = FeatureCategory.SECURITY,
        title = "IP 准入策略",
        subtitle = "命中高风险 IP 时的处置方式：拒绝入服 (reject) 或仅记录 (log)",
        statusText = if (ipAccessMode == "reject") "拒绝入服" else "仅记录(log)",
        tone = if (ipAccessMode == "reject") FeatureBadgeTone.SUCCESS else FeatureBadgeTone.WARNING,
        onClick = { menu, p ->
            val curMode = with(ipAccessGuard) { currentIpAccessGuardMode() }
            val next = with(ipAccessGuard) { setIpAccessGuardMode(if (curMode == "reject") "log" else "reject", p.name) }
            broadcast("[yellow]IP准入风控策略已由 [white]${p.name}[yellow] 切换为 [white]${if (next == "reject") "reject(拒绝入服)" else "log(仅记录)"}".with())
            MenuV4Toast.info(p, "[yellow]IP准入策略已切换为 ${if (next == "reject") "拒绝入服" else "仅记录(log)"}", 2.5f)
            if (!menu.isClosed) menu.refresh()
        },
    )
    rows += FeatureRowItem(
        id = "db_master",
        category = FeatureCategory.DATABASE,
        title = "数据库业务总开关",
        subtitle = "关闭时仅暂停下列 ${DatabaseFeature.entries.size} 项业务功能，不影响账号、权限、封禁与风控",
        statusText = if (dbMasterOn) "已开启" else "已关闭",
        tone = if (dbMasterOn) FeatureBadgeTone.SUCCESS else FeatureBadgeTone.DANGER,
        onClick = { menu, p ->
            val next = !databaseFeatures().masterEnabled()
            updateDatabaseBusinessMaster(next, p.name)
            MenuV4Toast.info(p, "[yellow]数据库业务总开关已${if (next) "[green]开启" else "[red]关闭"}", 2.5f)
            if (!menu.isClosed) menu.refresh()
        },
    )
    DatabaseFeature.entries.forEach { feature ->
        val effective = dbSettings.enabled(feature)
        val configured = dbSettings.configuredEnabled(feature)
        val (statusLabel, badgeTone) = when {
            effective -> "已开启" to FeatureBadgeTone.SUCCESS
            !dbMasterOn && configured -> "总开关暂停" to FeatureBadgeTone.WARNING
            else -> "已关闭" to FeatureBadgeTone.DANGER
        }
        rows += FeatureRowItem(
            id = "db_${feature.code}",
            category = FeatureCategory.DATABASE,
            title = feature.displayName,
            subtitle = databaseFeatureDescription(feature),
            statusText = statusLabel,
            tone = badgeTone,
            onClick = { menu, p ->
                val next = !databaseFeatures().configuredEnabled(feature)
                updateDatabaseFeature(feature, next, p.name)
                MenuV4Toast.info(p, "[yellow]${feature.displayName}已${if (next) "[green]开启" else "[red]关闭"}", 2.5f)
                if (!menu.isClosed) menu.refresh()
            },
        )
    }
    return rows
}

private fun UiContainerScope.renderFeatureRow(
    item: FeatureRowItem,
    rowAction: MenuV4Action,
) {
    val (accentColor, pillBg, textColor) = when (item.tone) {
        FeatureBadgeTone.SUCCESS -> Triple(MenuV4Theme.SUCCESS, "#163022e0", MenuV4Theme.SUCCESS)
        FeatureBadgeTone.WARNING -> Triple(MenuV4Theme.WARNING, MenuV4Theme.PILL_ACCENT_BG, MenuV4Theme.WARNING)
        FeatureBadgeTone.DANGER -> Triple(MenuV4Theme.DANGER, MenuV4Theme.SURFACE_ALERT_BG, MenuV4Theme.DANGER)
        FeatureBadgeTone.ACCENT -> Triple(MenuV4Theme.ACCENT, MenuV4Theme.PILL_ACCENT_BG, MenuV4Theme.ACCENT)
        FeatureBadgeTone.MUTED -> Triple(MenuV4Theme.TEXT_MUTED, MenuV4Theme.PILL_MUTED_BG, MenuV4Theme.TEXT_MUTED)
    }
    buttonTable(
        style = "flatBordert",
        margin = 0f,
        action = rowAction,
        cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
    ) {
        image(
            region = "whiteui",
            width = 3f,
            scaling = Scaling.stretch,
            color = accentColor,
            cell = { fillY() },
        )
        table(align = "left", cell = { growX(); pad(8f, 10f); align("left") }) {
            table(align = "left", cell = { growX(); align("left") }) {
                label(
                    text = item.title,
                    align = "left",
                    wrap = true,
                    cell = { growX() },
                )
                row()
                label(
                    text = MenuV4Theme.tint(MenuV4Theme.TEXT_SECONDARY, item.subtitle),
                    align = "left",
                    wrap = true,
                    cell = { growX(); padTop(2f) },
                )
            }
            pillTag(
                text = MenuV4Theme.tint(textColor, item.statusText),
                bgColor = pillBg,
                accentBarColor = accentColor,
                padH = 8f,
                padV = 3f,
                cell = { padLeft(10f); align("right") },
            )
        }
    }
}

private suspend fun openServerFeatureMenu(
    player: Player,
    initialCategory: String = FeatureCategory.ALL.key,
) {
    if (!canManageServerFeatures(player)) {
        player.sendMessage("[red]权限不足：只有已登录的4级玩家可以打开服务器功能设置。")
        return
    }
    MenuV4.open(
        player = player,
        title = "服务器功能设置",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        var selectedCategory by state(initialCategory, keyPrefix = "sfsCat")
        var currentPage by state(1, keyPrefix = "sfsPage")

        ui {
            val selfMenu = this@open
            val refreshAct = action("sfs_refresh") {
                if (!canManageServerFeatures(player)) {
                    MenuV4Toast.info(player, "[red]权限不足：只有已登录的4级玩家可以打开服务器功能设置。", 3f)
                    selfMenu.close()
                    return@action
                }
                if (!selfMenu.isClosed) selfMenu.refresh()
            }

            val ipAccessOn = with(ipAccessGuard) { isIpAccessGuardEnabled() }
            val ipAccessMode = with(ipAccessGuard) { currentIpAccessGuardMode() }
            val dbSettings = databaseFeatures()
            val dbMasterOn = dbSettings.masterEnabled()
            val dbActiveCount = DatabaseFeature.entries.count { dbSettings.enabled(it) }
            val dbTotalCount = DatabaseFeature.entries.size

            table(
                align = "top",
                cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) },
            ) {
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar("服务器功能设置")
                    row()
                }
                table(cell = { growX(); padBottom(4f) }) {
                    image(
                        region = "whiteui",
                        height = 3f,
                        scaling = Scaling.stretch,
                        color = MenuV4Theme.ACCENT,
                        cell = { growX(); height(3f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX() }) {
                        table(align = "left", cell = { growX(); align("left") }) {
                            wrapGrid(align = "left", cell = { growX() }) {
                                defaults { pad(2f) }
                                pillTag(
                                    text = MenuV4Theme.tint(
                                        MenuV4Theme.ACCENT,
                                        "MDC ×${multiplierText(featureSettings.mdcSettlementMultiplier())}",
                                    ),
                                    bgColor = MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = MenuV4Theme.ACCENT,
                                )
                                pillTag(
                                    text = MenuV4Theme.tint(
                                        if (ipAccessOn) MenuV4Theme.SUCCESS else MenuV4Theme.DANGER,
                                        if (ipAccessOn) "IP风控:${ipAccessMode}" else "IP风控:关闭",
                                    ),
                                    bgColor = if (ipAccessOn) "#163022e0" else MenuV4Theme.SURFACE_ALERT_BG,
                                    accentBarColor = if (ipAccessOn) MenuV4Theme.SUCCESS else MenuV4Theme.DANGER,
                                )
                                pillTag(
                                    text = MenuV4Theme.tint(
                                        if (dbMasterOn) MenuV4Theme.INFO else MenuV4Theme.WARNING,
                                        if (dbMasterOn) "DB业务 ${dbActiveCount}/${dbTotalCount}" else "DB总开关暂停",
                                    ),
                                    bgColor = if (dbMasterOn) MenuV4Theme.PILL_INFO_BG else MenuV4Theme.PILL_ACCENT_BG,
                                    accentBarColor = if (dbMasterOn) MenuV4Theme.INFO else MenuV4Theme.WARNING,
                                )
                            }
                            row()
                            label(
                                text = MenuV4Theme.tint(
                                    MenuV4Theme.TEXT_SECONDARY,
                                    "点击条目切换开关或编辑参数；子开关存 MdtSettings，数据库总开关存 ScriptAgent 配置。",
                                ),
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(5f) },
                            )
                        }
                        imageButton(
                            icon = "refresh",
                            style = "clearNonei",
                            iconSize = 20f,
                            iconColor = MenuV4Theme.INFO,
                            action = refreshAct,
                            cell = { size(38f); padLeft(6f); align("right") },
                        )
                    }
                }
                row()
                filterChipBar(
                    chips = featureCategoryChips,
                    selectedKeys = setOf(selectedCategory),
                    group = "sfsCategoryGroup",
                    idPrefix = "sfs_cat_",
                    style = "flatTogglet",
                    chipHeight = MenuV4Theme.CHIP_HEIGHT,
                    onSelect = { key, _ ->
                        if (key != selectedCategory) {
                            selectedCategory = key
                            currentPage = 1
                            if (!selfMenu.isClosed) selfMenu.updateRegion("sfsBody")
                        }
                    },
                    cell = { growX(); padBottom(3f) },
                )
                row()
                divider(color = MenuV4Theme.ACCENT, height = 2f, padV = 1f)
            }

            row()

            region(
                id = "sfsBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f) },
            ) {
                val allRows = buildFeatureRows()
                val filteredRows = if (selectedCategory == FeatureCategory.ALL.key) {
                    allRows
                } else {
                    allRows.filter { it.category.key == selectedCategory }
                }
                val totalPages = maxOf(1, (filteredRows.size + SFS_PAGE_SIZE - 1) / SFS_PAGE_SIZE)
                val curPage = currentPage.coerceIn(1, totalPages)
                currentPage = curPage
                val start = (curPage - 1) * SFS_PAGE_SIZE
                val pageItems = filteredRows.drop(start).take(SFS_PAGE_SIZE)

                val rowActions = pageItems.map { item ->
                    action("sfs_row_${item.id}") {
                        if (!canManageServerFeatures(player)) {
                            MenuV4Toast.info(player, "[red]权限不足：只有已登录的4级玩家可以修改服务器功能设置。", 3f)
                            selfMenu.close()
                            return@action
                        }
                        item.onClick(selfMenu, player)
                    }
                }
                val prevPageAct = action("sfs_page_prev") {
                    if (curPage > 1) {
                        currentPage = curPage - 1
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sfsBody")
                    }
                }
                val nextPageAct = action("sfs_page_next") {
                    if (curPage < totalPages) {
                        currentPage = curPage + 1
                        if (!selfMenu.isClosed) selfMenu.updateRegion("sfsBody")
                    }
                }
                val resetCatAct = action("sfs_reset_cat") {
                    selectedCategory = FeatureCategory.ALL.key
                    currentPage = 1
                    if (!selfMenu.isClosed) selfMenu.refresh()
                }

                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(
                        desktopWidth = 780f,
                        mediumWidth = null,
                        compactWidth = 420f,
                        desktopBp = 820,
                    ) { _ ->
                        if (pageItems.isEmpty()) {
                            emptyState(
                                message = "[yellow]当前分类暂无功能项",
                                icon = "infoCircle",
                                actionText = "查看全部",
                                onAction = resetCatAct,
                            )
                        } else {
                            pageItems.forEachIndexed { idx, item ->
                                if (idx > 0) row()
                                renderFeatureRow(item, rowActions[idx])
                            }
                        }
                    }
                }

                if (totalPages > 1) {
                    row()
                    pagerBar(
                        page = curPage,
                        totalPages = totalPages,
                        onPrev = prevPageAct,
                        onNext = nextPageAct,
                        extraText = "共 ${filteredRows.size} 项",
                        cell = { growX(); padTop(4f); padBottom(4f) },
                    )
                }
            }
        }
    }
}

private suspend fun openDatabaseFeatureMenu(player: Player) {
    if (!canManageServerFeatures(player)) {
        player.sendMessage("[red]权限不足：只有已登录的4级玩家可以管理数据库业务功能。")
        return
    }
    openServerFeatureMenu(player, initialCategory = FeatureCategory.DATABASE.key)
}

private fun parseFeatureToggle(text: String?): Boolean? = when (text?.trim()?.lowercase()) {
    "on", "true", "1", "open", "enable", "开启", "开" -> true
    "off", "false", "0", "close", "disable", "关闭", "关" -> false
    else -> null
}

private fun featureOperator(player: Player?): String = player?.name ?: "控制台"

private suspend fun updateMdcMultiplier(value: Double, operator: String): Double {
    val fixed = withContext(Dispatchers.IO) { featureSettings.setMdcSettlementMultiplier(value) }
    broadcast("[yellow]服务器结算MDC倍率已由 [white]$operator[yellow] 修改为 [gold]×${multiplierText(fixed)}".with())
    return fixed
}

private suspend fun updateForumEnabled(enabled: Boolean, operator: String) {
    withContext(Dispatchers.IO) { featureSettings.setForumEnabled(enabled) }
    broadcast("[yellow]帖子系统已由 [white]$operator[yellow] ${if (enabled) "[green]开启" else "[red]关闭"}".with())
}

private suspend fun updateRegistrationRequirementHours(hours: Int, operator: String) {
    val fixed = withContext(Dispatchers.IO) { featureSettings.setRegistrationOnlineRequirementHours(hours) }
    broadcast("[yellow]注册在线时长要求已由 [white]$operator[yellow] 修改为 [white]${registrationHoursText(fixed)}".with())
}

private suspend fun updateSocialActions(enabled: Boolean, operator: String) {
    withContext(Dispatchers.IO) { featureSettings.setSocialActionsEnabled(enabled) }
    broadcast("[yellow]点赞/点踩/认可功能已由 [white]$operator[yellow] ${if (enabled) "[green]开启" else "[red]关闭"}".with())
}

private suspend fun updateDefaultBoundLevel(level: String, operator: String): MdtStorage.BoundTrustLevelUpgradeResult? {
    if (level == featureSettings.defaultBoundTrustLevelCode()) return null
    val result = changeDefaultBoundLevel(level)
    broadcast(
        ("[yellow]已绑定玩家默认信任/资历等级已由 [white]$operator[yellow] 修改为 [gold]${result.levelCode}级[yellow]；" +
                defaultLevelChangeSummary(result)).with()
    )
    return result
}

private suspend fun updateDatabaseBusinessMaster(enabled: Boolean, operator: String) {
    databaseFeatureUpdateMutex.withLock {
        databaseFeatures().setMasterEnabled(enabled)
    }
    broadcast(
        "[yellow]数据库业务功能总开关已由 [white]$operator[yellow] ${if (enabled) "[green]开启" else "[red]关闭"}".with()
    )
}

private suspend fun updateDatabaseFeature(feature: DatabaseFeature, enabled: Boolean, operator: String) {
    databaseFeatureUpdateMutex.withLock {
        withContext(Dispatchers.IO) { databaseFeatures().setConfiguredEnabled(feature, enabled) }
    }
    broadcast(
        "[yellow]${feature.displayName}已由 [white]$operator[yellow] ${if (enabled) "[green]开启" else "[red]关闭"}".with()
    )
}

private fun databaseFeatureStatusReply(feature: DatabaseFeature): String {
    val settings = databaseFeatures()
    val configured = if (settings.configuredEnabled(feature)) "开启" else "关闭"
    val effective = if (settings.enabled(feature)) "[green]开启" else "[red]关闭"
    val masterSuffix = if (!settings.masterEnabled() && settings.configuredEnabled(feature)) {
        "[gray]（子开关为$configured，当前被总开关暂停）"
    } else "[gray]（子开关为$configured）"
    return "[cyan]${feature.displayName}：[white]$effective$masterSuffix"
}

onEnable {
    ServerFeatureSettings.provide(this, featureSettings)
    launch(Dispatchers.IO) {
        val loaded = runCatching { featureSettings.loadFromDatabase() }
        loaded.onFailure { error ->
            logger.warning("服务器功能设置读取失败，暂用安全默认值：${error.message}")
        }
        loaded.getOrNull()?.let { result ->
            if (result.legacyTestModeWasEnabled) {
                logger.warning("旧服务器测试模式数据库开关曾为开启，现已强制写为 false；旧临时测试文件不会自动删除，只会被忽略。")
            }
            if (result.needsSeniorityMigration) {
                val oldOnlineLevels = withContext(Dispatchers.game) { currentOnlineLevelSnapshots() }
                runCatching {
                    val migrated = MdtStorage.setDefaultBoundPlayerLevelAndRaise(
                        KEY_DEFAULT_BOUND_LEVEL,
                        featureSettings.defaultBoundTrustLevelCode(),
                    )
                    MdtStorage.setSetting(KEY_DEFAULT_BOUND_LEVEL_SENIORITY_MIGRATED, "true")
                    withContext(Dispatchers.game) { refreshPlayerLevelsAfterDefaultChange(oldOnlineLevels) }
                    migrated
                }.onSuccess { migrated ->
                    logger.info("已完成旧数据库的默认绑定等级→资历等级一次性兼容迁移：${defaultLevelChangeSummary(migrated)}")
                }.onFailure { error ->
                    logger.warning("默认绑定等级的资历兼容迁移失败，未写入完成标记，下次启动会重试：${error.message}")
                }
            }
            logger.info("服务器功能设置已加载：${featureSettings.statusText().replace('\n', ' ')}")
        }
    }
}

command("serverfeatures", "管理指令：查看服务器功能总览/菜单") {
    aliases = listOf("features", "serverconfig", "服务器功能", "功能设置")
    usage = "[status|menu|database]；修改请优先使用各独立管理根指令"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) {
            returnReply("[red]权限不足：只有已登录的4级玩家或控制台可以修改服务器功能设置。".with())
        }
        val operator = featureOperator(player)
        when (arg.firstOrNull()?.lowercase()) {
            null, "menu", "菜单" -> {
                val p = player ?: returnReply((featureSettings.statusText() + "\n" + databaseFeatures().statusText()).with())
                openServerFeatureMenu(p)
            }
            "status", "状态" -> reply((featureSettings.statusText() + "\n" + databaseFeatures().statusText()).with())
            "database", "db", "数据库", "数据库功能" -> {
                val p = player ?: returnReply(databaseFeatures().statusText().with())
                openDatabaseFeatureMenu(p)
            }
            // 保留旧子指令，避免旧运维脚本立即失效；新建独立根指令便于 /help 搜索和自动补全。
            "mdc", "multiplier", "倍率", "结算倍率" -> {
                val value = arg.getOrNull(1)?.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..20.0 }
                    ?: returnReply("[red]用法：/mdcmultiplier <0~20>".with())
                updateMdcMultiplier(value, operator)
            }
            "forum", "post", "帖子" -> {
                val enabled = parseFeatureToggle(arg.getOrNull(1))
                    ?: returnReply("[red]用法：/forumtoggle <on|off>".with())
                updateForumEnabled(enabled, operator)
            }
            "registertime", "register", "注册时长", "注册要求" -> {
                val raw = arg.getOrNull(1)?.trim()?.lowercase()
                val hours = when (raw) {
                    "off", "关", "关闭" -> 0
                    "on", "开", "开启" -> featureSettings.registrationOnlineRequirementHoursValue().coerceAtLeast(1)
                    else -> raw?.toIntOrNull()?.coerceIn(0, 72)
                } ?: returnReply("[red]用法：/registerrequirement <0~72|on|off>".with())
                updateRegistrationRequirementHours(hours, operator)
            }
            "social", "reputation", "赞踩认可" -> {
                val enabled = parseFeatureToggle(arg.getOrNull(1))
                    ?: returnReply("[red]用法：/socialactions <on|off>".with())
                updateSocialActions(enabled, operator)
            }
            "defaultlevel", "default", "默认等级" -> {
                val level = arg.getOrNull(1)?.let(::normalizeDefaultLevel)
                    ?: returnReply("[red]用法：/defaultboundlevel <1|2|3>".with())
                if (updateDefaultBoundLevel(level, operator) == null) {
                    reply("[yellow]已绑定玩家默认信任/资历等级已经是 [white]$level[yellow] 级。".with())
                }
            }
            else -> replyUsage()
        }
    }
}

command("mdcmultiplier", "管理指令：查看/修改玩家结算MDC倍率") {
    aliases = listOf("mdcrate", "mdcsettlement", "结算倍率", "MDC倍率")
    usage = "[0~20]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        if (arg.isEmpty()) returnReply("[cyan]当前结算MDC倍率：[gold]×${multiplierText(featureSettings.mdcSettlementMultiplier())}".with())
        val value = arg[0].toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..20.0 }
            ?: returnReply("[red]用法：/mdcmultiplier <0~20>".with())
        updateMdcMultiplier(value, featureOperator(player))
    }
}

command("forumtoggle", "管理指令：查看/开关帖子系统") {
    aliases = listOf("posttoggle", "forumsetting", "帖子开关", "论坛开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        if (arg.isEmpty()) returnReply("[cyan]帖子系统：${if (featureSettings.forumEnabled()) "[green]开启" else "[red]关闭"}".with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/forumtoggle <on|off>".with())
        updateForumEnabled(enabled, featureOperator(player))
    }
}

command("registerrequirement", "管理指令：查看/设置注册前在线时长要求（0~72 小时，0=关闭）") {
    aliases = listOf("registertime", "registrationrequirement", "注册要求", "注册时长")
    usage = "[0~72|on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        if (arg.isEmpty()) {
            returnReply("[cyan]注册前在线时长要求：[white]${registrationHoursText(featureSettings.registrationOnlineRequirementHoursValue())}".with())
        }
        val raw = arg[0].trim().lowercase()
        val hours = when (raw) {
            "off", "关", "关闭" -> 0
            "on", "开", "开启" -> featureSettings.registrationOnlineRequirementHoursValue().coerceAtLeast(1)
            else -> raw.toIntOrNull()?.coerceIn(0, 72)
        } ?: returnReply("[red]用法：/registerrequirement <0~72|on|off>".with())
        updateRegistrationRequirementHours(hours, featureOperator(player))
    }
}

command("socialactions", "管理指令：查看/开关点赞、点踩与认可") {
    aliases = listOf("socialtoggle", "reputationtoggle", "赞踩认可开关", "社交功能开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        if (arg.isEmpty()) returnReply("[cyan]点赞/点踩/认可：${if (featureSettings.socialActionsEnabled()) "[green]开启" else "[red]关闭"}".with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/socialactions <on|off>".with())
        updateSocialActions(enabled, featureOperator(player))
    }
}

command("defaultboundlevel", "管理指令：查看/修改已绑定玩家默认信任与资历等级") {
    aliases = listOf("defaultlevel", "bounddefaultlevel", "绑定默认等级", "默认绑定等级")
    usage = "[1|2|3]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        if (arg.isEmpty()) {
            returnReply("[cyan]已绑定玩家默认信任/资历等级：[gold]${featureSettings.defaultBoundTrustLevelCode()}级[gray]（只升不降）".with())
        }
        val level = normalizeDefaultLevel(arg[0]) ?: returnReply("[red]用法：/defaultboundlevel <1|2|3>".with())
        if (updateDefaultBoundLevel(level, featureOperator(player)) == null) {
            reply("[yellow]已绑定玩家默认信任/资历等级已经是 [white]$level[yellow] 级。".with())
        }
    }
}

command("databasefeatures", "管理指令：查看/开关数据库业务功能总开关") {
    aliases = listOf("dbfeatures", "databasebusiness", "数据库功能", "数据库业务开关")
    usage = "[on|off|status|menu]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        when (arg.firstOrNull()?.lowercase()) {
            null, "status", "状态" -> reply(databaseFeatures().statusText().with())
            "menu", "菜单" -> {
                val p = player ?: returnReply(databaseFeatures().statusText().with())
                openDatabaseFeatureMenu(p)
            }
            else -> {
                val enabled = parseFeatureToggle(arg[0])
                    ?: returnReply("[red]用法：/databasefeatures <on|off|status|menu>".with())
                updateDatabaseBusinessMaster(enabled, featureOperator(player))
            }
        }
    }
}

command("playtimerecording", "管理指令：开关玩家在线时长自动记录") {
    aliases = listOf("playtimetoggle", "onlinehours", "在线时长记录", "在线统计开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.PlayTimeRecording
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/playtimerecording <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("achievementtoggle", "管理指令：开关成就系统与自动检测") {
    aliases = listOf("achievementsetting", "成就开关", "成就系统开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.Achievement
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/achievementtoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("wikitoggle", "管理指令：开关数据库Wiki系统") {
    aliases = listOf("wikisetting", "wiki开关", "百科开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.Wiki
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/wikitoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("mdctransfertoggle", "管理指令：开关玩家MDC转账与红包") {
    aliases = listOf("mdcpaytoggle", "redpackettoggle", "转账红包开关", "MDC交易开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.MdcTransferAndRedPacket
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/mdctransfertoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("recentplayerrecording", "管理指令：开关最近玩家记录与离线管理面板") {
    aliases = listOf("recentplayertoggle", "recentrecording", "最近玩家记录", "最近玩家开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.RecentPlayerRecording
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/recentplayerrecording <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("trustpromotiontoggle", "管理指令：开关信任等级自动晋升/降级检测") {
    aliases = listOf("trustautotoggle", "trustpromotion", "信任晋升开关", "信任自动调整")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.TrustPromotion
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/trustpromotiontoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("senioritypromotiontoggle", "管理指令：开关资历等级自动晋升/调整检测") {
    aliases = listOf("seniorityautotoggle", "senioritypromotion", "资历晋升开关", "资历自动调整")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.SeniorityPromotion
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/senioritypromotiontoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("leaderboardtoggle", "管理指令：开关数据库排行榜") {
    aliases = listOf("ranktoggle", "leaderboardsetting", "排行榜开关", "排行开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.Leaderboard
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/leaderboardtoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("playerprofilestats", "管理指令：开关玩家信息菜单的数据库资料显示") {
    aliases = listOf("profilestatstoggle", "playerdatatoggle", "玩家资料显示", "资料显示开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.PlayerProfileStats
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/playerprofilestats <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("mailtoggle", "管理指令：开关游戏内邮件功能") {
    aliases = listOf("邮件开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.Mail
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/mailtoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("signintoggle", "管理指令：开关每日/每周签到系统") {
    aliases = listOf("qdtoggle", "qdsetting", "签到开关", "每日签到开关")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.SignIn
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/signintoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

command("stocktoggle", "管理指令：开关社区模拟盘（停用后进入退场态，仅允许卖出/平仓/转出）") {
    aliases = listOf("股市开关", "股票开关", "stockmarkettoggle")
    usage = "[on|off]"
    permission = "wayzer.admin.serverFeatures"
    body {
        if (!canManageServerFeatures(player)) returnReply("[red]仅已登录的4级玩家或控制台可修改。".with())
        val feature = DatabaseFeature.StockMarket
        if (arg.isEmpty()) returnReply(databaseFeatureStatusReply(feature).with())
        val enabled = parseFeatureToggle(arg[0]) ?: returnReply("[red]用法：/stocktoggle <on|off>".with())
        updateDatabaseFeature(feature, enabled, featureOperator(player))
    }
}

PermissionApi.registerDefault("wayzer.admin.serverFeatures", group = "@admin")
