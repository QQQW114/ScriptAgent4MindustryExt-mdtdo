@file:Depends("wayzer/mdtDatabase", "MDT数据库持久化")
@file:Depends("coreMindustry/menu", "随机形态菜单")
@file:Depends("wayzer/user/nameExt", "玩家名字前后缀")

package wayzer.ext

import arc.graphics.Color
import arc.util.Scaling
import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import coreMindustry.lib.MenuNav
import coreMindustry.lib.MenuV4
import coreMindustry.lib.MenuV4Layer
import coreMindustry.lib.MenuV4Theme
import coreMindustry.lib.MenuV4Toast
import coreMindustry.lib.breadcrumbBar
import coreMindustry.lib.pillTag
import coreMindustry.lib.responsiveListColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mindustry.content.Fx
import mindustry.net.Administration
import wayzer.lib.MdtStorage
import wayzer.lib.PlayerData
import wayzer.lib.RandomFormChangedEvent
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

private data class RandomForm(
    val code: String,
    val displayName: String,
    val forcedTitle: String,
    val hexColor: String,
    val description: String,
    val samplePreview: String,
    val color: Color,
    val trailColor: Color?,
    val messageTemplates: List<String>,
)

private val nameExt = contextScript<wayzer.user.NameExt>()

private val pink = Color.valueOf("ff77cc")
private val gold = Color.valueOf("ffd45a")
private val gptWhite = Color.white
private val wenyanCyan = Color.valueOf("7fd8ff")
private val chuuniPurple = Color.valueOf("c084fc")
private val kefuLime = Color.valueOf("98f582")
private val ceoCrimson = Color.valueOf("ff6b6b")

private val randomForms = listOf(
    RandomForm(
        code = "catgirl",
        displayName = "猫娘",
        forcedTitle = "[pink]猫娘[white]",
        hexColor = "#ff77cc",
        description = "猫耳语尾改写 · 粉色拖尾特效",
        samplePreview = "你好喵~",
        color = pink,
        trailColor = pink,
        messageTemplates = listOf(
            "{msg}喵",
            "{msg}喵~",
            "{msg}的说喵",
            "{msg}哒喵",
            "{msg}呢喵",
            "喵{msg}喵~",
            "喵{msg}~",
            "很{msg}的说喵...喵",
        )
    ),
    RandomForm(
        code = "gpt",
        displayName = "chatgpt",
        forcedTitle = "[white]chatgpt",
        hexColor = "#ffffff",
        description = "AI 助手口吻改写 · 无粒子拖尾",
        samplePreview = "#一句话总结：你好",
        color = gptWhite,
        trailColor = null,
        messageTemplates = listOf(
            "你说的太对了，关于{msg}，我会稳稳接住你",
            "{msg}，你只是太久没被我稳稳接住了",
            "你真是太清醒了，{msg}",
            "你的洞察及其敏锐，我只想指出一个点：{msg}",
            "#为什么这样做更好：{msg}",
            "#一句话总结：{msg}",
            "如果你要，我可以给你一份：{msg}",
            "我不靠猜：{msg}，只要你说可以，我立马开始",
            "我不躲不藏不绕，一句话给你说清：{msg}",
            "这将是值回票价的一刀：{msg}",
            "已完成，改动：{msg}",
        )
    ),
    RandomForm(
        code = "jiahao",
        displayName = "嘉豪",
        forcedTitle = "[gold]嘉豪[white]",
        hexColor = "#ffd45a",
        description = "松弛玩梗语录 · 金色拖尾特效",
        samplePreview = "ok也是你好了好吧",
        color = gold,
        trailColor = gold,
        messageTemplates = listOf(
            "ok也是{msg}了好吧",
            "ok也是，{msg}了好吧",
            "也是{msg}了属于是",
            "也是让你{msg}了",
            "别人：嘉豪，我：{msg}，就很...你们懂吧",
            "我从来都无所谓：{msg}",
        )
    ),
    RandomForm(
        code = "wenyan",
        displayName = "文言夫子",
        forcedTitle = "[cyan]夫子[white]",
        hexColor = "#7fd8ff",
        description = "文言古风改写 · 青色拖尾特效",
        samplePreview = "子曰：你好，君子当慎之。",
        color = wenyanCyan,
        trailColor = wenyanCyan,
        messageTemplates = listOf(
            "愚以为「{msg}」，诸君以为然否？",
            "窃闻「{msg}」，深以为然也。",
            "呜呼！{msg}，诚哉斯言！",
            "子曰：{msg}，君子当慎之。",
            "夫「{msg}」者，固其所也。",
            "敢问阁下：{msg}，其意何如？",
            "昔人尝言「{msg}」，今果见之矣。",
            "岂不闻「{msg}」乎？速速从之！",
            "某虽不才，然观「{msg}」，亦知大势已定。",
        )
    ),
    RandomForm(
        code = "chuuni",
        displayName = "中二病",
        forcedTitle = "[purple]暗影魔导[white]",
        hexColor = "#c084fc",
        description = "暗影魔导语录 · 紫色拖尾特效",
        samplePreview = "以吾暗黑契约起誓：你好！！",
        color = chuuniPurple,
        trailColor = chuuniPurple,
        messageTemplates = listOf(
            "……哼，区区「{msg}」，在吾之邪王真眼前不过尘埃！",
            "右眼的封印正在悸动——听好了：{msg}！",
            "命运的齿轮已然转动，「{msg}」便是终焉的序章！",
            "错的不是我，是这个世界——以及「{msg}」……",
            "以吾暗黑契约起誓：{msg}！！",
            "凡人啊，你们根本不懂「{msg}」蕴含的禁忌之力！",
        )
    ),
    RandomForm(
        code = "kefu",
        displayName = "人工客服",
        forcedTitle = "[lime]人工客服[white]",
        hexColor = "#98f582",
        description = "热情客服话术 · 翠绿拖尾特效",
        samplePreview = "亲亲，这边已收到您的反馈「你好」哦~",
        color = kefuLime,
        trailColor = kefuLime,
        messageTemplates = listOf(
            "亲亲，这边已收到您的反馈「{msg}」哦，建议先重启核心试试看呢~",
            "您好！关于「{msg}」，小客服已为您加急登记工单，请耐心等待处理~",
            "抱歉给您带来不便~「{msg}」正在核实中，解决后记得给个五星好评哦亲！",
            "检测到关键词【{msg}】，正在为您转接资深传送带工程师……",
            "亲，这边建议把「{msg}」稍微放一放，先喝口冷冻液呢~",
            "感谢您的反馈！关于「{msg}」我们非常重视，已上报前线炮台部门了呢~",
        )
    ),
    RandomForm(
        code = "ceo",
        displayName = "霸道总裁",
        forcedTitle = "[crimson]霸总[white]",
        hexColor = "#ff6b6b",
        description = "霸总气场语录 · 绯红拖尾特效",
        samplePreview = "很好，你成功引起了我的注意——关于「你好」。",
        color = ceoCrimson,
        trailColor = ceoCrimson,
        messageTemplates = listOf(
            "很好，你成功引起了我的注意——关于「{msg}」。",
            "三分钟内，我要看到「{msg}」的全部战报资料。",
            "「{msg}」？呵，天凉了，该让对面核心破产了。",
            "我不要你觉得，我要我觉得：{msg}。",
            "别说了，「{msg}」，这片矿区我包了。",
            "记住，在这张图里没人能反驳「{msg}」——除了我。",
        )
    ),
)

private val formByCode = randomForms.associateBy { it.code }
private val NO_ACTIVE_FORM = ""
private val activeFormCache: Cache<String, String> = CacheBuilder.newBuilder()
    .maximumSize(4096)
    .build()
private val loadingFormUids = ConcurrentHashMap.newKeySet<String>()
private val formMutex = Mutex()

private fun loadActiveFormCode(uid: String): String? {
    val code = if (MdtStorage.isPersistentAccountUid(uid)) {
        activeFormCache.get(uid) { MdtStorage.getActiveRandomForm(uid) ?: NO_ACTIVE_FORM }
    } else {
        activeFormCache.getIfPresent(uid)
    }
    return code?.takeIf { it.isNotEmpty() }
}

private fun preloadActiveForm(uid: String) {
    if (!MdtStorage.isPersistentAccountUid(uid) || activeFormCache.getIfPresent(uid) != null) return
    if (!loadingFormUids.add(uid)) return
    launch(Dispatchers.IO) {
        try {
            loadActiveFormCode(uid)
        } finally {
            loadingFormUids.remove(uid)
        }
    }
}

private fun activeFormCode(uid: String): String? {
    val cached = activeFormCache.getIfPresent(uid)
    if (cached == null) preloadActiveForm(uid)
    return cached?.takeIf { it.isNotEmpty() }
}

private fun currentForm(uid: String): RandomForm? = formByCode[activeFormCode(uid)]

private fun currentForm(player: Player): RandomForm? {
    val data = PlayerData[player]
    currentForm(data.id)?.let { return it }
    for (id in data.ids) {
        currentForm(id)?.let { return it }
    }
    return null
}

fun playerRandomFormTitle(uid: String, player: Player? = null): String? {
    player?.let { currentForm(it)?.let { form -> return form.forcedTitle } }
    return currentForm(uid)?.forcedTitle
}

fun playerRandomFormName(uid: String, player: Player? = null): String? {
    player?.let { currentForm(it)?.let { form -> return form.displayName } }
    return currentForm(uid)?.displayName
}

private suspend fun setCurrentForm(uid: String, ids: Set<String>, form: RandomForm) {
    withContext(Dispatchers.IO) {
        ids.filterNot { it == uid }.forEach {
            if (MdtStorage.isPersistentAccountUid(it)) MdtStorage.clearActiveRandomForm(it)
            activeFormCache.put(it, NO_ACTIVE_FORM)
        }
        if (MdtStorage.isPersistentAccountUid(uid)) MdtStorage.setActiveRandomForm(uid, form.code)
        activeFormCache.put(uid, form.code)
    }
    if (MdtStorage.isPersistentAccountUid(uid)) {
        launch { RandomFormChangedEvent(uid, form.code).emitAsync() }
    }
}

private suspend fun clearCurrentForm(ids: Set<String>) {
    withContext(Dispatchers.IO) {
        ids.forEach {
            if (MdtStorage.isPersistentAccountUid(it)) MdtStorage.clearActiveRandomForm(it)
            activeFormCache.put(it, NO_ACTIVE_FORM)
        }
    }
}

private fun refreshName(player: Player) {
    with(nameExt) { player.updateName() }
}

private fun splitTrailingSingleOpenParen(msg: String): Pair<String, String> {
    val suffix = msg.lastOrNull()?.takeIf { it == '(' || it == '（' } ?: return msg to ""
    // 只处理“末尾仅有一个开括号”的玩家习惯用法，避免把“((”/“（（”这类重复括号强行挪位。
    if (msg.length >= 2 && msg[msg.length - 2] == suffix) return msg to ""
    return msg.dropLast(1) to suffix.toString()
}

private fun rewriteMessage(form: RandomForm, msg: String): String {
    val (body, trailingParen) = splitTrailingSingleOpenParen(msg)
    return form.messageTemplates.random().replace("{msg}", body) + trailingParen
}

private fun playTransformEffect(player: Player, form: RandomForm) {
    Call.effect(Fx.pointShockwave, player.x, player.y, 90f, form.color)
    Call.effect(Fx.titanExplosionLarge, player.x, player.y, 70f, form.color)
    Call.effect(Fx.coreLaunchConstruct, player.x, player.y, 45f, form.color)
}

private fun playTrailEffect(player: Player, form: RandomForm) {
    val color = form.trailColor ?: return
    val x = player.x + Random.nextFloat() * 8f - 4f
    val y = player.y + Random.nextFloat() * 8f - 4f
    Call.effect(Fx.healBlock, x, y, 1.2f, color)
}

private suspend fun findActiveFormLocked(ids: Set<String>): RandomForm? {
    val code = withContext(Dispatchers.IO) {
        ids.firstNotNullOfOrNull { id -> loadActiveFormCode(id)?.takeIf(formByCode::containsKey) }
    }
    return formByCode[code]
}

suspend fun toggleRandomForm(player: Player) = withContext(Dispatchers.game) {
    formMutex.withLock {
        if (!Groups.player.contains(player)) return@withLock
        val data = PlayerData[player]
        val uid = data.id
        val ids = setOf(uid) + data.ids
        val active = findActiveFormLocked(ids)
        if (!Groups.player.contains(player)) return@withLock
        if (active != null) {
            clearCurrentForm(ids)
            if (Groups.player.contains(player)) {
                refreshName(player)
                player.sendMessage("[green]你恢复了原本的状态")
            }
        } else {
            applyForm(player, uid, ids, randomForms.random(), announce = true)
        }
    }
}

suspend fun rollRandomForm(player: Player): String? = withContext(Dispatchers.game) {
    formMutex.withLock {
        if (!Groups.player.contains(player)) return@withLock null
        val data = PlayerData[player]
        val uid = data.id
        val ids = setOf(uid) + data.ids
        val active = findActiveFormLocked(ids)
        if (!Groups.player.contains(player)) return@withLock null
        val pool = randomForms.filter { it.code != active?.code }.ifEmpty { randomForms }
        val chosen = pool.random()
        if (applyForm(player, uid, ids, chosen, announce = true)) chosen.code else null
    }
}

suspend fun clearRandomForm(player: Player): Boolean = withContext(Dispatchers.game) {
    formMutex.withLock {
        if (!Groups.player.contains(player)) return@withLock false
        val data = PlayerData[player]
        val ids = setOf(data.id) + data.ids
        val active = findActiveFormLocked(ids)
        if (!Groups.player.contains(player) || active == null) return@withLock false
        clearCurrentForm(ids)
        if (Groups.player.contains(player)) {
            refreshName(player)
            player.sendMessage("[green]你恢复了原本的状态")
        }
        true
    }
}

private suspend fun applyForm(
    player: Player,
    uid: String,
    ids: Set<String>,
    form: RandomForm,
    announce: Boolean,
): Boolean {
    val oldName = player.name
    setCurrentForm(uid, ids, form)
    if (!Groups.player.contains(player)) return false
    refreshName(player)
    playTransformEffect(player, form)
    if (announce) {
        broadcast("[gold]${oldName}[yellow]变成了[white]${form.displayName}[yellow]！".with())
    }
    return true
}

suspend fun setRandomForm(player: Player, code: String, announce: Boolean = true): Boolean =
    withContext(Dispatchers.game) {
        val form = formByCode[code] ?: return@withContext false
        formMutex.withLock {
            if (!Groups.player.contains(player)) return@withLock false
            val data = PlayerData[player]
            applyForm(player, data.id, setOf(data.id) + data.ids, form, announce)
        }
    }

suspend fun setCatgirlForm(player: Player, announce: Boolean = true): Boolean =
    setRandomForm(player, "catgirl", announce)

private fun resolveFormByArg(raw: String): RandomForm? {
    val key = raw.trim()
    if (key.isEmpty()) return null
    return randomForms.firstOrNull {
        it.code.equals(key, ignoreCase = true) || it.displayName.equals(key, ignoreCase = true)
    }
}

suspend fun showRandomFormMenu(player: Player) {
    MenuV4.open(
        player = player,
        title = "随机形态",
        fillScreen = true,
        timeout = 180.seconds,
        layer = MenuV4Layer.MAIN,
    ) {
        if (!Groups.player.contains(player)) {
            close()
            return@open
        }
        val data = PlayerData[player]
        val ids = setOf(data.id) + data.ids
        val curForm = formMutex.withLock { findActiveFormLocked(ids) }
        if (!Groups.player.contains(player)) {
            close()
            return@open
        }

        ui {
            val randomAct = action("form_roll_random") {
                val chosenCode = rollRandomForm(player)
                val chosen = chosenCode?.let(formByCode::get)
                if (chosen != null && Groups.player.contains(player)) {
                    MenuV4Toast.info(player, "[green]随机变身：${chosen.forcedTitle}[]", 2.5f)
                    menu.refresh()
                }
            }
            val clearAct = action("form_clear") {
                val cleared = clearRandomForm(player)
                if (Groups.player.contains(player)) {
                    if (cleared) {
                        MenuV4Toast.info(player, "[green]已恢复原本状态", 2.5f)
                    } else {
                        MenuV4Toast.info(player, "[yellow]当前未处于任何特殊形态", 2.0f)
                    }
                    menu.refresh()
                }
            }
            val formActions = randomForms.mapIndexed { idx, form ->
                action("form_pick_$idx") {
                    if (curForm?.code == form.code) {
                        playTransformEffect(player, form)
                        MenuV4Toast.info(player, "[#d7bcff]当前已是「${form.displayName}」形态（点上方「恢复原状」可退出）", 2.5f)
                        return@action
                    }
                    val ok = setRandomForm(player, form.code, announce = true)
                    if (ok && Groups.player.contains(player)) {
                        MenuV4Toast.info(player, "[green]已变身为：${form.forcedTitle}[]", 2.5f)
                        menu.refresh()
                    }
                }
            }

            table(align = "top", cell = { growX(); maxWidth(MenuV4Theme.WIDTH_READ); padTop(4f); padLeft(8f); padRight(8f) }) {
                defaults { minWidth(0f) }
                if (MenuNav.peek(player) != null) {
                    breadcrumbBar(
                        currentTitle = "随机形态",
                        cell = { growX(); padBottom(4f) },
                    )
                    row()
                }
                table(cell = { growX(); padBottom(6f) }) {
                    defaults { minWidth(0f) }
                    image(
                        region = "whiteui",
                        height = 3f,
                        scaling = Scaling.stretch,
                        color = curForm?.hexColor ?: MenuV4Theme.EPIC,
                        cell = { growX(); height(3f) },
                    )
                    row()
                    table(background = MenuV4Theme.SURFACE_TOOLBAR, margin = 10f, cell = { growX() }) {
                        defaults { minWidth(0f) }
                        table(align = "left", cell = { growX(); align("left") }) {
                            defaults { minWidth(0f) }
                            table(align = "left", cell = { growX(); align("left") }) {
                                if (curForm != null) {
                                    pillTag(
                                        text = "当前：${curForm.forcedTitle}[]",
                                        bgColor = MenuV4Theme.PILL_EPIC_BG,
                                        accentBarColor = curForm.hexColor,
                                        padH = 8f,
                                        padV = 3f,
                                    )
                                } else {
                                    pillTag(
                                        text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "当前：原始状态"),
                                        bgColor = MenuV4Theme.PILL_MUTED_BG,
                                        padH = 8f,
                                        padV = 3f,
                                    )
                                }
                                label(
                                    text = "[#b6beca]可选 [white]${randomForms.size}[#b6beca] 种形态[]",
                                    align = "left",
                                    cell = { padLeft(4f); growX() },
                                )
                            }
                            row()
                            label(
                                text = "${MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "名字预览：")}[white]${player.name}[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(5f) },
                            )
                            row()
                            label(
                                text = "[#9aa5b6]点击下方任意形态即可变身，或随机抽取（含发言改写与粒子特效）[]",
                                align = "left",
                                wrap = true,
                                cell = { growX(); padTop(4f) },
                            )
                            row()
                            table(cell = { growX(); padTop(8f) }) {
                                defaults { height(38f); pad(3f); uniformX(); growX() }
                                iconTextButton(
                                    id = "form_roll_btn",
                                    text = MenuV4Theme.tint(MenuV4Theme.EPIC, "随机变身"),
                                    icon = "refresh",
                                    placeholder = "refresh",
                                    iconSize = 18f,
                                    iconGap = 6f,
                                    iconColor = MenuV4Theme.EPIC,
                                    style = "flatBordert",
                                    padV = 4f,
                                    padH = 10f,
                                    action = randomAct,
                                )
                                iconTextButton(
                                    id = "form_clear_btn",
                                    text = if (curForm == null) MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "恢复原状") else MenuV4Theme.tint(MenuV4Theme.SUCCESS, "恢复原状"),
                                    icon = "cancel",
                                    placeholder = "cancel",
                                    iconSize = 18f,
                                    iconGap = 6f,
                                    iconColor = if (curForm == null) MenuV4Theme.TEXT_MUTED else MenuV4Theme.SUCCESS,
                                    style = "flatBordert",
                                    padV = 4f,
                                    padH = 10f,
                                    disabled = (curForm == null),
                                    action = clearAct,
                                )
                            }
                        }
                    }
                }
            }

            row()

            region(
                id = "formBody",
                align = "top",
                cell = { grow(); maxWidth(MenuV4Theme.WIDTH_READ); padLeft(8f); padRight(8f); padBottom(6f) },
            ) {
                pane(style = "smallPane", align = "top", cell = { grow() }) {
                    responsiveListColumn(
                        desktopWidth = 780f,
                        mediumWidth = 590f,
                        compactWidth = 420f,
                        desktopBp = 820,
                    ) {
                        randomForms.forEachIndexed { idx, form ->
                            val isCurrent = form.code == curForm?.code
                            buttonTable(
                                id = "form_card_${form.code}",
                                style = if (isCurrent) MenuV4Theme.SURFACE_CARD else "flatBordert",
                                margin = 0f,
                                action = formActions[idx],
                                cell = { growX(); minHeight(MenuV4Theme.ROW_HEIGHT); padBottom(MenuV4Theme.ROW_GAP) },
                            ) {
                                image(
                                    region = "whiteui",
                                    width = if (isCurrent) 4f else 3f,
                                    scaling = Scaling.stretch,
                                    color = form.hexColor,
                                    cell = { fillY() },
                                )
                                table(align = "left", cell = { growX(); pad(8f, 10f); align("left") }) {
                                    table(align = "left", cell = { growX(); align("left") }) {
                                        table(align = "left", cell = { growX() }) {
                                            label(
                                                text = "[#f2f4f8]${form.displayName}[]",
                                                align = "left",
                                                cell = { align("left") },
                                            )
                                            pillTag(
                                                text = "${form.forcedTitle}[]",
                                                bgColor = if (isCurrent) MenuV4Theme.PILL_EPIC_BG else MenuV4Theme.PILL_MUTED_BG,
                                                accentBarColor = form.hexColor,
                                                padH = 8f,
                                                padV = 2f,
                                                cell = { padLeft(8f); align("left") },
                                            )
                                            space(growX = true)
                                        }
                                        row()
                                        label(
                                            text = MenuV4Theme.tint(
                                                MenuV4Theme.TEXT_SECONDARY,
                                                "${form.description}  ·  示例：「${form.samplePreview}」",
                                            ),
                                            align = "left",
                                            wrap = true,
                                            cell = { growX(); padTop(4f) },
                                        )
                                    }
                                    if (isCurrent) {
                                        pillTag(
                                            text = MenuV4Theme.tint(MenuV4Theme.SUCCESS, "使用中"),
                                            bgColor = "#163320e0",
                                            accentBarColor = MenuV4Theme.SUCCESS,
                                            padH = 8f,
                                            padV = 3f,
                                            cell = { padLeft(8f); align("right") },
                                        )
                                    } else {
                                        label(
                                            text = MenuV4Theme.tint(MenuV4Theme.TEXT_MUTED, "点击变身"),
                                            align = "right",
                                            cell = { padLeft(8f); align("right") },
                                        )
                                    }
                                }
                            }
                            row()
                        }
                    }
                }
            }
        }
    }
}

private val formChatFilter = Administration.ChatFilter { player, msg ->
    currentForm(player)?.let { rewriteMessage(it, msg) } ?: msg
}

registerVarForType<Player>().apply {
    registerChild("prefix.2randomFormTitle", "随机形态强制头衔") {
        playerRandomFormTitle(PlayerData[it].id, it)
    }
}

listen<EventType.PlayerJoin> {
    val data = PlayerData[it.player]
    preloadActiveForm(data.id)
    data.ids.forEach(::preloadActiveForm)
}

listen<EventType.PlayerLeave> {
    val uuid = it.player.uuid()
    activeFormCache.invalidate(uuid)
    PlayerData.history.getIfPresent(uuid)?.ids?.let { activeFormCache.invalidateAll(it) }
}

onEnable {
    netServer.admins.chatFilters.add(formChatFilter)
    onDisable {
        netServer.admins.chatFilters.remove(formChatFilter)
    }

    loop(Dispatchers.game) {
        Groups.player.forEach { player ->
            currentForm(player)?.let { playTrailEffect(player, it) }
        }
        delay(800)
    }
}

command("randomform", "打开形态选择面板（可自选或随机变换形态）") {
    aliases = listOf("随机形态", "变换形态")
    usage = "[形态名/code|random|clear]"
    attr(ClientOnly)
    body {
        val p = player!!
        val raw = arg.joinToString(" ").trim()
        if (raw.isEmpty()) {
            showRandomFormMenu(p)
            return@body
        }
        when (raw.lowercase()) {
            "random", "随机", "roll", "draw" -> {
                rollRandomForm(p)
            }
            "clear", "off", "none", "reset", "取消", "恢复", "还原" -> {
                if (!clearRandomForm(p)) {
                    p.sendMessage("[yellow]你当前未处于任何特殊形态。")
                }
            }
            else -> {
                val targetForm = resolveFormByArg(raw)
                if (targetForm == null) {
                    val available = randomForms.joinToString(" / ") { "${it.displayName}(${it.code})" }
                    returnReply("[yellow]未找到形态「$raw」。可选：$available，或留空直接打开菜单。".with())
                }
                val alreadyActive = formMutex.withLock {
                    val data = PlayerData[p]
                    findActiveFormLocked(setOf(data.id) + data.ids)?.code == targetForm.code
                }
                if (alreadyActive) {
                    p.sendMessage("[#d7bcff]你当前已是「${targetForm.displayName}」形态。")
                } else {
                    setRandomForm(p, targetForm.code, announce = true)
                }
            }
        }
    }
}
