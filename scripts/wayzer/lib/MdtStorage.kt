package wayzer.lib

import coreLib.db.DBApi
import coreLib.db.DBApi.WithUpgrade
import coreLibrary.lib.get
import arc.struct.ObjectMap
import mindustry.io.JsonIO
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.dao.id.IntIdTable
import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.JoinType
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greater
import org.jetbrains.exposed.sql.SqlExpressionBuilder.greaterEq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.inList
import org.jetbrains.exposed.sql.SqlExpressionBuilder.isNull
import org.jetbrains.exposed.sql.SqlExpressionBuilder.less
import org.jetbrains.exposed.sql.SqlExpressionBuilder.like
import org.jetbrains.exposed.sql.SqlExpressionBuilder.neq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.alias
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.batchUpsert
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertAndGetId
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.javatime.CurrentTimestamp
import org.jetbrains.exposed.sql.javatime.date
import org.jetbrains.exposed.sql.javatime.timestamp
import org.jetbrains.exposed.sql.not
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.sum
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.transaction as exposedTransaction
import org.jetbrains.exposed.sql.update
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * MDT 自定义系统的数据库存储层。
 *
 * 当前用现有 ScriptAgent/Exposed 标准接口注册表，业务脚本只通过这里读写数据。
 * 逻辑仍保留在各自脚本中，避免把信任/称号/成就等规则揉进同一个大脚本。
 *
 * subjectUid 使用 wayzer.lib.PlayerData[player].id；玩家登录账号后会切换为 account:<id> 主体，
 * 未登录时仍使用游戏 UUID 主体。
 */
@Suppress("MemberVisibilityCanBePrivate", "unused")
object MdtStorage {
    const val UID_LENGTH = 128
    const val CODE_LENGTH = 96

    private const val SLOW_DB_TRANSACTION_WARN_MS = 200L
    private const val VERY_SLOW_DB_TRANSACTION_WARN_MS = 1000L
    private const val RECENT_REPUTATION_DAYS = 7L
    private const val KEEP_REPUTATION_DAILY_DAYS = 14L
    private const val KEEP_STOCK_AUDITS_DAYS = 90L
    const val STATS_ACTIVE_PLAYERS_KEEP_DAYS_DEFAULT = 90L
    const val IP_LAST_IDENTITY_KEEP_DAYS = 30L
    private val dbLogger = Logger.getLogger("wayzer.lib.MdtStorage")

    /** 由 wayzer/user/ban 注册，供 accountAuth 登录前执行封禁拦截，避免 accountAuth -> ban -> securityGuard -> accountAuth 循环依赖。 */
    @Volatile
    var activeBanEnforcer: (suspend (mindustry.gen.Player, Collection<String>) -> Boolean)? = null

    /** 由 wayzer/security/guestLockdown 维护的游客一键锁定实时状态（内存 O(1) 可读）。 */
    @Volatile
    var guestLockdownEnabled: Boolean = false

    data class DeviceBindingInfo(
        val accountId: Int,
        val lastUsid: String?,
        val lastIp: String?,
    )

    data class ReputationCounts(
        val receivedLikes: Int = 0,
        val receivedDislikes: Int = 0,
        val givenLikes: Int = 0,
        val givenDislikes: Int = 0,
    )

    data class ReputationVoteResult(
        val accepted: Boolean,
        val targetCount: Int,
        val totalCount: Int,
        val rejectedBy: String? = null,
    )

    data class RecognitionCounts(
        val received: Int = 0,
        val given: Int = 0,
    )

    data class TrustPointCounts(
        val current: Int = 0,
        val total: Int = 0,
    )

    data class TrustPointMigrationResult(
        val migratedCurrent: Int = 0,
        val migratedTotal: Int = 0,
        val targetCurrent: Int = 0,
        val targetTotal: Int = 0,
    ) {
        val changed: Boolean get() = migratedCurrent != 0 || migratedTotal != 0
    }

    data class AchievementStatsSnapshot(
        val points: TrustPointCounts = TrustPointCounts(),
        val reputation: ReputationCounts = ReputationCounts(),
        val recognition: RecognitionCounts = RecognitionCounts(),
        val playMillis: Long = 0L,
        val forumPosts: Int = 0,
        val trustLevelCode: String? = null,
        val seniorityLevelCode: String? = null,
        val ownedTitlesCount: Int = 0,
        val ownedProtocolsCount: Int = 0,
        val sentRedPacketsCount: Int = 0,
        val sentRedPacketsAmount: Int = 0,
        val claimedRedPacketsCount: Int = 0,
        val hasUsedRandomForm: Boolean = false,
    )

    data class CustomAchievementRecord(
        val code: String,
        val name: String,
        val enabled: Boolean,
        val hidden: Boolean,
        val conditionType: String,
        val conditionValue: String,
        val rewardPoints: Int,
        val titleCode: String?,
        val titleDisplay: String?,
        val updatedAt: Instant,
    )

    data class SeniorityProfileRecord(
        val uid: String,
        val levelCode: String?,
        val levelLocked: Boolean,
        val playMillis: Long,
    )

    data class TrustPromotionStats(
        val manualLevelCode: String?,
        val levelLocked: Boolean,
        val points: TrustPointCounts = TrustPointCounts(),
        val reputation: ReputationCounts = ReputationCounts(),
        val recentReputation: ReputationCounts = ReputationCounts(),
        val recognition: RecognitionCounts = RecognitionCounts(),
    )

    data class BoundTrustLevelUpgradeResult(
        val levelCode: String,
        val scannedAccounts: Int = 0,
        val insertedProfiles: Int = 0,
        val upgradedProfiles: Int = 0,
        val insertedSeniorityProfiles: Int = 0,
        val upgradedSeniorityProfiles: Int = 0,
    ) {
        val changedCount: Int get() =
            insertedProfiles + upgradedProfiles + insertedSeniorityProfiles + upgradedSeniorityProfiles
    }

    data class SeniorityAutoCheckStats(
        val seniority: SeniorityProfileRecord,
        val trustManualLevelCode: String?,
        val trustPoints: TrustPointCounts = TrustPointCounts(),
    )

    data class TitleDefinitionRecord(
        val code: String,
        val displayName: String,
        val description: String,
    )

    data class AccountRecord(
        val id: Int,
        val qq: String,
        val passwordHash: String,
        val status: String,
    )

    data class AutoLoginRecord(
        val account: AccountRecord,
        val subjectUid: String,
    )

    data class TitleShopItemRecord(
        val id: String,
        val titleContent: String,
        val price: Int,
        val requiredLevelCode: String,
        val requiredRecognitions: Int,
        val enabled: Boolean,
    )

    data class PlayerSkillRecord(
        val uid: String,
        val skillCode: String,
        val sourceTag: String,
    )

    data class ForumSectionRecord(
        val code: String,
        val name: String,
        val description: String,
        val sortOrder: Int,
        val enabled: Boolean,
    )

    data class ForumPostRecord(
        val id: Int,
        val sectionCode: String,
        val authorUid: String,
        val authorName: String,
        val title: String,
        val body: String,
        val pinned: Boolean,
        val status: String,
        val commentCount: Int,
        val authorLikeClicks: Int,
        val authorDislikeClicks: Int,
        val createdAt: Instant,
        val updatedAt: Instant,
    )

    data class ForumCommentRecord(
        val id: Int,
        val postId: Int,
        val authorUid: String,
        val authorName: String,
        val body: String,
        val status: String,
        val createdAt: Instant,
    )

    data class ForumStats(
        val currentPosts: Int,
        val totalPosts: Int,
    )

    data class ForumPostPage(
        val items: List<ForumPostRecord>,
        val total: Int,
    )

    data class ForumCommentPage(
        val items: List<ForumCommentRecord>,
        val total: Int,
    )

    data class RedPacketRecord(
        val id: Int,
        val senderUid: String,
        val senderName: String,
        val totalAmount: Int,
        val remainingAmount: Int,
        val totalShares: Int,
        val remainingShares: Int,
        val message: String,
        val status: String,
        val createdAt: Instant,
        val expireAt: Instant,
    )

    data class RedPacketClaimRecord(
        val id: Int,
        val packetId: Int,
        val claimerUid: String,
        val claimerName: String,
        val amount: Int,
        val claimedAt: Instant,
    )

    data class RedPacketClaimResult(
        val success: Boolean,
        val reason: String,
        val packet: RedPacketRecord? = null,
        val claim: RedPacketClaimRecord? = null,
    )

    data class LeaderboardEntry(
        val uid: String,
        val name: String?,
        val value: Int,
    )

    data class LeaderboardSelfRank(
        val rank: Int?,
        val value: Int,
    )

    data class IpAccountBindingRecord(
        val ip: String,
        val accountId: Int,
        val accountQq: String?,
        val lastName: String?,
        val lastUuid: String?,
        val lastUsid: String?,
        val firstSeenAt: Instant,
        val lastSeenAt: Instant,
    )

    data class IpAccountBindResult(
        val success: Boolean,
        val binding: IpAccountBindingRecord?,
        val message: String,
    )

    data class SignInDailyRecord(
        val id: Int,
        val signDate: String,
        val uid: String,
        val playerName: String,
        val mode: String,
        val trustLevelCode: String,
        val baseMdc: Int,
        val multiplierTenths: Int,
        val theoreticalDelta: Int,
        val actualDelta: Int,
        val wasClamped: Boolean,
        val settledAt: Instant,
    )

    data class SignInWeeklyRecord(
        val id: Int,
        val weekKey: String,
        val uid: String,
        val playerName: String,
        val trustLevelCode: String,
        val amount: Int,
        val claimedAt: Instant,
    )

    data class SignInTodayStats(
        val totalCount: Int = 0,
        val safeCount: Int = 0,
        val gambleCount: Int = 0,
        val kurumiCount: Int = 0,
    )

    data class SignInStatusSnapshot(
        val todayRecord: SignInDailyRecord? = null,
        val weeklyRecord: SignInWeeklyRecord? = null,
        val todayStats: SignInTodayStats = SignInTodayStats(),
        val points: TrustPointCounts = TrustPointCounts(),
    )

    data class SignInDailyAttemptResult(
        val status: String,
        val record: SignInDailyRecord? = null,
        val balanceBefore: Int = 0,
        val balanceAfter: Int = 0,
    )

    data class SignInWeeklyAttemptResult(
        val status: String,
        val record: SignInWeeklyRecord? = null,
        val balanceAfter: Int = 0,
    )

    object Accounts : IntIdTable("MdtAccounts") {
        val username = varchar("username", 50).uniqueIndex()
        val passwordHash = varchar("password_hash", 255)
        val status = varchar("status", 24).default("normal")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val lastLoginAt = timestamp("last_login_at").nullable()
    }

    object AccountBindings : IntIdTable("MdtAccountBindings"), WithUpgrade {
        override val version: Int = 2
        val account = reference("account_id", Accounts)
        val type = varchar("binding_type", 32)
        val identifier = varchar("identifier", 128)
        val verified = bool("verified").default(false)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val lastSeenAt = timestamp("last_seen_at").nullable()
        val unique = uniqueIndex(type, identifier)
        val accountIdx = index(isUnique = false, account)
    }

    object PlayerSubjects : IdTable<String>("MdtPlayerSubjects"), WithUpgrade {
        // v2: 为账号系统补充 account/last_ip/last_usid/last_login_at 等字段。
        // v3: 为 account_id 补齐二级索引。
        override val version: Int = 3
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val account = optReference("account_id", Accounts)
        val lastName = varchar("last_name", 64).nullable()
        val lastIp = varchar("last_ip", 64).nullable()
        val lastUsid = varchar("last_usid", 64).nullable()
        val lastLoginAt = timestamp("last_login_at").nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val accountIdx = index(isUnique = false, account)
    }

    object TrustProfiles : IdTable<String>("MdtTrustProfiles"), WithUpgrade {
        // v2: 清理历史遗留的无用列 custom_title_tokens。
        override val version: Int = 2
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val manualLevelCode = varchar("manual_level_code", 8).nullable()
        val levelLocked = bool("level_locked").default(false)
        val currentPoints = integer("current_points").default(0)
        val totalPoints = integer("total_points").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)

        override fun onUpgrade(oldVersion: Int) {
            SchemaUtils.createMissingTablesAndColumns(this)
            if (oldVersion in 1 until 2) {
                val sql = if (DBApi.isPostgreSql()) {
                    "ALTER TABLE mdttrustprofiles DROP COLUMN IF EXISTS custom_title_tokens"
                } else {
                    "ALTER TABLE MDTTRUSTPROFILES DROP COLUMN IF EXISTS CUSTOM_TITLE_TOKENS"
                }
                TransactionManager.current().exec(sql)
            }
        }
    }

    object SeniorityProfiles : IdTable<String>("MdtSeniorityProfiles") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val levelCode = varchar("level_code", 4).nullable()
        val levelLocked = bool("level_locked").default(false)
        val playMillis = long("play_millis").default(0L)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object ReputationStats : IdTable<String>("MdtReputationStats") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val receivedLikes = integer("received_likes").default(0)
        val receivedDislikes = integer("received_dislikes").default(0)
        val givenLikes = integer("given_likes").default(0)
        val givenDislikes = integer("given_dislikes").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object ReputationDaily : IntIdTable("MdtReputationDaily"), WithUpgrade {
        override val version: Int = 2
        val date = varchar("date", 10)
        val fromUid = varchar("from_uid", UID_LENGTH)
        val targetUid = varchar("target_uid", UID_LENGTH)
        val voteType = varchar("vote_type", 16)
        val count = integer("count").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(date, fromUid, targetUid, voteType)
        val targetDateIdx = index(isUnique = false, targetUid, date)
    }

    object RecognitionStats : IdTable<String>("MdtRecognitionStats") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val received = integer("received").default(0)
        val given = integer("given").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object RecognitionPairs : IntIdTable("MdtRecognitionPairs") {
        val fromUid = varchar("from_uid", UID_LENGTH)
        val targetUid = varchar("target_uid", UID_LENGTH)
        val createdDate = varchar("created_date", 10)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(fromUid, targetUid)
    }

    object RecognitionDaily : IntIdTable("MdtRecognitionDaily") {
        val date = varchar("date", 10)
        val fromUid = varchar("from_uid", UID_LENGTH)
        val targetUid = varchar("target_uid", UID_LENGTH)
        val unique = uniqueIndex(date, fromUid)
    }

    object TitleDefinitions : IdTable<String>("MdtTitleDefinitions") {
        override val id: Column<EntityID<String>> = varchar("code", CODE_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val displayName = varchar("display_name", 160)
        val description = text("description", eagerLoading = true).default("")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object PlayerTitles : IntIdTable("MdtPlayerTitles") {
        val uid = varchar("subject_uid", UID_LENGTH)
        val titleCode = varchar("title_code", CODE_LENGTH)
        val sourceTag = varchar("source", 120).nullable()
        val obtainedAt = timestamp("obtained_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(uid, titleCode)
    }

    object EquippedTitles : IdTable<String>("MdtEquippedTitles") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val titleCode = varchar("title_code", CODE_LENGTH)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object PlayerAchievements : IntIdTable("MdtPlayerAchievements") {
        val uid = varchar("subject_uid", UID_LENGTH)
        val achievementCode = varchar("achievement_code", CODE_LENGTH)
        val sourceTag = varchar("source", 120).nullable()
        val completedAt = timestamp("completed_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(uid, achievementCode)
    }

    object CustomAchievements : IdTable<String>("MdtCustomAchievements") {
        override val id: Column<EntityID<String>> = varchar("code", CODE_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val name = varchar("name", 96)
        val enabled = bool("enabled").default(true)
        val hidden = bool("hidden").default(false)
        val conditionType = varchar("condition_type", 48)
        val conditionValue = varchar("condition_value", 128).default("1")
        val rewardPoints = integer("reward_points").default(0)
        val titleCode = varchar("title_code", CODE_LENGTH).nullable()
        val titleDisplay = varchar("title_display", 160).nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object ShopPurchaseStats : IntIdTable("MdtShopPurchaseStats") {
        val uid = varchar("subject_uid", UID_LENGTH)
        val shopCode = varchar("shop_code", CODE_LENGTH)
        val itemId = varchar("item_id", CODE_LENGTH)
        val count = integer("count").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(uid, shopCode, itemId)
    }

    object TitleShopItems : IdTable<String>("MdtTitleShopItems") {
        override val id: Column<EntityID<String>> = varchar("item_id", CODE_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val titleContent = text("title_content", eagerLoading = true)
        val price = integer("price").default(0)
        val requiredLevelCode = varchar("required_level_code", 8).default("0")
        val requiredRecognitions = integer("required_recognitions").default(0)
        val enabled = bool("enabled").default(true)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object PlayerSkills : IntIdTable("MdtPlayerSkills") {
        val uid = varchar("subject_uid", UID_LENGTH)
        val skillCode = varchar("skill_code", CODE_LENGTH)
        val sourceTag = varchar("source", 120).default("")
        val obtainedAt = timestamp("obtained_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(uid, skillCode)
    }

    object RandomForms : IdTable<String>("MdtRandomForms") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val activeForm = varchar("active_form", 32).nullable()
        val dailyRewardDate = varchar("daily_reward_date", 10).nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object MutedPlayers : IdTable<String>("MdtMutedPlayers") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val reason = text("reason", eagerLoading = true)
        val operator = varchar("operator", UID_LENGTH).nullable()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object ForumSections : IdTable<String>("MdtForumSections") {
        override val id: Column<EntityID<String>> = varchar("code", CODE_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val name = varchar("name", 64)
        val description = text("description", eagerLoading = true).default("")
        val sortOrder = integer("sort_order").default(0)
        val enabled = bool("enabled").default(true)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object ForumPosts : IntIdTable("MdtForumPosts"), WithUpgrade {
        // v2: 为帖子分区系统补充 section_code 字段。
        // v3: 补齐列表与作者查询二级索引。
        override val version: Int = 3
        val sectionCode = varchar("section_code", CODE_LENGTH).default("all")
        val authorUid = varchar("author_uid", UID_LENGTH)
        val authorName = varchar("author_name", 64)
        val title = varchar("title", 96)
        val body = text("body", eagerLoading = true)
        val pinned = bool("pinned").default(false)
        val status = varchar("status", 16).default("normal")
        val commentCount = integer("comment_count").default(0)
        val authorLikeClicks = integer("author_like_clicks").default(0)
        val authorDislikeClicks = integer("author_dislike_clicks").default(0)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val listIdx = index(isUnique = false, status, pinned, id)
        val authorCreatedIdx = index(isUnique = false, authorUid, createdAt)
    }

    object ForumComments : IntIdTable("MdtForumComments"), WithUpgrade {
        override val version: Int = 2
        val post = reference("post_id", ForumPosts)
        val authorUid = varchar("author_uid", UID_LENGTH)
        val authorName = varchar("author_name", 64)
        val body = text("body", eagerLoading = true)
        val status = varchar("status", 16).default("normal")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val postStatusIdx = index(isUnique = false, post, status)
    }

    object ForumAuthorStats : IdTable<String>("MdtForumAuthorStats") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val totalPosts = integer("total_posts").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object RedPackets : IntIdTable("MdtRedPackets"), WithUpgrade {
        override val version: Int = 2
        val senderUid = varchar("sender_uid", UID_LENGTH)
        val senderName = varchar("sender_name", 64)
        val totalAmount = integer("total_amount")
        val remainingAmount = integer("remaining_amount")
        val totalShares = integer("total_shares")
        val remainingShares = integer("remaining_shares")
        val message = varchar("message", 120).default("")
        val status = varchar("status", 16).default("active")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val expireAt = timestamp("expire_at")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val statusExpireIdx = index(isUnique = false, status, expireAt)
        val senderIdx = index(isUnique = false, senderUid)
    }

    object RedPacketClaims : IntIdTable("MdtRedPacketClaims"), WithUpgrade {
        override val version: Int = 2
        val packet = reference("packet_id", RedPackets)
        val claimerUid = varchar("claimer_uid", UID_LENGTH)
        val claimerName = varchar("claimer_name", 64)
        val amount = integer("amount")
        val claimedAt = timestamp("claimed_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(packet, claimerUid)
        val claimerIdx = index(isUnique = false, claimerUid)
    }

    object IpAccountBindings : IdTable<String>("MdtIpAccountBindings") {
        override val id: Column<EntityID<String>> = varchar("ip", 64).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val account = reference("account_id", Accounts)
        val lastName = varchar("last_name", 64).nullable()
        val lastUuid = varchar("last_uuid", UID_LENGTH).nullable()
        val lastUsid = varchar("last_usid", 64).nullable()
        val firstSeenAt = timestamp("first_seen_at").defaultExpression(CurrentTimestamp)
        val lastSeenAt = timestamp("last_seen_at").defaultExpression(CurrentTimestamp)
    }

    object Settings : IdTable<String>("MdtSettings") {
        override val id: Column<EntityID<String>> = varchar("key", 96).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val value = text("value", eagerLoading = true).nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /**
     * 服务器状态统计的“去重玩家登记表”：
     * - 每行 = 一个统计主体（登录玩家为 account:<id>，游客为设备UUID）；
     * - 主键查找即可判断是否新玩家/今日是否已计数，避免全库 COUNT 暴力统计；
     * - curLevel 记录主体最后一次进入时的等级，用于等级分布的增量维护与自愈。
     */
    object StatsPlayers : IdTable<String>("MdtStatsPlayers"), WithUpgrade {
        override val version: Int = 2
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val curLevel = varchar("cur_level", 8).default("0")
        val lastJoinDate = varchar("last_join_date", 10).nullable()
        val firstSeenDate = varchar("first_seen_date", 10).nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val lastJoinDateIdx = index(isUnique = false, lastJoinDate)
    }

    /**
     * 每日活跃主体登记：(日期 + 主体) 复合主键。
     *
     * 每个主体每天最多一行，因此“某日游玩人数”= 该日行数（有界：单日行数 = 当日活跃人数），
     * 近 N 天人数曲线 = 日期区间扫描（14 天 ≈ 14 天 × 日均活跃人数），**不需要全表 COUNT**。
     * 行数随日期推进线性增长，由 pruneServerStats 按保留窗口裁剪。
     */
    object StatsActivePlayers : Table("MdtStatsActivePlayers") {
        val date = varchar("date", 10)
        val uid = varchar("subject_uid", UID_LENGTH)
        val hour = integer("hour").default(0)
        override val primaryKey: PrimaryKey = PrimaryKey(date, uid)
    }

    /**
     * 每日汇总：逐日累计的“履历数据”中**无法从现有表推导**的部分。
     *
     * 只保留事件驱动增量（聊天/人流量/游玩时长/峰值在线）；帖子、评论、点赞、认可直接
     * 从各自业务表按日期区间聚合（见 loadStatsForumDaily），因此这里不重复存一份。
     * 只有当天行会被更新；近 N 天汇总 = 日期区间内几十行求和。
     */
    object StatsDaily : Table("MdtStatsDaily") {
        val date = varchar("date", 10)
        val joins = long("joins").default(0L)
        val chatMessages = long("chat_messages").default(0L)
        val playMillis = long("play_millis").default(0L)
        val peakOnline = integer("peak_online").default(0)
        override val primaryKey: PrimaryKey = PrimaryKey(date)
    }

    /**
     * 每小时明细：(日期 + 小时) 复合主键，只保留最近 STATS_HOURLY_KEEP_DAYS 天。
     * 支撑“一天内 24 小时人数/人流量折线图”与跨天的近 24 小时走势。
     */
    object StatsHourly : Table("MdtStatsHourly") {
        val date = varchar("date", 10)
        val hour = integer("hour")
        val joins = long("joins").default(0L)
        val peakOnline = integer("peak_online").default(0)
        override val primaryKey: PrimaryKey = PrimaryKey(date, hour)
    }

    /**
     * 每玩家界面/个性化偏好（2026-09-13 新增）。
     *
     * 目前承载帖子系统的界面缩放（百分数）；业务脚本负责内存缓存与合并落盘，
     * 这里只提供一次性读写，避免菜单交互每次都走一次数据库事务。
     */
    object PlayerUiPrefs : IdTable<String>("MdtPlayerUiPrefs") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val forumScalePct = integer("forum_scale_pct").default(100)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 同 IP 最近一次历史身份（从 MdtSettings 拆出，按 expires_at 清理 30 天前记录）。 */
    object IpLastIdentities : IdTable<String>("MdtIpLastIdentities") {
        override val id: Column<EntityID<String>> = varchar("ip", 64).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val subjectKey = varchar("subject_key", UID_LENGTH)
        val displayId = varchar("display_id", 32)
        val name = varchar("name", 64).default("")
        val uuid = varchar("uuid", UID_LENGTH).default("")
        val atMs = long("at_ms")
        val expiresAt = timestamp("expires_at").index()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 玩家语言偏好（仅持久化 account:<id>，取代 kvStore.mv）。 */
    object PlayerLangs : IdTable<String>("MdtPlayerLangs") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val lang = varchar("lang", 32)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 带 TTL 过期的轻量 KV 状态（邮箱限流/引导关闭/入服提示/删帖删除频控）。 */
    object KvExpirable : IdTable<String>("MdtKvExpirable") {
        override val id: Column<EntityID<String>> = varchar("key", 128).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val value = text("value", eagerLoading = true)
        val expiresAt = timestamp("expires_at").index()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 服内 Wiki 结构化词条表（取代 MdtSettings 中 wiki.page.* 碎片键）。 */
    object WikiPages : IdTable<String>("MdtWikiPages") {
        override val id: Column<EntityID<String>> = varchar("id", CODE_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val title = varchar("title", 128)
        val body = text("body", eagerLoading = true)
        val preview = varchar("preview", 192).default("")
        val history = text("history", eagerLoading = true).default("")
        val bodyLength = integer("body_length").default(0)
        val updatedBy = varchar("updated_by", 64).default("系统")
        val protected = bool("protected").default(false)
        val deleted = bool("deleted").default(false).index()
        val deletedMeta = text("deleted_meta", eagerLoading = true).nullable()
        val sortOrder = integer("sort_order").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 惩罚体系检举限制记录（取代 MdtSettings 中 punishment.report.bans 多行文本）。 */
    object PunishmentReports : IdTable<String>("MdtPunishmentReports") {
        override val id: Column<EntityID<String>> = varchar("subject_uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val name = varchar("name", 64).default("")
        val untilMillis = long("until_millis").default(0L)
        val strikeCount = integer("strike_count").default(0)
        val voteStartUntilMillis = long("vote_start_until_millis").default(0L)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 每日签到记录：同一账号同一天最多一条记录。 */
    object SignInDailyRecords : IntIdTable("MdtSignInDaily") {
        val signDate = varchar("sign_date", 10)
        val uid = varchar("subject_uid", UID_LENGTH)
        val playerName = varchar("player_name", 64)
        val mode = varchar("mode", 16)
        val trustLevelCode = varchar("trust_level_code", 8)
        val baseMdc = integer("base_mdc")
        val multiplierTenths = integer("multiplier_tenths")
        val theoreticalDelta = integer("theoretical_delta")
        val actualDelta = integer("actual_delta")
        val wasClamped = bool("was_clamped").default(false)
        val settledAt = timestamp("settled_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(signDate, uid)
        val dateModeIdx = index(isUnique = false, signDate, mode)
        val dateDeltaIdx = index(isUnique = false, signDate, actualDelta, id)
        val dateSettledIdx = index(isUnique = false, signDate, settledAt)
        val uidIdx = index(isUnique = false, uid)
    }

    /** 每周工资签到记录：同一账号同一自然周最多一条记录。 */
    object SignInWeeklyRecords : IntIdTable("MdtSignInWeekly") {
        val weekKey = varchar("week_key", 16)
        val uid = varchar("subject_uid", UID_LENGTH)
        val playerName = varchar("player_name", 64)
        val trustLevelCode = varchar("trust_level_code", 8)
        val amount = integer("amount")
        val claimedAt = timestamp("claimed_at").defaultExpression(CurrentTimestamp)
        val unique = uniqueIndex(weekKey, uid)
        val uidIdx = index(isUnique = false, uid)
    }

    /** 游戏内邮件主表（禁用级联删除外键，采用逻辑删除与发送者快照）。 */
    object MailMessages : IntIdTable("MdtMail") {
        val title = varchar("title", 128)
        val body = text("body", eagerLoading = true)
        val templateKey = varchar("template_key", 64).nullable()
        val slotsJson = text("slots_json", eagerLoading = true).default("")
        val senderUid = varchar("sender_uid", UID_LENGTH).index()
        val senderName = varchar("sender_name", 64)
        val senderLevel = varchar("sender_level", 16)
        val senderMode = varchar("sender_mode", 16).default("SERVER")
        val targetMode = varchar("target_mode", 16)
        val targetCount = integer("target_count").default(0)
        val perPersonMdc = integer("per_person_mdc").default(0)
        val backfillPolicy = varchar("backfill_policy", 16).default("NONE")
        val claimDeadline = timestamp("claim_deadline").nullable()
        val status = varchar("status", 16).default("ACTIVE").index()
        val sentAt = timestamp("sent_at").defaultExpression(CurrentTimestamp).index()
        val recalledAt = timestamp("recalled_at").nullable()
        val recalledByUid = varchar("recalled_by_uid", UID_LENGTH).nullable()
        val recalledByName = varchar("recalled_by_name", 64).nullable()
        val deleted = bool("deleted").default(false).index()
    }

    /** 游戏内邮件收件人与领取状态表（禁用级联外键，唯一索引保证幂等）。 */
    object MailRecipients : IntIdTable("MdtMailRecipient") {
        val mailId = integer("mail_id").index()
        val recipientUid = varchar("recipient_uid", UID_LENGTH).index()
        val status = varchar("status", 16).default("UNCLAIMED").index()
        val isBackfilled = bool("is_backfilled").default(false)
        val readAt = timestamp("read_at").nullable()
        val claimedAt = timestamp("claimed_at").nullable()
        val deleted = bool("deleted").default(false).index()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val uniqueRecipient = uniqueIndex(mailId, recipientUid)
        val inboxIdx = index(isUnique = false, recipientUid, status, deleted)
    }

    /** 游戏内邮件奖励附件明细表（禁用级联外键）。 */
    object MailRewards : IntIdTable("MdtMailReward") {
        val mailId = integer("mail_id").index()
        val rewardType = varchar("reward_type", 32)
        val amount = integer("amount")
        val metaJson = text("meta_json", eagerLoading = true).default("")
        val sortOrder = integer("sort_order").default(0)
    }

    /** 游戏内邮件操作审计日志表。 */
    object MailAudits : IntIdTable("MdtMailAudit") {
        val action = varchar("action", 32).index()
        val actorUid = varchar("actor_uid", UID_LENGTH).index()
        val actorName = varchar("actor_name", 64)
        val mailId = integer("mail_id").nullable().index()
        val targetUid = varchar("target_uid", UID_LENGTH).nullable().index()
        val detail = text("detail", eagerLoading = true).default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp).index()
    }

    /** 邮件发放的抽奖券批次表（支持 FEFO 按最早截止时间扣减）。 */
    object MailTicketLots : IntIdTable("MdtMailTicketLot") {
        val ownerUid = varchar("owner_uid", UID_LENGTH).index()
        val mailId = integer("mail_id").index()
        val totalCount = integer("total_count")
        val remainingCount = integer("remaining_count")
        val expiresAt = timestamp("expires_at").nullable().index()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val fefoIdx = index(isUnique = false, ownerUid, remainingCount, expiresAt)
    }

    /** 未注册 3++/4 级管理员的双因子凭据表（UUID + USID 绑定）。 */
    object MailStaffCredentials : IdTable<String>("MdtMailStaffCredentials") {
        override val id: Column<EntityID<String>> = varchar("uuid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val usid = varchar("usid", 64)
        val levelCode = varchar("level_code", 8).default("3++")
        val boundByUid = varchar("bound_by_uid", UID_LENGTH)
        val boundByName = varchar("bound_by_name", 64)
        val enabled = bool("enabled").default(true)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 股票市场全局状态表（单行 global，记录当前有效交易日、累计对局时长与做市/保险池余额）。 */
    object StockMarketState : IdTable<String>("MdtStockMarketState") {
        override val id: Column<EntityID<String>> = varchar("key", 32).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val tradingDay = integer("trading_day").default(1)
        val activeRoundMillis = long("active_round_millis").default(0L)
        val lastMakerDay = integer("last_maker_day").default(1)
        val makerDailyNetSpentMdc = long("maker_daily_net_spent_mdc").default(0L)
        val insurancePoolMdc = long("insurance_pool_mdc").default(0L)
        val burnedFeeMdc = long("burned_fee_mdc").default(0L)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 股票上市标的表（价格字段采用千分位毫MDC整型存储以支持小数精确跳动，玩家资金均按整数MDC四舍五入结算）。 */
    object StockSymbols : IdTable<String>("MdtStockSymbols"), WithUpgrade {
        override val version: Int = 2
        override val id: Column<EntityID<String>> = varchar("symbol", 16).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val name = varchar("name", 48)
        val sector = varchar("sector", 32)
        val isIndex = bool("is_index").default(false)
        val totalShares = long("total_shares").default(100_000L)
        val makerShares = long("maker_shares").default(60_000L)
        val basePriceMilli = long("base_price_milli").default(100_000L)
        val lastPriceMilli = long("last_price_milli").default(100_000L)
        val anchorPriceMilli = long("anchor_price_milli").default(100_000L)
        val prevCloseMilli = long("prev_close_milli").default(100_000L)
        val dayOpenMilli = long("day_open_milli").default(100_000L)
        val dayHighMilli = long("day_high_milli").default(100_000L)
        val dayLowMilli = long("day_low_milli").default(100_000L)
        val dayVolume = long("day_volume").default(0L)
        val dayTurnoverMdc = long("day_turnover_mdc").default(0L)
        val status = varchar("status", 16).default("ACTIVE")
        val ipoListedDay = integer("ipo_listed_day").default(0)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 玩家证券资金账户表（全部资金均为整数 MDC）。 */
    object StockAccounts : IdTable<String>("MdtStockAccounts"), WithUpgrade {
        // v4: 新增单日转出累计与最近转出时间，用于单日转出上限与转出冷却风控。
        override val version: Int = 4
        override val id: Column<EntityID<String>> = varchar("uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val availableMdc = long("available_mdc").default(0L)
        val frozenMdc = long("frozen_mdc").default(0L)
        val transferDayKey = varchar("transfer_day_key", 16).default("")
        val dailyTransferInMdc = long("daily_transfer_in_mdc").default(0L)
        val dailyTransferOutMdc = long("daily_transfer_out_mdc").default(0L)
        val lastTransferOutAt = timestamp("last_transfer_out_at").nullable()
        val marginProfitDayKey = varchar("margin_profit_day_key", 16).default("")
        val dailyMarginNetProfitMdc = long("daily_margin_net_profit_mdc").default(0L)
        val totalFeesPaidMdc = long("total_fees_paid_mdc").default(0L)
        val lastIp = varchar("last_ip", 64).default("")
        val lastIpUpdatedAt = timestamp("last_ip_updated_at").nullable()
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 玩家现货持仓表（禁用级联外键，包含 T+1 锁仓与挂单冻结股份）。 */
    object StockPositions : IntIdTable("MdtStockPositions") {
        val uid = varchar("uid", UID_LENGTH)
        val symbol = varchar("symbol", 16)
        val totalShares = long("total_shares").default(0L)
        val frozenShares = long("frozen_shares").default(0L)
        val t1LockedShares = long("t1_locked_shares").default(0L)
        val unlockDay = integer("unlock_day").default(1)
        val avgCostMilli = long("avg_cost_milli").default(0L)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val uniquePos = uniqueIndex(uid, symbol)
        val symbolIdx = index(isUnique = false, symbol)
    }

    /** 股票现货订单簿表（冻结资金与累计手续费全部按整数 MDC 精确记账）。 */
    object StockOrders : IntIdTable("MdtStockOrders") {
        val uid = varchar("uid", UID_LENGTH).index()
        val playerName = varchar("player_name", 64).default("")
        val symbol = varchar("symbol", 16).index()
        val side = varchar("side", 8)
        val orderType = varchar("order_type", 8)
        val limitPriceMilli = long("limit_price_milli")
        val qty = long("qty")
        val filledQty = long("filled_qty").default(0L)
        val filledNotionalMdc = long("filled_notional_mdc").default(0L)
        val feeChargedMdc = long("fee_charged_mdc").default(0L)
        val frozenRemainingMdc = long("frozen_remaining_mdc").default(0L)
        val status = varchar("status", 16).default("OPEN")
        val tradingDay = integer("trading_day")
        val clientReqId = varchar("client_req_id", 64).default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val bookIdx = index(isUnique = false, symbol, status, side, limitPriceMilli)
        val reqIdx = index(isUnique = false, uid, clientReqId)
    }

    /** 股票交易日 K 线归档表。 */
    object StockBars : IntIdTable("MdtStockBars"), WithUpgrade {
        override val version: Int = 2
        val symbol = varchar("symbol", 16)
        val tradingDay = integer("trading_day")
        val openMilli = long("open_milli")
        val highMilli = long("high_milli")
        val lowMilli = long("low_milli")
        val closeMilli = long("close_milli")
        val volume = long("volume").default(0L)
        val turnoverMdc = long("turnover_mdc").default(0L)
        val recordedAt = timestamp("recorded_at").defaultExpression(CurrentTimestamp)
        val uniqueBar = uniqueIndex(symbol, tradingDay)
        val dayIdx = index(isUnique = false, tradingDay)
    }

    /** 股票银证划转、成交与日结审计流水表（禁用级联外键）。 */
    object StockAudits : IntIdTable("MdtStockAudits") {
        val action = varchar("action", 24).index()
        val uid = varchar("uid", UID_LENGTH).index()
        val symbol = varchar("symbol", 16).nullable().index()
        val qty = long("qty").default(0L)
        val priceMilli = long("price_milli").default(0L)
        val mdcDelta = long("mdc_delta").default(0L)
        val feeMdc = long("fee_mdc").default(0L)
        val detail = varchar("detail", 256).default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp).index()
    }

    /** 逐仓杠杆多空持仓表（最高 1000x，严禁穿仓）。 */
    object StockMarginPositions : IntIdTable("MdtStockMarginPositions") {
        val uid = varchar("uid", UID_LENGTH).index()
        val symbol = varchar("symbol", 16).index()
        val side = varchar("side", 8)
        val leverage = integer("leverage")
        val marginMdc = long("margin_mdc")
        val notionalMdc = long("notional_mdc")
        val entryPriceMilli = long("entry_price_milli")
        val openedDay = integer("opened_day")
        val maintPct = integer("maint_pct")
        val status = varchar("status", 16).default("OPEN").index()
        val closePriceMilli = long("close_price_milli").default(0L)
        val realizedPnlMdc = long("realized_pnl_mdc").default(0L)
        val settlePayoutMdc = long("settle_payout_mdc").default(0L)
        val closedReason = varchar("closed_reason", 64).default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val closedAt = timestamp("closed_at").nullable()
    }

    /** 股市突发财经新闻与基本面冲击事件表。 */
    object StockNews : IntIdTable("MdtStockNews") {
        val tradingDay = integer("trading_day").index()
        val symbol = varchar("symbol", 16).index()
        val headline = varchar("headline", 128)
        val impactBps = integer("impact_bps")
        val oldAnchorMilli = long("old_anchor_milli")
        val newAnchorMilli = long("new_anchor_milli")
        val origin = varchar("origin", 24).default("AUTO")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp).index()
    }

    /** 新股 IPO 发行标的表。 */
    object StockIpoOffers : IntIdTable("MdtStockIpoOffers") {
        val symbol = varchar("symbol", 16).index()
        val name = varchar("name", 48)
        val sector = varchar("sector", 32)
        val issuePriceMilli = long("issue_price_milli")
        val offerShares = long("offer_shares")
        val totalShares = long("total_shares")
        val startDay = integer("start_day")
        val endDay = integer("end_day")
        val status = varchar("status", 16).default("OPEN").index()
        val listedDay = integer("listed_day").default(0)
        val totalSubscribedMdc = long("total_subscribed_mdc").default(0L)
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val settledAt = timestamp("settled_at").nullable()
    }

    /** 玩家 IPO 申购认缴记录表（整数 MDC 冻结与配售退还）。 */
    object StockIpoSubs : IntIdTable("MdtStockIpoSubs") {
        val offerId = integer("offer_id").index()
        val uid = varchar("uid", UID_LENGTH).index()
        val playerName = varchar("player_name", 64).default("")
        val committedMdc = long("committed_mdc")
        val allocatedShares = long("allocated_shares").default(0L)
        val spentMdc = long("spent_mdc").default(0L)
        val refundedMdc = long("refunded_mdc").default(0L)
        val status = varchar("status", 16).default("PENDING").index()
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    fun tables(): Array<Table> = arrayOf(
        Accounts,
        AccountBindings,
        PlayerSubjects,
        TrustProfiles,
        SeniorityProfiles,
        ReputationStats,
        ReputationDaily,
        RecognitionStats,
        RecognitionPairs,
        RecognitionDaily,
        TitleDefinitions,
        PlayerTitles,
        EquippedTitles,
        PlayerAchievements,
        CustomAchievements,
        ShopPurchaseStats,
        TitleShopItems,
        PlayerSkills,
        RandomForms,
        MutedPlayers,
        ForumSections,
        ForumPosts,
        ForumComments,
        ForumAuthorStats,
        RedPackets,
        RedPacketClaims,
        IpAccountBindings,
        Settings,
        PlayerUiPrefs,
        StatsPlayers,
        StatsActivePlayers,
        StatsDaily,
        StatsHourly,
        IpLastIdentities,
        PlayerLangs,
        KvExpirable,
        WikiPages,
        PunishmentReports,
        SignInDailyRecords,
        SignInWeeklyRecords,
        MailMessages,
        MailRecipients,
        MailRewards,
        MailAudits,
        MailTicketLots,
        MailStaffCredentials,
        StockMarketState,
        StockSymbols,
        StockAccounts,
        StockPositions,
        StockOrders,
        StockBars,
        StockAudits,
        StockMarginPositions,
        StockNews,
        StockIpoOffers,
        StockIpoSubs,
    )

    val SHANGHAI_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    const val STAFF_UID_PREFIX = "staff:"
    const val DAILY_MAIL_MDC_LIMIT = 500
    const val STALE_DISPATCHING_MAIL_MINUTES = 5L

    private fun now(): Instant = Instant.now()

    fun shanghaiTodayStartInstant(reference: Instant = now()): Instant =
        reference.atZone(SHANGHAI_ZONE).toLocalDate().atStartOfDay(SHANGHAI_ZONE).toInstant()

    fun shanghaiDateString(reference: Instant = now()): String =
        reference.atZone(SHANGHAI_ZONE).toLocalDate().toString()

    fun staffSubjectUid(gameUuid: String): String = "$STAFF_UID_PREFIX$gameUuid"

    fun isStaffSubjectUid(uid: String?): Boolean =
        !uid.isNullOrBlank() && uid.startsWith(STAFF_UID_PREFIX) && uid.length > STAFF_UID_PREFIX.length

    fun isMailEligibleUid(uid: String?): Boolean =
        isPersistentAccountUid(uid) || isStaffSubjectUid(uid)

    fun isPersistentAccountUid(uid: String?): Boolean {
        if (uid.isNullOrBlank() || !uid.startsWith("account:")) return false
        val accountId = uid.substringAfter("account:").toIntOrNull() ?: return false
        return accountId > 0
    }

    fun accountSubjectUid(accountId: Int): String = "account:$accountId"

    private fun accountIdFromSubjectUid(uid: String?): Int? {
        if (!isPersistentAccountUid(uid)) return null
        return uid!!.substringAfter("account:").toIntOrNull()
    }

    private fun slowDbCaller(): String {
        val self = MdtStorage::class.java.name
        return Thread.currentThread().stackTrace.firstOrNull {
            it.className == self && it.methodName !in setOf("transaction", "slowDbCaller")
        }?.methodName ?: "unknown"
    }

    private fun mainThreadViolationStack(): String {
        val self = MdtStorage::class.java.name
        return Thread.currentThread().stackTrace
            .asSequence()
            .filter { frame ->
                val cls = frame.className
                !cls.startsWith("java.lang.Thread") &&
                    cls != self &&
                    !cls.startsWith("org.jetbrains.exposed.") &&
                    !cls.startsWith("kotlin.") &&
                    !cls.startsWith("kotlinx.")
            }
            .take(6)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            .ifBlank { "unknown" }
    }

    private fun <T> transaction(block: Transaction.() -> T): T {
        val threadName = Thread.currentThread().name
        if (threadName == "HeadlessApplication") {
            dbLogger.warning("[数据库][主线程违规] ${slowDbCaller()} 在主线程发起数据库事务 | stack=${mainThreadViolationStack()}")
        }
        val start = System.nanoTime()
        var error: Throwable? = null
        try {
            return exposedTransaction(DBApi.db.get()) { block() }
        } catch (t: Throwable) {
            error = t
            throw t
        } finally {
            val costMs = (System.nanoTime() - start) / 1_000_000L
            if (costMs >= SLOW_DB_TRANSACTION_WARN_MS) {
                val level = if (costMs >= VERY_SLOW_DB_TRANSACTION_WARN_MS) "严重慢事务" else "慢事务"
                val failed = error?.let { " failed=${it.javaClass.simpleName}: ${it.message}" } ?: ""
                dbLogger.warning("[数据库] $level: ${slowDbCaller()} cost=${costMs}ms thread=$threadName$failed")
            }
        }
    }

    private fun isRetryableDeadlockOrSerialization(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is SQLException && cur.sqlState in setOf("40P01", "40001")) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /** 仅用于无副作用重入的安全数据库事务（遇 PostgreSQL 死锁/序列化冲突 40P01/40001 时短退避重试）。 */
    private fun <T> transactionWithDeadlockRetry(maxAttempts: Int = 3, block: Transaction.() -> T): T {
        val attempts = maxAttempts.coerceIn(1, 5)
        var lastError: Throwable? = null
        for (attempt in 1..attempts) {
            try {
                return transaction(block)
            } catch (t: Throwable) {
                lastError = t
                if (attempt >= attempts || !isRetryableDeadlockOrSerialization(t)) throw t
                dbLogger.warning("[数据库][死锁重试] 第 $attempt 次遇到并发冲突 (${t.message}), 将短暂退避重试")
                if (Thread.currentThread().name != "HeadlessApplication") {
                    runCatching { Thread.sleep(15L * attempt) }
                }
            }
        }
        throw lastError ?: IllegalStateException("Unexpected retry exit")
    }

    private fun ResultRow.toAccountRecord() = AccountRecord(
        id = get(Accounts.id).value,
        qq = get(Accounts.username),
        passwordHash = get(Accounts.passwordHash),
        status = get(Accounts.status),
    )

    private fun findAccountByIdInTx(accountId: Int): AccountRecord? =
        Accounts.selectAll().where { Accounts.id eq accountId }.firstOrNull()?.toAccountRecord()

    fun findAccountById(accountId: Int): AccountRecord? = transaction { findAccountByIdInTx(accountId) }

    private fun ResultRow.toIpAccountBindingRecord(): IpAccountBindingRecord {
        val accountId = get(IpAccountBindings.account).value
        return IpAccountBindingRecord(
            ip = get(IpAccountBindings.id).value,
            accountId = accountId,
            accountQq = findAccountByIdInTx(accountId)?.qq,
            lastName = get(IpAccountBindings.lastName),
            lastUuid = get(IpAccountBindings.lastUuid),
            lastUsid = get(IpAccountBindings.lastUsid),
            firstSeenAt = get(IpAccountBindings.firstSeenAt),
            lastSeenAt = get(IpAccountBindings.lastSeenAt),
        )
    }

    private fun getIpAccountBindingInTx(ip: String): IpAccountBindingRecord? =
        IpAccountBindings.selectAll().where { IpAccountBindings.id eq ip }
            .firstOrNull()
            ?.toIpAccountBindingRecord()

    fun getIpAccountBinding(ip: String): IpAccountBindingRecord? = transaction {
        getIpAccountBindingInTx(ip)
    }

    fun bindIpToAccount(
        ip: String,
        accountId: Int,
        lastName: String? = null,
        uuid: String? = null,
        usid: String? = null,
    ): IpAccountBindResult = transaction {
        val accountEntity = EntityID(accountId, Accounts)
        val loginAt = now()
        val old = IpAccountBindings.selectAll().where { IpAccountBindings.id eq ip }.firstOrNull()
        if (old == null) {
            IpAccountBindings.insert {
                it[id] = ip
                it[account] = accountEntity
                it[IpAccountBindings.lastName] = lastName
                it[lastUuid] = uuid
                it[lastUsid] = usid
                it[firstSeenAt] = loginAt
                it[lastSeenAt] = loginAt
            }
            return@transaction IpAccountBindResult(true, getIpAccountBindingInTx(ip), "已绑定IP到账号")
        }

        val oldAccountId = old[IpAccountBindings.account].value
        if (oldAccountId != accountId) {
            return@transaction IpAccountBindResult(false, old.toIpAccountBindingRecord(), "该IP已绑定其他账号")
        }

        IpAccountBindings.update({ IpAccountBindings.id eq ip }) {
            it[IpAccountBindings.lastName] = lastName
            it[lastUuid] = uuid
            it[lastUsid] = usid
            it[lastSeenAt] = loginAt
        }
        IpAccountBindResult(true, getIpAccountBindingInTx(ip), "IP账号绑定已更新")
    }

    fun deleteIpAccountBinding(ip: String): Boolean = transaction {
        IpAccountBindings.deleteWhere { IpAccountBindings.id eq ip } > 0
    }

    fun findAccountByQq(qq: String): AccountRecord? = transaction {
        Accounts.selectAll().where { Accounts.username eq qq }.firstOrNull()?.toAccountRecord()
    }

    fun createAccount(qq: String, passwordHash: String): AccountRecord? = transaction {
        if (Accounts.selectAll().where { Accounts.username eq qq }.any()) return@transaction null
        val accountId = Accounts.insertAndGetId {
            it[username] = qq
            it[Accounts.passwordHash] = passwordHash
            it[status] = "normal"
        }.value
        AccountBindings.insert {
            it[account] = EntityID(accountId, Accounts)
            it[type] = "QQ"
            it[identifier] = qq
            it[verified] = true
        }
        findAccountByIdInTx(accountId)
    }

    fun updateAccountPassword(accountId: Int, passwordHash: String): Boolean = transaction {
        Accounts.update({ Accounts.id eq accountId }) {
            it[Accounts.passwordHash] = passwordHash
        } > 0
    }

    fun updateAccountPasswordByQq(qq: String, passwordHash: String): Boolean = transaction {
        Accounts.update({ Accounts.username eq qq }) {
            it[Accounts.passwordHash] = passwordHash
        } > 0
    }

    /**
     * 更新账号密码，并吊销该账号名下游戏 UUID 的设备自动登录绑定。
     *
     * 只清 [PlayerSubjects] 中 `account = 该账号` 的游戏 UUID 行：把 `account` 置空，
     * 保留 `account:<id>` 主体行与 last_ip/last_usid 等排查元数据；行还在但已无账号归属，
     * [autoLoginByDevice] 因此不再命中，相关设备下次进服必须手动 /login，
     * 登录成功时由 [recordAccountLogin] 重新写入绑定。
     * 若传入 [keepGameUuid]，则保留该设备的自动登录绑定，仅吊销其余设备（用于玩家自助改密）。
     *
     * 密码更新与绑定吊销在同一事务内完成，避免"密码已改、旧设备凭据未清"的半成功状态。
     *
     * @return 吊销的设备绑定数；账号不存在时返回 null。
     */
    fun resetAccountPasswordAndRevokeDeviceBindings(
        accountId: Int,
        passwordHash: String,
        keepGameUuid: String? = null,
    ): Int? = transaction {
        val updated = Accounts.update({ Accounts.id eq accountId }) {
            it[Accounts.passwordHash] = passwordHash
        } > 0
        if (!updated) return@transaction null
        val accountEntity = EntityID(accountId, Accounts)
        val accountSubjectUid = accountSubjectUid(accountId)
        val keepUuid = keepGameUuid?.trim()?.takeIf { it.isNotEmpty() }
        val updatedAtNow = now()
        PlayerSubjects.update({
            val base = (PlayerSubjects.account eq accountEntity) and (PlayerSubjects.id neq accountSubjectUid)
            if (keepUuid != null) base and (PlayerSubjects.id neq keepUuid) else base
        }) {
            it[PlayerSubjects.account] = null
            it[PlayerSubjects.updatedAt] = updatedAtNow
        }
    }

    private fun deleteSubjectBusinessDataInTx(subjectUid: String) {
        val ownedTitleCodes = PlayerTitles.selectAll().where { PlayerTitles.uid eq subjectUid }
            .map { it[PlayerTitles.titleCode] }

        val authoredPostIds = ForumPosts.selectAll().where { ForumPosts.authorUid eq subjectUid }
            .map { it[ForumPosts.id].value }
        authoredPostIds.forEach { deleteForumPostInTx(it) }
        ForumComments.deleteWhere { ForumComments.authorUid eq subjectUid }
        ForumAuthorStats.deleteWhere { ForumAuthorStats.id eq subjectUid }

        val sentPacketIds = RedPackets.selectAll().where { RedPackets.senderUid eq subjectUid }
            .map { it[RedPackets.id].value }
        sentPacketIds.forEach { packetId ->
            RedPacketClaims.deleteWhere { RedPacketClaims.packet eq EntityID(packetId, RedPackets) }
        }
        RedPacketClaims.deleteWhere { RedPacketClaims.claimerUid eq subjectUid }
        RedPackets.deleteWhere { RedPackets.senderUid eq subjectUid }

        TrustProfiles.deleteWhere { TrustProfiles.id eq subjectUid }
        SeniorityProfiles.deleteWhere { SeniorityProfiles.id eq subjectUid }
        ReputationStats.deleteWhere { ReputationStats.id eq subjectUid }
        ReputationDaily.deleteWhere { (ReputationDaily.fromUid eq subjectUid) or (ReputationDaily.targetUid eq subjectUid) }
        RecognitionStats.deleteWhere { RecognitionStats.id eq subjectUid }
        RecognitionPairs.deleteWhere { (RecognitionPairs.fromUid eq subjectUid) or (RecognitionPairs.targetUid eq subjectUid) }
        RecognitionDaily.deleteWhere { (RecognitionDaily.fromUid eq subjectUid) or (RecognitionDaily.targetUid eq subjectUid) }
        PlayerTitles.deleteWhere { PlayerTitles.uid eq subjectUid }
        EquippedTitles.deleteWhere { EquippedTitles.id eq subjectUid }
        PlayerAchievements.deleteWhere { PlayerAchievements.uid eq subjectUid }
        ShopPurchaseStats.deleteWhere { ShopPurchaseStats.uid eq subjectUid }
        PlayerSkills.deleteWhere { PlayerSkills.uid eq subjectUid }
        RandomForms.deleteWhere { RandomForms.id eq subjectUid }
        PlayerUiPrefs.deleteWhere { PlayerUiPrefs.id eq subjectUid }
        PlayerLangs.deleteWhere { PlayerLangs.id eq subjectUid }
        MutedPlayers.deleteWhere { MutedPlayers.id eq subjectUid }
        SignInDailyRecords.deleteWhere { SignInDailyRecords.uid eq subjectUid }
        SignInWeeklyRecords.deleteWhere { SignInWeeklyRecords.uid eq subjectUid }
        cleanupStockSubjectInTx(subjectUid)

        ownedTitleCodes
            .filter { it.startsWith("shop_custom_") }
            .forEach { code ->
                val stillOwned = PlayerTitles.selectAll().where { PlayerTitles.titleCode eq code }.any()
                if (!stillOwned) TitleDefinitions.deleteWhere { TitleDefinitions.id eq code }
            }
    }

    private fun sha256Hex(value: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun deleteAccountBusinessDataInTx(accountId: Int, accountEntity: EntityID<Int>, accountQq: String? = null) {
        val accountSubjectUid = accountSubjectUid(accountId)
        val boundGameUids = PlayerSubjects.selectAll().where { PlayerSubjects.account eq accountEntity }
            .map { it[PlayerSubjects.id].value }
        val allSubjectUids = (listOf(accountSubjectUid) + boundGameUids).distinct()
        // 严格遵循 股票全局锁 -> UID 升序锁 -> 业务子表清理，防止与交易/风控产生锁序反转死锁
        val ts = lockGlobalStockMarketInTx()
        lockStockSubjectsSortedInTx(*allSubjectUids.toTypedArray(), ts = ts)

        allSubjectUids
            .forEach { deleteSubjectBusinessDataInTx(it) }

        val boundEmail = Settings.selectAll().where { Settings.id eq "email.bind.$accountId" }
            .firstOrNull()?.get(Settings.value)?.trim()?.lowercase()
        val emailKeysToDelete = mutableListOf(
            "email.bind.$accountId",
            "email.lock.$accountId",
            "email.reward.$accountId",
            "email.prompt.bind.dismissed.$accountId",
        )
        if (!boundEmail.isNullOrBlank()) {
            emailKeysToDelete += "email.index.${sha256Hex(boundEmail)}"
            val emailQq = boundEmail.substringBefore('@').trim()
            if (emailQq.isNotEmpty()) emailKeysToDelete += "qq.index.$emailQq"
        }
        if (!accountQq.isNullOrBlank()) {
            emailKeysToDelete += "qq.index.${accountQq.trim()}"
        }
        Settings.deleteWhere { Settings.id inList emailKeysToDelete.distinct() }
        KvExpirable.deleteWhere { KvExpirable.id eq "email.prompt.bind.dismissed.$accountId" }

        PlayerSubjects.deleteWhere { (PlayerSubjects.id eq accountSubjectUid) or (PlayerSubjects.account eq accountEntity) }
        IpAccountBindings.deleteWhere { IpAccountBindings.account eq accountEntity }
    }

    fun deleteAccount(accountId: Int): Boolean = transactionWithDeadlockRetry {
        val accountRow = Accounts.selectAll().where { Accounts.id eq accountId }.firstOrNull() ?: return@transactionWithDeadlockRetry false
        val accountEntity = accountRow[Accounts.id]
        deleteAccountBusinessDataInTx(accountId, accountEntity, accountRow[Accounts.username])
        AccountBindings.deleteWhere { AccountBindings.account eq accountEntity }
        Accounts.deleteWhere { Accounts.id eq accountId } > 0
    }

    fun deleteAccountByQq(qq: String): AccountRecord? = transactionWithDeadlockRetry {
        val accountRow = Accounts.selectAll().where { Accounts.username eq qq }.firstOrNull()
            ?: return@transactionWithDeadlockRetry null
        val account = accountRow.toAccountRecord()
        val accountEntity = accountRow[Accounts.id]
        deleteAccountBusinessDataInTx(account.id, accountEntity, account.qq)
        AccountBindings.deleteWhere { AccountBindings.account eq accountEntity }
        Accounts.deleteWhere { Accounts.id eq account.id }
        account
    }

    fun recordAccountLogin(
        gameUuid: String,
        accountId: Int,
        ip: String,
        usid: String,
        lastName: String?,
        minimumTrustLevelCode: String? = null,
        minimumSeniorityLevelCode: String? = null,
    ): String = transaction {
        val accountEntity = EntityID(accountId, Accounts)
        val loginAt = now()
        val existing = PlayerSubjects.selectAll().where { PlayerSubjects.id eq gameUuid }.firstOrNull()
        if (existing == null) {
            PlayerSubjects.insert {
                it[id] = gameUuid
                it[account] = accountEntity
                it[PlayerSubjects.lastName] = lastName
                it[lastIp] = ip
                it[lastUsid] = usid
                it[lastLoginAt] = loginAt
            }
        } else {
            PlayerSubjects.update({ PlayerSubjects.id eq gameUuid }) {
                it[account] = accountEntity
                it[PlayerSubjects.lastName] = lastName
                it[lastIp] = ip
                it[lastUsid] = usid
                it[lastLoginAt] = loginAt
                it[updatedAt] = loginAt
            }
        }
        val subjectUid = accountSubjectUid(accountId)
        val subjectExisting = PlayerSubjects.selectAll().where { PlayerSubjects.id eq subjectUid }.firstOrNull()
        if (subjectExisting == null) {
            PlayerSubjects.insert {
                it[id] = subjectUid
                it[account] = accountEntity
                it[PlayerSubjects.lastName] = lastName
                it[lastIp] = ip
                it[lastUsid] = usid
                it[lastLoginAt] = loginAt
            }
        } else {
            PlayerSubjects.update({ PlayerSubjects.id eq subjectUid }) {
                it[account] = accountEntity
                it[PlayerSubjects.lastName] = lastName
                it[lastIp] = ip
                it[lastUsid] = usid
                it[lastLoginAt] = loginAt
                it[updatedAt] = loginAt
            }
        }
        Accounts.update({ Accounts.id eq accountId }) {
            it[lastLoginAt] = loginAt
        }
        minimumTrustLevelCode?.let { ensureMinimumManualLevelCodeInTx(subjectUid, it) }
        minimumSeniorityLevelCode?.let { ensureMinimumSeniorityLevelCodeInTx(subjectUid, it) }
        subjectUid
    }

    fun getDeviceBindingInfo(gameUuid: String): DeviceBindingInfo? = transaction {
        val row = PlayerSubjects.selectAll().where { PlayerSubjects.id eq gameUuid }.firstOrNull()
            ?: return@transaction null
        val accountId = row[PlayerSubjects.account]?.value ?: return@transaction null
        DeviceBindingInfo(
            accountId = accountId,
            lastUsid = row[PlayerSubjects.lastUsid],
            lastIp = row[PlayerSubjects.lastIp],
        )
    }

    fun autoLoginByDevice(gameUuid: String, usid: String, ip: String? = null): AutoLoginRecord? = transaction {
        val row = PlayerSubjects.selectAll().where { PlayerSubjects.id eq gameUuid }.firstOrNull() ?: return@transaction null
        val accountId = row[PlayerSubjects.account]?.value ?: return@transaction null
        // 自动登录只检查游戏 UUID + USID，不再检查 IP，避免玩家网络变化后频繁重新登录。
        if (row[PlayerSubjects.lastUsid] != usid) return@transaction null
        val account = findAccountByIdInTx(accountId) ?: return@transaction null
        val subjectUid = accountSubjectUid(accountId)
        val cleanIp = ip?.trim()?.takeIf { it.isNotEmpty() && it != "unknown" }
        if (account.status == "normal" && cleanIp != null && row[PlayerSubjects.lastIp] != cleanIp) {
            val loginAt = now()
            PlayerSubjects.update({ PlayerSubjects.id eq gameUuid }) {
                it[lastIp] = cleanIp
                it[lastLoginAt] = loginAt
                it[updatedAt] = loginAt
            }
            PlayerSubjects.update({ PlayerSubjects.id eq subjectUid }) {
                it[lastIp] = cleanIp
                it[lastLoginAt] = loginAt
                it[updatedAt] = loginAt
            }
        }
        AutoLoginRecord(account, subjectUid)
    }

    fun logoutDevice(gameUuid: String): Boolean = transaction {
        PlayerSubjects.deleteWhere { PlayerSubjects.id eq gameUuid } > 0
    }

    fun getAccountForGameUuid(gameUuid: String): AccountRecord? = transaction {
        val accountId = PlayerSubjects.selectAll().where { PlayerSubjects.id eq gameUuid }
            .firstOrNull()?.get(PlayerSubjects.account)?.value ?: return@transaction null
        findAccountByIdInTx(accountId)
    }

    fun getAccountForSubjectUid(subjectUid: String): AccountRecord? = transaction {
        val accountId = PlayerSubjects.selectAll().where { PlayerSubjects.id eq subjectUid }
            .firstOrNull()?.get(PlayerSubjects.account)?.value ?: return@transaction null
        findAccountByIdInTx(accountId)
    }

    private fun subjectNameInTx(uid: String): String? =
        PlayerSubjects.selectAll().where { PlayerSubjects.id eq uid }
            .firstOrNull()
            ?.get(PlayerSubjects.lastName)

    fun getSubjectName(uid: String): String? = transaction {
        subjectNameInTx(uid)
    }

    fun getSubjectNames(uids: Iterable<String>): Map<String, String?> = transaction {
        val fixed = uids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (fixed.isEmpty()) return@transaction emptyMap()
        val found = PlayerSubjects.selectAll().where { PlayerSubjects.id inList fixed }
            .associate { it[PlayerSubjects.id].value to it[PlayerSubjects.lastName] }
        fixed.associateWith { found[it] }
    }

    fun getSubjectLastIp(uid: String): String? = transaction {
        PlayerSubjects.selectAll().where { PlayerSubjects.id eq uid }
            .firstOrNull()
            ?.get(PlayerSubjects.lastIp)
    }

    fun getSetting(key: String): String? = transaction {
        Settings.selectAll().where { Settings.id eq key }.firstOrNull()?.get(Settings.value)
    }

    fun getSettings(keys: Iterable<String>): Map<String, String?> = transaction {
        val normalized = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (normalized.isEmpty()) return@transaction emptyMap()
        val result = normalized.associateWithTo(linkedMapOf<String, String?>()) { null }
        normalized.chunked(400).forEach { chunk ->
            Settings.selectAll().where { Settings.id inList chunk }.forEach { row ->
                result[row[Settings.id].value] = row[Settings.value]
            }
        }
        result
    }

    // ---------- 每玩家界面偏好（帖子系统缩放等，2026-09-13）----------

    /** 读取玩家的帖子系统缩放百分数；无记录返回 null（由调用方决定默认值）。 */
    fun getForumScalePct(uid: String): Int? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        PlayerUiPrefs.selectAll().where { PlayerUiPrefs.id eq uid }
            .firstOrNull()?.get(PlayerUiPrefs.forumScalePct)
    }

    /** 写入玩家的帖子系统缩放百分数（无记录则插入，仅持久化已登录账号）。 */
    fun setForumScalePct(uid: String, pct: Int): Unit = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        val updated = PlayerUiPrefs.update({ PlayerUiPrefs.id eq uid }) {
            it[PlayerUiPrefs.forumScalePct] = pct
            it[PlayerUiPrefs.updatedAt] = now()
        }
        if (updated == 0) {
            PlayerUiPrefs.insertIgnore {
                it[PlayerUiPrefs.id] = uid
                it[PlayerUiPrefs.forumScalePct] = pct
            }
        }
    }

    // ---------- 名字后缀标记（自定义/隐藏管理标）----------
    // 2026-09-12：从脚本会话态改为落库持久化，键值存在 MdtSettings，格式为 JSON 对象 {"主体uid": "标记"}。
    // 标记是任意可见字符串（可能含颜色标记、图标字符），因此用 JSON 而不是分隔符拼接，避免转义问题。

    private const val SUFFIX_MARKS_KEY = "suffix.customMarks"

    /** 读取全部自定义后缀标记（主体 uid → 标记；空字符串表示"隐藏"）。 */
    fun loadCustomSuffixMarks(): Map<String, String> = transaction {
        val raw = Settings.selectAll().where { Settings.id eq SUFFIX_MARKS_KEY }
            .firstOrNull()?.get(Settings.value)
        if (raw.isNullOrBlank()) return@transaction emptyMap()
        runCatching { JsonIO.read(ObjectMap::class.java, raw) as? ObjectMap<*, *> }
            .getOrNull()
            ?.let { map ->
                val out = linkedMapOf<String, String>()
                // ObjectMap 既没有 Kotlin 解构也没有 forEach，用 entries() 显式迭代。
                val it = map.entries().iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    val k = entry.key
                    val v = entry.value
                    if (k != null && v != null) out[k.toString()] = v.toString()
                }
                out
            }
            ?: emptyMap()
    }

    /** 覆盖写入全部自定义后缀标记（整体替换语义，与内存态保持一致）。 */
    fun saveCustomSuffixMarks(marks: Map<String, String>) = transaction {
        val map = ObjectMap<String, String>()
        marks.forEach { (k, v) -> map.put(k, v) }
        setSettingInTx(SUFFIX_MARKS_KEY, JsonIO.write(map))
        Unit
    }

    /** 删除单个主体的后缀标记；返回是否存在过。 */
    fun removeCustomSuffixMark(uid: String): Boolean = transaction {
        val current = loadCustomSuffixMarks()
        if (!current.containsKey(uid)) return@transaction false
        val map = ObjectMap<String, String>()
        current.filterKeys { it != uid }.forEach { (k, v) -> map.put(k, v) }
        setSettingInTx(SUFFIX_MARKS_KEY, JsonIO.write(map))
        true
    }

    private fun setSettingInTx(key: String, value: String?) {
        val fixedKey = key.trim()
        if (fixedKey.isEmpty()) return
        if (value == null) {
            Settings.deleteWhere { Settings.id eq fixedKey }
            return
        }
        val ts = now()
        val updated = Settings.update({ Settings.id eq fixedKey }) {
            it[Settings.value] = value
            it[updatedAt] = ts
        }
        if (updated == 0) {
            val inserted = Settings.insertIgnore {
                it[id] = fixedKey
                it[Settings.value] = value
                it[updatedAt] = ts
            }.insertedCount
            if (inserted == 0) {
                Settings.update({ Settings.id eq fixedKey }) {
                    it[Settings.value] = value
                    it[updatedAt] = ts
                }
            }
        }
    }

    fun setSetting(key: String, value: String?) = transaction {
        setSettingInTx(key, value)
        Unit
    }

    fun setSettings(values: Map<String, String?>) = transaction {
        if (values.isEmpty()) return@transaction
        val normalized = linkedMapOf<String, String?>()
        values.forEach { (key, value) ->
            val k = key.trim()
            if (k.isNotEmpty()) normalized[k] = value
        }
        if (normalized.isEmpty()) return@transaction

        val deleteKeys = normalized.filterValues { it == null }.keys.toList()
        deleteKeys.chunked(400).forEach { chunk ->
            Settings.deleteWhere { Settings.id inList chunk }
        }

        val upserts = normalized.filterValues { it != null }.mapValues { it.value!! }
        if (upserts.isEmpty()) return@transaction
        val ts = now()
        upserts.entries.chunked(400).forEach { chunk ->
            Settings.batchUpsert(chunk, shouldReturnGeneratedValues = false) { (key, value) ->
                this[Settings.id] = key
                this[Settings.value] = value
                this[Settings.updatedAt] = ts
            }
        }
        Unit
    }

    // ---------- 同 IP 历史身份（30 天 TTL，MdtIpLastIdentities）----------

    data class IpLastIdentityRecord(
        val ip: String,
        val subjectKey: String,
        val displayId: String,
        val name: String,
        val uuid: String,
        val atMs: Long,
    )

    fun getIpLastIdentity(ip: String): IpLastIdentityRecord? = transaction {
        val cleanIp = ip.trim().take(64)
        if (cleanIp.isEmpty()) return@transaction null
        val row = IpLastIdentities.selectAll().where { IpLastIdentities.id eq cleanIp }.firstOrNull()
            ?: return@transaction null
        if (!row[IpLastIdentities.expiresAt].isAfter(now())) return@transaction null
        IpLastIdentityRecord(
            ip = row[IpLastIdentities.id].value,
            subjectKey = row[IpLastIdentities.subjectKey],
            displayId = row[IpLastIdentities.displayId],
            name = row[IpLastIdentities.name],
            uuid = row[IpLastIdentities.uuid],
            atMs = row[IpLastIdentities.atMs],
        )
    }

    fun upsertIpLastIdentity(record: IpLastIdentityRecord, keepDays: Long = IP_LAST_IDENTITY_KEEP_DAYS) = transaction {
        val cleanIp = record.ip.trim().take(64)
        if (cleanIp.isEmpty()) return@transaction
        val ts = now()
        val exp = Instant.ofEpochMilli(record.atMs).plus(keepDays.coerceAtLeast(1L), ChronoUnit.DAYS)
        val subj = record.subjectKey.take(UID_LENGTH)
        val disp = record.displayId.take(32)
        val playerName = record.name.take(64)
        val gameUuid = record.uuid.take(UID_LENGTH)
        val updated = IpLastIdentities.update({ IpLastIdentities.id eq cleanIp }) {
            it[subjectKey] = subj
            it[displayId] = disp
            it[name] = playerName
            it[uuid] = gameUuid
            it[atMs] = record.atMs
            it[expiresAt] = exp
            it[updatedAt] = ts
        }
        if (updated == 0) {
            IpLastIdentities.insertIgnore {
                it[id] = cleanIp
                it[subjectKey] = subj
                it[displayId] = disp
                it[name] = playerName
                it[uuid] = gameUuid
                it[atMs] = record.atMs
                it[expiresAt] = exp
                it[updatedAt] = ts
            }
        }
    }

    fun pruneIpLastIdentities(cutoffInstant: Instant = now()): Int = transaction {
        IpLastIdentities.deleteWhere { IpLastIdentities.expiresAt less cutoffInstant }
    }

    // ---------- 玩家语言偏好（MdtPlayerLangs，仅持久化已登录账号）----------

    fun getPlayerLang(uid: String): String? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        PlayerLangs.selectAll().where { PlayerLangs.id eq uid }.firstOrNull()?.get(PlayerLangs.lang)
    }

    fun setPlayerLang(uid: String, lang: String?) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        val fixedLang = lang?.trim()?.take(32)
        if (fixedLang.isNullOrEmpty()) {
            PlayerLangs.deleteWhere { PlayerLangs.id eq uid }
            return@transaction
        }
        val ts = now()
        val updated = PlayerLangs.update({ PlayerLangs.id eq uid }) {
            it[PlayerLangs.lang] = fixedLang
            it[updatedAt] = ts
        }
        if (updated == 0) {
            PlayerLangs.insertIgnore {
                it[id] = uid
                it[PlayerLangs.lang] = fixedLang
                it[updatedAt] = ts
            }
        }
    }

    // ---------- 带过期时间的轻量状态 KV（MdtKvExpirable）----------

    fun getExpirableKv(key: String, nowInstant: Instant = now()): String? = transaction {
        val fixedKey = key.trim().take(128)
        if (fixedKey.isEmpty()) return@transaction null
        val row = KvExpirable.selectAll().where { KvExpirable.id eq fixedKey }.firstOrNull()
            ?: return@transaction null
        if (!row[KvExpirable.expiresAt].isAfter(nowInstant)) return@transaction null
        row[KvExpirable.value]
    }

    fun setExpirableKv(key: String, value: String?, expiresAt: Instant) = transaction {
        val fixedKey = key.trim().take(128)
        if (fixedKey.isEmpty()) return@transaction
        if (value == null) {
            KvExpirable.deleteWhere { KvExpirable.id eq fixedKey }
            return@transaction
        }
        val ts = now()
        val updated = KvExpirable.update({ KvExpirable.id eq fixedKey }) {
            it[KvExpirable.value] = value
            it[KvExpirable.expiresAt] = expiresAt
            it[updatedAt] = ts
        }
        if (updated == 0) {
            val inserted = KvExpirable.insertIgnore {
                it[id] = fixedKey
                it[KvExpirable.value] = value
                it[KvExpirable.expiresAt] = expiresAt
                it[updatedAt] = ts
            }.insertedCount
            if (inserted == 0) {
                KvExpirable.update({ KvExpirable.id eq fixedKey }) {
                    it[KvExpirable.value] = value
                    it[KvExpirable.expiresAt] = expiresAt
                    it[updatedAt] = ts
                }
            }
        }
    }

    fun incrementExpirableIntCounter(key: String, expiresAt: Instant, delta: Int = 1): Int = transaction {
        val fixedKey = key.trim().take(128)
        if (fixedKey.isEmpty()) return@transaction 0
        val ts = now()
        val row = KvExpirable.selectAll().where { KvExpirable.id eq fixedKey }.firstOrNull()
        val base = if (row != null && row[KvExpirable.expiresAt].isAfter(ts)) {
            row[KvExpirable.value].toIntOrNull() ?: 0
        } else {
            0
        }
        val next = (base + delta).coerceAtLeast(0)
        if (row == null) {
            KvExpirable.insertIgnore {
                it[id] = fixedKey
                it[KvExpirable.value] = next.toString()
                it[KvExpirable.expiresAt] = expiresAt
                it[updatedAt] = ts
            }
        } else {
            KvExpirable.update({ KvExpirable.id eq fixedKey }) {
                it[KvExpirable.value] = next.toString()
                it[KvExpirable.expiresAt] = expiresAt
                it[updatedAt] = ts
            }
        }
        next
    }

    fun pruneExpirableKv(cutoffInstant: Instant = now()): Int = transaction {
        KvExpirable.deleteWhere { KvExpirable.expiresAt less cutoffInstant }
    }

    // ---------- 服内 Wiki 页面（MdtWikiPages）----------

    data class WikiPageRecord(
        val id: String,
        val title: String,
        val body: String,
        val preview: String,
        val history: String,
        val bodyLength: Int,
        val updatedBy: String,
        val protected: Boolean,
        val deleted: Boolean,
        val deletedMeta: String?,
        val sortOrder: Int,
        val updatedAt: Instant,
    )

    private fun ResultRow.toWikiPageRecord() = WikiPageRecord(
        id = get(WikiPages.id).value,
        title = get(WikiPages.title),
        body = get(WikiPages.body),
        preview = get(WikiPages.preview),
        history = get(WikiPages.history),
        bodyLength = get(WikiPages.bodyLength),
        updatedBy = get(WikiPages.updatedBy),
        protected = get(WikiPages.protected),
        deleted = get(WikiPages.deleted),
        deletedMeta = get(WikiPages.deletedMeta),
        sortOrder = get(WikiPages.sortOrder),
        updatedAt = get(WikiPages.updatedAt),
    )

    fun isWikiEmpty(): Boolean = transaction {
        WikiPages.selectAll().limit(1).empty()
    }

    fun getWikiPageRecord(id: String): WikiPageRecord? = transaction {
        WikiPages.selectAll().where { WikiPages.id eq id }.firstOrNull()?.toWikiPageRecord()
    }

    fun listWikiPages(
        deleted: Boolean = false,
        filterProtected: Boolean? = null,
        offset: Int = 0,
        limit: Int = 50,
    ): Pair<List<WikiPageRecord>, Int> = transaction {
        var condition = (WikiPages.deleted eq deleted)
        if (filterProtected != null) {
            condition = condition and (WikiPages.protected eq filterProtected)
        }
        val total = WikiPages.selectAll().where { condition }.count().toInt()
        val items = WikiPages.selectAll().where { condition }
            .orderBy(WikiPages.sortOrder to SortOrder.ASC, WikiPages.id to SortOrder.ASC)
            .limit(limit.coerceAtLeast(1))
            .offset(offset.coerceAtLeast(0).toLong())
            .map { it.toWikiPageRecord() }
        items to total
    }

    fun listActiveWikiPageMetas(filterProtected: Boolean? = null): List<WikiPageRecord> = transaction {
        var condition = (WikiPages.deleted eq false)
        if (filterProtected != null) {
            condition = condition and (WikiPages.protected eq filterProtected)
        }
        WikiPages.selectAll().where { condition }
            .orderBy(WikiPages.sortOrder to SortOrder.ASC, WikiPages.id to SortOrder.ASC)
            .map { it.toWikiPageRecord() }
    }

    fun countActiveWikiStats(): Pair<Int, Int> = transaction {
        val total = WikiPages.selectAll().where { WikiPages.deleted eq false }.count().toInt()
        val protectedCount = WikiPages.selectAll()
            .where { (WikiPages.deleted eq false) and (WikiPages.protected eq true) }
            .count().toInt()
        total to protectedCount
    }

    fun saveWikiPageRecord(
        id: String,
        title: String,
        body: String,
        preview: String,
        updatedBy: String,
        historyEntryLine: String,
        historyLimit: Int = 20,
    ): WikiPageRecord? = transaction {
        val existing = WikiPages.selectAll().where { WikiPages.id eq id }.firstOrNull()
        val ts = now()
        val fixedTitle = title.take(128)
        val fixedPreview = preview.take(192)
        val fixedUpdater = updatedBy.take(64)
        if (existing == null) {
            val nextOrder = (WikiPages.selectAll().count().toInt()) + 1
            WikiPages.insert {
                it[WikiPages.id] = id
                it[WikiPages.title] = fixedTitle
                it[WikiPages.body] = body
                it[WikiPages.preview] = fixedPreview
                it[WikiPages.history] = historyEntryLine
                it[WikiPages.bodyLength] = body.length
                it[WikiPages.updatedBy] = fixedUpdater
                it[WikiPages.protected] = false
                it[WikiPages.deleted] = false
                it[WikiPages.deletedMeta] = null
                it[WikiPages.sortOrder] = nextOrder
                it[WikiPages.updatedAt] = ts
            }
        } else {
            val mergedHistory = (sequenceOf(historyEntryLine) + existing[WikiPages.history].lineSequence().filter { it.isNotBlank() })
                .take(historyLimit.coerceAtLeast(1))
                .joinToString("\n")
            WikiPages.update({ WikiPages.id eq id }) {
                it[WikiPages.title] = fixedTitle
                it[WikiPages.body] = body
                it[WikiPages.preview] = fixedPreview
                it[WikiPages.history] = mergedHistory
                it[WikiPages.bodyLength] = body.length
                it[WikiPages.updatedBy] = fixedUpdater
                it[WikiPages.updatedAt] = ts
            }
        }
        WikiPages.selectAll().where { WikiPages.id eq id }.firstOrNull()?.toWikiPageRecord()
    }

    fun setWikiPageProtected(id: String, protected: Boolean): Boolean = transaction {
        WikiPages.update({ (WikiPages.id eq id) and (WikiPages.deleted eq false) }) {
            it[WikiPages.protected] = protected
            it[WikiPages.updatedAt] = now()
        } > 0
    }

    fun softDeleteWikiPage(
        id: String,
        deletedMeta: String,
        historyEntryLine: String? = null,
        historyLimit: Int = 20,
    ): Boolean = transaction {
        val mergedHistory = if (!historyEntryLine.isNullOrBlank()) {
            val existing = WikiPages.selectAll().where { (WikiPages.id eq id) and (WikiPages.deleted eq false) }.firstOrNull()
                ?: return@transaction false
            (sequenceOf(historyEntryLine) + existing[WikiPages.history].lineSequence().filter { it.isNotBlank() })
                .take(historyLimit.coerceAtLeast(1))
                .joinToString("\n")
        } else null
        WikiPages.update({ (WikiPages.id eq id) and (WikiPages.deleted eq false) }) {
            it[WikiPages.deleted] = true
            it[WikiPages.deletedMeta] = deletedMeta
            if (mergedHistory != null) it[WikiPages.history] = mergedHistory
            it[WikiPages.updatedAt] = now()
        } > 0
    }

    fun restoreWikiPage(id: String, historyEntryLine: String, historyLimit: Int = 20): Boolean = transaction {
        val existing = WikiPages.selectAll().where { (WikiPages.id eq id) and (WikiPages.deleted eq true) }.firstOrNull()
            ?: return@transaction false
        val mergedHistory = (sequenceOf(historyEntryLine) + existing[WikiPages.history].lineSequence().filter { it.isNotBlank() })
            .take(historyLimit.coerceAtLeast(1))
            .joinToString("\n")
        WikiPages.update({ WikiPages.id eq id }) {
            it[WikiPages.deleted] = false
            it[WikiPages.deletedMeta] = null
            it[WikiPages.history] = mergedHistory
            it[WikiPages.updatedAt] = now()
        } > 0
    }

    fun purgeWikiPage(id: String): Boolean = transaction {
        WikiPages.deleteWhere { WikiPages.id eq id } > 0
    }

    // ---------- 惩罚体系检举限制记录（MdtPunishmentReports + MdtKvExpirable 冷却）----------

    data class PunishmentReportRecord(
        val uid: String,
        val name: String,
        val untilMillis: Long,
        val strikeCount: Int,
        val voteStartUntilMillis: Long,
    )

    private const val PUNISH_COOLDOWN_PREFIX = "punishment.report.cooldown."

    fun loadAllPunishmentReports(): List<PunishmentReportRecord> = transaction {
        PunishmentReports.selectAll().map { row ->
            PunishmentReportRecord(
                uid = row[PunishmentReports.id].value,
                name = row[PunishmentReports.name],
                untilMillis = row[PunishmentReports.untilMillis],
                strikeCount = row[PunishmentReports.strikeCount],
                voteStartUntilMillis = row[PunishmentReports.voteStartUntilMillis],
            )
        }
    }

    fun upsertPunishmentReport(record: PunishmentReportRecord) = transaction {
        val uid = record.uid.trim().take(UID_LENGTH)
        if (uid.isEmpty()) return@transaction
        val ts = now()
        val cleanName = record.name.take(64)
        val updated = PunishmentReports.update({ PunishmentReports.id eq uid }) {
            it[PunishmentReports.name] = cleanName
            it[PunishmentReports.untilMillis] = record.untilMillis
            it[PunishmentReports.strikeCount] = record.strikeCount
            it[PunishmentReports.voteStartUntilMillis] = record.voteStartUntilMillis
            it[PunishmentReports.updatedAt] = ts
        }
        if (updated == 0) {
            PunishmentReports.insertIgnore {
                it[id] = uid
                it[PunishmentReports.name] = cleanName
                it[PunishmentReports.untilMillis] = record.untilMillis
                it[PunishmentReports.strikeCount] = record.strikeCount
                it[PunishmentReports.voteStartUntilMillis] = record.voteStartUntilMillis
                it[PunishmentReports.updatedAt] = ts
            }
        }
    }

    fun deletePunishmentReport(uid: String): Boolean = transaction {
        PunishmentReports.deleteWhere { PunishmentReports.id eq uid } > 0
    }

    fun loadActivePunishmentCooldowns(nowMillis: Long = System.currentTimeMillis()): Map<String, Long> = transaction {
        val nowInstant = Instant.ofEpochMilli(nowMillis)
        val out = linkedMapOf<String, Long>()
        KvExpirable.selectAll().where {
            (KvExpirable.id like "$PUNISH_COOLDOWN_PREFIX%") and (KvExpirable.expiresAt greater nowInstant)
        }.forEach { row ->
            val key = row[KvExpirable.id].value.removePrefix(PUNISH_COOLDOWN_PREFIX)
            val until = row[KvExpirable.value].toLongOrNull() ?: return@forEach
            if (key.isNotBlank() && until > nowMillis) out[key] = until
        }
        out
    }

    fun upsertPunishmentCooldown(pairKey: String, untilMillis: Long) = transaction {
        val fullKey = "$PUNISH_COOLDOWN_PREFIX$pairKey".take(128)
        val expiresAt = Instant.ofEpochMilli(untilMillis)
        val ts = now()
        val updated = KvExpirable.update({ KvExpirable.id eq fullKey }) {
            it[KvExpirable.value] = untilMillis.toString()
            it[KvExpirable.expiresAt] = expiresAt
            it[KvExpirable.updatedAt] = ts
        }
        if (updated == 0) {
            KvExpirable.insertIgnore {
                it[id] = fullKey
                it[KvExpirable.value] = untilMillis.toString()
                it[KvExpirable.expiresAt] = expiresAt
                it[KvExpirable.updatedAt] = ts
            }
        }
    }

    fun clearPunishmentCooldownsForUid(uid: String): Int = transaction {
        KvExpirable.deleteWhere {
            (KvExpirable.id like "$PUNISH_COOLDOWN_PREFIX$uid|%") or
                (KvExpirable.id like "$PUNISH_COOLDOWN_PREFIX%|$uid")
        }
    }

    // ---------- 服务器状态统计 ----------
    // 计数全部增量维护（事件驱动 + 每日滚动），只依赖 MdtSettings 键值（PK 读写）
    // 与 StatsPlayers 主键注册表，绝不通过全表 COUNT 统计所有玩家。

    const val SERVER_STATS_ENABLED_KEY = "serverStats.enabled"
    private const val SERVER_STATS_DATE_KEY = "serverStats.date"
    private const val SERVER_STATS_TOTAL_PLAYERS_KEY = "serverStats.totalPlayers"
    private const val SERVER_STATS_TOTAL_FLOW_KEY = "serverStats.totalFlow"
    private const val SERVER_STATS_TODAY_PLAYERS_KEY = "serverStats.todayPlayers"
    private const val SERVER_STATS_TODAY_FLOW_KEY = "serverStats.todayFlow"
    private const val SERVER_STATS_RANK_0_KEY = "serverStats.rank0"
    private const val SERVER_STATS_RANK_1_KEY = "serverStats.rank1"
    private const val SERVER_STATS_RANK_2_KEY = "serverStats.rank2"
    private const val SERVER_STATS_RANK_3_KEY = "serverStats.rank3"
    private const val SERVER_STATS_RANK_3PLUS_KEY = "serverStats.rank3plus"

    /** 服务器状态统计的持久化计数快照（启用开关单独存 SERVER_STATS_ENABLED_KEY）。 */
    data class ServerStatsRecord(
        val date: String = "",
        val totalPlayers: Long = 0L,
        val totalFlow: Long = 0L,
        val todayPlayers: Long = 0L,
        val todayFlow: Long = 0L,
        val rank0: Long = 0L,
        val rank1: Long = 0L,
        val rank2: Long = 0L,
        val rank3: Long = 0L,
        val rank3plus: Long = 0L,
    )

    /** markStatsPlayerSeen 结果：告知调用方应如何更新内存计数。 */
    data class StatsPlayerSeenResult(
        val isNew: Boolean = false,
        val countedToday: Boolean = false,
        val prevLevel: String? = null,
        val currentLevel: String? = null,
    )

    private val SERVER_STATS_KEYS = listOf(
        SERVER_STATS_DATE_KEY,
        SERVER_STATS_TOTAL_PLAYERS_KEY,
        SERVER_STATS_TOTAL_FLOW_KEY,
        SERVER_STATS_TODAY_PLAYERS_KEY,
        SERVER_STATS_TODAY_FLOW_KEY,
        SERVER_STATS_RANK_0_KEY,
        SERVER_STATS_RANK_1_KEY,
        SERVER_STATS_RANK_2_KEY,
        SERVER_STATS_RANK_3_KEY,
        SERVER_STATS_RANK_3PLUS_KEY,
    )

    fun loadServerStats(): ServerStatsRecord = transaction {
        val raw = Settings.selectAll().where { Settings.id inList SERVER_STATS_KEYS }
            .associate { it[Settings.id].value to it[Settings.value] }
        fun longValue(key: String): Long = raw[key]?.toLongOrNull() ?: 0L
        ServerStatsRecord(
            date = raw[SERVER_STATS_DATE_KEY] ?: "",
            totalPlayers = longValue(SERVER_STATS_TOTAL_PLAYERS_KEY),
            totalFlow = longValue(SERVER_STATS_TOTAL_FLOW_KEY),
            todayPlayers = longValue(SERVER_STATS_TODAY_PLAYERS_KEY),
            todayFlow = longValue(SERVER_STATS_TODAY_FLOW_KEY),
            rank0 = longValue(SERVER_STATS_RANK_0_KEY),
            rank1 = longValue(SERVER_STATS_RANK_1_KEY),
            rank2 = longValue(SERVER_STATS_RANK_2_KEY),
            rank3 = longValue(SERVER_STATS_RANK_3_KEY),
            rank3plus = longValue(SERVER_STATS_RANK_3PLUS_KEY),
        )
    }

    fun saveServerStats(record: ServerStatsRecord) = transaction {
        setSettingInTx(SERVER_STATS_DATE_KEY, record.date)
        setSettingInTx(SERVER_STATS_TOTAL_PLAYERS_KEY, record.totalPlayers.toString())
        setSettingInTx(SERVER_STATS_TOTAL_FLOW_KEY, record.totalFlow.toString())
        setSettingInTx(SERVER_STATS_TODAY_PLAYERS_KEY, record.todayPlayers.toString())
        setSettingInTx(SERVER_STATS_TODAY_FLOW_KEY, record.todayFlow.toString())
        setSettingInTx(SERVER_STATS_RANK_0_KEY, record.rank0.toString())
        setSettingInTx(SERVER_STATS_RANK_1_KEY, record.rank1.toString())
        setSettingInTx(SERVER_STATS_RANK_2_KEY, record.rank2.toString())
        setSettingInTx(SERVER_STATS_RANK_3_KEY, record.rank3.toString())
        setSettingInTx(SERVER_STATS_RANK_3PLUS_KEY, record.rank3plus.toString())
        Unit
    }

    /**
     * 玩家人数去重登记（主键操作，绝不扫描全表）：
     * - 首次出现：插入行，isNew=true 且 countedToday=true（总人数 +1、今日人数 +1）；
     * - 已有行且 lastJoinDate != date：今日首次出现，countedToday=true；
     * - curLevel 与当前等级不同：返回 prevLevel/currentLevel 供等级分布桶迁移。
     */
    fun markStatsPlayerSeen(uid: String, date: String, levelCode: String): StatsPlayerSeenResult = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction StatsPlayerSeenResult(false, false)
        val existing = StatsPlayers.selectAll().where { StatsPlayers.id eq uid }.firstOrNull()
        if (existing == null) {
            StatsPlayers.insert {
                it[id] = uid
                it[StatsPlayers.curLevel] = levelCode
                it[StatsPlayers.lastJoinDate] = date
                it[StatsPlayers.firstSeenDate] = date
            }
            return@transaction StatsPlayerSeenResult(isNew = true, countedToday = true)
        }
        val prevLevel = existing[StatsPlayers.curLevel]
        val countedToday = existing[StatsPlayers.lastJoinDate] != date
        val levelChanged = prevLevel != levelCode
        if (countedToday || levelChanged) {
            StatsPlayers.update({ StatsPlayers.id eq uid }) {
                it[StatsPlayers.lastJoinDate] = date
                if (levelChanged) {
                    it[StatsPlayers.curLevel] = levelCode
                    it[updatedAt] = now()
                }
            }
        }
        StatsPlayerSeenResult(
            isNew = false,
            countedToday = countedToday,
            prevLevel = if (levelChanged) prevLevel else null,
            currentLevel = if (levelChanged) levelCode else null,
        )
    }

    /**
     * 等级变化时迁移登记行的 curLevel；从未登记过的玩家返回 null（调用方忽略，
     * 该玩家会在下次进入时按当时等级计入，端到端自愈）。
     */
    fun moveStatsPlayerLevel(uid: String, levelCode: String): Pair<String, String>? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        val existing = StatsPlayers.selectAll().where { StatsPlayers.id eq uid }.firstOrNull()
            ?: return@transaction null
        val prev = existing[StatsPlayers.curLevel]
        if (prev == levelCode) return@transaction null
        StatsPlayers.update({ StatsPlayers.id eq uid }) {
            it[curLevel] = levelCode
            it[updatedAt] = now()
        }
        prev to levelCode
    }

    // ---------- 服务器状态统计：每日 / 每小时履历数据 ----------
    // 设计约束（与上层脚本一致）：
    // - 全部由事件驱动增量累加，**不做任何全表 COUNT / SUM**；
    // - 每次落盘只写“本周期真正变化过的行”（逐行主键定位），条数与在线人数同阶；
    // - 时间维度只有两级：每天 1 行汇总 + 每天最多 24 行小时明细，行数完全有界；
    // - 只会被统计 IO 协程单写者调用，游戏线程不接触这些函数。

    /** 每小时明细保留天数（与上层脚本配置一致）。 */
    const val STATS_HOURLY_KEEP_DAYS = 14L

    private const val STATS_LIFETIME_BACKFILL_KEY = "serverStats.lifetimeBackfilled"
    private const val SERVER_STATS_TOTAL_CHAT_KEY = "serverStats.totalChatMessages"
    private const val SERVER_STATS_PEAK_ONLINE_KEY = "serverStats.peakOnline"
    private const val STATS_TOTAL_POSTS_KEY = "serverStats.totalForumPosts"
    private const val STATS_TOTAL_COMMENTS_KEY = "serverStats.totalForumComments"
    private const val STATS_TOTAL_LIKES_KEY = "serverStats.totalLikes"
    private const val STATS_TOTAL_DISLIKES_KEY = "serverStats.totalDislikes"
    private const val STATS_TOTAL_RECOGNITIONS_KEY = "serverStats.totalRecognitions"
    private const val STATS_TOTAL_PLAY_MILLIS_KEY = "serverStats.totalPlayMillis"

    private val STATS_LIFETIME_VALUE_KEYS = listOf(
        SERVER_STATS_TOTAL_CHAT_KEY,
        STATS_TOTAL_PLAY_MILLIS_KEY,
        STATS_TOTAL_POSTS_KEY,
        STATS_TOTAL_COMMENTS_KEY,
        STATS_TOTAL_LIKES_KEY,
        STATS_TOTAL_DISLIKES_KEY,
        STATS_TOTAL_RECOGNITIONS_KEY,
    )

    /** 每日汇总行（近 N 天曲线与“近 N 天合计”都只在这张表上做区间查询）。 */
    data class StatsDailyRecord(
        val date: String = "",
        val joins: Long = 0L,
        val chatMessages: Long = 0L,
        val playMillis: Long = 0L,
        val peakOnline: Int = 0,
    )

    /** 当日某小时的人流量与峰值在线。 */
    data class StatsHourlyFlow(val joins: Long = 0L, val peakOnline: Int = 0)

    /** 论坛/社区互动按日聚合结果（不是增量计数，而是从业务表按日期区间直接聚合）。 */
    data class StatsCommunityDay(
        val posts: Long = 0L,
        val comments: Long = 0L,
        val likes: Long = 0L,
        val dislikes: Long = 0L,
        val recognitions: Long = 0L,
    )

    /** 跨重启累计总量（只增不减的历史总计，由脚本内存计数落盘）。 */
    data class StatsTotalsRecord(
        val chatMessages: Long = 0L,
        val playMillis: Long = 0L,
        val forumPosts: Long = 0L,
        val forumComments: Long = 0L,
        val likes: Long = 0L,
        val dislikes: Long = 0L,
        val recognitions: Long = 0L,
        val peakOnline: Int = 0,
    )

    /** 每日行增量（只带本周期变化过的字段）。 */
    data class StatsDailyDelta(
        val joins: Long = 0L,
        val chatMessages: Long = 0L,
        val playMillis: Long = 0L,
    )

    /** 每日人流量 +1（不存在则建行）。 */
    fun addStatsDailyJoins(date: String) = transaction {
        StatsDaily.insertIgnore {
            it[StatsDaily.date] = date
            it[StatsDaily.joins] = 0L
        }
        StatsDaily.update({ StatsDaily.date eq date }) {
            with(SqlExpressionBuilder) {
                it.update(joins, joins + 1L)
            }
        }
        Unit
    }

    /** 每日累计字段写入（本周期累计的增量，一次事务内一次 UPDATE）。 */
    fun addStatsDailyValues(date: String, delta: StatsDailyDelta) = transaction {
        if (delta == StatsDailyDelta()) return@transaction
        StatsDaily.insertIgnore {
            it[StatsDaily.date] = date
        }
        StatsDaily.update({ StatsDaily.date eq date }) {
            with(SqlExpressionBuilder) {
                if (delta.joins != 0L) it.update(joins, joins + delta.joins)
                if (delta.chatMessages != 0L) it.update(chatMessages, chatMessages + delta.chatMessages)
                if (delta.playMillis != 0L) it.update(playMillis, playMillis + delta.playMillis)
            }
        }
        Unit
    }

    /**
     * 每日峰值在线取历史最大值（只在当前峰值高于行内记录时更新）。
     * 返回新的历史峰值（调用方用于内存态同步）。
     */
    fun raiseStatsDailyPeak(date: String, online: Int, historyPeak: Int): Int = transaction {
        if (online <= 0) return@transaction historyPeak
        StatsDaily.insertIgnore {
            it[StatsDaily.date] = date
            it[StatsDaily.peakOnline] = 0
        }
        StatsDaily.update({ (StatsDaily.date eq date) and (StatsDaily.peakOnline less online) }) {
            it[StatsDaily.peakOnline] = online
        }
        maxOf(historyPeak, online)
    }

    /** 每小时人流量累加（一次事务、一次 UPDATE；[joins] 为本周期累计增量）。 */
    fun addStatsHourlyJoins(date: String, hour: Int, joins: Long) = transaction {
        if (joins <= 0L) return@transaction
        StatsHourly.insertIgnore {
            it[StatsHourly.date] = date
            it[StatsHourly.hour] = hour
            it[StatsHourly.joins] = 0L
        }
        StatsHourly.update({ (StatsHourly.date eq date) and (StatsHourly.hour eq hour) }) {
            with(SqlExpressionBuilder) {
                it.update(StatsHourly.joins, StatsHourly.joins + joins)
            }
        }
        Unit
    }

    /** 每小时峰值在线取历史最大值（只在更高时更新）。 */
    fun raiseStatsHourlyPeak(date: String, hour: Int, online: Int) = transaction {
        if (online <= 0) return@transaction
        StatsHourly.insertIgnore {
            it[StatsHourly.date] = date
            it[StatsHourly.hour] = hour
            it[StatsHourly.peakOnline] = 0
        }
        StatsHourly.update({
            (StatsHourly.date eq date) and (StatsHourly.hour eq hour) and (StatsHourly.peakOnline less online)
        }) {
            it[StatsHourly.peakOnline] = online
        }
        Unit
    }

    /** 登记“某主体在某日活跃”（复合主键：已存在则跳过）。返回 true 表示当天首次登记。 */
    fun markStatsPlayerActive(date: String, uid: String, hour: Int): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        StatsActivePlayers.insertIgnore {
            it[StatsActivePlayers.date] = date
            it[StatsActivePlayers.uid] = uid
            it[StatsActivePlayers.hour] = hour
        }.insertedCount > 0
    }

    /**
     * 某日已登记的活跃主体（重启后回填内存去重集合，避免同一玩家当天被重复计数）。
     * 只按日期扫描 `StatsActivePlayers`，规模 = 当日活跃人数，不是全库扫描。
     */
    fun loadStatsActiveUids(date: String): Set<String> = transaction {
        StatsActivePlayers.selectAll().where { StatsActivePlayers.date eq date }
            .map { it[StatsActivePlayers.uid] }
            .toSet()
    }

    /** 某日游玩人数（活跃主体登记行数；行数与当日活跃人数同阶，非全表 COUNT）。 */
    fun countStatsActivePlayers(date: String): Long = transaction {
        StatsActivePlayers.selectAll().where { StatsActivePlayers.date eq date }.count()
    }

    /** 最早有每日明细的日期（只取 1 行，用于声明统计起始日）。 */
    fun loadStatsFirstDate(): String? = transaction {
        StatsDaily.selectAll().orderBy(StatsDaily.date to SortOrder.ASC).limit(1)
            .firstOrNull()?.get(StatsDaily.date)
    }

    /** 最近 [days] 天的每日汇总（默认只取有数据的日期，按日期升序）。 */
    fun loadStatsDaily(days: Long): List<StatsDailyRecord> = transaction {
        val cutoff = LocalDate.now().minusDays(days.coerceAtLeast(1L) - 1L).toString()
        StatsDaily.selectAll().where { StatsDaily.date greaterEq cutoff }
            .orderBy(StatsDaily.date to SortOrder.ASC)
            .map { row ->
                StatsDailyRecord(
                    date = row[StatsDaily.date],
                    joins = row[StatsDaily.joins],
                    chatMessages = row[StatsDaily.chatMessages],
                    playMillis = row[StatsDaily.playMillis],
                    peakOnline = row[StatsDaily.peakOnline],
                )
            }
    }

    /** 某日的每小时明细（默认全 0 → 脚本按 24 桶展开）。 */
    fun loadStatsHourly(date: String): Map<Int, StatsHourlyFlow> = transaction {
        StatsHourly.selectAll().where { StatsHourly.date eq date }
            .associate { row ->
                row[StatsHourly.hour] to StatsHourlyFlow(row[StatsHourly.joins], row[StatsHourly.peakOnline])
            }
    }

    // ---------- 社区互动按日聚合 ----------
    // 说明：帖子/评论/点赞/认可本来就有现成的业务表（含日期列），直接按“日期区间 + GROUP BY 日期”
    // 聚合即可，**不需要在业务写入点插桩、也不需要额外维护一份增量计数**，因此也不会漏掉
    // 统计系统上线之前的历史数据。
    //
    // 成本边界（明确记录，避免后续误判为性能问题）：
    // - 只扫描“最近 N 天”这一个日期区间（有界），不做全表 COUNT；
    // - 结果由上层脚本按较长间隔（默认 5 分钟）缓存，不是每个刷新周期都查；
    // - 只可能运行在统计 IO 协程里，游戏线程永不调用。

    /** 最近 [days] 天的帖子/评论/点赞/认可按日聚合。 */
    fun loadStatsCommunityDaily(days: Long): Map<String, StatsCommunityDay> {
        val cutoff = LocalDate.now().minusDays(days.coerceAtLeast(1L) - 1L).toString()
        return transaction {
            val result = linkedMapOf<String, StatsCommunityDay>()
            fun merge(date: String, transform: (StatsCommunityDay) -> StatsCommunityDay) {
                result[date] = transform(result[date] ?: StatsCommunityDay())
            }
            // 点赞/认可本身就有日期列，直接按日期区间筛选即可（天级数据行数极少）。
            ReputationDaily.selectAll().where { ReputationDaily.date greaterEq cutoff }
                .forEach { row ->
                    val count = row[ReputationDaily.count].toLong()
                    val type = row[ReputationDaily.voteType]
                    merge(row[ReputationDaily.date]) {
                        when (type) {
                            "like" -> it.copy(likes = it.likes + count)
                            "dislike" -> it.copy(dislikes = it.dislikes + count)
                            else -> it
                        }
                    }
                }
            RecognitionDaily.selectAll().where { RecognitionDaily.date greaterEq cutoff }
                .forEach { row ->
                    merge(row[RecognitionDaily.date]) { it.copy(recognitions = it.recognitions + 1L) }
                }
            // 帖子/评论表存的是时间戳，用数据库侧 DATE(created_at) + COUNT GROUP BY 聚合（只扫最近 N 天）。
            val postDayExpr = ForumPosts.createdAt.date()
            val postCountExpr = ForumPosts.id.count()
            ForumPosts.select(postDayExpr, postCountExpr)
                .where { ForumPosts.createdAt greaterEq cutoffInstant(cutoff) }
                .groupBy(postDayExpr)
                .forEach { row ->
                    merge(row[postDayExpr].toString()) { it.copy(posts = it.posts + row[postCountExpr]) }
                }
            val commentDayExpr = ForumComments.createdAt.date()
            val commentCountExpr = ForumComments.id.count()
            ForumComments.select(commentDayExpr, commentCountExpr)
                .where { ForumComments.createdAt greaterEq cutoffInstant(cutoff) }
                .groupBy(commentDayExpr)
                .forEach { row ->
                    merge(row[commentDayExpr].toString()) {
                        it.copy(comments = it.comments + row[commentCountExpr])
                    }
                }
            result
        }
    }

    /** 帖子/评论的累计总数（只用于一次性历史回填，不参与周期刷新）。 */
    fun countStatsCommunityTotals(): Pair<Long, Long> = transaction {
        ForumPosts.selectAll().count() to ForumComments.selectAll().count()
    }

    private fun cutoffInstant(cutoffDate: String): Instant =
        runCatching { LocalDate.parse(cutoffDate).atStartOfDay(ZoneId.systemDefault()).toInstant() }
            .getOrElse { Instant.EPOCH }

    private fun dayOf(instant: Instant): String =
        instant.atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /** 读取跨重启累计总量。 */
    fun loadStatsTotals(): StatsTotalsRecord = transaction {
        val raw = Settings.selectAll().where { Settings.id inList STATS_LIFETIME_VALUE_KEYS }
            .associate { it[Settings.id].value to it[Settings.value] }
        fun longValue(key: String): Long = raw[key]?.toLongOrNull() ?: 0L
        StatsTotalsRecord(
            chatMessages = longValue(SERVER_STATS_TOTAL_CHAT_KEY),
            playMillis = longValue(STATS_TOTAL_PLAY_MILLIS_KEY),
            forumPosts = longValue(STATS_TOTAL_POSTS_KEY),
            forumComments = longValue(STATS_TOTAL_COMMENTS_KEY),
            likes = longValue(STATS_TOTAL_LIKES_KEY),
            dislikes = longValue(STATS_TOTAL_DISLIKES_KEY),
            recognitions = longValue(STATS_TOTAL_RECOGNITIONS_KEY),
            peakOnline = (raw[SERVER_STATS_PEAK_ONLINE_KEY]?.toIntOrNull() ?: 0),
        )
    }

    /** 写入跨重启累计总量（只在数值变化时由上层调用）。 */
    fun saveStatsTotals(record: StatsTotalsRecord) = transaction {
        setSettingInTx(SERVER_STATS_TOTAL_CHAT_KEY, record.chatMessages.toString())
        setSettingInTx(STATS_TOTAL_PLAY_MILLIS_KEY, record.playMillis.toString())
        setSettingInTx(STATS_TOTAL_POSTS_KEY, record.forumPosts.toString())
        setSettingInTx(STATS_TOTAL_COMMENTS_KEY, record.forumComments.toString())
        setSettingInTx(STATS_TOTAL_LIKES_KEY, record.likes.toString())
        setSettingInTx(STATS_TOTAL_DISLIKES_KEY, record.dislikes.toString())
        setSettingInTx(STATS_TOTAL_RECOGNITIONS_KEY, record.recognitions.toString())
        setSettingInTx(SERVER_STATS_PEAK_ONLINE_KEY, record.peakOnline.toString())
        Unit
    }

    /**
     * 是否需要做一次性历史回填。
     *
     * 两种情况需要回填：
     * 1. 从未回填过（`serverStats.lifetimeBackfilled` 缺失）——全新启用；
     * 2. **标记已存在但社区总量为 0**——老库由早期版本写过该标记（早期版本没有社区统计），
     *    此时若不重做，帖子/评论/点赞/认可会永久停留在 0。回填是幂等的（按表全量重算后覆盖），
     *    因此这里可以安全地自愈。
     */
    fun needsStatsLifetimeBackfill(): Boolean = transaction {
        val marker = Settings.selectAll().where { Settings.id eq STATS_LIFETIME_BACKFILL_KEY }
            .firstOrNull()?.get(Settings.value)
        if (marker != "true") return@transaction true
        val raw = Settings.selectAll().where { Settings.id inList STATS_LIFETIME_VALUE_KEYS }
            .associate { it[Settings.id].value to it[Settings.value] }
        val posts = raw[STATS_TOTAL_POSTS_KEY]?.toLongOrNull() ?: 0L
        val comments = raw[STATS_TOTAL_COMMENTS_KEY]?.toLongOrNull() ?: 0L
        posts <= 0L && comments <= 0L
    }

    /** 是否已完成一次性历史总量回填。 */
    fun isStatsLifetimeBackfilled(): Boolean = transaction {
        Settings.selectAll().where { Settings.id eq STATS_LIFETIME_BACKFILL_KEY }
            .firstOrNull()?.get(Settings.value) == "true"
    }

    /**
     * 一次性历史回填：把统计系统上线**之前**已有的帖子/评论/点赞/认可/在线时长总量取出来，
     * 作为累计总量的基线。
     *
     * 说明：这是整个统计链路里唯一的重查询，只在“首次启用且从未回填过”时执行一次；
     * 结果立即写入 MdtSettings，之后永不重复。**不做任何按日期的历史拆分**（那需要按时间戳
     * 扫描全表，属于明确避免的做法），因此近 N 天曲线只统计上线之后的数据。
     */
    fun backfillStatsLifetime(): StatsTotalsRecord = transaction {
        val (posts, comments) = countStatsCommunityTotals()
        val sumCountExpr = ReputationDaily.count.sum()
        var likes = 0L
        var dislikes = 0L
        ReputationDaily.select(ReputationDaily.voteType, sumCountExpr)
            .groupBy(ReputationDaily.voteType)
            .forEach { row ->
                val count = (row[sumCountExpr] ?: 0).toLong()
                when (row[ReputationDaily.voteType]) {
                    "like" -> likes += count
                    "dislike" -> dislikes += count
                }
            }
        val recognitions = RecognitionPairs.selectAll().count()
        val playMillisSumExpr = SeniorityProfiles.playMillis.sum()
        val playMillis = SeniorityProfiles.select(playMillisSumExpr).firstOrNull()?.get(playMillisSumExpr) ?: 0L
        setSettingInTx(STATS_LIFETIME_BACKFILL_KEY, "true")
        StatsTotalsRecord(
            chatMessages = 0L,
            playMillis = playMillis,
            forumPosts = posts,
            forumComments = comments,
            likes = likes,
            dislikes = dislikes,
            recognitions = recognitions,
            peakOnline = 0,
        )
    }

    /**
     * 按保留窗口裁剪旧明细：每日汇总保留 [keepDailyDays] 天、小时明细保留
     * [MdtStorage.STATS_HOURLY_KEEP_DAYS] 天、活跃主体明细与过期游客登记保留 [activeKeepDays] 天。
     * 只在启动与跨天滚动时各调用一次，删除范围是日期前缀区间，不是全表扫描。
     */
    fun pruneServerStats(
        keepDailyDays: Long,
        today: String,
        activeKeepDays: Long = STATS_ACTIVE_PLAYERS_KEEP_DAYS_DEFAULT,
    ) {
        val base = runCatching { LocalDate.parse(today) }.getOrNull() ?: LocalDate.now()
        val dailyCutoff = base.minusDays(keepDailyDays.coerceAtLeast(2L) - 1L).toString()
        val hourlyCutoff = base.minusDays(STATS_HOURLY_KEEP_DAYS - 1L).toString()
        val activeCutoff = base.minusDays(activeKeepDays.coerceAtLeast(2L) - 1L).toString()
        transaction {
            StatsDaily.deleteWhere { StatsDaily.date less dailyCutoff }
            StatsHourly.deleteWhere { StatsHourly.date less hourlyCutoff }
            StatsActivePlayers.deleteWhere { StatsActivePlayers.date less activeCutoff }
            StatsPlayers.deleteWhere {
                not(StatsPlayers.id like "account:%") and (
                    (StatsPlayers.lastJoinDate less activeCutoff) or StatsPlayers.lastJoinDate.isNull()
                )
            }
            Unit
        }
    }

    private fun ensureTrustProfile(uid: String) {
        TrustProfiles.insertIgnore { it[id] = uid }
    }

    private fun ensureSeniorityProfile(uid: String) {
        SeniorityProfiles.insertIgnore { it[id] = uid }
    }

    private fun ensureReputationStats(uid: String) {
        ReputationStats.insertIgnore { it[id] = uid }
    }

    private fun ensureRecognitionStats(uid: String) {
        RecognitionStats.insertIgnore { it[id] = uid }
    }

    private fun ensureRandomForm(uid: String) {
        RandomForms.insertIgnore { it[id] = uid }
    }

    fun touchSubject(uid: String, lastName: String? = null) = transaction {
        val existing = PlayerSubjects.selectAll().where { PlayerSubjects.id eq uid }.firstOrNull()
        if (existing == null) {
            PlayerSubjects.insertIgnore {
                it[id] = uid
                it[PlayerSubjects.lastName] = lastName
            }
        } else if (lastName != null && existing[PlayerSubjects.lastName] != lastName) {
            PlayerSubjects.update({ PlayerSubjects.id eq uid }) {
                it[PlayerSubjects.lastName] = lastName
                it[updatedAt] = now()
            }
        }
        Unit
    }

    // Trust level / points (仅持久化 account:<id>；游客走内存会话态)
    fun getManualLevelCode(uid: String): String? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()?.get(TrustProfiles.manualLevelCode)
    }

    fun setManualLevelCode(uid: String, levelCode: String) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        ensureTrustProfile(uid)
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[manualLevelCode] = levelCode
            it[updatedAt] = now()
        }
    }

    fun isTrustLevelLocked(uid: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()?.get(TrustProfiles.levelLocked) ?: false
    }

    fun setTrustLevelLocked(uid: String, locked: Boolean) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        ensureTrustProfile(uid)
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[levelLocked] = locked
            it[updatedAt] = now()
        }
    }

    fun getTrustPoints(uid: String): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()?.get(TrustProfiles.currentPoints) ?: 0
    }

    fun getTotalTrustPoints(uid: String): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()?.get(TrustProfiles.totalPoints) ?: 0
    }

    fun getTrustPointCounts(uid: String): TrustPointCounts = transaction {
        getTrustPointCountsInternal(uid, allowStaffSubject = false)
    }

    private fun getTrustPointCountsInternal(uid: String, allowStaffSubject: Boolean): TrustPointCounts {
        val allowed = if (allowStaffSubject) isMailEligibleUid(uid) else isPersistentAccountUid(uid)
        if (!allowed) return TrustPointCounts()
        return TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()?.toTrustPointCounts()
            ?: TrustPointCounts()
    }

    private fun ResultRow.toTrustPointCounts() = TrustPointCounts(
        current = get(TrustProfiles.currentPoints),
        total = get(TrustProfiles.totalPoints),
    )

    private fun safeAddInt(a: Int, b: Int): Int =
        (a.toLong() + b.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    fun getTrustPromotionStats(uid: String): TrustPromotionStats = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction TrustPromotionStats(null, false)
        val trust = TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()
        val recentSince = LocalDate.now().minusDays(RECENT_REPUTATION_DAYS - 1).toString()
        TrustPromotionStats(
            manualLevelCode = trust?.get(TrustProfiles.manualLevelCode),
            levelLocked = trust?.get(TrustProfiles.levelLocked) ?: false,
            points = trust?.toTrustPointCounts() ?: TrustPointCounts(),
            reputation = ReputationStats.selectAll().where { ReputationStats.id eq uid }.firstOrNull()?.toReputationCounts()
                ?: ReputationCounts(),
            recentReputation = receivedReputationSinceInTx(uid, recentSince),
            recognition = RecognitionStats.selectAll().where { RecognitionStats.id eq uid }.firstOrNull()?.toRecognitionCounts()
                ?: RecognitionCounts(),
        )
    }

    private fun trustLevelOrderForStorage(levelCode: String?): Int = when (levelCode?.trim()?.lowercase()) {
        "1" -> 10
        "2" -> 20
        "3" -> 30
        "3+", "3p", "3plus" -> 35
        "3++", "3pp", "3plusplus" -> 38
        "4", "admin", "4+admin", "4admin" -> 40
        else -> 0
    }

    private fun seniorityLevelOrderForStorage(levelCode: String?): Int = when (levelCode?.trim()?.lowercase()) {
        "1" -> 10
        "2" -> 20
        "3" -> 30
        "4", "admin", "4+admin", "4admin" -> 40
        else -> 0
    }

    private fun ensureMinimumManualLevelCodeInTx(uid: String, levelCode: String): Boolean {
        if (!isPersistentAccountUid(uid)) return false
        val requiredOrder = trustLevelOrderForStorage(levelCode)
        require(requiredOrder in 10..30) { "Default bound trust level must be 1, 2 or 3: $levelCode" }
        val existing = TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()
        if (existing == null) {
            TrustProfiles.insertIgnore {
                it[id] = uid
                it[manualLevelCode] = levelCode
            }
            return true
        }
        if (trustLevelOrderForStorage(existing[TrustProfiles.manualLevelCode]) >= requiredOrder) return false
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[manualLevelCode] = levelCode
            it[updatedAt] = now()
        }
        return true
    }

    fun ensureMinimumManualLevelCode(uid: String, levelCode: String): Boolean = transaction {
        ensureMinimumManualLevelCodeInTx(uid, levelCode)
    }

    private fun ensureMinimumSeniorityLevelCodeInTx(uid: String, levelCode: String): Boolean {
        if (!isPersistentAccountUid(uid)) return false
        val requiredOrder = seniorityLevelOrderForStorage(levelCode)
        require(requiredOrder in 10..30) { "Default bound seniority level must be 1, 2 or 3: $levelCode" }
        val existing = SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()
        if (existing == null) {
            SeniorityProfiles.insertIgnore {
                it[SeniorityProfiles.id] = uid
                it[SeniorityProfiles.levelCode] = levelCode
            }
            return true
        }
        if (seniorityLevelOrderForStorage(existing[SeniorityProfiles.levelCode]) >= requiredOrder) return false
        SeniorityProfiles.update({ SeniorityProfiles.id eq uid }) {
            it[SeniorityProfiles.levelCode] = levelCode
            it[SeniorityProfiles.updatedAt] = now()
        }
        return true
    }

    fun ensureMinimumSeniorityLevelCode(uid: String, levelCode: String): Boolean = transaction {
        ensureMinimumSeniorityLevelCodeInTx(uid, levelCode)
    }

    /** 为单个已绑定账号同时兜底信任等级与资历等级，保持一次事务完成。 */
    fun ensureMinimumBoundPlayerLevels(uid: String, levelCode: String): Pair<Boolean, Boolean> = transaction {
        ensureMinimumManualLevelCodeInTx(uid, levelCode) to ensureMinimumSeniorityLevelCodeInTx(uid, levelCode)
    }

    /**
     * 原子写入新的“已绑定玩家默认等级”，并把所有账号主体中低于该等级的
     * 信任等级与资历等级资料一并批量抬升。
     *
     * 不新增表/列，兼容旧数据库；查询与更新按小批次构造 IN 条件，避免生产库账号量较大时
     * 触发 SQLite/数据库驱动的参数数量上限。整个过程仍处于同一个事务中，失败会整体回滚。
     */
    fun setDefaultBoundPlayerLevelAndRaise(settingKey: String, levelCode: String): BoundTrustLevelUpgradeResult = transaction {
        val requiredTrustOrder = trustLevelOrderForStorage(levelCode)
        val requiredSeniorityOrder = seniorityLevelOrderForStorage(levelCode)
        require(requiredTrustOrder in 10..30) { "Default bound trust level must be 1, 2 or 3: $levelCode" }
        require(requiredSeniorityOrder in 10..30) { "Default bound seniority level must be 1, 2 or 3: $levelCode" }

        val accountUids = Accounts.selectAll().map { accountSubjectUid(it[Accounts.id].value) }
        var insertedProfiles = 0
        var upgradedProfiles = 0
        var insertedSeniorityProfiles = 0
        var upgradedSeniorityProfiles = 0

        // 逐块读取并立即处理，避免生产库账号较多时同时保留全量等级 Map、缺失列表、
        // 升级列表和 changed UID 列表。事务仍覆盖完整扫描与设置写入，失败整体回滚。
        accountUids.chunked(400).forEach { chunk ->
            if (chunk.isEmpty()) return@forEach
            val existingLevels = TrustProfiles.selectAll()
                .where { TrustProfiles.id inList chunk }
                .associate { row -> row[TrustProfiles.id].value to row[TrustProfiles.manualLevelCode] }

            val missing = chunk.filterNot(existingLevels::containsKey)
            missing.forEach { uid ->
                TrustProfiles.insert {
                    it[id] = uid
                    it[manualLevelCode] = levelCode
                }
            }
            insertedProfiles += missing.size

            val upgrades = existingLevels
                .filterValues { trustLevelOrderForStorage(it) < requiredTrustOrder }
                .keys
                .toList()
            if (upgrades.isNotEmpty()) {
                TrustProfiles.update({ TrustProfiles.id inList upgrades }) {
                    it[manualLevelCode] = levelCode
                    it[updatedAt] = now()
                }
                upgradedProfiles += upgrades.size
            }

            val existingSeniorityLevels = SeniorityProfiles.selectAll()
                .where { SeniorityProfiles.id inList chunk }
                .associate { row -> row[SeniorityProfiles.id].value to row[SeniorityProfiles.levelCode] }

            val missingSeniority = chunk.filterNot(existingSeniorityLevels::containsKey)
            missingSeniority.forEach { uid ->
                SeniorityProfiles.insert {
                    it[SeniorityProfiles.id] = uid
                    it[SeniorityProfiles.levelCode] = levelCode
                }
            }
            insertedSeniorityProfiles += missingSeniority.size

            val seniorityUpgrades = existingSeniorityLevels
                .filterValues { seniorityLevelOrderForStorage(it) < requiredSeniorityOrder }
                .keys
                .toList()
            if (seniorityUpgrades.isNotEmpty()) {
                SeniorityProfiles.update({ SeniorityProfiles.id inList seniorityUpgrades }) {
                    it[SeniorityProfiles.levelCode] = levelCode
                    it[SeniorityProfiles.updatedAt] = now()
                }
                upgradedSeniorityProfiles += seniorityUpgrades.size
            }
        }
        setSettingInTx(settingKey, levelCode)

        BoundTrustLevelUpgradeResult(
            levelCode = levelCode,
            scannedAccounts = accountUids.size,
            insertedProfiles = insertedProfiles,
            upgradedProfiles = upgradedProfiles,
            insertedSeniorityProfiles = insertedSeniorityProfiles,
            upgradedSeniorityProfiles = upgradedSeniorityProfiles,
        )
    }

    /** 保留旧方法名，供热重载期间尚未更新的调用方兼容。 */
    fun setDefaultBoundTrustLevelAndRaise(settingKey: String, levelCode: String): BoundTrustLevelUpgradeResult =
        setDefaultBoundPlayerLevelAndRaise(settingKey, levelCode)

    private fun adjustCurrentTrustPointsInTx(
        uid: String,
        delta: Int,
        countTowardTotal: Boolean,
        allowStaffSubject: Boolean = false,
    ): Int {
        val allowed = if (allowStaffSubject) isMailEligibleUid(uid) else isPersistentAccountUid(uid)
        if (!allowed) return 0
        ensureTrustProfile(uid)
        val ts = now()
        when {
            delta > 0 -> {
                TrustProfiles.update({ TrustProfiles.id eq uid }) {
                    with(SqlExpressionBuilder) {
                        it.update(currentPoints, currentPoints + delta)
                        if (countTowardTotal) it.update(totalPoints, totalPoints + delta)
                    }
                    it[updatedAt] = ts
                }
            }
            delta < 0 -> {
                val deduct = (-delta).coerceAtLeast(1)
                val updated = TrustProfiles.update({
                    (TrustProfiles.id eq uid) and (TrustProfiles.currentPoints greaterEq deduct)
                }) {
                    with(SqlExpressionBuilder) {
                        it.update(currentPoints, currentPoints - deduct)
                    }
                    it[updatedAt] = ts
                }
                if (updated == 0) {
                    TrustProfiles.update({ (TrustProfiles.id eq uid) and (TrustProfiles.currentPoints less deduct) }) {
                        it[currentPoints] = 0
                        it[updatedAt] = ts
                    }
                }
            }
        }
        return TrustProfiles.select(TrustProfiles.currentPoints)
            .where { TrustProfiles.id eq uid }
            .first()[TrustProfiles.currentPoints]
    }

    fun addTrustPoints(uid: String, amount: Int): Int = transaction {
        adjustCurrentTrustPointsInTx(uid, amount, countTowardTotal = true)
    }

    fun addTrustPointsBatch(rewards: Map<String, Int>): Map<String, Int> = transaction {
        val fixed = rewards
            .filterKeys(::isPersistentAccountUid)
            .mapValues { it.value.coerceAtLeast(0) }
            .filterValues { it > 0 }
        if (fixed.isEmpty()) return@transaction emptyMap()

        val ts = now()
        fixed.keys.chunked(400).forEach { chunk ->
            val existing = TrustProfiles.select(TrustProfiles.id)
                .where { TrustProfiles.id inList chunk }
                .mapTo(hashSetOf()) { it[TrustProfiles.id].value }
            val missing = chunk.filterNot(existing::contains)
            if (missing.isNotEmpty()) {
                TrustProfiles.batchInsert(missing, ignore = true) { uid ->
                    this[TrustProfiles.id] = uid
                }
            }
        }
        fixed.forEach { (uid, amount) ->
            TrustProfiles.update({ TrustProfiles.id eq uid }) {
                with(SqlExpressionBuilder) {
                    it.update(currentPoints, currentPoints + amount)
                    it.update(totalPoints, totalPoints + amount)
                }
                it[updatedAt] = ts
            }
        }
        val result = linkedMapOf<String, Int>()
        fixed.keys.chunked(400).forEach { chunk ->
            TrustProfiles.select(TrustProfiles.id, TrustProfiles.currentPoints)
                .where { TrustProfiles.id inList chunk }
                .forEach { row -> result[row[TrustProfiles.id].value] = row[TrustProfiles.currentPoints] }
        }
        result
    }

    private fun addCurrentTrustPointsInTx(
        uid: String,
        amount: Int,
        allowStaffSubject: Boolean = false,
    ): Int = adjustCurrentTrustPointsInTx(uid, amount, countTowardTotal = false, allowStaffSubject = allowStaffSubject)

    fun addCurrentTrustPoints(uid: String, amount: Int): Int = transaction {
        addCurrentTrustPointsInTx(uid, amount)
    }

    fun addCurrentMailMdcPoints(uid: String, amount: Int): Int = transaction {
        if (!isMailEligibleUid(uid)) return@transaction 0
        if (amount == 0) return@transaction getTrustPointCountsInternal(uid, allowStaffSubject = true).current
        addCurrentTrustPointsInTx(uid, amount, allowStaffSubject = true)
    }

    private fun debitCurrentTrustPointsInTx(
        uid: String,
        amount: Int,
        allowStaffSubject: Boolean = false,
        minRemainingPoints: Int = 0,
    ): Boolean {
        val allowed = if (allowStaffSubject) isMailEligibleUid(uid) else isPersistentAccountUid(uid)
        if (!allowed) return false
        if (amount <= 0) return true
        val floor = minRemainingPoints.coerceAtLeast(0)
        val requiredPoints = amount.toLong() + floor.toLong()
        if (requiredPoints > Int.MAX_VALUE) return false
        ensureTrustProfile(uid)
        val updated = TrustProfiles.update({
            (TrustProfiles.id eq uid) and (TrustProfiles.currentPoints greaterEq requiredPoints.toInt())
        }) {
            with(SqlExpressionBuilder) {
                it.update(currentPoints, currentPoints - amount)
            }
            it[updatedAt] = now()
        }
        return updated > 0
    }

    private fun creditCurrentTrustPointsInTx(uid: String, amount: Int): Int =
        adjustCurrentTrustPointsInTx(uid, amount, countTowardTotal = false)

    fun transferTrustPoints(fromUid: String, toUid: String, amount: Int): Boolean = transaction {
        if (!isPersistentAccountUid(fromUid) || !isPersistentAccountUid(toUid)) return@transaction false
        if (amount <= 0 || fromUid == toUid) return@transaction false
        ensureTrustProfile(toUid)
        if (!debitCurrentTrustPointsInTx(fromUid, amount)) return@transaction false
        creditCurrentTrustPointsInTx(toUid, amount)
        true
    }

    /**
     * 将未登录 UUID 主体下历史上残留的 MDC 合并到注册后的账号主体。
     *
     * 只迁移 TrustProfiles 中的 current/total MDC，不迁移手动信任等级或等级锁。
     * 若来源行没有其它信任元数据，迁移后会删除来源行；否则仅把来源 MDC 清零，避免后续重复使用。
     */
    fun migrateTrustPoints(fromUid: String, toUid: String): TrustPointMigrationResult = transaction {
        migrateTrustPointsInTx(fromUid, toUid)
    }

    private fun migrateTrustPointsInTx(fromUid: String, toUid: String): TrustPointMigrationResult {
        if (!isPersistentAccountUid(toUid)) return TrustPointMigrationResult()
        if (fromUid == toUid) {
            val target = TrustProfiles.selectAll().where { TrustProfiles.id eq toUid }.firstOrNull()?.toTrustPointCounts()
                ?: TrustPointCounts()
            return TrustPointMigrationResult(targetCurrent = target.current, targetTotal = target.total)
        }

        val fromRow = TrustProfiles.selectAll().where { TrustProfiles.id eq fromUid }.firstOrNull()
            ?: return TrustPointMigrationResult()
        val rawCurrent = fromRow[TrustProfiles.currentPoints]
        val rawTotal = fromRow[TrustProfiles.totalPoints]
        val migratedCurrent = rawCurrent.coerceAtLeast(0)
        val migratedTotal = rawTotal.coerceAtLeast(0)
        if (migratedCurrent == 0 && migratedTotal == 0) {
            return TrustPointMigrationResult()
        }

        // 先按乐观条件原子清零/删除来源行，防止并发重复迁移同一份历史余额。
        val hasSourceMetadata = fromRow[TrustProfiles.manualLevelCode] != null || fromRow[TrustProfiles.levelLocked]
        val claimed = if (hasSourceMetadata) {
            TrustProfiles.update({
                (TrustProfiles.id eq fromUid) and
                        (TrustProfiles.currentPoints eq rawCurrent) and
                        (TrustProfiles.totalPoints eq rawTotal)
            }) {
                it[currentPoints] = 0
                it[totalPoints] = 0
                it[updatedAt] = now()
            }
        } else {
            TrustProfiles.deleteWhere {
                (TrustProfiles.id eq fromUid) and
                        (TrustProfiles.currentPoints eq rawCurrent) and
                        (TrustProfiles.totalPoints eq rawTotal)
            }
        }
        if (claimed <= 0) {
            val target = TrustProfiles.selectAll().where { TrustProfiles.id eq toUid }.firstOrNull()?.toTrustPointCounts()
                ?: TrustPointCounts()
            return TrustPointMigrationResult(targetCurrent = target.current, targetTotal = target.total)
        }

        ensureTrustProfile(toUid)
        TrustProfiles.update({ TrustProfiles.id eq toUid }) {
            with(SqlExpressionBuilder) {
                it.update(currentPoints, currentPoints + migratedCurrent)
                it.update(totalPoints, totalPoints + migratedTotal)
            }
            it[updatedAt] = now()
        }
        val toRow = TrustProfiles.selectAll().where { TrustProfiles.id eq toUid }.first()
        return TrustPointMigrationResult(
            migratedCurrent,
            migratedTotal,
            toRow[TrustProfiles.currentPoints],
            toRow[TrustProfiles.totalPoints],
        )
    }

    fun spendTrustPoints(uid: String, amount: Int): Boolean = transaction {
        debitCurrentTrustPointsInTx(uid, amount)
    }

    /**
     * 在同一事务内执行带下限条件的 MDC 扣款并返回扣款后的主钱包最新余额；
     * 主体不合法、余额不足或扣款后将跌破 minRemainingPoints 保级底仓时返回 null 且不落库。
     * 可独立调用，也可嵌入 MdtStorage.inTransaction 供跨钱包或组合扣款事务复用。
     */
    fun spendTrustPointsWithBalance(
        uid: String,
        amount: Int,
        allowStaffSubject: Boolean = false,
        minRemainingPoints: Int = 0,
    ): Int? = transaction {
        if (!debitCurrentTrustPointsInTx(uid, amount, allowStaffSubject, minRemainingPoints)) return@transaction null
        TrustProfiles.select(TrustProfiles.currentPoints).where { TrustProfiles.id eq uid }
            .firstOrNull()?.get(TrustProfiles.currentPoints) ?: 0
    }

    fun setTrustPoints(uid: String, value: Int): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        val fixed = value.coerceAtLeast(0)
        ensureTrustProfile(uid)
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[currentPoints] = fixed
            it[updatedAt] = now()
        }
        fixed
    }

    fun setTotalTrustPoints(uid: String, value: Int): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        val fixed = value.coerceAtLeast(0)
        ensureTrustProfile(uid)
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[totalPoints] = fixed
            it[updatedAt] = now()
        }
        fixed
    }

    // Seniority / play time (仅持久化 account:<id>；游客走内存会话态)
    private fun ResultRow.toSeniorityProfileRecord() = SeniorityProfileRecord(
        uid = get(SeniorityProfiles.id).value,
        levelCode = get(SeniorityProfiles.levelCode),
        levelLocked = get(SeniorityProfiles.levelLocked),
        playMillis = get(SeniorityProfiles.playMillis),
    )

    fun getSeniorityProfile(uid: String): SeniorityProfileRecord = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction SeniorityProfileRecord(uid, null, false, 0L)
        SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()?.toSeniorityProfileRecord()
            ?: SeniorityProfileRecord(uid, null, false, 0L)
    }

    fun getSeniorityLevelCode(uid: String): String? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()?.get(SeniorityProfiles.levelCode)
    }

    fun setSeniorityLevelCode(uid: String, levelCode: String?) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        ensureSeniorityProfile(uid)
        SeniorityProfiles.update({ SeniorityProfiles.id eq uid }) {
            it[SeniorityProfiles.levelCode] = levelCode
            it[updatedAt] = now()
        }
    }

    fun isSeniorityLevelLocked(uid: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()?.get(SeniorityProfiles.levelLocked) ?: false
    }

    fun setSeniorityLevelLocked(uid: String, locked: Boolean) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        ensureSeniorityProfile(uid)
        SeniorityProfiles.update({ SeniorityProfiles.id eq uid }) {
            it[SeniorityProfiles.levelLocked] = locked
            it[updatedAt] = now()
        }
    }

    fun getPlayMillis(uid: String): Long = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0L
        SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()?.get(SeniorityProfiles.playMillis) ?: 0L
    }

    fun getSeniorityAutoCheckStats(uid: String): SeniorityAutoCheckStats = transaction {
        if (!isPersistentAccountUid(uid)) {
            return@transaction SeniorityAutoCheckStats(
                seniority = SeniorityProfileRecord(uid, null, false, 0L),
                trustManualLevelCode = null,
                trustPoints = TrustPointCounts(),
            )
        }
        val seniority = SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()?.toSeniorityProfileRecord()
            ?: SeniorityProfileRecord(uid, null, false, 0L)
        val trust = TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()
        SeniorityAutoCheckStats(
            seniority = seniority,
            trustManualLevelCode = trust?.get(TrustProfiles.manualLevelCode),
            trustPoints = trust?.toTrustPointCounts() ?: TrustPointCounts(),
        )
    }

    fun addPlayMillis(uid: String, millis: Long): Long = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0L
        ensureSeniorityProfile(uid)
        if (millis > 0L) {
            SeniorityProfiles.update({ SeniorityProfiles.id eq uid }) {
                with(SqlExpressionBuilder) {
                    it.update(playMillis, playMillis + millis)
                }
                it[updatedAt] = now()
            }
        }
        SeniorityProfiles.select(SeniorityProfiles.playMillis)
            .where { SeniorityProfiles.id eq uid }
            .first()[SeniorityProfiles.playMillis]
    }

    fun addPlayMillisBatch(deltas: Map<String, Long>): Map<String, Long> = transaction {
        val fixed = deltas
            .filterKeys(::isPersistentAccountUid)
            .mapValues { it.value.coerceAtLeast(0L) }
            .filterValues { it > 0L }
        if (fixed.isEmpty()) return@transaction emptyMap()

        val ts = now()
        fixed.keys.chunked(400).forEach { chunk ->
            val existing = SeniorityProfiles.select(SeniorityProfiles.id)
                .where { SeniorityProfiles.id inList chunk }
                .mapTo(hashSetOf()) { it[SeniorityProfiles.id].value }
            val missing = chunk.filterNot(existing::contains)
            if (missing.isNotEmpty()) {
                SeniorityProfiles.batchInsert(missing, ignore = true) { uid ->
                    this[SeniorityProfiles.id] = uid
                }
            }
        }
        fixed.forEach { (uid, delta) ->
            SeniorityProfiles.update({ SeniorityProfiles.id eq uid }) {
                with(SqlExpressionBuilder) {
                    it.update(playMillis, playMillis + delta)
                }
                it[updatedAt] = ts
            }
        }
        val result = linkedMapOf<String, Long>()
        fixed.keys.chunked(400).forEach { chunk ->
            SeniorityProfiles.select(SeniorityProfiles.id, SeniorityProfiles.playMillis)
                .where { SeniorityProfiles.id inList chunk }
                .forEach { row -> result[row[SeniorityProfiles.id].value] = row[SeniorityProfiles.playMillis] }
        }
        result
    }

    fun setPlayMillis(uid: String, millis: Long): Long = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0L
        val fixed = millis.coerceAtLeast(0L)
        ensureSeniorityProfile(uid)
        SeniorityProfiles.update({ SeniorityProfiles.id eq uid }) {
            it[playMillis] = fixed
            it[updatedAt] = now()
        }
        fixed
    }

    // Reputation / likes / dislikes
    private fun ResultRow.toReputationCounts() = ReputationCounts(
        receivedLikes = get(ReputationStats.receivedLikes),
        receivedDislikes = get(ReputationStats.receivedDislikes),
        givenLikes = get(ReputationStats.givenLikes),
        givenDislikes = get(ReputationStats.givenDislikes),
    )

    fun getReputation(uid: String): ReputationCounts = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction ReputationCounts()
        ReputationStats.selectAll().where { ReputationStats.id eq uid }.firstOrNull()?.toReputationCounts()
            ?: ReputationCounts()
    }

    fun getReceivedReputation(uid: String, type: String): Int = getReputation(uid).let {
        if (type == "like") it.receivedLikes else it.receivedDislikes
    }

    private fun receivedReputationSinceInTx(uid: String, sinceDateInclusive: String): ReputationCounts {
        if (!isPersistentAccountUid(uid)) return ReputationCounts()
        val sumExpr = ReputationDaily.count.sum()
        var likes = 0
        var dislikes = 0
        ReputationDaily.select(ReputationDaily.voteType, sumExpr)
            .where { (ReputationDaily.targetUid eq uid) and (ReputationDaily.date greaterEq sinceDateInclusive) }
            .groupBy(ReputationDaily.voteType)
            .forEach { row ->
                val count = row[sumExpr] ?: 0
                when (row[ReputationDaily.voteType]) {
                    "like" -> likes += count
                    "dislike" -> dislikes += count
                }
            }
        return ReputationCounts(receivedLikes = likes, receivedDislikes = dislikes)
    }

    fun getRecentReceivedReputation(uid: String, sinceDateInclusive: String): ReputationCounts = transaction {
        receivedReputationSinceInTx(uid, sinceDateInclusive)
    }

    fun setReceivedReputation(uid: String, type: String, value: Int): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        val fixed = value.coerceAtLeast(0)
        ensureReputationStats(uid)
        val column = if (type == "like") ReputationStats.receivedLikes else ReputationStats.receivedDislikes
        ReputationStats.update({ ReputationStats.id eq uid }) {
            it[column] = fixed
            it[updatedAt] = now()
        }
        fixed
    }

    fun addReceivedReputation(uid: String, type: String, delta: Int): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        ensureReputationStats(uid)
        val column = if (type == "like") ReputationStats.receivedLikes else ReputationStats.receivedDislikes
        val ts = now()
        when {
            delta > 0 -> {
                ReputationStats.update({ ReputationStats.id eq uid }) {
                    with(SqlExpressionBuilder) {
                        it.update(column, column + delta)
                    }
                    it[updatedAt] = ts
                }
            }
            delta < 0 -> {
                val deduct = -delta
                val updated = ReputationStats.update({ (ReputationStats.id eq uid) and (column greaterEq deduct) }) {
                    with(SqlExpressionBuilder) {
                        it.update(column, column - deduct)
                    }
                    it[updatedAt] = ts
                }
                if (updated == 0) {
                    ReputationStats.update({ (ReputationStats.id eq uid) and (column less deduct) }) {
                        it[column] = 0
                        it[updatedAt] = ts
                    }
                }
            }
        }
        ReputationStats.select(column).where { ReputationStats.id eq uid }.first()[column]
    }

    fun dailyVoteTargetCount(date: String, fromUid: String, targetUid: String, type: String): Int = transaction {
        if (!isPersistentAccountUid(fromUid) || !isPersistentAccountUid(targetUid)) return@transaction 0
        val sumExpr = ReputationDaily.count.sum()
        ReputationDaily.select(sumExpr).where {
            (ReputationDaily.date eq date) and
                    (ReputationDaily.fromUid eq fromUid) and
                    (ReputationDaily.targetUid eq targetUid) and
                    (ReputationDaily.voteType eq type)
        }.firstOrNull()?.get(sumExpr) ?: 0
    }

    fun dailyVoteTotal(date: String, fromUid: String, type: String): Int = transaction {
        if (!isPersistentAccountUid(fromUid)) return@transaction 0
        val sumExpr = ReputationDaily.count.sum()
        ReputationDaily.select(sumExpr).where {
            (ReputationDaily.date eq date) and
                    (ReputationDaily.fromUid eq fromUid) and
                    (ReputationDaily.voteType eq type)
        }.firstOrNull()?.get(sumExpr) ?: 0
    }

    private fun incrementReputationPairAtomicInTx(date: String, fromUid: String, targetUid: String, type: String): Int {
        val ts = now()
        ReputationDaily.insertIgnore {
            it[ReputationDaily.date] = date
            it[ReputationDaily.fromUid] = fromUid
            it[ReputationDaily.targetUid] = targetUid
            it[ReputationDaily.voteType] = type
            it[ReputationDaily.count] = 0
        }
        val cond = (ReputationDaily.date eq date) and
                (ReputationDaily.fromUid eq fromUid) and
                (ReputationDaily.targetUid eq targetUid) and
                (ReputationDaily.voteType eq type)
        ReputationDaily.update({ cond }) {
            with(SqlExpressionBuilder) {
                it.update(count, count + 1)
            }
            it[updatedAt] = ts
        }
        val newTargetCount = ReputationDaily.select(ReputationDaily.count).where { cond }
            .firstOrNull()?.get(ReputationDaily.count) ?: 1

        ReputationStats.update({ ReputationStats.id eq targetUid }) {
            with(SqlExpressionBuilder) {
                if (type == "like") it.update(receivedLikes, receivedLikes + 1)
                else it.update(receivedDislikes, receivedDislikes + 1)
            }
            it[updatedAt] = ts
        }
        ReputationStats.update({ ReputationStats.id eq fromUid }) {
            with(SqlExpressionBuilder) {
                if (type == "like") it.update(givenLikes, givenLikes + 1)
                else it.update(givenDislikes, givenDislikes + 1)
            }
            it[updatedAt] = ts
        }
        return newTargetCount
    }

    fun recordReputationVote(date: String, fromUid: String, targetUid: String, type: String): Int = transaction {
        if (!isPersistentAccountUid(fromUid) || !isPersistentAccountUid(targetUid)) return@transaction 0
        ensureReputationStats(fromUid)
        ensureReputationStats(targetUid)
        incrementReputationPairAtomicInTx(date, fromUid, targetUid, type)
    }

    fun recordReputationVoteChecked(
        date: String,
        fromUid: String,
        targetUid: String,
        type: String,
        totalLimit: Int?,
        targetLimit: Int?,
    ): ReputationVoteResult = transaction {
        if (!isPersistentAccountUid(fromUid) || !isPersistentAccountUid(targetUid)) {
            return@transaction ReputationVoteResult(false, 0, 0, "guest")
        }
        ensureReputationStats(fromUid)
        ensureReputationStats(targetUid)

        val totalSumExpr = ReputationDaily.count.sum()
        val todayTotal = ReputationDaily.select(totalSumExpr).where {
            (ReputationDaily.date eq date) and
                    (ReputationDaily.fromUid eq fromUid) and
                    (ReputationDaily.voteType eq type)
        }.firstOrNull()?.get(totalSumExpr) ?: 0
        if (totalLimit != null && todayTotal >= totalLimit) {
            return@transaction ReputationVoteResult(false, 0, todayTotal, "total")
        }

        val cond = (ReputationDaily.date eq date) and
                (ReputationDaily.fromUid eq fromUid) and
                (ReputationDaily.targetUid eq targetUid) and
                (ReputationDaily.voteType eq type)
        val oldTargetCount = ReputationDaily.select(ReputationDaily.count).where { cond }
            .firstOrNull()?.get(ReputationDaily.count) ?: 0
        if (targetLimit != null && oldTargetCount >= targetLimit) {
            return@transaction ReputationVoteResult(false, oldTargetCount, todayTotal, "target")
        }

        val newTargetCount = incrementReputationPairAtomicInTx(date, fromUid, targetUid, type)
        ReputationVoteResult(true, newTargetCount, todayTotal + 1, null)
    }

    fun pruneReputationDaily(today: String) = transaction {
        val cutoff = runCatching {
            LocalDate.parse(today).minusDays(KEEP_REPUTATION_DAILY_DAYS - 1).toString()
        }.getOrDefault(today)
        ReputationDaily.deleteWhere { ReputationDaily.date less cutoff }
    }

    // Recognition (仅持久化 account:<id>)
    private fun ResultRow.toRecognitionCounts() = RecognitionCounts(
        received = get(RecognitionStats.received),
        given = get(RecognitionStats.given),
    )

    fun getRecognition(uid: String): RecognitionCounts = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction RecognitionCounts()
        RecognitionStats.selectAll().where { RecognitionStats.id eq uid }.firstOrNull()?.toRecognitionCounts()
            ?: RecognitionCounts()
    }

    fun hasRecognitionPair(fromUid: String, targetUid: String): Boolean = transaction {
        if (!isPersistentAccountUid(fromUid) || !isPersistentAccountUid(targetUid)) return@transaction false
        !RecognitionPairs.selectAll().where {
            (RecognitionPairs.fromUid eq fromUid) and (RecognitionPairs.targetUid eq targetUid)
        }.empty()
    }

    fun hasDailyRecognition(date: String, fromUid: String): Boolean = transaction {
        if (!isPersistentAccountUid(fromUid)) return@transaction false
        !RecognitionDaily.selectAll().where {
            (RecognitionDaily.date eq date) and (RecognitionDaily.fromUid eq fromUid)
        }.empty()
    }

    fun recordRecognition(date: String, fromUid: String, targetUid: String): Boolean = transaction {
        if (!isPersistentAccountUid(fromUid) || !isPersistentAccountUid(targetUid)) return@transaction false
        val dailyInserted = RecognitionDaily.insertIgnore {
            it[RecognitionDaily.date] = date
            it[RecognitionDaily.fromUid] = fromUid
            it[RecognitionDaily.targetUid] = targetUid
        }.insertedCount
        if (dailyInserted <= 0) return@transaction false

        val pairInserted = RecognitionPairs.insertIgnore {
            it[RecognitionPairs.fromUid] = fromUid
            it[RecognitionPairs.targetUid] = targetUid
            it[createdDate] = date
        }.insertedCount
        if (pairInserted <= 0) {
            RecognitionDaily.deleteWhere {
                (RecognitionDaily.date eq date) and (RecognitionDaily.fromUid eq fromUid)
            }
            return@transaction false
        }

        ensureRecognitionStats(fromUid)
        ensureRecognitionStats(targetUid)
        val ts = now()
        RecognitionStats.update({ RecognitionStats.id eq fromUid }) {
            with(SqlExpressionBuilder) {
                it.update(given, given + 1)
            }
            it[updatedAt] = ts
        }
        RecognitionStats.update({ RecognitionStats.id eq targetUid }) {
            with(SqlExpressionBuilder) {
                it.update(received, received + 1)
            }
            it[updatedAt] = ts
        }
        true
    }

    fun pruneRecognitionDaily(today: String) = transaction {
        RecognitionDaily.deleteWhere { RecognitionDaily.date neq today }
    }

    // Titles
    private fun ResultRow.toTitleDefinitionRecord() = TitleDefinitionRecord(
        code = get(TitleDefinitions.id).value,
        displayName = get(TitleDefinitions.displayName),
        description = get(TitleDefinitions.description),
    )

    fun getTitleDefinition(code: String): TitleDefinitionRecord? = transaction {
        TitleDefinitions.selectAll().where { TitleDefinitions.id eq code }.firstOrNull()?.toTitleDefinitionRecord()
    }

    fun upsertTitleDefinition(code: String, displayName: String, description: String = ""): Boolean = transaction {
        val old = TitleDefinitions.selectAll().where { TitleDefinitions.id eq code }.firstOrNull()
        if (old == null) {
            TitleDefinitions.insert {
                it[id] = code
                it[TitleDefinitions.displayName] = displayName
                it[TitleDefinitions.description] = description
            }
            true
        } else {
            val changed = old[TitleDefinitions.displayName] != displayName || old[TitleDefinitions.description] != description
            if (changed) {
                TitleDefinitions.update({ TitleDefinitions.id eq code }) {
                    it[TitleDefinitions.displayName] = displayName
                    it[TitleDefinitions.description] = description
                    it[updatedAt] = now()
                }
            }
            changed
        }
    }

    fun playerOwnedTitles(uid: String): Set<String> = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction emptySet()
        PlayerTitles.selectAll().where { PlayerTitles.uid eq uid }
            .mapTo(linkedSetOf()) { it[PlayerTitles.titleCode] }
    }

    fun grantTitle(uid: String, code: String, source: String = ""): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        PlayerTitles.insertIgnore {
            it[PlayerTitles.uid] = uid
            it[titleCode] = code
            it[PlayerTitles.sourceTag] = source.ifBlank { null }
        }.insertedCount > 0
    }

    fun revokeTitle(uid: String, code: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        val removed = PlayerTitles.deleteWhere { (PlayerTitles.uid eq uid) and (PlayerTitles.titleCode eq code) } > 0
        if (removed) {
            EquippedTitles.deleteWhere { (EquippedTitles.id eq uid) and (EquippedTitles.titleCode eq code) }
        }
        removed
    }

    fun getEquippedTitle(uid: String): String? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        EquippedTitles.selectAll().where { EquippedTitles.id eq uid }.firstOrNull()?.get(EquippedTitles.titleCode)
    }

    fun setEquippedTitle(uid: String, code: String) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        val ts = now()
        val updated = EquippedTitles.update({ EquippedTitles.id eq uid }) {
            it[titleCode] = code
            it[updatedAt] = ts
        }
        if (updated == 0) {
            EquippedTitles.insertIgnore {
                it[id] = uid
                it[titleCode] = code
                it[updatedAt] = ts
            }
        }
    }

    fun clearEquippedTitle(uid: String) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        EquippedTitles.deleteWhere { EquippedTitles.id eq uid }
    }

    // Shop / title shop
    private fun ResultRow.toTitleShopItemRecord() = TitleShopItemRecord(
        id = get(TitleShopItems.id).value,
        titleContent = get(TitleShopItems.titleContent),
        price = get(TitleShopItems.price),
        requiredLevelCode = get(TitleShopItems.requiredLevelCode),
        requiredRecognitions = get(TitleShopItems.requiredRecognitions),
        enabled = get(TitleShopItems.enabled),
    )

    fun titleShopItems(includeDisabled: Boolean = false): List<TitleShopItemRecord> = transaction {
        val rows = TitleShopItems.selectAll()
        rows.filter { includeDisabled || it[TitleShopItems.enabled] }
            .map { it.toTitleShopItemRecord() }
    }

    fun getTitleShopItem(id: String): TitleShopItemRecord? = transaction {
        TitleShopItems.selectAll().where { TitleShopItems.id eq id }.firstOrNull()?.toTitleShopItemRecord()
    }

    fun upsertTitleShopItem(
        id: String,
        titleContent: String,
        price: Int,
        requiredLevelCode: String,
        requiredRecognitions: Int,
        enabled: Boolean = true,
    ): Boolean = transaction {
        val old = TitleShopItems.selectAll().where { TitleShopItems.id eq id }.firstOrNull()
        if (old == null) {
            TitleShopItems.insert {
                it[TitleShopItems.id] = id
                it[TitleShopItems.titleContent] = titleContent
                it[TitleShopItems.price] = price.coerceAtLeast(0)
                it[TitleShopItems.requiredLevelCode] = requiredLevelCode
                it[TitleShopItems.requiredRecognitions] = requiredRecognitions.coerceAtLeast(0)
                it[TitleShopItems.enabled] = enabled
            }
            true
        } else {
            val changed = old[TitleShopItems.titleContent] != titleContent ||
                    old[TitleShopItems.price] != price.coerceAtLeast(0) ||
                    old[TitleShopItems.requiredLevelCode] != requiredLevelCode ||
                    old[TitleShopItems.requiredRecognitions] != requiredRecognitions.coerceAtLeast(0) ||
                    old[TitleShopItems.enabled] != enabled
            if (changed) {
                TitleShopItems.update({ TitleShopItems.id eq id }) {
                    it[TitleShopItems.titleContent] = titleContent
                    it[TitleShopItems.price] = price.coerceAtLeast(0)
                    it[TitleShopItems.requiredLevelCode] = requiredLevelCode
                    it[TitleShopItems.requiredRecognitions] = requiredRecognitions.coerceAtLeast(0)
                    it[TitleShopItems.enabled] = enabled
                    it[updatedAt] = now()
                }
            }
            changed
        }
    }

    fun deleteTitleShopItem(id: String): Boolean = transaction {
        TitleShopItems.deleteWhere { TitleShopItems.id eq id } > 0
    }

    fun titleShopIsEmpty(): Boolean = transaction {
        TitleShopItems.selectAll().empty()
    }

    fun recordShopPurchase(uid: String, shopCode: String, itemId: String): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        val ts = now()
        ShopPurchaseStats.insertIgnore {
            it[ShopPurchaseStats.uid] = uid
            it[ShopPurchaseStats.shopCode] = shopCode
            it[ShopPurchaseStats.itemId] = itemId
            it[count] = 0
        }
        val cond = (ShopPurchaseStats.uid eq uid) and
                (ShopPurchaseStats.shopCode eq shopCode) and
                (ShopPurchaseStats.itemId eq itemId)
        ShopPurchaseStats.update({ cond }) {
            with(SqlExpressionBuilder) {
                it.update(count, count + 1)
            }
            it[updatedAt] = ts
        }
        ShopPurchaseStats.select(ShopPurchaseStats.count).where { cond }
            .firstOrNull()?.get(ShopPurchaseStats.count) ?: 1
    }

    fun shopPurchaseCount(uid: String, shopCode: String, itemId: String? = null): Int = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0
        val sumExpr = ShopPurchaseStats.count.sum()
        val cond = if (itemId == null) {
            (ShopPurchaseStats.uid eq uid) and (ShopPurchaseStats.shopCode eq shopCode)
        } else {
            (ShopPurchaseStats.uid eq uid) and
                    (ShopPurchaseStats.shopCode eq shopCode) and
                    (ShopPurchaseStats.itemId eq itemId)
        }
        ShopPurchaseStats.select(sumExpr).where { cond }.firstOrNull()?.get(sumExpr) ?: 0
    }

    // Player skills (仅持久化 account:<id>)
    private fun ResultRow.toPlayerSkillRecord() = PlayerSkillRecord(
        uid = get(PlayerSkills.uid),
        skillCode = get(PlayerSkills.skillCode),
        sourceTag = get(PlayerSkills.sourceTag),
    )

    fun playerSkills(uid: String): List<PlayerSkillRecord> = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction emptyList()
        PlayerSkills.selectAll().where { PlayerSkills.uid eq uid }
            .map { it.toPlayerSkillRecord() }
    }

    fun playerOwnedSkillCodes(uid: String): Set<String> = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction emptySet()
        PlayerSkills.selectAll().where { PlayerSkills.uid eq uid }
            .mapTo(linkedSetOf()) { it[PlayerSkills.skillCode] }
    }

    fun hasPlayerSkill(uid: String, skillCode: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        !PlayerSkills.selectAll().where {
            (PlayerSkills.uid eq uid) and (PlayerSkills.skillCode eq skillCode)
        }.empty()
    }

    fun grantPlayerSkill(uid: String, skillCode: String, source: String = ""): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        PlayerSkills.insertIgnore {
            it[PlayerSkills.uid] = uid
            it[PlayerSkills.skillCode] = skillCode
            it[sourceTag] = source.take(120)
        }.insertedCount > 0
    }

    fun revokePlayerSkill(uid: String, skillCode: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        PlayerSkills.deleteWhere { (PlayerSkills.uid eq uid) and (PlayerSkills.skillCode eq skillCode) } > 0
    }

    // Achievements (仅持久化 account:<id>)
    fun completedAchievements(uid: String): Set<String> = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction emptySet()
        PlayerAchievements.selectAll().where { PlayerAchievements.uid eq uid }
            .mapTo(linkedSetOf()) { it[PlayerAchievements.achievementCode] }
    }

    fun isAchievementCompleted(uid: String, code: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        !PlayerAchievements.selectAll().where {
            (PlayerAchievements.uid eq uid) and (PlayerAchievements.achievementCode eq code)
        }.empty()
    }

    fun completeAchievement(uid: String, code: String, source: String = ""): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        PlayerAchievements.insertIgnore {
            it[PlayerAchievements.uid] = uid
            it[achievementCode] = code
            it[PlayerAchievements.sourceTag] = source.ifBlank { null }
        }.insertedCount > 0
    }

    fun revokeAchievement(uid: String, code: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        PlayerAchievements.deleteWhere { (PlayerAchievements.uid eq uid) and (PlayerAchievements.achievementCode eq code) } > 0
    }

    private fun ResultRow.toCustomAchievementRecord() = CustomAchievementRecord(
        code = get(CustomAchievements.id).value,
        name = get(CustomAchievements.name),
        enabled = get(CustomAchievements.enabled),
        hidden = get(CustomAchievements.hidden),
        conditionType = get(CustomAchievements.conditionType),
        conditionValue = get(CustomAchievements.conditionValue),
        rewardPoints = get(CustomAchievements.rewardPoints),
        titleCode = get(CustomAchievements.titleCode),
        titleDisplay = get(CustomAchievements.titleDisplay),
        updatedAt = get(CustomAchievements.updatedAt),
    )

    fun listCustomAchievements(includeDisabled: Boolean = false): List<CustomAchievementRecord> = transaction {
        val query = if (includeDisabled) {
            CustomAchievements.selectAll()
        } else {
            CustomAchievements.selectAll().where { CustomAchievements.enabled eq true }
        }
        query
            .orderBy(CustomAchievements.id to SortOrder.ASC)
            .map { it.toCustomAchievementRecord() }
    }

    fun getCustomAchievement(code: String): CustomAchievementRecord? = transaction {
        CustomAchievements.selectAll().where { CustomAchievements.id eq code }
            .firstOrNull()
            ?.toCustomAchievementRecord()
    }

    fun upsertCustomAchievement(record: CustomAchievementRecord): CustomAchievementRecord = transaction {
        val fixedCode = record.code.take(CODE_LENGTH)
        val fixedName = record.name.take(96).ifBlank { fixedCode }
        val fixedConditionType = record.conditionType.take(48)
        val fixedConditionValue = record.conditionValue.take(128)
        val fixedTitleCode = record.titleCode?.take(CODE_LENGTH)?.ifBlank { null }
        val fixedTitleDisplay = record.titleDisplay?.take(160)?.ifBlank { null }
        val exists = !CustomAchievements.selectAll().where { CustomAchievements.id eq fixedCode }.empty()
        if (exists) {
            CustomAchievements.update({ CustomAchievements.id eq fixedCode }) {
                it[name] = fixedName
                it[enabled] = record.enabled
                it[hidden] = record.hidden
                it[conditionType] = fixedConditionType
                it[conditionValue] = fixedConditionValue
                it[rewardPoints] = record.rewardPoints.coerceAtLeast(0)
                it[titleCode] = fixedTitleCode
                it[titleDisplay] = fixedTitleDisplay
                it[updatedAt] = now()
            }
        } else {
            CustomAchievements.insert {
                it[id] = fixedCode
                it[name] = fixedName
                it[enabled] = record.enabled
                it[hidden] = record.hidden
                it[conditionType] = fixedConditionType
                it[conditionValue] = fixedConditionValue
                it[rewardPoints] = record.rewardPoints.coerceAtLeast(0)
                it[titleCode] = fixedTitleCode
                it[titleDisplay] = fixedTitleDisplay
                it[updatedAt] = now()
            }
        }
        CustomAchievements.selectAll().where { CustomAchievements.id eq fixedCode }.first().toCustomAchievementRecord()
    }

    fun deleteCustomAchievement(code: String): Boolean = transaction {
        CustomAchievements.deleteWhere { CustomAchievements.id eq code } > 0
    }

    fun getAchievementStatsSnapshot(uid: String): AchievementStatsSnapshot = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction AchievementStatsSnapshot()
        val trust = TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()
        val seniority = SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()
        ensureForumStatsInitializedInTx()
        val forumPosts = ForumAuthorStats.selectAll().where { ForumAuthorStats.id eq uid }
            .firstOrNull()
            ?.get(ForumAuthorStats.totalPosts)
            ?: ForumPosts.selectAll().where { ForumPosts.authorUid eq uid }.count().toInt()
        val ownedTitlesCount = PlayerTitles.selectAll().where { PlayerTitles.uid eq uid }.count().toInt()
        val ownedProtocolsCount = PlayerSkills.selectAll().where {
            (PlayerSkills.uid eq uid) and (PlayerSkills.skillCode like "proto_%")
        }.count().toInt()
        val packetCountExpr = RedPackets.id.count()
        val packetSumExpr = RedPackets.totalAmount.sum()
        val packetAgg = RedPackets.select(packetCountExpr, packetSumExpr)
            .where { RedPackets.senderUid eq uid }
            .firstOrNull()
        val sentRedPacketsCount = packetAgg?.get(packetCountExpr)?.toInt() ?: 0
        val sentRedPacketsAmount = packetAgg?.get(packetSumExpr) ?: 0
        val claimedRedPacketsCount = RedPacketClaims.selectAll().where { RedPacketClaims.claimerUid eq uid }.count().toInt()
        val hasUsedRandomForm = !RandomForms.selectAll().where { RandomForms.id eq uid }.empty()
        AchievementStatsSnapshot(
            points = trust?.toTrustPointCounts() ?: TrustPointCounts(),
            reputation = ReputationStats.selectAll().where { ReputationStats.id eq uid }.firstOrNull()?.toReputationCounts()
                ?: ReputationCounts(),
            recognition = RecognitionStats.selectAll().where { RecognitionStats.id eq uid }.firstOrNull()?.toRecognitionCounts()
                ?: RecognitionCounts(),
            playMillis = seniority?.get(SeniorityProfiles.playMillis) ?: 0L,
            forumPosts = forumPosts,
            trustLevelCode = trust?.get(TrustProfiles.manualLevelCode),
            seniorityLevelCode = seniority?.get(SeniorityProfiles.levelCode),
            ownedTitlesCount = ownedTitlesCount,
            ownedProtocolsCount = ownedProtocolsCount,
            sentRedPacketsCount = sentRedPacketsCount,
            sentRedPacketsAmount = sentRedPacketsAmount,
            claimedRedPacketsCount = claimedRedPacketsCount,
            hasUsedRandomForm = hasUsedRandomForm,
        )
    }

    // Random forms (仅持久化 account:<id>)
    fun getActiveRandomForm(uid: String): String? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        RandomForms.selectAll().where { RandomForms.id eq uid }.firstOrNull()?.get(RandomForms.activeForm)
    }

    fun setActiveRandomForm(uid: String, code: String) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        ensureRandomForm(uid)
        RandomForms.update({ RandomForms.id eq uid }) {
            it[activeForm] = code
            it[updatedAt] = now()
        }
    }

    fun clearActiveRandomForm(uid: String) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        val old = RandomForms.selectAll().where { RandomForms.id eq uid }.firstOrNull() ?: return@transaction
        if (old[RandomForms.dailyRewardDate] == null) {
            RandomForms.deleteWhere { RandomForms.id eq uid }
        } else {
            RandomForms.update({ RandomForms.id eq uid }) {
                it[activeForm] = null
                it[updatedAt] = now()
            }
        }
    }

    fun getRandomFormRewardDate(uid: String): String? = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction null
        RandomForms.selectAll().where { RandomForms.id eq uid }.firstOrNull()?.get(RandomForms.dailyRewardDate)
    }

    fun setRandomFormRewardDate(uid: String, date: String) = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction
        ensureRandomForm(uid)
        RandomForms.update({ RandomForms.id eq uid }) {
            it[dailyRewardDate] = date
            it[updatedAt] = now()
        }
    }

    // Forum / posts
    private const val FORUM_STATS_INITIALIZED_KEY = "forum.stats.initialized.v1"
    private const val FORUM_TOTAL_POSTS_KEY = "forum.stats.totalPosts"
    private const val FORUM_LOCKED_POST_IDS_KEY = "forum.lockedPostIds"
    private const val FORUM_PROTECTED_POST_IDS_KEY = "forum.protectedPostIds"

    private fun ResultRow.toForumSectionRecord() = ForumSectionRecord(
        code = get(ForumSections.id).value,
        name = get(ForumSections.name),
        description = get(ForumSections.description),
        sortOrder = get(ForumSections.sortOrder),
        enabled = get(ForumSections.enabled),
    )

    private fun ResultRow.toForumPostRecord() = ForumPostRecord(
        id = get(ForumPosts.id).value,
        sectionCode = get(ForumPosts.sectionCode),
        authorUid = get(ForumPosts.authorUid),
        authorName = get(ForumPosts.authorName),
        title = get(ForumPosts.title),
        body = get(ForumPosts.body),
        pinned = get(ForumPosts.pinned),
        status = get(ForumPosts.status),
        commentCount = get(ForumPosts.commentCount),
        authorLikeClicks = get(ForumPosts.authorLikeClicks),
        authorDislikeClicks = get(ForumPosts.authorDislikeClicks),
        createdAt = get(ForumPosts.createdAt),
        updatedAt = get(ForumPosts.updatedAt),
    )

    private fun ResultRow.toForumCommentRecord() = ForumCommentRecord(
        id = get(ForumComments.id).value,
        postId = get(ForumComments.post).value,
        authorUid = get(ForumComments.authorUid),
        authorName = get(ForumComments.authorName),
        body = get(ForumComments.body),
        status = get(ForumComments.status),
        createdAt = get(ForumComments.createdAt),
    )

    private fun lockedForumPostIdsInTx(): Set<Int> =
        Settings.selectAll().where { Settings.id eq FORUM_LOCKED_POST_IDS_KEY }
            .firstOrNull()
            ?.get(Settings.value)
            .orEmpty()
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .toSet()

    private fun setLockedForumPostIdsInTx(ids: Set<Int>) {
        setSettingInTx(FORUM_LOCKED_POST_IDS_KEY, ids.sorted().joinToString(","))
    }

    private fun protectedForumPostIdsInTx(): Set<Int> =
        Settings.selectAll().where { Settings.id eq FORUM_PROTECTED_POST_IDS_KEY }
            .firstOrNull()
            ?.get(Settings.value)
            .orEmpty()
            .split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .toSet()

    private fun setProtectedForumPostIdsInTx(ids: Set<Int>) {
        setSettingInTx(FORUM_PROTECTED_POST_IDS_KEY, ids.sorted().joinToString(","))
    }

    private fun ensureForumStatsInitializedInTx() {
        if (Settings.selectAll().where { Settings.id eq FORUM_STATS_INITIALIZED_KEY }
                .firstOrNull()
                ?.get(Settings.value) == "true"
        ) return

        val countsByAuthor = ForumPosts.selectAll()
            .map { it[ForumPosts.authorUid] }
            .groupingBy { it }
            .eachCount()

        countsByAuthor.forEach { (uid, count) ->
            val old = ForumAuthorStats.selectAll().where { ForumAuthorStats.id eq uid }.firstOrNull()
            if (old == null) {
                ForumAuthorStats.insert {
                    it[id] = uid
                    it[totalPosts] = count
                }
            } else if (old[ForumAuthorStats.totalPosts] < count) {
                ForumAuthorStats.update({ ForumAuthorStats.id eq uid }) {
                    it[totalPosts] = count
                    it[updatedAt] = now()
                }
            }
        }

        val existingTotal = Settings.selectAll().where { Settings.id eq FORUM_TOTAL_POSTS_KEY }
            .firstOrNull()
            ?.get(Settings.value)
            ?.toIntOrNull() ?: 0
        val countedTotal = ForumPosts.selectAll().count().toInt()
        setSettingInTx(FORUM_TOTAL_POSTS_KEY, maxOf(existingTotal, countedTotal).toString())
        setSettingInTx(FORUM_STATS_INITIALIZED_KEY, "true")
    }

    private fun incrementForumPostStatsInTx(authorUid: String): Int {
        ensureForumStatsInitializedInTx()
        val currentTotal = Settings.selectAll().where { Settings.id eq FORUM_TOTAL_POSTS_KEY }
            .firstOrNull()
            ?.get(Settings.value)
            ?.toIntOrNull() ?: 0
        setSettingInTx(FORUM_TOTAL_POSTS_KEY, (currentTotal + 1).toString())

        val ts = now()
        ForumAuthorStats.insertIgnore {
            it[id] = authorUid
            it[totalPosts] = 0
        }
        ForumAuthorStats.update({ ForumAuthorStats.id eq authorUid }) {
            with(SqlExpressionBuilder) {
                it.update(totalPosts, totalPosts + 1)
            }
            it[updatedAt] = ts
        }
        return ForumAuthorStats.select(ForumAuthorStats.totalPosts)
            .where { ForumAuthorStats.id eq authorUid }
            .firstOrNull()?.get(ForumAuthorStats.totalPosts) ?: 1
    }

    fun ensureForumStatsInitialized() = transaction {
        ensureForumStatsInitializedInTx()
        Unit
    }

    fun getForumStats(): ForumStats = transaction {
        ensureForumStatsInitializedInTx()
        val current = ForumPosts.selectAll().where { ForumPosts.status eq "normal" }.count().toInt()
        val total = Settings.selectAll().where { Settings.id eq FORUM_TOTAL_POSTS_KEY }
            .firstOrNull()
            ?.get(Settings.value)
            ?.toIntOrNull() ?: current
        ForumStats(current, maxOf(total, current))
    }

    fun getForumAuthorPostCount(authorUid: String): Int = transaction {
        ensureForumStatsInitializedInTx()
        val statCount = ForumAuthorStats.selectAll().where { ForumAuthorStats.id eq authorUid }
            .firstOrNull()
            ?.get(ForumAuthorStats.totalPosts) ?: 0
        if (statCount > 0) statCount
        else ForumPosts.selectAll().where { ForumPosts.authorUid eq authorUid }.count().toInt()
    }

    fun isForumPostLocked(id: Int): Boolean = transaction {
        id in lockedForumPostIdsInTx()
    }

    fun lockedForumPostIds(): Set<Int> = transaction {
        lockedForumPostIdsInTx()
    }

    fun isForumPostProtected(id: Int): Boolean = transaction {
        id in protectedForumPostIdsInTx()
    }

    fun protectedForumPostIds(): Set<Int> = transaction {
        protectedForumPostIdsInTx()
    }

    fun setForumPostLocked(id: Int, locked: Boolean): Boolean = transaction {
        val exists = ForumPosts.selectAll().where { (ForumPosts.id eq id) and (ForumPosts.status eq "normal") }.any()
        if (!exists) return@transaction false
        val ids = lockedForumPostIdsInTx().toMutableSet()
        if (locked) ids += id else ids -= id
        setLockedForumPostIdsInTx(ids)
        true
    }

    fun setForumPostProtected(id: Int, protected: Boolean): Boolean = transaction {
        val exists = ForumPosts.selectAll().where { (ForumPosts.id eq id) and (ForumPosts.status eq "normal") }.any()
        if (!exists) return@transaction false
        val ids = protectedForumPostIdsInTx().toMutableSet()
        if (protected) ids += id else ids -= id
        setProtectedForumPostIdsInTx(ids)
        true
    }

    fun listForumSections(includeDisabled: Boolean = false): List<ForumSectionRecord> = transaction {
        ForumSections.selectAll()
            .filter { includeDisabled || it[ForumSections.enabled] }
            .map { it.toForumSectionRecord() }
            .sortedWith(compareBy<ForumSectionRecord> { it.sortOrder }.thenBy { it.code })
    }

    fun getForumSection(code: String): ForumSectionRecord? = transaction {
        ForumSections.selectAll().where { ForumSections.id eq code }.firstOrNull()?.toForumSectionRecord()
    }

    fun upsertForumSection(
        code: String,
        name: String,
        description: String,
        sortOrder: Int = 100,
        enabled: Boolean = true,
    ): Boolean = transaction {
        val fixedCode = code.trim().lowercase().take(CODE_LENGTH)
        val fixedName = name.replace('\n', ' ').replace('\r', ' ').trim().take(64)
        val fixedDescription = description.trim()
        if (fixedCode.isBlank() || fixedName.isBlank()) return@transaction false
        val old = ForumSections.selectAll().where { ForumSections.id eq fixedCode }.firstOrNull()
        if (old == null) {
            ForumSections.insert {
                it[id] = fixedCode
                it[ForumSections.name] = fixedName
                it[ForumSections.description] = fixedDescription
                it[ForumSections.sortOrder] = sortOrder
                it[ForumSections.enabled] = enabled
            }
            true
        } else {
            ForumSections.update({ ForumSections.id eq fixedCode }) {
                it[ForumSections.name] = fixedName
                it[ForumSections.description] = fixedDescription
                it[ForumSections.sortOrder] = sortOrder
                it[ForumSections.enabled] = enabled
                it[updatedAt] = now()
            } > 0
        }
    }

    fun setForumSectionEnabled(code: String, enabled: Boolean): Boolean = transaction {
        ForumSections.update({ ForumSections.id eq code }) {
            it[ForumSections.enabled] = enabled
            it[updatedAt] = now()
        } > 0
    }

    fun createForumPost(sectionCode: String, authorUid: String, authorName: String, title: String, body: String): ForumPostRecord? = transaction {
        ensureForumStatsInitializedInTx()
        val fixedTitle = title.replace('\n', ' ').replace('\r', ' ').trim().take(96)
        val fixedBody = body.trim()
        if (fixedTitle.isBlank() || fixedBody.isBlank()) return@transaction null
        val fixedSectionCode = sectionCode.trim().lowercase().take(CODE_LENGTH).ifBlank { "all" }
        val id = ForumPosts.insertAndGetId {
            it[ForumPosts.sectionCode] = fixedSectionCode
            it[ForumPosts.authorUid] = authorUid
            it[ForumPosts.authorName] = authorName.take(64)
            it[ForumPosts.title] = fixedTitle
            it[ForumPosts.body] = fixedBody
        }.value
        incrementForumPostStatsInTx(authorUid)
        ForumPosts.selectAll().where { ForumPosts.id eq id }.firstOrNull()?.toForumPostRecord()
    }

    fun getForumPost(id: Int): ForumPostRecord? = transaction {
        ForumPosts.selectAll().where { (ForumPosts.id eq id) and (ForumPosts.status eq "normal") }
            .firstOrNull()?.toForumPostRecord()
    }

    fun getForumPostAnyStatus(id: Int): ForumPostRecord? = transaction {
        ForumPosts.selectAll().where { ForumPosts.id eq id }
            .firstOrNull()?.toForumPostRecord()
    }

    fun listForumPosts(sectionCode: String? = null): List<ForumPostRecord> = transaction {
        ForumPosts.selectAll().where {
            if (sectionCode == null || sectionCode == "all") {
                ForumPosts.status eq "normal"
            } else {
                (ForumPosts.status eq "normal") and (ForumPosts.sectionCode eq sectionCode)
            }
        }
            .map { it.toForumPostRecord() }
            .sortedWith(
                compareByDescending<ForumPostRecord> { it.pinned }
                    .thenByDescending { it.updatedAt }
                    .thenByDescending { it.createdAt }
            )
    }

    fun listForumPostsPaged(
        sectionCode: String? = null,
        offset: Int = 0,
        limit: Int = 20,
        excludedSectionCodes: Set<String> = emptySet(),
    ): ForumPostPage = transaction {
        val baseCondition = if (sectionCode == null || sectionCode == "all") {
            ForumPosts.status eq "normal"
        } else {
            (ForumPosts.status eq "normal") and (ForumPosts.sectionCode eq sectionCode)
        }
        val condition = if (sectionCode == null || sectionCode == "all") {
            excludedSectionCodes.fold(baseCondition) { acc, code ->
                acc and (ForumPosts.sectionCode neq code)
            }
        } else {
            baseCondition
        }
        val total = ForumPosts.selectAll().where { condition }.count().toInt()
        val items = ForumPosts.selectAll().where { condition }
            .orderBy(
                ForumPosts.pinned to SortOrder.DESC,
                ForumPosts.updatedAt to SortOrder.DESC,
                ForumPosts.createdAt to SortOrder.DESC,
            )
            .limit(limit.coerceAtLeast(0))
            .offset(offset.coerceAtLeast(0).toLong())
            .map { it.toForumPostRecord() }
        ForumPostPage(items, total)
    }

    private fun isLeaderboardAccountUid(col: Column<EntityID<String>>) =
        (col like "account:%") and (col neq "account:0")

    private fun isLeaderboardAccountUidStr(col: Column<String>) =
        (col like "account:%") and (col neq "account:0")

    private fun joinedLeaderboardTop(
        table: Table,
        idCol: Column<EntityID<String>>,
        valueCol: Column<Int>,
        limit: Int,
    ): List<LeaderboardEntry> = transaction {
        table.join(PlayerSubjects, JoinType.LEFT, onColumn = idCol, otherColumn = PlayerSubjects.id)
            .select(idCol, valueCol, PlayerSubjects.lastName)
            .where { isLeaderboardAccountUid(idCol) and (valueCol greater 0) }
            .orderBy(valueCol to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .map { row ->
                LeaderboardEntry(
                    uid = row[idCol].value,
                    name = row[PlayerSubjects.lastName],
                    value = row[valueCol],
                )
            }
    }

    fun topCurrentTrustPoints(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(TrustProfiles, TrustProfiles.id, TrustProfiles.currentPoints, limit)

    fun topTotalTrustPoints(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(TrustProfiles, TrustProfiles.id, TrustProfiles.totalPoints, limit)

    fun topForumPosts(limit: Int = 10): List<LeaderboardEntry> = transaction {
        ensureForumStatsInitializedInTx()
        ForumAuthorStats.join(PlayerSubjects, JoinType.LEFT, onColumn = ForumAuthorStats.id, otherColumn = PlayerSubjects.id)
            .select(ForumAuthorStats.id, ForumAuthorStats.totalPosts, PlayerSubjects.lastName)
            .where { isLeaderboardAccountUid(ForumAuthorStats.id) and (ForumAuthorStats.totalPosts greater 0) }
            .orderBy(ForumAuthorStats.totalPosts to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .map { row ->
                LeaderboardEntry(
                    uid = row[ForumAuthorStats.id].value,
                    name = row[PlayerSubjects.lastName],
                    value = row[ForumAuthorStats.totalPosts],
                )
            }
    }

    fun topReceivedLikes(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(ReputationStats, ReputationStats.id, ReputationStats.receivedLikes, limit)

    fun topReceivedDislikes(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(ReputationStats, ReputationStats.id, ReputationStats.receivedDislikes, limit)

    fun topGivenLikes(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(ReputationStats, ReputationStats.id, ReputationStats.givenLikes, limit)

    fun topGivenDislikes(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(ReputationStats, ReputationStats.id, ReputationStats.givenDislikes, limit)

    fun topReceivedRecognitions(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(RecognitionStats, RecognitionStats.id, RecognitionStats.received, limit)

    fun topGivenRecognitions(limit: Int = 10): List<LeaderboardEntry> =
        joinedLeaderboardTop(RecognitionStats, RecognitionStats.id, RecognitionStats.given, limit)

    fun topPlayMinutes(limit: Int = 10): List<LeaderboardEntry> = transaction {
        SeniorityProfiles.join(PlayerSubjects, JoinType.LEFT, onColumn = SeniorityProfiles.id, otherColumn = PlayerSubjects.id)
            .select(SeniorityProfiles.id, SeniorityProfiles.playMillis, PlayerSubjects.lastName)
            .where { isLeaderboardAccountUid(SeniorityProfiles.id) and (SeniorityProfiles.playMillis greaterEq 60_000L) }
            .orderBy(SeniorityProfiles.playMillis to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .map { row ->
                val mins = (row[SeniorityProfiles.playMillis] / 60_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                LeaderboardEntry(row[SeniorityProfiles.id].value, row[PlayerSubjects.lastName], mins)
            }
    }

    fun topAchievements(limit: Int = 10): List<LeaderboardEntry> = transaction {
        val countExpr = PlayerAchievements.id.count()
        PlayerAchievements.join(PlayerSubjects, JoinType.LEFT, onColumn = PlayerAchievements.uid, otherColumn = PlayerSubjects.id)
            .select(PlayerAchievements.uid, PlayerSubjects.lastName, countExpr)
            .where { isLeaderboardAccountUidStr(PlayerAchievements.uid) }
            .groupBy(PlayerAchievements.uid, PlayerSubjects.lastName)
            .orderBy(countExpr to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .map { LeaderboardEntry(it[PlayerAchievements.uid], it[PlayerSubjects.lastName], it[countExpr].toInt()) }
    }

    fun topTitles(limit: Int = 10): List<LeaderboardEntry> = transaction {
        val countExpr = PlayerTitles.id.count()
        PlayerTitles.join(PlayerSubjects, JoinType.LEFT, onColumn = PlayerTitles.uid, otherColumn = PlayerSubjects.id)
            .select(PlayerTitles.uid, PlayerSubjects.lastName, countExpr)
            .where { isLeaderboardAccountUidStr(PlayerTitles.uid) }
            .groupBy(PlayerTitles.uid, PlayerSubjects.lastName)
            .orderBy(countExpr to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .map { LeaderboardEntry(it[PlayerTitles.uid], it[PlayerSubjects.lastName], it[countExpr].toInt()) }
    }

    fun topRedPacketSentAmount(limit: Int = 10): List<LeaderboardEntry> = transaction {
        val sumExpr = RedPackets.totalAmount.sum()
        RedPackets.join(PlayerSubjects, JoinType.LEFT, onColumn = RedPackets.senderUid, otherColumn = PlayerSubjects.id)
            .select(RedPackets.senderUid, PlayerSubjects.lastName, sumExpr)
            .where { isLeaderboardAccountUidStr(RedPackets.senderUid) }
            .groupBy(RedPackets.senderUid, PlayerSubjects.lastName)
            .orderBy(sumExpr to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .mapNotNull { row ->
                val amount = (row[sumExpr] ?: 0).coerceAtLeast(0)
                if (amount <= 0) null else LeaderboardEntry(row[RedPackets.senderUid], row[PlayerSubjects.lastName], amount)
            }
    }

    fun getLeaderboardSelfRank(categoryCode: String, uid: String): LeaderboardSelfRank = transaction {
        if (!isPersistentAccountUid(uid)) {
            return@transaction LeaderboardSelfRank(null, 0)
        }
        fun simpleRank(table: Table, idCol: Column<EntityID<String>>, valueCol: Column<Int>): LeaderboardSelfRank {
            val ownValue = table.selectAll().where { idCol eq uid }.firstOrNull()?.get(valueCol) ?: 0
            if (ownValue <= 0) return LeaderboardSelfRank(null, 0)
            val higher = table.selectAll().where { isLeaderboardAccountUid(idCol) and (valueCol greater ownValue) }.count().toInt()
            return LeaderboardSelfRank(higher + 1, ownValue)
        }
        when (categoryCode) {
            "points_current" -> simpleRank(TrustProfiles, TrustProfiles.id, TrustProfiles.currentPoints)
            "points_total" -> simpleRank(TrustProfiles, TrustProfiles.id, TrustProfiles.totalPoints)
            "forum_posts" -> {
                ensureForumStatsInitializedInTx()
                simpleRank(ForumAuthorStats, ForumAuthorStats.id, ForumAuthorStats.totalPosts)
            }
            "received_likes" -> simpleRank(ReputationStats, ReputationStats.id, ReputationStats.receivedLikes)
            "received_dislikes" -> simpleRank(ReputationStats, ReputationStats.id, ReputationStats.receivedDislikes)
            "given_likes" -> simpleRank(ReputationStats, ReputationStats.id, ReputationStats.givenLikes)
            "given_dislikes" -> simpleRank(ReputationStats, ReputationStats.id, ReputationStats.givenDislikes)
            "received_recognitions" -> simpleRank(RecognitionStats, RecognitionStats.id, RecognitionStats.received)
            "given_recognitions" -> simpleRank(RecognitionStats, RecognitionStats.id, RecognitionStats.given)
            "play_time" -> {
                val ownMillis = SeniorityProfiles.selectAll().where { SeniorityProfiles.id eq uid }.firstOrNull()?.get(SeniorityProfiles.playMillis) ?: 0L
                val ownMins = (ownMillis / 60_000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                if (ownMins <= 0) LeaderboardSelfRank(null, 0)
                else {
                    val thresholdMillis = (ownMins.toLong() + 1L) * 60_000L
                    val higher = SeniorityProfiles.selectAll().where {
                        isLeaderboardAccountUid(SeniorityProfiles.id) and (SeniorityProfiles.playMillis greaterEq thresholdMillis)
                    }.count().toInt()
                    LeaderboardSelfRank(higher + 1, ownMins)
                }
            }
            "achievements" -> {
                val own = PlayerAchievements.selectAll().where { PlayerAchievements.uid eq uid }.count().toInt()
                if (own <= 0) LeaderboardSelfRank(null, 0)
                else {
                    val sub = PlayerAchievements.select(PlayerAchievements.uid)
                        .where { isLeaderboardAccountUidStr(PlayerAchievements.uid) }
                        .groupBy(PlayerAchievements.uid)
                        .having { PlayerAchievements.id.count() greater own.toLong() }
                        .alias("higher_achievements")
                    val higher = sub.selectAll().count().toInt()
                    LeaderboardSelfRank(higher + 1, own)
                }
            }
            "titles" -> {
                val own = PlayerTitles.selectAll().where { PlayerTitles.uid eq uid }.count().toInt()
                if (own <= 0) LeaderboardSelfRank(null, 0)
                else {
                    val sub = PlayerTitles.select(PlayerTitles.uid)
                        .where { isLeaderboardAccountUidStr(PlayerTitles.uid) }
                        .groupBy(PlayerTitles.uid)
                        .having { PlayerTitles.id.count() greater own.toLong() }
                        .alias("higher_titles")
                    val higher = sub.selectAll().count().toInt()
                    LeaderboardSelfRank(higher + 1, own)
                }
            }
            "redpacket_sent" -> {
                val sumExpr = RedPackets.totalAmount.sum()
                val own = RedPackets.select(sumExpr).where { RedPackets.senderUid eq uid }.firstOrNull()?.get(sumExpr)?.coerceAtLeast(0) ?: 0
                if (own <= 0) LeaderboardSelfRank(null, 0)
                else {
                    val sub = RedPackets.select(RedPackets.senderUid)
                        .where { isLeaderboardAccountUidStr(RedPackets.senderUid) }
                        .groupBy(RedPackets.senderUid)
                        .having { sumExpr greater own }
                        .alias("higher_redpacket")
                    val higher = sub.selectAll().count().toInt()
                    LeaderboardSelfRank(higher + 1, own)
                }
            }
            else -> LeaderboardSelfRank(null, 0)
        }
    }

    fun countForumPostsByAuthorSince(authorUid: String, since: Instant): Int = transaction {
        ForumPosts.selectAll().where {
            (ForumPosts.authorUid eq authorUid) and
                    (ForumPosts.status eq "normal") and
                    (ForumPosts.createdAt greaterEq since)
        }.count().toInt()
    }

    fun updateForumPost(id: Int, title: String, body: String): Boolean = transaction {
        val fixedTitle = title.replace('\n', ' ').replace('\r', ' ').trim().take(96)
        val fixedBody = body.trim()
        if (fixedTitle.isBlank() || fixedBody.isBlank()) return@transaction false
        ForumPosts.update({ (ForumPosts.id eq id) and (ForumPosts.status eq "normal") }) {
            it[ForumPosts.title] = fixedTitle
            it[ForumPosts.body] = fixedBody
            it[updatedAt] = now()
        } > 0
    }

    fun setForumPostPinned(id: Int, pinned: Boolean): Boolean = transaction {
        ForumPosts.update({ (ForumPosts.id eq id) and (ForumPosts.status eq "normal") }) {
            it[ForumPosts.pinned] = pinned
            it[updatedAt] = now()
        } > 0
    }

    private fun deleteForumPostInTx(id: Int): Boolean {
        ForumComments.deleteWhere { ForumComments.post eq EntityID(id, ForumPosts) }
        val deleted = ForumPosts.deleteWhere { ForumPosts.id eq id } > 0
        if (deleted) {
            val ids = lockedForumPostIdsInTx()
            if (id in ids) setLockedForumPostIdsInTx(ids - id)
            val protectedIds = protectedForumPostIdsInTx()
            if (id in protectedIds) setProtectedForumPostIdsInTx(protectedIds - id)
        }
        return deleted
    }

    fun purgeForumPost(id: Int): Boolean = transaction {
        deleteForumPostInTx(id)
    }

    /** 兼容旧调用：现在普通删除改为软删除，帖子会进入回收站。 */
    fun deleteForumPost(id: Int): Boolean = transaction {
        softDeleteForumPostInTx(id)
    }

    private fun softDeleteForumPostInTx(id: Int): Boolean {
        val updated = ForumPosts.update({ (ForumPosts.id eq id) and (ForumPosts.status eq "normal") }) {
            it[ForumPosts.status] = "deleted"
            it[updatedAt] = now()
        } > 0
        if (updated) {
            val ids = lockedForumPostIdsInTx()
            if (id in ids) setLockedForumPostIdsInTx(ids - id)
        }
        return updated
    }

    fun softDeleteForumPost(id: Int): Boolean = transaction {
        softDeleteForumPostInTx(id)
    }

    fun restoreForumPost(id: Int): Boolean = transaction {
        ForumPosts.update({ (ForumPosts.id eq id) and (ForumPosts.status eq "deleted") }) {
            it[ForumPosts.status] = "normal"
            it[updatedAt] = now()
        } > 0
    }

    fun listDeletedForumPostsPaged(offset: Int = 0, limit: Int = 20): ForumPostPage = transaction {
        val condition = ForumPosts.status eq "deleted"
        val total = ForumPosts.selectAll().where { condition }.count().toInt()
        val items = ForumPosts.selectAll().where { condition }
            .orderBy(ForumPosts.updatedAt to SortOrder.DESC, ForumPosts.createdAt to SortOrder.DESC)
            .limit(limit.coerceAtLeast(0))
            .offset(offset.coerceAtLeast(0).toLong())
            .map { it.toForumPostRecord() }
        ForumPostPage(items, total)
    }

    fun createForumComment(postId: Int, authorUid: String, authorName: String, body: String): ForumCommentRecord? = transaction {
        val post = ForumPosts.selectAll().where { (ForumPosts.id eq postId) and (ForumPosts.status eq "normal") }.firstOrNull()
            ?: return@transaction null
        val fixedBody = body.trim()
        if (fixedBody.isBlank()) return@transaction null
        val id = ForumComments.insertAndGetId {
            it[ForumComments.post] = post[ForumPosts.id]
            it[ForumComments.authorUid] = authorUid
            it[ForumComments.authorName] = authorName.take(64)
            it[ForumComments.body] = fixedBody
        }.value
        ForumPosts.update({ ForumPosts.id eq postId }) {
            with(SqlExpressionBuilder) {
                it.update(commentCount, commentCount + 1)
            }
            it[updatedAt] = now()
        }
        ForumComments.selectAll().where { ForumComments.id eq id }.firstOrNull()?.toForumCommentRecord()
    }

    fun listForumComments(postId: Int): List<ForumCommentRecord> = transaction {
        ForumComments.selectAll().where {
            (ForumComments.post eq EntityID(postId, ForumPosts)) and (ForumComments.status eq "normal")
        }.map { it.toForumCommentRecord() }
            .sortedBy { it.createdAt }
    }

    fun listForumCommentsPaged(postId: Int, offset: Int = 0, limit: Int = 20): ForumCommentPage = transaction {
        val condition = (ForumComments.post eq EntityID(postId, ForumPosts)) and (ForumComments.status eq "normal")
        val total = ForumComments.selectAll().where { condition }.count().toInt()
        val items = ForumComments.selectAll().where { condition }
            .orderBy(ForumComments.createdAt to SortOrder.ASC)
            .limit(limit.coerceAtLeast(0))
            .offset(offset.coerceAtLeast(0).toLong())
            .map { it.toForumCommentRecord() }
        ForumCommentPage(items, total)
    }

    fun incrementForumPostAuthorReaction(postId: Int, type: String): Boolean = transaction {
        ForumPosts.update({ (ForumPosts.id eq postId) and (ForumPosts.status eq "normal") }) {
            with(SqlExpressionBuilder) {
                if (type == "dislike") it.update(authorDislikeClicks, authorDislikeClicks + 1)
                else it.update(authorLikeClicks, authorLikeClicks + 1)
            }
            it[updatedAt] = now()
        } > 0
    }

    fun pruneForumPosts(maxNormalPosts: Int, cutoff: Instant): Int = transaction {
        val max = maxNormalPosts.coerceAtLeast(0)
        val lockedIds = lockedForumPostIdsInTx()
        val posts = ForumPosts.selectAll().where {
            (ForumPosts.status eq "normal") and (ForumPosts.pinned eq false)
        }.map { it.toForumPostRecord() }
            .filter { it.id !in lockedIds }
        val overflow = posts.size - max
        if (overflow <= 0) return@transaction 0

        val candidates = posts
            .filter { !it.createdAt.isAfter(cutoff) }
            .sortedWith(
                compareBy<ForumPostRecord> { it.authorLikeClicks - it.authorDislikeClicks }
                    .thenBy { it.commentCount }
                    .thenBy { it.createdAt }
            )
            .take(overflow)

        var removed = 0
        candidates.forEach {
            if (softDeleteForumPostInTx(it.id)) removed++
        }
        removed
    }

    // MDC red packets
    private fun ResultRow.toRedPacketRecord() = RedPacketRecord(
        id = get(RedPackets.id).value,
        senderUid = get(RedPackets.senderUid),
        senderName = get(RedPackets.senderName),
        totalAmount = get(RedPackets.totalAmount),
        remainingAmount = get(RedPackets.remainingAmount),
        totalShares = get(RedPackets.totalShares),
        remainingShares = get(RedPackets.remainingShares),
        message = get(RedPackets.message),
        status = get(RedPackets.status),
        createdAt = get(RedPackets.createdAt),
        expireAt = get(RedPackets.expireAt),
    )

    private fun ResultRow.toRedPacketClaimRecord() = RedPacketClaimRecord(
        id = get(RedPacketClaims.id).value,
        packetId = get(RedPacketClaims.packet).value,
        claimerUid = get(RedPacketClaims.claimerUid),
        claimerName = get(RedPacketClaims.claimerName),
        amount = get(RedPacketClaims.amount),
        claimedAt = get(RedPacketClaims.claimedAt),
    )

    private fun isSystemRedPacketSender(senderUid: String): Boolean =
        senderUid.startsWith("system:")

    private fun addTrustPointsInTx(uid: String, amount: Int, allowStaffSubject: Boolean = false): Int =
        adjustCurrentTrustPointsInTx(uid, amount, countTowardTotal = true, allowStaffSubject = allowStaffSubject)

    private fun expireRedPacketsInTx(now: Instant = now()): List<RedPacketRecord> {
        val candidates = RedPackets.selectAll()
            .where { (RedPackets.status eq "active") and (RedPackets.expireAt lessEq now) }
            .map { it.toRedPacketRecord() }
        val actuallyExpired = mutableListOf<RedPacketRecord>()
        candidates.forEach { packet ->
            val updated = RedPackets.update({
                (RedPackets.id eq packet.id) and
                        (RedPackets.status eq "active") and
                        (RedPackets.remainingAmount eq packet.remainingAmount)
            }) {
                it[RedPackets.status] = "expired"
                it[updatedAt] = now
            }
            if (updated > 0) {
                if (packet.remainingAmount > 0 && !isSystemRedPacketSender(packet.senderUid)) {
                    creditCurrentTrustPointsInTx(packet.senderUid, packet.remainingAmount)
                }
                actuallyExpired += packet
            }
        }
        return actuallyExpired
    }

    fun expireRedPackets(): List<RedPacketRecord> = transaction {
        expireRedPacketsInTx()
    }

    fun createRedPacket(
        senderUid: String,
        senderName: String,
        totalAmount: Int,
        totalShares: Int,
        message: String,
        expireAt: Instant,
    ): RedPacketRecord? = transaction {
        if (!isPersistentAccountUid(senderUid)) return@transaction null
        val amount = totalAmount.coerceAtLeast(0)
        val shares = totalShares.coerceAtLeast(0)
        if (amount <= 0 || shares <= 0 || amount < shares) return@transaction null
        if (!debitCurrentTrustPointsInTx(senderUid, amount)) return@transaction null
        val packetId = RedPackets.insertAndGetId {
            it[RedPackets.senderUid] = senderUid
            it[RedPackets.senderName] = senderName.take(64)
            it[RedPackets.totalAmount] = amount
            it[RedPackets.remainingAmount] = amount
            it[RedPackets.totalShares] = shares
            it[RedPackets.remainingShares] = shares
            it[RedPackets.message] = message.replace('\n', ' ').replace('\r', ' ').trim().take(120)
            it[RedPackets.status] = "active"
            it[RedPackets.expireAt] = expireAt
        }.value
        RedPackets.selectAll().where { RedPackets.id eq packetId }.firstOrNull()?.toRedPacketRecord()
    }

    /** 创建系统出资红包（如全服抽奖共振保底红包）：不扣玩家余额、过期不退回、支持均匀手气分包。 */
    fun createSystemRedPacket(
        senderTag: String,
        senderName: String,
        totalAmount: Int,
        totalShares: Int,
        message: String,
        expireAt: Instant,
    ): RedPacketRecord? = transaction {
        val amount = totalAmount.coerceAtLeast(0)
        val shares = totalShares.coerceAtLeast(0)
        if (amount <= 0 || shares <= 0 || amount < shares) return@transaction null
        val normalizedSender = if (senderTag.startsWith("system:")) senderTag else "system:$senderTag"
        val packetId = RedPackets.insertAndGetId {
            it[RedPackets.senderUid] = normalizedSender.take(64)
            it[RedPackets.senderName] = senderName.take(64)
            it[RedPackets.totalAmount] = amount
            it[RedPackets.remainingAmount] = amount
            it[RedPackets.totalShares] = shares
            it[RedPackets.remainingShares] = shares
            it[RedPackets.message] = message.replace('\n', ' ').replace('\r', ' ').trim().take(120)
            it[RedPackets.status] = "active"
            it[RedPackets.expireAt] = expireAt
        }.value
        RedPackets.selectAll().where { RedPackets.id eq packetId }.firstOrNull()?.toRedPacketRecord()
    }

    fun getRedPacket(id: Int): RedPacketRecord? = transaction {
        expireRedPacketsInTx()
        RedPackets.selectAll().where { RedPackets.id eq id }.firstOrNull()?.toRedPacketRecord()
    }

    fun listRedPackets(limit: Int = 20, includeClosed: Boolean = false): List<RedPacketRecord> = transaction {
        expireRedPacketsInTx()
        val query = if (includeClosed) {
            RedPackets.selectAll()
        } else {
            RedPackets.selectAll().where { RedPackets.status eq "active" }
        }
        query
            .orderBy(RedPackets.createdAt to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .map { it.toRedPacketRecord() }
    }

    fun listRedPacketClaims(packetId: Int): List<RedPacketClaimRecord> = transaction {
        RedPacketClaims.selectAll().where { RedPacketClaims.packet eq EntityID(packetId, RedPackets) }
            .orderBy(RedPacketClaims.claimedAt to SortOrder.DESC)
            .map { it.toRedPacketClaimRecord() }
    }

    fun getClaimedRedPacketAmounts(claimerUid: String, packetIds: Collection<Int>): Map<Int, Int> = transaction {
        val ids = packetIds.distinct()
        if (ids.isEmpty() || claimerUid.isBlank()) return@transaction emptyMap()
        val entities = ids.map { EntityID(it, RedPackets) }
        RedPacketClaims.selectAll().where {
            (RedPacketClaims.claimerUid eq claimerUid) and (RedPacketClaims.packet inList entities)
        }.associate { it[RedPacketClaims.packet].value to it[RedPacketClaims.amount] }
    }

    fun claimRedPacket(packetId: Int, claimerUid: String, claimerName: String): RedPacketClaimResult = transaction {
        if (!isPersistentAccountUid(claimerUid)) return@transaction RedPacketClaimResult(false, "guest")
        expireRedPacketsInTx()
        val row = RedPackets.selectAll().where { RedPackets.id eq packetId }.firstOrNull()
            ?: return@transaction RedPacketClaimResult(false, "not_found")
        val packet = row.toRedPacketRecord()
        if (packet.senderUid == claimerUid) return@transaction RedPacketClaimResult(false, "self", packet)
        if (packet.status != "active") return@transaction RedPacketClaimResult(false, packet.status, packet)
        if (packet.remainingAmount <= 0 || packet.remainingShares <= 0) return@transaction RedPacketClaimResult(false, "empty", packet)
        val exists = RedPacketClaims.selectAll().where {
            (RedPacketClaims.packet eq EntityID(packetId, RedPackets)) and (RedPacketClaims.claimerUid eq claimerUid)
        }.any()
        if (exists) return@transaction RedPacketClaimResult(false, "claimed", packet)

        val maxAmount = packet.remainingAmount - (packet.remainingShares - 1)
        val amount = when {
            packet.remainingShares == 1 -> packet.remainingAmount
            packet.senderUid.startsWith("system:lottery") -> {
                val avg = packet.remainingAmount.toDouble() / packet.remainingShares.toDouble()
                val low = kotlin.math.floor(avg * 0.65).toInt().coerceIn(1, maxAmount)
                val high = kotlin.math.ceil(avg * 1.35).toInt().coerceIn(low, maxAmount)
                Random.nextInt(low, high + 1)
            }
            else -> Random.nextInt(1, maxAmount + 1)
        }
        val nextAmount = packet.remainingAmount - amount
        val nextShares = packet.remainingShares - 1
        val newStatus = if (nextAmount <= 0 || nextShares <= 0) "finished" else "active"
        val updated = RedPackets.update({
            (RedPackets.id eq packetId) and
                    (RedPackets.status eq "active") and
                    (RedPackets.remainingAmount eq packet.remainingAmount) and
                    (RedPackets.remainingShares eq packet.remainingShares)
        }) {
            it[RedPackets.remainingAmount] = nextAmount
            it[RedPackets.remainingShares] = nextShares
            it[RedPackets.status] = newStatus
            it[updatedAt] = now()
        }
        if (updated <= 0) {
            val latest = RedPackets.selectAll().where { RedPackets.id eq packetId }.firstOrNull()?.toRedPacketRecord()
            return@transaction RedPacketClaimResult(false, latest?.status?.takeIf { it != "active" } ?: "busy", latest)
        }
        val claimId = RedPacketClaims.insertAndGetId {
            it[RedPacketClaims.packet] = EntityID(packetId, RedPackets)
            it[RedPacketClaims.claimerUid] = claimerUid
            it[RedPacketClaims.claimerName] = claimerName.take(64)
            it[RedPacketClaims.amount] = amount
        }.value
        if (isSystemRedPacketSender(packet.senderUid)) {
            addTrustPointsInTx(claimerUid, amount)
        } else {
            creditCurrentTrustPointsInTx(claimerUid, amount)
        }
        val updatedPacket = RedPackets.selectAll().where { RedPackets.id eq packetId }.first().toRedPacketRecord()
        val claim = RedPacketClaims.selectAll().where { RedPacketClaims.id eq claimId }.first().toRedPacketClaimRecord()
        RedPacketClaimResult(true, "ok", updatedPacket, claim)
    }

    // Mute
    fun getMuteReason(uid: String): String? = transaction {
        MutedPlayers.selectAll().where { MutedPlayers.id eq uid }.firstOrNull()?.get(MutedPlayers.reason)
    }

    fun setMute(uid: String, reason: String, operatorUid: String? = null) = transaction {
        val old = MutedPlayers.selectAll().where { MutedPlayers.id eq uid }.firstOrNull()
        if (old == null) {
            MutedPlayers.insert {
                it[id] = uid
                it[MutedPlayers.reason] = reason
                it[operator] = operatorUid
            }
        } else {
            MutedPlayers.update({ MutedPlayers.id eq uid }) {
                it[MutedPlayers.reason] = reason
                it[operator] = operatorUid
                it[updatedAt] = now()
            }
        }
    }

    fun clearMute(uid: String): Boolean = transaction {
        MutedPlayers.deleteWhere { MutedPlayers.id eq uid } > 0
    }

    // SignIn (仅持久化 account:<id>)
    private fun ResultRow.toSignInDailyRecord() = SignInDailyRecord(
        id = get(SignInDailyRecords.id).value,
        signDate = get(SignInDailyRecords.signDate),
        uid = get(SignInDailyRecords.uid),
        playerName = get(SignInDailyRecords.playerName),
        mode = get(SignInDailyRecords.mode),
        trustLevelCode = get(SignInDailyRecords.trustLevelCode),
        baseMdc = get(SignInDailyRecords.baseMdc),
        multiplierTenths = get(SignInDailyRecords.multiplierTenths),
        theoreticalDelta = get(SignInDailyRecords.theoreticalDelta),
        actualDelta = get(SignInDailyRecords.actualDelta),
        wasClamped = get(SignInDailyRecords.wasClamped),
        settledAt = get(SignInDailyRecords.settledAt),
    )

    private fun ResultRow.toSignInWeeklyRecord() = SignInWeeklyRecord(
        id = get(SignInWeeklyRecords.id).value,
        weekKey = get(SignInWeeklyRecords.weekKey),
        uid = get(SignInWeeklyRecords.uid),
        playerName = get(SignInWeeklyRecords.playerName),
        trustLevelCode = get(SignInWeeklyRecords.trustLevelCode),
        amount = get(SignInWeeklyRecords.amount),
        claimedAt = get(SignInWeeklyRecords.claimedAt),
    )

    private fun loadSignInTodayStatsInTx(signDate: String): SignInTodayStats {
        val countExpr = SignInDailyRecords.id.count()
        var safe = 0
        var gamble = 0
        var kurumi = 0
        SignInDailyRecords.select(SignInDailyRecords.mode, countExpr)
            .where { SignInDailyRecords.signDate eq signDate }
            .groupBy(SignInDailyRecords.mode)
            .forEach { row ->
                val c = row[countExpr].toInt()
                when (row[SignInDailyRecords.mode]) {
                    "safe" -> safe += c
                    "gamble" -> gamble += c
                    "kurumi" -> kurumi += c
                }
            }
        return SignInTodayStats(
            totalCount = safe + gamble + kurumi,
            safeCount = safe,
            gambleCount = gamble,
            kurumiCount = kurumi,
        )
    }

    fun getSignInTodayStats(signDate: String): SignInTodayStats = transaction {
        loadSignInTodayStatsInTx(signDate)
    }

    fun getSignInWeekClaimCount(weekKey: String): Int = transaction {
        SignInWeeklyRecords.selectAll().where { SignInWeeklyRecords.weekKey eq weekKey }.count().toInt()
    }

    fun getSignInStatusSnapshot(uid: String, signDate: String, weekKey: String): SignInStatusSnapshot = transaction {
        val todayStats = loadSignInTodayStatsInTx(signDate)
        if (!isPersistentAccountUid(uid)) {
            return@transaction SignInStatusSnapshot(todayStats = todayStats)
        }
        val todayRecord = SignInDailyRecords.selectAll().where {
            (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
        }.firstOrNull()?.toSignInDailyRecord()
        val weeklyRecord = SignInWeeklyRecords.selectAll().where {
            (SignInWeeklyRecords.weekKey eq weekKey) and (SignInWeeklyRecords.uid eq uid)
        }.firstOrNull()?.toSignInWeeklyRecord()
        val points = TrustProfiles.selectAll().where { TrustProfiles.id eq uid }.firstOrNull()?.toTrustPointCounts()
            ?: TrustPointCounts()
        SignInStatusSnapshot(
            todayRecord = todayRecord,
            weeklyRecord = weeklyRecord,
            todayStats = todayStats,
            points = points,
        )
    }

    fun getSignInDailyLeaderboard(signDate: String, sortMode: String, limit: Int = 10): List<SignInDailyRecord> = transaction {
        val safeLimit = limit.coerceIn(1, 50)
        val query = SignInDailyRecords.selectAll().where { SignInDailyRecords.signDate eq signDate }
        val ordered = when (sortMode.lowercase()) {
            "recent" -> query.orderBy(SignInDailyRecords.settledAt to SortOrder.DESC, SignInDailyRecords.id to SortOrder.DESC)
            "unlucky" -> query.orderBy(
                SignInDailyRecords.actualDelta to SortOrder.ASC,
                SignInDailyRecords.theoreticalDelta to SortOrder.ASC,
                SignInDailyRecords.id to SortOrder.ASC,
            )
            else -> query.orderBy(
                SignInDailyRecords.actualDelta to SortOrder.DESC,
                SignInDailyRecords.theoreticalDelta to SortOrder.DESC,
                SignInDailyRecords.id to SortOrder.ASC,
            )
        }
        ordered.limit(safeLimit).map { it.toSignInDailyRecord() }
    }

    fun performDailySignIn(
        signDate: String,
        uid: String,
        playerName: String,
        mode: String,
        trustLevelCode: String,
        baseMdc: Int,
        multiplierTenths: Int,
        theoreticalDelta: Int,
        minBalanceRequired: Int,
    ): SignInDailyAttemptResult = transaction {
        if (!isPersistentAccountUid(uid)) {
            return@transaction SignInDailyAttemptResult(status = "guest")
        }
        if (baseMdc <= 0 || mode !in setOf("safe", "gamble", "kurumi")) {
            return@transaction SignInDailyAttemptResult(status = "invalid")
        }
        ensureTrustProfile(uid)
        val existing = SignInDailyRecords.selectAll().where {
            (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
        }.firstOrNull()?.toSignInDailyRecord()
        val initialBalance = TrustProfiles.select(TrustProfiles.currentPoints)
            .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
        if (existing != null) {
            return@transaction SignInDailyAttemptResult(
                status = "already_signed",
                record = existing,
                balanceBefore = initialBalance,
                balanceAfter = initialBalance,
            )
        }
        if (minBalanceRequired > 0 && initialBalance < minBalanceRequired) {
            return@transaction SignInDailyAttemptResult(
                status = "insufficient_balance",
                balanceBefore = initialBalance,
                balanceAfter = initialBalance,
            )
        }

        val cleanName = playerName.trim().ifBlank { uid }.take(64)
        val inserted = SignInDailyRecords.insertIgnore {
            it[SignInDailyRecords.signDate] = signDate
            it[SignInDailyRecords.uid] = uid
            it[SignInDailyRecords.playerName] = cleanName
            it[SignInDailyRecords.mode] = mode
            it[SignInDailyRecords.trustLevelCode] = trustLevelCode.take(8)
            it[SignInDailyRecords.baseMdc] = baseMdc
            it[SignInDailyRecords.multiplierTenths] = multiplierTenths
            it[SignInDailyRecords.theoreticalDelta] = theoreticalDelta
            it[SignInDailyRecords.actualDelta] = 0
            it[SignInDailyRecords.wasClamped] = false
            it[SignInDailyRecords.settledAt] = now()
        }.insertedCount
        if (inserted <= 0) {
            val winner = SignInDailyRecords.selectAll().where {
                (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
            }.firstOrNull()?.toSignInDailyRecord()
            val cur = TrustProfiles.select(TrustProfiles.currentPoints)
                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            return@transaction SignInDailyAttemptResult(
                status = "already_signed",
                record = winner,
                balanceBefore = cur,
                balanceAfter = cur,
            )
        }

        fun abortInsufficient(curBalance: Int): SignInDailyAttemptResult {
            SignInDailyRecords.deleteWhere {
                (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
            }
            return SignInDailyAttemptResult(
                status = "insufficient_balance",
                balanceBefore = curBalance,
                balanceAfter = curBalance,
            )
        }

        var balanceBefore = TrustProfiles.select(TrustProfiles.currentPoints)
            .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
        if (minBalanceRequired > 0 && balanceBefore < minBalanceRequired) {
            return@transaction abortInsufficient(balanceBefore)
        }

        var actualDelta = 0
        var wasClamped = false
        var balanceAfter = balanceBefore

        when {
            theoreticalDelta > 0 -> {
                val updated = TrustProfiles.update({
                    if (minBalanceRequired > 0) {
                        (TrustProfiles.id eq uid) and (TrustProfiles.currentPoints greaterEq minBalanceRequired)
                    } else {
                        TrustProfiles.id eq uid
                    }
                }) {
                    with(SqlExpressionBuilder) {
                        it.update(currentPoints, currentPoints + theoreticalDelta)
                        it.update(totalPoints, totalPoints + theoreticalDelta)
                    }
                    it[updatedAt] = now()
                }
                if (updated <= 0) {
                    val cur = TrustProfiles.select(TrustProfiles.currentPoints)
                        .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
                    return@transaction abortInsufficient(cur)
                }
                actualDelta = theoreticalDelta
                balanceAfter = TrustProfiles.select(TrustProfiles.currentPoints)
                    .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            }
            theoreticalDelta < 0 -> {
                val wantDeduct = (-theoreticalDelta).coerceAtLeast(1)
                var settledNegative = false
                for (attempt in 0 until 4) {
                    val cur = TrustProfiles.select(TrustProfiles.currentPoints)
                        .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
                    if (minBalanceRequired > 0 && cur < minBalanceRequired) {
                        return@transaction abortInsufficient(cur)
                    }
                    balanceBefore = cur
                    if (cur >= wantDeduct) {
                        val updatedFull = TrustProfiles.update({
                            (TrustProfiles.id eq uid) and
                                (TrustProfiles.currentPoints greaterEq wantDeduct.coerceAtLeast(minBalanceRequired))
                        }) {
                            with(SqlExpressionBuilder) {
                                it.update(currentPoints, currentPoints - wantDeduct)
                            }
                            it[updatedAt] = now()
                        }
                        if (updatedFull > 0) {
                            actualDelta = -wantDeduct
                            wasClamped = false
                            balanceAfter = TrustProfiles.select(TrustProfiles.currentPoints)
                                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
                            settledNegative = true
                            break
                        }
                    } else {
                        val updatedClamp = TrustProfiles.update({
                            (TrustProfiles.id eq uid) and
                                (TrustProfiles.currentPoints eq cur) and
                                (TrustProfiles.currentPoints greaterEq minBalanceRequired)
                        }) {
                            it[currentPoints] = 0
                            it[updatedAt] = now()
                        }
                        if (updatedClamp > 0) {
                            actualDelta = -cur
                            wasClamped = true
                            balanceAfter = 0
                            settledNegative = true
                            break
                        }
                    }
                }
                if (!settledNegative) {
                    val cur = TrustProfiles.select(TrustProfiles.currentPoints)
                        .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
                    return@transaction abortInsufficient(cur)
                }
            }
        }

        SignInDailyRecords.update({
            (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
        }) {
            it[SignInDailyRecords.actualDelta] = actualDelta
            it[SignInDailyRecords.wasClamped] = wasClamped
        }
        val saved = SignInDailyRecords.selectAll().where {
            (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
        }.first().toSignInDailyRecord()
        SignInDailyAttemptResult(
            status = "ok",
            record = saved,
            balanceBefore = balanceBefore,
            balanceAfter = balanceAfter,
        )
    }

    fun claimWeeklySalary(
        weekKey: String,
        uid: String,
        playerName: String,
        trustLevelCode: String,
        amount: Int,
    ): SignInWeeklyAttemptResult = transaction {
        if (!isPersistentAccountUid(uid)) {
            return@transaction SignInWeeklyAttemptResult(status = "guest")
        }
        if (amount <= 0) {
            return@transaction SignInWeeklyAttemptResult(status = "invalid")
        }
        ensureTrustProfile(uid)
        val existing = SignInWeeklyRecords.selectAll().where {
            (SignInWeeklyRecords.weekKey eq weekKey) and (SignInWeeklyRecords.uid eq uid)
        }.firstOrNull()?.toSignInWeeklyRecord()
        if (existing != null) {
            val cur = TrustProfiles.select(TrustProfiles.currentPoints)
                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            return@transaction SignInWeeklyAttemptResult(
                status = "already_claimed",
                record = existing,
                balanceAfter = cur,
            )
        }
        val cleanName = playerName.trim().ifBlank { uid }.take(64)
        val inserted = SignInWeeklyRecords.insertIgnore {
            it[SignInWeeklyRecords.weekKey] = weekKey
            it[SignInWeeklyRecords.uid] = uid
            it[SignInWeeklyRecords.playerName] = cleanName
            it[SignInWeeklyRecords.trustLevelCode] = trustLevelCode.take(8)
            it[SignInWeeklyRecords.amount] = amount
            it[SignInWeeklyRecords.claimedAt] = now()
        }.insertedCount
        if (inserted <= 0) {
            val winner = SignInWeeklyRecords.selectAll().where {
                (SignInWeeklyRecords.weekKey eq weekKey) and (SignInWeeklyRecords.uid eq uid)
            }.firstOrNull()?.toSignInWeeklyRecord()
            val cur = TrustProfiles.select(TrustProfiles.currentPoints)
                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            return@transaction SignInWeeklyAttemptResult(
                status = "already_claimed",
                record = winner,
                balanceAfter = cur,
            )
        }
        val balanceAfter = adjustCurrentTrustPointsInTx(uid, amount, countTowardTotal = true)
        val saved = SignInWeeklyRecords.selectAll().where {
            (SignInWeeklyRecords.weekKey eq weekKey) and (SignInWeeklyRecords.uid eq uid)
        }.first().toSignInWeeklyRecord()
        SignInWeeklyAttemptResult(
            status = "ok",
            record = saved,
            balanceAfter = balanceAfter,
        )
    }

    fun resetSignInRecords(uid: String, signDate: String, weekKey: String, scope: String): Pair<Int, Int> = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction 0 to 0
        val norm = scope.lowercase()
        val delDaily = if (norm == "daily" || norm == "all") {
            SignInDailyRecords.deleteWhere {
                (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
            }
        } else 0
        val delWeekly = if (norm == "weekly" || norm == "all") {
            SignInWeeklyRecords.deleteWhere {
                (SignInWeeklyRecords.weekKey eq weekKey) and (SignInWeeklyRecords.uid eq uid)
            }
        } else 0
        delDaily to delWeekly
    }

    // Mail system P0 foundation
    data class MailStaffCredentialRecord(
        val uuid: String,
        val usid: String,
        val levelCode: String,
        val boundByUid: String,
        val boundByName: String,
        val enabled: Boolean,
        val createdAt: Instant,
        val updatedAt: Instant,
    )

    data class StaffMigrationResult(
        val mdcMigration: TrustPointMigrationResult = TrustPointMigrationResult(),
        val migratedRecipients: Int = 0,
        val deduplicatedRecipients: Int = 0,
        val migratedTicketLots: Int = 0,
        val credentialDisabled: Boolean = false,
    ) {
        val changed: Boolean
            get() = mdcMigration.changed || migratedRecipients > 0 || deduplicatedRecipients > 0 ||
                migratedTicketLots > 0 || credentialDisabled
    }

    private fun ResultRow.toMailStaffCredentialRecord() = MailStaffCredentialRecord(
        uuid = get(MailStaffCredentials.id).value,
        usid = get(MailStaffCredentials.usid),
        levelCode = get(MailStaffCredentials.levelCode),
        boundByUid = get(MailStaffCredentials.boundByUid),
        boundByName = get(MailStaffCredentials.boundByName),
        enabled = get(MailStaffCredentials.enabled),
        createdAt = get(MailStaffCredentials.createdAt),
        updatedAt = get(MailStaffCredentials.updatedAt),
    )

    fun listEnabledMailStaffCredentials(): List<MailStaffCredentialRecord> = transaction {
        MailStaffCredentials.selectAll()
            .where { MailStaffCredentials.enabled eq true }
            .map { it.toMailStaffCredentialRecord() }
    }

    fun getMailStaffCredential(uuid: String): MailStaffCredentialRecord? = transaction {
        if (uuid.isBlank()) return@transaction null
        MailStaffCredentials.selectAll()
            .where { MailStaffCredentials.id eq uuid }
            .firstOrNull()
            ?.toMailStaffCredentialRecord()
    }

    fun upsertMailStaffCredential(
        uuid: String,
        usid: String,
        levelCode: String,
        boundByUid: String,
        boundByName: String,
    ): MailStaffCredentialRecord? = transaction {
        val cleanUuid = uuid.trim()
        val cleanUsid = usid.trim()
        val cleanLevel = levelCode.trim()
        if (cleanUuid.isBlank() || cleanUsid.isBlank() || cleanLevel !in setOf("3++", "4")) {
            return@transaction null
        }
        val ts = now()
        val existing = MailStaffCredentials.selectAll().where { MailStaffCredentials.id eq cleanUuid }.firstOrNull()
        if (existing == null) {
            MailStaffCredentials.insert {
                it[id] = cleanUuid
                it[MailStaffCredentials.usid] = cleanUsid.take(64)
                it[MailStaffCredentials.levelCode] = cleanLevel
                it[MailStaffCredentials.boundByUid] = boundByUid.take(UID_LENGTH)
                it[MailStaffCredentials.boundByName] = boundByName.take(64)
                it[enabled] = true
                it[createdAt] = ts
                it[updatedAt] = ts
            }
        } else {
            MailStaffCredentials.update({ MailStaffCredentials.id eq cleanUuid }) {
                it[MailStaffCredentials.usid] = cleanUsid.take(64)
                it[MailStaffCredentials.levelCode] = cleanLevel
                it[MailStaffCredentials.boundByUid] = boundByUid.take(UID_LENGTH)
                it[MailStaffCredentials.boundByName] = boundByName.take(64)
                it[enabled] = true
                it[updatedAt] = ts
            }
        }
        appendMailAuditInTx(
            action = "STAFF_BIND",
            actorUid = boundByUid,
            actorName = boundByName,
            mailId = null,
            targetUid = staffSubjectUid(cleanUuid),
            detail = "level=$cleanLevel",
        )
        MailStaffCredentials.selectAll().where { MailStaffCredentials.id eq cleanUuid }.firstOrNull()?.toMailStaffCredentialRecord()
    }

    fun disableMailStaffCredential(
        uuid: String,
        actorUid: String,
        actorName: String,
        reason: String = "manual",
    ): Boolean = transaction {
        val cleanUuid = uuid.trim()
        if (cleanUuid.isBlank()) return@transaction false
        val updated = MailStaffCredentials.update({
            (MailStaffCredentials.id eq cleanUuid) and (MailStaffCredentials.enabled eq true)
        }) {
            it[enabled] = false
            it[updatedAt] = now()
        }
        if (updated > 0) {
            appendMailAuditInTx(
                action = "STAFF_UNBIND",
                actorUid = actorUid,
                actorName = actorName,
                mailId = null,
                targetUid = staffSubjectUid(cleanUuid),
                detail = reason.take(128),
            )
        }
        updated > 0
    }

    private fun getDailyMailMdcUsedInTx(senderUid: String, reference: Instant = now()): Int {
        if (!isMailEligibleUid(senderUid)) return 0
        val dayStart = shanghaiTodayStartInstant(reference)
        val sumCol = MailMessages.perPersonMdc.sum()
        return MailMessages.select(sumCol)
            .where {
                (MailMessages.senderUid eq senderUid) and
                    (MailMessages.sentAt greaterEq dayStart) and
                    (MailMessages.perPersonMdc greater 0) and
                    (MailMessages.status neq "FAILED") and
                    (MailMessages.deleted eq false)
            }
            .firstOrNull()
            ?.get(sumCol) ?: 0
    }

    fun getDailyMailMdcUsed(senderUid: String, reference: Instant = now()): Int = transaction {
        getDailyMailMdcUsedInTx(senderUid, reference)
    }

    fun getDailyMailMdcRemaining(
        senderUid: String,
        reference: Instant = now(),
        dailyMdcLimit: Int = 0,
    ): Int {
        if (dailyMdcLimit <= 0) return Int.MAX_VALUE
        return (dailyMdcLimit - getDailyMailMdcUsed(senderUid, reference)).coerceAtLeast(0)
    }

    private fun appendMailAuditInTx(
        action: String,
        actorUid: String,
        actorName: String,
        mailId: Int? = null,
        targetUid: String? = null,
        detail: String = "",
    ): Int = MailAudits.insertAndGetId {
        it[MailAudits.action] = action.take(32)
        it[MailAudits.actorUid] = actorUid.take(UID_LENGTH)
        it[MailAudits.actorName] = actorName.take(64)
        it[MailAudits.mailId] = mailId
        it[MailAudits.targetUid] = targetUid?.take(UID_LENGTH)
        it[MailAudits.detail] = detail
        it[createdAt] = now()
    }.value

    fun appendMailAudit(
        action: String,
        actorUid: String,
        actorName: String,
        mailId: Int? = null,
        targetUid: String? = null,
        detail: String = "",
    ): Int = transaction {
        appendMailAuditInTx(action, actorUid, actorName, mailId, targetUid, detail)
    }

    fun getMailMdcPointCounts(uid: String): TrustPointCounts = transaction {
        getTrustPointCountsInternal(uid, allowStaffSubject = true)
    }

    fun addMailMdcPoints(uid: String, amount: Int): Int = transaction {
        if (!isMailEligibleUid(uid)) return@transaction 0
        if (amount == 0) return@transaction getTrustPointCountsInternal(uid, allowStaffSubject = true).current
        addTrustPointsInTx(uid, amount, allowStaffSubject = true)
    }

    fun spendMailMdcPoints(uid: String, amount: Int): Boolean = transaction {
        debitCurrentTrustPointsInTx(uid, amount, allowStaffSubject = true)
    }

    /**
     * 将已核验通过 UUID+USID 的未注册管理员临时主体 (staff:<uuid>) 下的邮件、MDC 与未过期抽奖券批次
     * 一次性迁移至正式账号主体 (account:<id>)。
     */
    fun migrateStaffSubjectToAccount(
        gameUuid: String,
        targetAccountUid: String,
        actorName: String,
    ): StaffMigrationResult = transactionWithDeadlockRetry {
        if (gameUuid.isBlank() || !isPersistentAccountUid(targetAccountUid)) {
            return@transactionWithDeadlockRetry StaffMigrationResult()
        }
        val staffUid = staffSubjectUid(gameUuid)
        if (staffUid == targetAccountUid) return@transactionWithDeadlockRetry StaffMigrationResult()

        val ts = now()
        val hadStaffProfileBeforeLock = TrustProfiles.select(TrustProfiles.id)
            .where { TrustProfiles.id eq staffUid }
            .firstOrNull() != null
        // 统一先按 UID 字典序锁齐双主体，与资产交换/互换事务保持完全一致的加锁顺序，防止并发迁移与资产划转互锁。
        lockMailSubjectsSortedInTx(staffUid, targetAccountUid, ts = ts)

        val mdcMigration = migrateTrustPointsInTx(staffUid, targetAccountUid)

        // 迁移邮件收件人记录：若目标账号已存在同一封邮件的收件记录，则保留较优状态并删除重复 staff 记录。
        val staffRecipients = MailRecipients.selectAll()
            .where { MailRecipients.recipientUid eq staffUid }
            .map {
                Triple(
                    it[MailRecipients.id].value,
                    it[MailRecipients.mailId],
                    it[MailRecipients.status] to it[MailRecipients.claimedAt],
                )
            }
        var migratedRecipients = 0
        var deduplicatedRecipients = 0
        if (staffRecipients.isNotEmpty()) {
            val mailIds = staffRecipients.map { it.second }.distinct()
            val existingAccountRows = MailRecipients.selectAll()
                .where { (MailRecipients.recipientUid eq targetAccountUid) and (MailRecipients.mailId inList mailIds) }
                .associate { it[MailRecipients.mailId] to (it[MailRecipients.id].value to it[MailRecipients.status]) }
            staffRecipients.forEach { (recId, mailId, statusPair) ->
                val accountEntry = existingAccountRows[mailId]
                if (accountEntry == null) {
                    MailRecipients.update({ MailRecipients.id eq recId }) {
                        it[recipientUid] = targetAccountUid
                    }
                    migratedRecipients++
                } else {
                    if (statusPair.first == "CLAIMED" && accountEntry.second != "CLAIMED") {
                        MailRecipients.update({ MailRecipients.id eq accountEntry.first }) {
                            it[status] = "CLAIMED"
                            it[claimedAt] = statusPair.second ?: now()
                        }
                    }
                    MailRecipients.deleteWhere { MailRecipients.id eq recId }
                    deduplicatedRecipients++
                }
            }
        }

        // 迁移未过期且仍有余量的抽奖券批次
        val migratedTicketLots = MailTicketLots.update({
            (MailTicketLots.ownerUid eq staffUid) and
                (MailTicketLots.remainingCount greater 0) and
                (MailTicketLots.expiresAt.isNull() or (MailTicketLots.expiresAt greater ts))
        }) {
            it[ownerUid] = targetAccountUid
        }

        val credentialDisabled = MailStaffCredentials.update({
            (MailStaffCredentials.id eq gameUuid) and (MailStaffCredentials.enabled eq true)
        }) {
            it[enabled] = false
            it[updatedAt] = ts
        } > 0

        if (!hadStaffProfileBeforeLock) {
            val transientRow = TrustProfiles.selectAll().where { TrustProfiles.id eq staffUid }.firstOrNull()
            if (transientRow != null &&
                transientRow[TrustProfiles.manualLevelCode] == null &&
                !transientRow[TrustProfiles.levelLocked] &&
                transientRow[TrustProfiles.currentPoints] == 0 &&
                transientRow[TrustProfiles.totalPoints] == 0
            ) {
                TrustProfiles.deleteWhere { TrustProfiles.id eq staffUid }
            }
        }

        val result = StaffMigrationResult(
            mdcMigration = mdcMigration,
            migratedRecipients = migratedRecipients,
            deduplicatedRecipients = deduplicatedRecipients,
            migratedTicketLots = migratedTicketLots,
            credentialDisabled = credentialDisabled,
        )
        if (result.changed) {
            appendMailAuditInTx(
                action = "STAFF_MIGRATE",
                actorUid = targetAccountUid,
                actorName = actorName,
                mailId = null,
                targetUid = staffUid,
                detail = "mdc=${mdcMigration.migratedCurrent}/${mdcMigration.migratedTotal}," +
                    "mail=$migratedRecipients,dedup=$deduplicatedRecipients,lots=$migratedTicketLots",
            )
        }
        result
    }

    // Mail system P1 admin dispatch & recall
    data class MailRewardSpec(
        val rewardType: String,
        val amount: Int,
        val metaJson: String = "",
    )

    data class MailRewardRecord(
        val id: Int,
        val mailId: Int,
        val rewardType: String,
        val amount: Int,
        val metaJson: String,
        val sortOrder: Int,
    )

    data class MailMessageRecord(
        val id: Int,
        val title: String,
        val body: String,
        val templateKey: String?,
        val slotsJson: String,
        val senderUid: String,
        val senderName: String,
        val senderLevel: String,
        val senderMode: String,
        val targetMode: String,
        val targetCount: Int,
        val perPersonMdc: Int,
        val backfillPolicy: String,
        val claimDeadline: Instant?,
        val status: String,
        val sentAt: Instant,
        val recalledAt: Instant?,
        val recalledByUid: String?,
        val recalledByName: String?,
        val deleted: Boolean,
        val rewards: List<MailRewardRecord> = emptyList(),
    )

    data class MailAdminSummaryRecord(
        val mail: MailMessageRecord,
        val totalRecipients: Int,
        val claimedCount: Int,
        val unclaimedCount: Int,
    )

    data class MailTargetInfo(
        val uid: String,
        val label: String,
    )

    data class MailCreateResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val mail: MailMessageRecord? = null,
        val dispatchedCount: Int = 0,
    )

    data class MailRecallResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val mail: MailMessageRecord? = null,
    )

    private fun ResultRow.toMailRewardRecord() = MailRewardRecord(
        id = get(MailRewards.id).value,
        mailId = get(MailRewards.mailId),
        rewardType = get(MailRewards.rewardType),
        amount = get(MailRewards.amount),
        metaJson = get(MailRewards.metaJson),
        sortOrder = get(MailRewards.sortOrder),
    )

    private fun ResultRow.toMailMessageRecord(rewards: List<MailRewardRecord> = emptyList()) = MailMessageRecord(
        id = get(MailMessages.id).value,
        title = get(MailMessages.title),
        body = get(MailMessages.body),
        templateKey = get(MailMessages.templateKey),
        slotsJson = get(MailMessages.slotsJson),
        senderUid = get(MailMessages.senderUid),
        senderName = get(MailMessages.senderName),
        senderLevel = get(MailMessages.senderLevel),
        senderMode = get(MailMessages.senderMode),
        targetMode = get(MailMessages.targetMode),
        targetCount = get(MailMessages.targetCount),
        perPersonMdc = get(MailMessages.perPersonMdc),
        backfillPolicy = get(MailMessages.backfillPolicy),
        claimDeadline = get(MailMessages.claimDeadline),
        status = get(MailMessages.status),
        sentAt = get(MailMessages.sentAt),
        recalledAt = get(MailMessages.recalledAt),
        recalledByUid = get(MailMessages.recalledByUid),
        recalledByName = get(MailMessages.recalledByName),
        deleted = get(MailMessages.deleted),
        rewards = rewards,
    )

    private fun loadMailRewardsMapInTx(mailIds: List<Int>): Map<Int, List<MailRewardRecord>> {
        if (mailIds.isEmpty()) return emptyMap()
        return MailRewards.selectAll()
            .where { MailRewards.mailId inList mailIds }
            .orderBy(MailRewards.sortOrder to SortOrder.ASC, MailRewards.id to SortOrder.ASC)
            .map { it.toMailRewardRecord() }
            .groupBy { it.mailId }
    }

    fun resolveMailTargetByQuery(query: String): MailTargetInfo? = transaction {
        val raw = query.trim()
        if (raw.isBlank()) return@transaction null
        if (raw.startsWith("account:")) {
            val id = raw.substringAfter("account:").toIntOrNull() ?: return@transaction null
            val acc = findAccountByIdInTx(id)?.takeIf { it.status == "normal" } ?: return@transaction null
            return@transaction MailTargetInfo(accountSubjectUid(acc.id), "账号#${acc.id} (${acc.qq})")
        }
        if (raw.startsWith("#")) {
            val id = raw.removePrefix("#").toIntOrNull() ?: return@transaction null
            val acc = findAccountByIdInTx(id)?.takeIf { it.status == "normal" } ?: return@transaction null
            return@transaction MailTargetInfo(accountSubjectUid(acc.id), "账号#${acc.id} (${acc.qq})")
        }
        if (raw.startsWith(STAFF_UID_PREFIX)) {
            val uuid = raw.removePrefix(STAFF_UID_PREFIX)
            val cred = MailStaffCredentials.selectAll()
                .where { (MailStaffCredentials.id eq uuid) and (MailStaffCredentials.enabled eq true) }
                .firstOrNull()
                ?.toMailStaffCredentialRecord()
                ?: return@transaction null
            return@transaction MailTargetInfo(staffSubjectUid(cred.uuid), "管理员凭证(${cred.levelCode})")
        }
        val byUsername = Accounts.selectAll()
            .where { (Accounts.username eq raw) and (Accounts.status eq "normal") }
            .firstOrNull()
            ?.toAccountRecord()
        if (byUsername != null) {
            return@transaction MailTargetInfo(accountSubjectUid(byUsername.id), "账号#${byUsername.id} (${byUsername.qq})")
        }
        raw.toIntOrNull()?.let { numId ->
            val byId = findAccountByIdInTx(numId)?.takeIf { it.status == "normal" }
            if (byId != null) {
                return@transaction MailTargetInfo(accountSubjectUid(byId.id), "账号#${byId.id} (${byId.qq})")
            }
        }
        val subjectRow = PlayerSubjects.selectAll()
            .where { PlayerSubjects.id eq raw }
            .firstOrNull()
        val mappedAccount = subjectRow?.get(PlayerSubjects.account)?.value
        if (mappedAccount != null) {
            val acc = findAccountByIdInTx(mappedAccount)?.takeIf { it.status == "normal" }
            if (acc != null) {
                return@transaction MailTargetInfo(accountSubjectUid(acc.id), "账号#${acc.id} (${acc.qq})")
            }
        }
        val staffCred = MailStaffCredentials.selectAll()
            .where { (MailStaffCredentials.id eq raw) and (MailStaffCredentials.enabled eq true) }
            .firstOrNull()
            ?.toMailStaffCredentialRecord()
        if (staffCred != null) {
            return@transaction MailTargetInfo(staffSubjectUid(staffCred.uuid), "管理员凭证(${staffCred.levelCode})")
        }
        null
    }

    fun listAllMailTargetUids(extraOnlineStaffUids: Collection<String> = emptyList()): List<String> = transaction {
        val result = LinkedHashSet<String>()
        Accounts.select(Accounts.id)
            .where { Accounts.status eq "normal" }
            .forEach { result += accountSubjectUid(it[Accounts.id].value) }
        MailStaffCredentials.select(MailStaffCredentials.id)
            .where { MailStaffCredentials.enabled eq true }
            .forEach { result += staffSubjectUid(it[MailStaffCredentials.id].value) }
        extraOnlineStaffUids.filter(::isStaffSubjectUid).forEach { result += it }
        result.toList()
    }

    fun createMailAndDispatch(
        title: String,
        body: String,
        templateKey: String?,
        slotsJson: String,
        senderUid: String,
        senderName: String,
        senderLevel: String,
        senderMode: String,
        targetMode: String,
        explicitTargetUids: List<String>,
        extraOnlineStaffUids: Collection<String>,
        perPersonMdc: Int,
        rewards: List<MailRewardSpec>,
        backfillPolicy: String,
        claimDeadline: Instant?,
        dailyMdcLimit: Int = 0,
    ): MailCreateResult {
        val cleanTitle = title.trim().take(128)
        val cleanBody = body.trim()
        if (cleanTitle.isBlank()) {
            return MailCreateResult(false, "empty_title", "邮件标题不能为空。")
        }
        if (cleanBody.isBlank()) {
            return MailCreateResult(false, "empty_body", "邮件正文不能为空。")
        }
        if (!isMailEligibleUid(senderUid)) {
            return MailCreateResult(false, "invalid_sender", "发送者主体无效，未通过账号或双因子核验。")
        }
        if (!senderLevel.trim().equals("4", ignoreCase = true)) {
            return MailCreateResult(false, "forbidden", "权限不足：仅核心 4 级管理员可以发送游戏内邮件。")
        }
        if (perPersonMdc < 0 || (dailyMdcLimit > 0 && perPersonMdc > dailyMdcLimit)) {
            val maxText = if (dailyMdcLimit > 0) dailyMdcLimit.toString() else "无上限"
            return MailCreateResult(false, "invalid_mdc", "单人单次 MDC 额度无效（允许范围：0~$maxText）。")
        }
        if (backfillPolicy !in setOf("NONE", "ALLOWED")) {
            return MailCreateResult(false, "invalid_backfill", "无效的补发策略。")
        }
        if (backfillPolicy == "ALLOWED" && claimDeadline == null) {
            return MailCreateResult(false, "backfill_requires_deadline", "允许登录补发与永久有效硬性互斥，请设置截止时间。")
        }
        if (targetMode !in setOf("ALL", "SELECTED")) {
            return MailCreateResult(false, "invalid_target_mode", "无效的发送目标模式。")
        }

        val cleanRewards = rewards
            .mapNotNull { spec ->
                val type = spec.rewardType.trim().uppercase().take(32)
                if (type.isBlank() || spec.amount <= 0) null
                else MailRewardSpec(type, spec.amount, spec.metaJson)
            }

        val targets = if (targetMode == "ALL") {
            listAllMailTargetUids(extraOnlineStaffUids)
        } else {
            explicitTargetUids.filter(::isMailEligibleUid).distinct()
        }
        if (targets.isEmpty() && backfillPolicy != "ALLOWED") {
            return MailCreateResult(false, "no_targets", "没有符合条件的有效收件人。")
        }

        val normSenderMode = if (senderMode.trim().equals("ADMIN", ignoreCase = true)) "ADMIN" else "SERVER"

        val createdMailId = try {
            transaction {
                val ts = now()
                // PG 行锁同一发送者主体，防止毫秒级并发连发突破每人每日单人面额 500 MDC 上限。
                ensureTrustProfile(senderUid)
                TrustProfiles.update({ TrustProfiles.id eq senderUid }) {
                    it[updatedAt] = ts
                }
                val usedToday = getDailyMailMdcUsedInTx(senderUid, ts)
                if (dailyMdcLimit > 0 && perPersonMdc > 0 && usedToday.toLong() + perPersonMdc.toLong() > dailyMdcLimit.toLong()) {
                    return@transaction -1
                }
                val mailId = MailMessages.insertAndGetId {
                    it[MailMessages.title] = cleanTitle
                    it[MailMessages.body] = cleanBody
                    it[MailMessages.templateKey] = templateKey?.trim()?.take(64)?.takeIf { k -> k.isNotEmpty() }
                    it[MailMessages.slotsJson] = slotsJson
                    it[MailMessages.senderUid] = senderUid.take(UID_LENGTH)
                    it[MailMessages.senderName] = senderName.trim().take(64).ifBlank { "未知管理" }
                    it[MailMessages.senderLevel] = "4"
                    it[MailMessages.senderMode] = normSenderMode
                    it[MailMessages.targetMode] = targetMode
                    it[MailMessages.targetCount] = targets.size
                    it[MailMessages.perPersonMdc] = perPersonMdc
                    it[MailMessages.backfillPolicy] = backfillPolicy
                    it[MailMessages.claimDeadline] = claimDeadline
                    it[MailMessages.status] = "DISPATCHING"
                    it[MailMessages.sentAt] = ts
                    it[MailMessages.deleted] = false
                }.value

                cleanRewards.forEachIndexed { idx, spec ->
                    MailRewards.insert {
                        it[MailRewards.mailId] = mailId
                        it[MailRewards.rewardType] = spec.rewardType
                        it[MailRewards.amount] = spec.amount
                        it[MailRewards.metaJson] = spec.metaJson
                        it[MailRewards.sortOrder] = idx
                    }
                }
                mailId
            }
        } catch (t: Throwable) {
            return MailCreateResult(false, "db_error", "创建邮件失败：${t.message ?: t.javaClass.simpleName}")
        }

        if (createdMailId == -1) {
            val remaining = getDailyMailMdcRemaining(senderUid, dailyMdcLimit = dailyMdcLimit)
            return MailCreateResult(
                false,
                "quota_exceeded",
                "每人今日单人发信 MDC 额度不足（剩余 $remaining / $dailyMdcLimit，本次单人需要 $perPersonMdc）。",
            )
        }
        if (createdMailId <= 0) {
            return MailCreateResult(false, "db_error", "创建邮件失败（未知状态 $createdMailId）。")
        }

        return try {
            val batchTs = now()
            targets.chunked(300).forEach { chunk ->
                transaction {
                    MailRecipients.batchInsert(chunk, ignore = true) { uid ->
                        this[MailRecipients.mailId] = createdMailId
                        this[MailRecipients.recipientUid] = uid
                        this[MailRecipients.status] = "UNCLAIMED"
                        this[MailRecipients.isBackfilled] = false
                        this[MailRecipients.deleted] = false
                        this[MailRecipients.createdAt] = batchTs
                    }
                }
            }
            val finalMail = transaction {
                MailMessages.update({ MailMessages.id eq createdMailId }) {
                    it[status] = "ACTIVE"
                    it[targetCount] = targets.size
                }
                appendMailAuditInTx(
                    action = "SEND",
                    actorUid = senderUid,
                    actorName = senderName,
                    mailId = createdMailId,
                    targetUid = if (targetMode == "SELECTED" && targets.size == 1) targets.first() else null,
                    detail = "mode=$targetMode,targets=${targets.size},mdc=$perPersonMdc,backfill=$backfillPolicy",
                )
                val rewardsMap = loadMailRewardsMapInTx(listOf(createdMailId))
                MailMessages.selectAll().where { MailMessages.id eq createdMailId }.first()
                    .toMailMessageRecord(rewardsMap[createdMailId].orEmpty())
            }
            MailCreateResult(true, "ok", "邮件 #$createdMailId 已发送，共覆盖 ${targets.size} 个账号。", finalMail, targets.size)
        } catch (t: Throwable) {
            runCatching {
                transaction {
                    MailMessages.update({ MailMessages.id eq createdMailId }) {
                        it[status] = "FAILED"
                        it[deleted] = true
                    }
                    appendMailAuditInTx(
                        action = "SEND_FAILED",
                        actorUid = senderUid,
                        actorName = senderName,
                        mailId = createdMailId,
                        detail = (t.message ?: t.javaClass.simpleName).take(256),
                    )
                }
            }
            MailCreateResult(false, "dispatch_failed", "批写收件人失败，已自动作废该邮件：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun buildMailRecipientStatsMapInTx(mailIds: List<Int>): Map<Int, Pair<Int, Int>> {
        if (mailIds.isEmpty()) return emptyMap()
        val countExpr = MailRecipients.id.count()
        val map = HashMap<Int, Pair<Int, Int>>()
        MailRecipients.select(MailRecipients.mailId, MailRecipients.status, countExpr)
            .where { (MailRecipients.mailId inList mailIds) and (MailRecipients.deleted eq false) }
            .groupBy(MailRecipients.mailId, MailRecipients.status)
            .forEach { row ->
                val mid = row[MailRecipients.mailId]
                val st = row[MailRecipients.status]
                val cnt = row[countExpr].toInt()
                val prev = map[mid] ?: (0 to 0)
                map[mid] = when (st) {
                    "CLAIMED" -> (prev.first + cnt) to prev.second
                    else -> prev.first to (prev.second + cnt)
                }
            }
        return map
    }

    fun listAdminMailsPaged(
        senderUidFilter: String? = null,
        offset: Int = 0,
        limit: Int = 6,
    ): Pair<List<MailAdminSummaryRecord>, Int> = transaction {
        val cond = if (senderUidFilter != null) {
            (MailMessages.deleted eq false) and (MailMessages.status neq "FAILED") and (MailMessages.senderUid eq senderUidFilter)
        } else {
            (MailMessages.deleted eq false) and (MailMessages.status neq "FAILED")
        }
        val total = MailMessages.select(MailMessages.id).where { cond }.count().toInt()
        if (total == 0) return@transaction emptyList<MailAdminSummaryRecord>() to 0
        val rows = MailMessages.selectAll()
            .where { cond }
            .orderBy(MailMessages.id to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .offset(offset.coerceAtLeast(0).toLong())
            .toList()
        val mailIds = rows.map { it[MailMessages.id].value }
        val rewardsMap = loadMailRewardsMapInTx(mailIds)
        val statsMap = buildMailRecipientStatsMapInTx(mailIds)
        val items = rows.map { row ->
            val mid = row[MailMessages.id].value
            val mail = row.toMailMessageRecord(rewardsMap[mid].orEmpty())
            val stats = statsMap[mid] ?: (0 to 0)
            MailAdminSummaryRecord(
                mail = mail,
                totalRecipients = stats.first + stats.second,
                claimedCount = stats.first,
                unclaimedCount = stats.second,
            )
        }
        items to total
    }

    fun getMailAdminSummary(mailId: Int): MailAdminSummaryRecord? = transaction {
        val row = MailMessages.selectAll()
            .where { (MailMessages.id eq mailId) and (MailMessages.deleted eq false) }
            .firstOrNull() ?: return@transaction null
        val rewardsMap = loadMailRewardsMapInTx(listOf(mailId))
        val stats = buildMailRecipientStatsMapInTx(listOf(mailId))[mailId] ?: (0 to 0)
        MailAdminSummaryRecord(
            mail = row.toMailMessageRecord(rewardsMap[mailId].orEmpty()),
            totalRecipients = stats.first + stats.second,
            claimedCount = stats.first,
            unclaimedCount = stats.second,
        )
    }

    fun recallMail(
        mailId: Int,
        operatorUid: String,
        operatorName: String,
        canRecallAny: Boolean,
    ): MailRecallResult = transaction {
        if (!isMailEligibleUid(operatorUid)) {
            return@transaction MailRecallResult(false, "invalid_operator", "操作者身份未通过核验。")
        }
        val row = MailMessages.selectAll()
            .where { (MailMessages.id eq mailId) and (MailMessages.deleted eq false) }
            .firstOrNull() ?: return@transaction MailRecallResult(false, "not_found", "邮件 #$mailId 不存在。")
        if (!canRecallAny) {
            return@transaction MailRecallResult(false, "forbidden", "权限不足：仅 4 级管理员可撤回邮件。")
        }
        val curStatus = row[MailMessages.status]
        if (curStatus == "RECALLED") {
            return@transaction MailRecallResult(false, "already_recalled", "邮件 #$mailId 已经被撤回。")
        }
        if (curStatus != "ACTIVE") {
            return@transaction MailRecallResult(false, "invalid_status", "邮件 #$mailId 当前状态($curStatus)不可撤回。")
        }
        val ts = now()
        val updated = MailMessages.update({
            (MailMessages.id eq mailId) and (MailMessages.status eq "ACTIVE")
        }) {
            it[status] = "RECALLED"
            it[recalledAt] = ts
            it[recalledByUid] = operatorUid.take(UID_LENGTH)
            it[recalledByName] = operatorName.trim().take(64).ifBlank { "未知管理" }
        }
        if (updated <= 0) {
            return@transaction MailRecallResult(false, "busy", "邮件状态已变化，请刷新后重试。")
        }
        appendMailAuditInTx(
            action = "RECALL",
            actorUid = operatorUid,
            actorName = operatorName,
            mailId = mailId,
            detail = "previousStatus=$curStatus",
        )
        val rewardsMap = loadMailRewardsMapInTx(listOf(mailId))
        val updatedMail = MailMessages.selectAll().where { MailMessages.id eq mailId }.first()
            .toMailMessageRecord(rewardsMap[mailId].orEmpty())
        MailRecallResult(true, "ok", "邮件 #$mailId 已撤回；未领取玩家将无法领取，已到账奖励不会追回。", updatedMail)
    }

    /**
     * 清理超过 [staleMinutes] 仍卡在 DISPATCHING 状态的僵尸邮件，标记为 FAILED + deleted=true 并释放发信人当日额度。
     * 按时间阈值筛选可避免多服共用数据库时误伤其他节点正在跨批派发的新邮件。
     */
    @JvmOverloads
    fun cleanupStaleDispatchingMails(
        staleMinutes: Long = STALE_DISPATCHING_MAIL_MINUTES,
        reference: Instant = now(),
    ): List<Int> = transaction {
        val safeMinutes = staleMinutes.coerceAtLeast(1L)
        val cutoff = reference.minusSeconds(safeMinutes * 60L)
        val staleIds = MailMessages.select(MailMessages.id)
            .where {
                (MailMessages.deleted eq false) and
                    (MailMessages.status eq "DISPATCHING") and
                    (MailMessages.sentAt lessEq cutoff)
            }
            .map { it[MailMessages.id].value }
        if (staleIds.isEmpty()) return@transaction emptyList()

        val cleaned = mutableListOf<Int>()
        staleIds.forEach { mailId ->
            val updated = MailMessages.update({
                (MailMessages.id eq mailId) and
                    (MailMessages.status eq "DISPATCHING") and
                    (MailMessages.deleted eq false)
            }) {
                it[status] = "FAILED"
                it[deleted] = true
            }
            if (updated > 0) {
                appendMailAuditInTx(
                    action = "SEND_STALE_FAILED",
                    actorUid = "system",
                    actorName = "system",
                    mailId = mailId,
                    detail = "stale_dispatching_cleanup cutoffMinutes=$safeMinutes",
                )
                cleaned += mailId
            }
        }
        cleaned
    }

    /**
     * 由管理员手工将长期滞留于 DISPATCHING 状态的半成品邮件作废清理，避免占列表并释放被占用的当日额度。
     */
    @JvmOverloads
    fun discardStuckDispatchingMail(
        mailId: Int,
        operatorUid: String,
        operatorName: String,
        canDiscardAny: Boolean,
        minAgeMinutes: Long = STALE_DISPATCHING_MAIL_MINUTES,
        reference: Instant = now(),
    ): MailRecallResult = transaction {
        if (!isMailEligibleUid(operatorUid)) {
            return@transaction MailRecallResult(false, "invalid_operator", "操作者身份未通过核验。")
        }
        val row = MailMessages.selectAll()
            .where { (MailMessages.id eq mailId) and (MailMessages.deleted eq false) }
            .firstOrNull() ?: return@transaction MailRecallResult(false, "not_found", "邮件 #$mailId 不存在或已清理。")
        if (!canDiscardAny) {
            return@transaction MailRecallResult(false, "forbidden", "权限不足：仅 4 级管理员可作废异常派发邮件。")
        }
        val curStatus = row[MailMessages.status]
        if (curStatus != "DISPATCHING") {
            return@transaction MailRecallResult(false, "invalid_status", "邮件 #$mailId 当前状态($curStatus)不是「派发中」，无需作废。")
        }
        val safeMinAge = minAgeMinutes.coerceAtLeast(0L)
        if (safeMinAge > 0L) {
            val minCutoff = reference.minusSeconds(safeMinAge * 60L)
            if (row[MailMessages.sentAt].isAfter(minCutoff)) {
                return@transaction MailRecallResult(
                    false,
                    "dispatching_too_recent",
                    "邮件 #$mailId 发起不足 $safeMinAge 分钟，可能仍在跨批写入收件人，请稍候刷新后再试。",
                )
            }
        }
        val updated = MailMessages.update({
            (MailMessages.id eq mailId) and
                (MailMessages.status eq "DISPATCHING") and
                (MailMessages.deleted eq false)
        }) {
            it[status] = "FAILED"
            it[deleted] = true
        }
        if (updated <= 0) {
            return@transaction MailRecallResult(false, "busy", "邮件状态已变化，请刷新后重试。")
        }
        appendMailAuditInTx(
            action = "SEND_DISCARD",
            actorUid = operatorUid,
            actorName = operatorName,
            mailId = mailId,
            detail = "manual_discard_stuck_dispatching minAgeMinutes=$safeMinAge",
        )
        val rewardsMap = loadMailRewardsMapInTx(listOf(mailId))
        val updatedMail = MailMessages.selectAll().where { MailMessages.id eq mailId }.first()
            .toMailMessageRecord(rewardsMap[mailId].orEmpty())
        MailRecallResult(true, "ok", "邮件 #$mailId 已作废清理，相关当日发信额度已释放。", updatedMail)
    }

    // Mail system P2 player inbox, claim & login backfill
    data class MailInboxItemRecord(
        val recipientId: Int,
        val mail: MailMessageRecord,
        val status: String,
        val isBackfilled: Boolean,
        val readAt: Instant?,
        val claimedAt: Instant?,
    )

    data class MailPlayerStatsRecord(
        val totalCount: Int = 0,
        val unclaimedCount: Int = 0,
        val claimableCount: Int = 0,
    )

    data class MailClaimResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val grantedMdc: Int = 0,
        val newMdcBalance: Int = 0,
        val grantedTickets: Int = 0,
    )

    data class MailBackfillResult(
        val backfilledCount: Int = 0,
        val claimableCount: Int = 0,
    )

    private fun countPlayerClaimableInTx(recipientUid: String, reference: Instant): Int =
        MailRecipients
            .join(MailMessages, JoinType.INNER, onColumn = MailRecipients.mailId, otherColumn = MailMessages.id)
            .select(MailRecipients.id)
            .where {
                (MailRecipients.recipientUid eq recipientUid) and
                    (MailRecipients.deleted eq false) and
                    (MailRecipients.status eq "UNCLAIMED") and
                    (MailMessages.deleted eq false) and
                    (MailMessages.status eq "ACTIVE") and
                    (MailMessages.claimDeadline.isNull() or (MailMessages.claimDeadline greater reference))
            }
            .count()
            .toInt()

    fun getPlayerInboxStats(recipientUid: String): MailPlayerStatsRecord = transaction {
        if (!isMailEligibleUid(recipientUid)) return@transaction MailPlayerStatsRecord()
        val ts = now()
        val total = MailRecipients
            .join(MailMessages, JoinType.INNER, onColumn = MailRecipients.mailId, otherColumn = MailMessages.id)
            .select(MailRecipients.id)
            .where {
                (MailRecipients.recipientUid eq recipientUid) and
                    (MailRecipients.deleted eq false) and
                    (MailMessages.deleted eq false) and
                    (MailMessages.status neq "DISPATCHING") and
                    (MailMessages.status neq "FAILED")
            }
            .count()
            .toInt()
        val claimable = countPlayerClaimableInTx(recipientUid, ts)
        MailPlayerStatsRecord(totalCount = total, unclaimedCount = claimable, claimableCount = claimable)
    }

    fun listPlayerInboxPaged(
        recipientUid: String,
        filter: String = "ALL",
        offset: Int = 0,
        limit: Int = 6,
    ): Pair<List<MailInboxItemRecord>, Int> = transaction {
        if (!isMailEligibleUid(recipientUid)) return@transaction emptyList<MailInboxItemRecord>() to 0
        val ts = now()
        val joined = MailRecipients.join(MailMessages, JoinType.INNER, onColumn = MailRecipients.mailId, otherColumn = MailMessages.id)
        var cond = (MailRecipients.recipientUid eq recipientUid) and
            (MailRecipients.deleted eq false) and
            (MailMessages.deleted eq false) and
            (MailMessages.status neq "DISPATCHING") and
            (MailMessages.status neq "FAILED")
        when (filter.uppercase()) {
            "CLAIMABLE" -> {
                cond = cond and
                    (MailRecipients.status eq "UNCLAIMED") and
                    (MailMessages.status eq "ACTIVE") and
                    (MailMessages.claimDeadline.isNull() or (MailMessages.claimDeadline greater ts))
            }
            "CLAIMED" -> {
                cond = cond and (MailRecipients.status eq "CLAIMED")
            }
        }
        val total = joined.select(MailRecipients.id).where { cond }.count().toInt()
        if (total == 0) return@transaction emptyList<MailInboxItemRecord>() to 0
        val rows = joined.selectAll()
            .where { cond }
            .orderBy(MailMessages.id to SortOrder.DESC)
            .limit(limit.coerceAtLeast(1))
            .offset(offset.coerceAtLeast(0).toLong())
            .toList()
        val mailIds = rows.map { it[MailMessages.id].value }
        val rewardsMap = loadMailRewardsMapInTx(mailIds)
        val items = rows.map { row ->
            val mid = row[MailMessages.id].value
            MailInboxItemRecord(
                recipientId = row[MailRecipients.id].value,
                mail = row.toMailMessageRecord(rewardsMap[mid].orEmpty()),
                status = row[MailRecipients.status],
                isBackfilled = row[MailRecipients.isBackfilled],
                readAt = row[MailRecipients.readAt],
                claimedAt = row[MailRecipients.claimedAt],
            )
        }
        items to total
    }

    fun getPlayerInboxItem(mailId: Int, recipientUid: String): MailInboxItemRecord? = transaction {
        if (!isMailEligibleUid(recipientUid)) return@transaction null
        val row = MailRecipients
            .join(MailMessages, JoinType.INNER, onColumn = MailRecipients.mailId, otherColumn = MailMessages.id)
            .selectAll()
            .where {
                (MailRecipients.mailId eq mailId) and
                    (MailRecipients.recipientUid eq recipientUid) and
                    (MailRecipients.deleted eq false) and
                    (MailMessages.deleted eq false)
            }
            .firstOrNull() ?: return@transaction null
        val rewardsMap = loadMailRewardsMapInTx(listOf(mailId))
        MailInboxItemRecord(
            recipientId = row[MailRecipients.id].value,
            mail = row.toMailMessageRecord(rewardsMap[mailId].orEmpty()),
            status = row[MailRecipients.status],
            isBackfilled = row[MailRecipients.isBackfilled],
            readAt = row[MailRecipients.readAt],
            claimedAt = row[MailRecipients.claimedAt],
        )
    }

    fun markMailRead(mailId: Int, recipientUid: String): Boolean = transaction {
        if (!isMailEligibleUid(recipientUid)) return@transaction false
        MailRecipients.update({
            (MailRecipients.mailId eq mailId) and
                (MailRecipients.recipientUid eq recipientUid) and
                (MailRecipients.deleted eq false) and
                MailRecipients.readAt.isNull()
        }) {
            it[readAt] = now()
        } > 0
    }

    fun claimMail(
        mailId: Int,
        recipientUid: String,
        actorName: String,
        supportedRewardTypes: Set<String> = setOf("MDC", "LOTTERY_TICKET"),
    ): MailClaimResult = transaction {
        if (!isMailEligibleUid(recipientUid)) {
            return@transaction MailClaimResult(false, "guest", "请先注册并登录账号后再领取邮件。")
        }
        val ts = now()
        val mailRow = MailMessages.selectAll()
            .where { (MailMessages.id eq mailId) and (MailMessages.deleted eq false) }
            .firstOrNull()
            ?: return@transaction MailClaimResult(false, "not_found", "邮件不存在或已删除。")
        val recRow = MailRecipients.selectAll()
            .where {
                (MailRecipients.mailId eq mailId) and
                    (MailRecipients.recipientUid eq recipientUid) and
                    (MailRecipients.deleted eq false)
            }
            .firstOrNull()
            ?: return@transaction MailClaimResult(false, "not_found", "你的收件箱中没有该邮件。")

        val mailStatus = mailRow[MailMessages.status]
        if (mailStatus == "RECALLED") {
            return@transaction MailClaimResult(false, "recalled", "该邮件已被管理员撤回，无法领取。")
        }
        if (mailStatus != "ACTIVE") {
            return@transaction MailClaimResult(false, "invalid_status", "该邮件当前状态不可领取。")
        }
        val recId = recRow[MailRecipients.id].value
        val recStatus = recRow[MailRecipients.status]
        if (recStatus == "CLAIMED") {
            return@transaction MailClaimResult(false, "already_claimed", "该邮件已领取过，请勿重复领取。")
        }
        val deadline = mailRow[MailMessages.claimDeadline]
        if (deadline != null && !deadline.isAfter(ts)) {
            if (recStatus == "UNCLAIMED") {
                MailRecipients.update({
                    (MailRecipients.id eq recId) and (MailRecipients.status eq "UNCLAIMED")
                }) {
                    it[status] = "EXPIRED"
                }
            }
            return@transaction MailClaimResult(false, "expired", "该邮件已超过领取截止时间，奖励已失效。")
        }
        if (recStatus != "UNCLAIMED") {
            return@transaction MailClaimResult(false, "invalid_status", "该邮件当前状态不可领取。")
        }

        val rewards = loadMailRewardsMapInTx(listOf(mailId))[mailId].orEmpty()
        val unsupported = rewards.firstOrNull { it.rewardType.uppercase() !in supportedRewardTypes }
        if (unsupported != null) {
            return@transaction MailClaimResult(
                false,
                "unsupported_reward",
                "该邮件包含暂未接入的奖励类型（${unsupported.rewardType}），暂不可领取。",
            )
        }

        val updated = MailRecipients.update({
            (MailRecipients.id eq recId) and
                (MailRecipients.status eq "UNCLAIMED") and
                (MailRecipients.deleted eq false)
        }) {
            it[status] = "CLAIMED"
            it[readAt] = recRow[MailRecipients.readAt] ?: ts
            it[claimedAt] = ts
        }
        if (updated <= 0) {
            return@transaction MailClaimResult(false, "already_claimed", "该邮件已被领取，请勿重复操作。")
        }

        val mdcTotal = rewards.filter { it.rewardType.equals("MDC", ignoreCase = true) }.sumOf { it.amount.coerceAtLeast(0) }
        val ticketTotal = rewards.filter { it.rewardType.equals("LOTTERY_TICKET", ignoreCase = true) }.sumOf { it.amount.coerceAtLeast(0) }
        val newBalance = if (mdcTotal > 0) {
            addTrustPointsInTx(recipientUid, mdcTotal, allowStaffSubject = true)
        } else {
            getTrustPointCountsInternal(recipientUid, allowStaffSubject = true).current
        }
        if (ticketTotal > 0) {
            MailTicketLots.insert {
                it[ownerUid] = recipientUid
                it[MailTicketLots.mailId] = mailId
                it[totalCount] = ticketTotal
                it[remainingCount] = ticketTotal
                it[expiresAt] = deadline
                it[createdAt] = ts
            }
        }

        appendMailAuditInTx(
            action = "CLAIM",
            actorUid = recipientUid,
            actorName = actorName,
            mailId = mailId,
            detail = "mdc=$mdcTotal,tickets=$ticketTotal",
        )
        val parts = buildList {
            if (mdcTotal > 0) add("$mdcTotal MDC（当前余额：$newBalance MDC）")
            if (ticketTotal > 0) {
                val expNote = deadline?.let { "，有效期同邮件截止时间" } ?: ""
                add("单抽免费券 x$ticketTotal$expNote")
            }
        }
        val msg = if (parts.isEmpty()) "已确认查收。" else "领取成功！获得 ${parts.joinToString("、")}"
        MailClaimResult(
            success = true,
            code = "ok",
            message = msg,
            grantedMdc = mdcTotal,
            newMdcBalance = newBalance,
            grantedTickets = ticketTotal,
        )
    }

    fun hideExpiredOrClaimedRecipientMail(mailId: Int, recipientUid: String): Boolean = transaction {
        if (!isMailEligibleUid(recipientUid)) return@transaction false
        val ts = now()
        val row = MailRecipients
            .join(MailMessages, JoinType.INNER, onColumn = MailRecipients.mailId, otherColumn = MailMessages.id)
            .selectAll()
            .where {
                (MailRecipients.mailId eq mailId) and
                    (MailRecipients.recipientUid eq recipientUid) and
                    (MailRecipients.deleted eq false)
            }
            .firstOrNull() ?: return@transaction false
        val recStatus = row[MailRecipients.status]
        val mailStatus = row[MailMessages.status]
        val deadline = row[MailMessages.claimDeadline]
        val isExpired = deadline != null && !deadline.isAfter(ts)
        val canHide = recStatus != "UNCLAIMED" || mailStatus != "ACTIVE" || isExpired
        if (!canHide) return@transaction false
        MailRecipients.update({ MailRecipients.id eq row[MailRecipients.id].value }) {
            it[deleted] = true
        } > 0
    }

    fun backfillAndCountInboxOnLogin(recipientUid: String, actorName: String): MailBackfillResult = transaction {
        if (!isMailEligibleUid(recipientUid)) return@transaction MailBackfillResult()
        val ts = now()
        var backfilledCount = 0
        if (isPersistentAccountUid(recipientUid)) {
            val candidates = MailMessages.select(MailMessages.id)
                .where {
                    (MailMessages.deleted eq false) and
                        (MailMessages.status eq "ACTIVE") and
                        (MailMessages.backfillPolicy eq "ALLOWED") and
                        (MailMessages.targetMode eq "ALL") and
                        not(MailMessages.claimDeadline.isNull()) and
                        (MailMessages.claimDeadline greater ts)
                }
                .map { it[MailMessages.id].value }
            if (candidates.isNotEmpty()) {
                // 不限制 deleted，确保曾经收到并主动归档/删除的邮件不会被重复补发。
                val existingIds = MailRecipients.select(MailRecipients.mailId)
                    .where {
                        (MailRecipients.recipientUid eq recipientUid) and
                            (MailRecipients.mailId inList candidates)
                    }
                    .mapTo(hashSetOf()) { it[MailRecipients.mailId] }
                val missingIds = candidates.filterNot(existingIds::contains)
                missingIds.forEach { mid ->
                    val inserted = MailRecipients.insertIgnore {
                        it[mailId] = mid
                        it[MailRecipients.recipientUid] = recipientUid
                        it[status] = "UNCLAIMED"
                        it[isBackfilled] = true
                        it[deleted] = false
                        it[createdAt] = ts
                    }.insertedCount
                    if (inserted > 0) {
                        backfilledCount++
                        appendMailAuditInTx(
                            action = "BACKFILL",
                            actorUid = "system",
                            actorName = "system",
                            mailId = mid,
                            targetUid = recipientUid,
                            detail = "login_backfill:${actorName.take(32)}",
                        )
                    }
                }
            }
        }
        val claimableCount = countPlayerClaimableInTx(recipientUid, ts)
        MailBackfillResult(backfilledCount = backfilledCount, claimableCount = claimableCount)
    }

    // Mail system P3 ticket lots, FEFO consumption & atomic transaction helpers
    data class MailTicketSummary(
        val availableCount: Int = 0,
        val earliestExpiresAt: Instant? = null,
        val lotCount: Int = 0,
    )

    data class MailTicketLotDeduction(
        val lotId: Int,
        val mailId: Int,
        val usedCount: Int,
        val expiresAt: Instant?,
    )

    fun <T> inTransaction(block: Transaction.() -> T): T = transaction(block)

    fun lockMailSubjectInTx(uid: String, ts: Instant = now()) {
        if (!isMailEligibleUid(uid)) return
        ensureTrustProfile(uid)
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[updatedAt] = ts
        }
    }

    /**
     * 按 UID 字典序依次锁定多个邮件主体（MdtTrustProfiles 行锁）。
     * 所有跨双主体的 MDC/抽奖券划转、互换与身份迁移事务均须先通过本方法取齐主体锁，再操作 MdtMailTicketLot 等从表，
     * 以保持全局锁序一致、消除反向并发死锁。
     */
    fun lockMailSubjectsSortedInTx(vararg uids: String, ts: Instant = now()) {
        uids.asSequence()
            .map { it.trim() }
            .filter { isMailEligibleUid(it) }
            .distinct()
            .sorted()
            .forEach { lockMailSubjectInTx(it, ts) }
    }

    fun getMailMdcCountInTx(uid: String): Int =
        getTrustPointCountsInternal(uid, allowStaffSubject = true).current

    fun debitMailMdcInTx(uid: String, amount: Int): Boolean =
        debitCurrentTrustPointsInTx(uid, amount, allowStaffSubject = true)

    fun addCurrentMailMdcInTx(uid: String, amount: Int): Int {
        if (!isMailEligibleUid(uid)) return 0
        if (amount == 0) return getTrustPointCountsInternal(uid, allowStaffSubject = true).current
        return addCurrentTrustPointsInTx(uid, amount, allowStaffSubject = true)
    }

    fun getMailTicketSummaryInTx(ownerUid: String, reference: Instant = now()): MailTicketSummary {
        if (!isMailEligibleUid(ownerUid)) return MailTicketSummary()
        val rows = MailTicketLots.select(
            MailTicketLots.remainingCount,
            MailTicketLots.expiresAt,
        ).where {
            (MailTicketLots.ownerUid eq ownerUid) and
                (MailTicketLots.remainingCount greater 0) and
                (MailTicketLots.expiresAt.isNull() or (MailTicketLots.expiresAt greater reference))
        }.toList()
        if (rows.isEmpty()) return MailTicketSummary()
        var total = 0
        var earliest: Instant? = null
        rows.forEach { row ->
            total += row[MailTicketLots.remainingCount].coerceAtLeast(0)
            val exp = row[MailTicketLots.expiresAt]
            if (exp != null && (earliest == null || exp.isBefore(earliest))) {
                earliest = exp
            }
        }
        return MailTicketSummary(
            availableCount = total,
            earliestExpiresAt = earliest,
            lotCount = rows.size,
        )
    }

    fun getMailTicketSummary(ownerUid: String, reference: Instant = now()): MailTicketSummary = transaction {
        getMailTicketSummaryInTx(ownerUid, reference)
    }

    /**
     * 按 FEFO 顺序扣减指定主体的有效邮件抽奖券批次。
     * 调用方须在当前事务中提前调用 [lockMailSubjectInTx] 或 [lockMailSubjectsSortedInTx] 持有所有涉及主体的行锁。
     */
    fun consumeMailTicketLotsFefoInTx(
        ownerUid: String,
        maxCount: Int,
        actorName: String,
        reference: Instant = now(),
        recordAudit: Boolean = true,
        auditDetailNote: String = "lottery_draw",
    ): List<MailTicketLotDeduction> {
        if (maxCount <= 0 || !isMailEligibleUid(ownerUid)) return emptyList()
        val activeLots = MailTicketLots.selectAll()
            .where {
                (MailTicketLots.ownerUid eq ownerUid) and
                    (MailTicketLots.remainingCount greater 0) and
                    (MailTicketLots.expiresAt.isNull() or (MailTicketLots.expiresAt greater reference))
            }
            .toList()
            .sortedWith(
                compareBy<ResultRow>(
                    { it[MailTicketLots.expiresAt] == null },
                    { it[MailTicketLots.expiresAt] },
                    { it[MailTicketLots.id].value },
                )
            )
        if (activeLots.isEmpty()) return emptyList()
        var need = maxCount
        val deductions = mutableListOf<MailTicketLotDeduction>()
        for (row in activeLots) {
            if (need <= 0) break
            val lotId = row[MailTicketLots.id].value
            val rem = row[MailTicketLots.remainingCount]
            val take = minOf(need, rem)
            if (take <= 0) continue
            val updated = MailTicketLots.update({
                (MailTicketLots.id eq lotId) and (MailTicketLots.remainingCount greaterEq take)
            }) {
                with(SqlExpressionBuilder) {
                    it.update(remainingCount, remainingCount - take)
                }
            }
            if (updated != 1) {
                error("Concurrent MailTicketLot modification for lotId=$lotId")
            }
            deductions += MailTicketLotDeduction(
                lotId = lotId,
                mailId = row[MailTicketLots.mailId],
                usedCount = take,
                expiresAt = row[MailTicketLots.expiresAt],
            )
            need -= take
        }
        if (recordAudit && deductions.isNotEmpty()) {
            val totalUsed = deductions.sumOf { it.usedCount }
            appendMailAuditInTx(
                action = "LOTTERY_TICKET_USE",
                actorUid = ownerUid,
                actorName = actorName,
                mailId = deductions.singleOrNull()?.mailId,
                detail = "used=$totalUsed,note=$auditDetailNote,lots=${deductions.joinToString(";") { "${it.lotId}:${it.mailId}:${it.usedCount}" }}",
            )
        }
        return deductions
    }

    fun restoreMailTicketLotsInTx(
        ownerUid: String,
        deductions: List<MailTicketLotDeduction>,
        actorName: String,
        reason: String = "lottery_rollback",
    ): Int {
        if (deductions.isEmpty() || !isMailEligibleUid(ownerUid)) return 0
        var restoredTotal = 0
        deductions.forEach { d ->
            if (d.usedCount <= 0) return@forEach
            val curRow = MailTicketLots.select(MailTicketLots.remainingCount, MailTicketLots.totalCount)
                .where { (MailTicketLots.id eq d.lotId) and (MailTicketLots.ownerUid eq ownerUid) }
                .firstOrNull()
                ?: return@forEach
            val curRem = curRow[MailTicketLots.remainingCount]
            val maxCap = curRow[MailTicketLots.totalCount]
            val nextRem = (curRem + d.usedCount).coerceAtMost(maxCap)
            val added = (nextRem - curRem).coerceAtLeast(0)
            if (added > 0) {
                MailTicketLots.update({ (MailTicketLots.id eq d.lotId) and (MailTicketLots.ownerUid eq ownerUid) }) {
                    it[remainingCount] = nextRem
                }
                restoredTotal += added
            }
        }
        if (restoredTotal > 0) {
            appendMailAuditInTx(
                action = "LOTTERY_TICKET_ROLLBACK",
                actorUid = ownerUid,
                actorName = actorName,
                mailId = deductions.singleOrNull()?.mailId,
                detail = "restored=$restoredTotal,reason=$reason,lots=${deductions.joinToString(";") { "${it.lotId}:${it.mailId}:${it.usedCount}" }}",
            )
        }
        return restoredTotal
    }

    // Mail system P4 countable asset exchange (single-tx transfer / swap & EXCHANGE audit)
    data class MailAssetExchangeResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val assetType: String = "",
        val amount: Int = 0,
        val fromUid: String = "",
        val toUid: String = "",
        val auditId: Int? = null,
        val fromBalanceAfter: Int = 0,
        val toBalanceAfter: Int = 0,
        val transferredLots: Int = 0,
    )

    data class MailAssetSwapResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val auditId: Int? = null,
        val sideAFromAfter: Int = 0,
        val sideAToAfter: Int = 0,
        val sideBFromAfter: Int = 0,
        val sideBToAfter: Int = 0,
        val transferredLotsA: Int = 0,
        val transferredLotsB: Int = 0,
    )

    private data class AssetTransferStepOutcome(
        val fromBalanceAfter: Int,
        val toBalanceAfter: Int,
        val transferredLots: Int,
        val firstMailId: Int? = null,
        val lotAuditSummary: String = "",
    )

    private fun isSupportedExchangeAssetType(assetType: String): Boolean =
        assetType in setOf("MDC", "LOTTERY_TICKET")

    private fun getCountableAssetBalanceInTx(uid: String, normalizedType: String, ts: Instant): Int = when (normalizedType) {
        "MDC" -> getMailMdcCountInTx(uid)
        "LOTTERY_TICKET" -> getMailTicketSummaryInTx(uid, ts).availableCount
        else -> 0
    }

    fun getCountableAssetBalance(uid: String, assetType: String): Int {
        val norm = assetType.trim().uppercase()
        if (!isMailEligibleUid(uid) || !isSupportedExchangeAssetType(norm)) return 0
        return transaction {
            getCountableAssetBalanceInTx(uid, norm, now())
        }
    }

    /**
     * 在已按字典序锁定双主体（[lockMailSubjectsSortedInTx]）的前提下执行单向计数型资产划转。
     * 不可绕过外层排序主体锁直接暴露给并发双边交易。
     */
    private fun transferCountableAssetInTx(
        fromUid: String,
        toUid: String,
        normalizedType: String,
        amount: Int,
        actorName: String,
        ts: Instant,
    ): AssetTransferStepOutcome = when (normalizedType) {
        "MDC" -> {
            if (!debitMailMdcInTx(fromUid, amount)) {
                error("Insufficient MDC during atomic exchange from=$fromUid amount=$amount")
            }
            val toAfter = addCurrentMailMdcInTx(toUid, amount)
            val fromAfter = getMailMdcCountInTx(fromUid)
            AssetTransferStepOutcome(fromAfter, toAfter, transferredLots = 0)
        }
        "LOTTERY_TICKET" -> {
            val deductions = consumeMailTicketLotsFefoInTx(
                ownerUid = fromUid,
                maxCount = amount,
                actorName = actorName,
                reference = ts,
                recordAudit = false,
            )
            val consumed = deductions.sumOf { it.usedCount }
            if (consumed != amount) {
                error("Insufficient active mail tickets during atomic exchange from=$fromUid need=$amount got=$consumed")
            }
            deductions.forEach { d ->
                MailTicketLots.insert {
                    it[ownerUid] = toUid
                    it[MailTicketLots.mailId] = d.mailId
                    it[totalCount] = d.usedCount
                    it[remainingCount] = d.usedCount
                    it[expiresAt] = d.expiresAt
                    it[createdAt] = ts
                }
            }
            val fromAfter = getMailTicketSummaryInTx(fromUid, ts).availableCount
            val toAfter = getMailTicketSummaryInTx(toUid, ts).availableCount
            val lotSummary = deductions.joinToString(";") { "${it.lotId}:${it.mailId}:${it.usedCount}" }
            AssetTransferStepOutcome(
                fromBalanceAfter = fromAfter,
                toBalanceAfter = toAfter,
                transferredLots = deductions.size,
                firstMailId = deductions.singleOrNull()?.mailId,
                lotAuditSummary = lotSummary,
            )
        }
        else -> error("Unsupported countable asset type: $normalizedType")
    }

    fun exchangeCountableAsset(
        actorUid: String,
        actorName: String,
        fromUid: String,
        toUid: String,
        assetType: String,
        amount: Int,
        reason: String = "",
    ): MailAssetExchangeResult {
        val normType = assetType.trim().uppercase()
        if (!isSupportedExchangeAssetType(normType)) {
            return MailAssetExchangeResult(false, "unsupported_asset", "不支持的计数型资产类型：$assetType")
        }
        if (amount <= 0) {
            return MailAssetExchangeResult(false, "invalid_amount", "资产划转数量必须大于 0。", normType, amount, fromUid, toUid)
        }
        if (actorUid.isBlank()) {
            return MailAssetExchangeResult(false, "invalid_actor", "操作者身份标识不能为空。", normType, amount, fromUid, toUid)
        }
        if (!isMailEligibleUid(fromUid) || !isMailEligibleUid(toUid)) {
            return MailAssetExchangeResult(false, "invalid_uid", "源主体与目标主体均须为有效账号或受控管理主体。", normType, amount, fromUid, toUid)
        }
        if (fromUid == toUid) {
            return MailAssetExchangeResult(false, "same_uid", "转出主体与接收主体不能相同。", normType, amount, fromUid, toUid)
        }

        val cleanActorName = actorName.trim().take(64).ifBlank { "未知管理" }
        val cleanReason = reason.trim().take(120)
        return transactionWithDeadlockRetry {
            val ts = now()
            lockMailSubjectsSortedInTx(fromUid, toUid, ts = ts)
            val available = getCountableAssetBalanceInTx(fromUid, normType, ts)
            if (available < amount) {
                val targetBal = getCountableAssetBalanceInTx(toUid, normType, ts)
                return@transactionWithDeadlockRetry MailAssetExchangeResult(
                    success = false,
                    code = "insufficient_balance",
                    message = "转出主体 $normType 可用余量不足（当前 $available，需要 $amount）。",
                    assetType = normType,
                    amount = amount,
                    fromUid = fromUid,
                    toUid = toUid,
                    fromBalanceAfter = available,
                    toBalanceAfter = targetBal,
                )
            }
            val xfer = transferCountableAssetInTx(fromUid, toUid, normType, amount, cleanActorName, ts)
            val auditDetail = buildString {
                append("mode=TRANSFER,type=").append(normType)
                append(",from=").append(fromUid)
                append(",to=").append(toUid)
                append(",amount=").append(amount)
                append(",fromAfter=").append(xfer.fromBalanceAfter)
                append(",toAfter=").append(xfer.toBalanceAfter)
                if (xfer.lotAuditSummary.isNotEmpty()) append(",lots=").append(xfer.lotAuditSummary)
                if (cleanReason.isNotEmpty()) append(",reason=").append(cleanReason)
            }
            val auditId = appendMailAuditInTx(
                action = "EXCHANGE",
                actorUid = actorUid,
                actorName = cleanActorName,
                mailId = xfer.firstMailId,
                targetUid = toUid,
                detail = auditDetail,
            )
            MailAssetExchangeResult(
                success = true,
                code = "ok",
                message = "资产划转成功：$normType x$amount ($fromUid -> $toUid)",
                assetType = normType,
                amount = amount,
                fromUid = fromUid,
                toUid = toUid,
                auditId = auditId,
                fromBalanceAfter = xfer.fromBalanceAfter,
                toBalanceAfter = xfer.toBalanceAfter,
                transferredLots = xfer.transferredLots,
            )
        }
    }

    fun swapCountableAssets(
        actorUid: String,
        actorName: String,
        sideAUid: String,
        assetTypeA: String,
        amountA: Int,
        sideBUid: String,
        assetTypeB: String,
        amountB: Int,
        reason: String = "",
    ): MailAssetSwapResult {
        val normA = assetTypeA.trim().uppercase()
        val normB = assetTypeB.trim().uppercase()
        if (!isSupportedExchangeAssetType(normA) || !isSupportedExchangeAssetType(normB)) {
            return MailAssetSwapResult(false, "unsupported_asset", "包含不支持的计数型资产类型：$assetTypeA / $assetTypeB")
        }
        if (amountA <= 0 || amountB <= 0) {
            return MailAssetSwapResult(false, "invalid_amount", "互换双方的资产数量均须大于 0。")
        }
        if (actorUid.isBlank()) {
            return MailAssetSwapResult(false, "invalid_actor", "操作者身份标识不能为空。")
        }
        if (!isMailEligibleUid(sideAUid) || !isMailEligibleUid(sideBUid)) {
            return MailAssetSwapResult(false, "invalid_uid", "交换双方均须为有效账号或受控管理主体。")
        }
        if (sideAUid == sideBUid) {
            return MailAssetSwapResult(false, "same_uid", "交换双方主体不能相同。")
        }

        val cleanActorName = actorName.trim().take(64).ifBlank { "未知管理" }
        val cleanReason = reason.trim().take(120)
        return transactionWithDeadlockRetry {
            val ts = now()
            lockMailSubjectsSortedInTx(sideAUid, sideBUid, ts = ts)
            val availA = getCountableAssetBalanceInTx(sideAUid, normA, ts)
            if (availA < amountA) {
                return@transactionWithDeadlockRetry MailAssetSwapResult(
                    success = false,
                    code = "insufficient_balance",
                    message = "主体 A($sideAUid) $normA 可用余量不足（当前 $availA，需要 $amountA）。",
                    sideAFromAfter = availA,
                )
            }
            val availB = getCountableAssetBalanceInTx(sideBUid, normB, ts)
            if (availB < amountB) {
                return@transactionWithDeadlockRetry MailAssetSwapResult(
                    success = false,
                    code = "insufficient_balance",
                    message = "主体 B($sideBUid) $normB 可用余量不足（当前 $availB，需要 $amountB）。",
                    sideAFromAfter = availA,
                    sideBFromAfter = availB,
                )
            }

            val stepA = transferCountableAssetInTx(sideAUid, sideBUid, normA, amountA, cleanActorName, ts)
            val stepB = transferCountableAssetInTx(sideBUid, sideAUid, normB, amountB, cleanActorName, ts)
            val sideAFromAfter = getCountableAssetBalanceInTx(sideAUid, normA, ts)
            val sideAToAfter = getCountableAssetBalanceInTx(sideBUid, normA, ts)
            val sideBFromAfter = getCountableAssetBalanceInTx(sideBUid, normB, ts)
            val sideBToAfter = getCountableAssetBalanceInTx(sideAUid, normB, ts)

            val auditDetail = buildString {
                append("mode=SWAP")
                append(",sideA=").append(sideAUid).append('(').append(normA).append(':').append(amountA).append(')')
                append(",sideB=").append(sideBUid).append('(').append(normB).append(':').append(amountB).append(')')
                if (stepA.lotAuditSummary.isNotEmpty()) append(",lotsA=").append(stepA.lotAuditSummary)
                if (stepB.lotAuditSummary.isNotEmpty()) append(",lotsB=").append(stepB.lotAuditSummary)
                if (cleanReason.isNotEmpty()) append(",reason=").append(cleanReason)
            }
            val auditId = appendMailAuditInTx(
                action = "EXCHANGE",
                actorUid = actorUid,
                actorName = cleanActorName,
                mailId = stepA.firstMailId ?: stepB.firstMailId,
                targetUid = sideBUid,
                detail = auditDetail,
            )
            MailAssetSwapResult(
                success = true,
                code = "ok",
                message = "双向资产互换成功：$sideAUid($normA x$amountA) <-> $sideBUid($normB x$amountB)",
                auditId = auditId,
                sideAFromAfter = sideAFromAfter,
                sideAToAfter = sideAToAfter,
                sideBFromAfter = sideBFromAfter,
                sideBToAfter = sideBToAfter,
                transferredLotsA = stepA.transferredLots,
                transferredLotsB = stepB.transferredLots,
            )
        }
    }

    // ==================== 股票交易市场存储与原子账务 ====================

    data class StockSymbolSeed(
        val symbol: String,
        val name: String,
        val sector: String,
        val isIndex: Boolean = false,
        val totalShares: Long = 100_000L,
        val makerShares: Long = 60_000L,
        val basePriceMilli: Long = 100_000L,
    )

    data class StockSymbolRecord(
        val symbol: String,
        val name: String,
        val sector: String,
        val isIndex: Boolean,
        val totalShares: Long,
        val makerShares: Long,
        val basePriceMilli: Long,
        val lastPriceMilli: Long,
        val anchorPriceMilli: Long,
        val prevCloseMilli: Long,
        val dayOpenMilli: Long,
        val dayHighMilli: Long,
        val dayLowMilli: Long,
        val dayVolume: Long,
        val dayTurnoverMdc: Long,
        val status: String,
        val limitDownMilli: Long,
        val limitUpMilli: Long,
        val makerBidMilli: Long,
        val makerAskMilli: Long,
        val ipoListedDay: Int = 0,
    )

    data class StockOrderBookLevel(
        val priceMilli: Long,
        val totalRemainingQty: Long,
        val orderCount: Int,
        val isMaker: Boolean = false,
    )

    data class StockBarRecord(
        val symbol: String,
        val tradingDay: Int,
        val openMilli: Long,
        val highMilli: Long,
        val lowMilli: Long,
        val closeMilli: Long,
        val volume: Long,
        val turnoverMdc: Long,
    )

    data class StockMarginTier(
        val minLeverage: Int,
        val maxLeverage: Int,
        val maxMarginMdc: Long,
        val maintPct: Int,
    )

    data class StockMarginPositionRecord(
        val id: Int,
        val uid: String,
        val symbol: String,
        val side: String,
        val leverage: Int,
        val marginMdc: Long,
        val notionalMdc: Long,
        val entryPriceMilli: Long,
        val estLiqPriceMilli: Long,
        val openedDay: Int,
        val maintPct: Int,
        val status: String,
        val closePriceMilli: Long,
        val realizedPnlMdc: Long,
        val settlePayoutMdc: Long,
        val closedReason: String,
        val createdAt: Instant,
        val closedAt: Instant?,
    )

    data class StockNewsRecord(
        val id: Int,
        val tradingDay: Int,
        val symbol: String,
        val headline: String,
        val impactBps: Int,
        val oldAnchorMilli: Long,
        val newAnchorMilli: Long,
        val source: String,
        val createdAt: Instant,
    )

    data class StockIpoOfferRecord(
        val id: Int,
        val symbol: String,
        val name: String,
        val sector: String,
        val issuePriceMilli: Long,
        val offerShares: Long,
        val totalShares: Long,
        val startDay: Int,
        val endDay: Int,
        val status: String,
        val listedDay: Int,
        val totalSubscribedMdc: Long,
        val createdAt: Instant,
        val settledAt: Instant?,
    )

    data class StockIpoSubRecord(
        val id: Int,
        val offerId: Int,
        val symbol: String,
        val uid: String,
        val playerName: String,
        val committedMdc: Long,
        val allocatedShares: Long,
        val spentMdc: Long,
        val refundedMdc: Long,
        val status: String,
        val createdAt: Instant,
    )

    data class StockMarketSnapshot(
        val tradingDay: Int = 1,
        val activeRoundMillis: Long = 0L,
        val makerDailyNetSpentMdc: Long = 0L,
        val insurancePoolMdc: Long = 0L,
        val burnedFeeMdc: Long = 0L,
        val symbols: List<StockSymbolRecord> = emptyList(),
        val bidsBySymbol: Map<String, List<StockOrderBookLevel>> = emptyMap(),
        val asksBySymbol: Map<String, List<StockOrderBookLevel>> = emptyMap(),
        val barsBySymbol: Map<String, List<StockBarRecord>> = emptyMap(),
        val openIpos: List<StockIpoOfferRecord> = emptyList(),
        val recentNews: List<StockNewsRecord> = emptyList(),
    )

    data class StockPositionRecord(
        val symbol: String,
        val totalShares: Long,
        val frozenShares: Long,
        val t1LockedShares: Long,
        val unlockDay: Int,
        val avgCostMilli: Long,
    ) {
        fun effectiveT1Locked(tradingDay: Int): Long = if (tradingDay >= unlockDay) 0L else t1LockedShares
        fun sellableShares(tradingDay: Int): Long =
            (totalShares - effectiveT1Locked(tradingDay) - frozenShares).coerceAtLeast(0L)
    }

    data class StockOrderRecord(
        val id: Int,
        val uid: String,
        val playerName: String,
        val symbol: String,
        val side: String,
        val orderType: String,
        val limitPriceMilli: Long,
        val qty: Long,
        val filledQty: Long,
        val filledNotionalMdc: Long,
        val feeChargedMdc: Long,
        val frozenRemainingMdc: Long,
        val status: String,
        val tradingDay: Int,
        val createdAt: Instant,
    ) {
        val remainingQty: Long get() = (qty - filledQty).coerceAtLeast(0L)
    }

    data class StockAuditRecord(
        val id: Int,
        val action: String,
        val uid: String,
        val symbol: String?,
        val qty: Long,
        val priceMilli: Long,
        val mdcDelta: Long,
        val feeMdc: Long,
        val detail: String,
        val createdAt: Instant,
    )

    data class PlayerStockSnapshot(
        val uid: String,
        val walletMdc: Int = 0,
        val walletFloorMdc: Int = 0,
        val maxTransferInMdc: Long = 0L,
        val dailyTransferInMdc: Long = 0L,
        val dailyTransferRemainingMdc: Long = 0L,
        val dailyTransferOutMdc: Long = 0L,
        val dailyTransferOutRemainingMdc: Long = 0L,
        val transferOutCooldownRemainingSec: Long = 0L,
        val stockAvailableMdc: Long = 0L,
        val stockFrozenMdc: Long = 0L,
        val totalFeesPaidMdc: Long = 0L,
        val tradingDay: Int = 1,
        val positions: List<StockPositionRecord> = emptyList(),
        val openOrders: List<StockOrderRecord> = emptyList(),
        val recentAudits: List<StockAuditRecord> = emptyList(),
        val marginPositions: List<StockMarginPositionRecord> = emptyList(),
        val ipoSubs: List<StockIpoSubRecord> = emptyList(),
    )

    data class StockTransferResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val walletBefore: Int = 0,
        val walletAfter: Int = 0,
        val walletFloor: Int = 0,
        val stockAvailableAfter: Long = 0L,
    )

    data class StockLiquidationNotice(
        val uid: String,
        val summary: String,
    )

    data class StockOrderResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val orderId: Int? = null,
        val filledQty: Long = 0L,
        val remainingQty: Long = 0L,
        val totalNotionalMdc: Long = 0L,
        val totalFeeMdc: Long = 0L,
        val avgFillPriceMilli: Long = 0L,
        val bigTradeSymbol: String? = null,
        val hitLimitState: String? = null,
        val washSkippedCount: Int = 0,
        val liquidatedCount: Int = 0,
        val liquidatedNotices: List<StockLiquidationNotice> = emptyList(),
    )

    data class StockDayRolloverResult(
        val advanced: Boolean,
        val newTradingDay: Int,
        val activeRoundMillis: Long,
        val indexMilli: Long,
        val indexChangePct: Double,
        val autoClosedMarginCount: Int = 0,
        val liquidatedMarginCount: Int = 0,
        val liquidatedNotices: List<StockLiquidationNotice> = emptyList(),
        val settledIpoSymbols: List<String> = emptyList(),
    )

    data class StockMarginResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val positionId: Int? = null,
        val marginMdc: Long = 0L,
        val notionalMdc: Long = 0L,
        val feeMdc: Long = 0L,
        val payoutMdc: Long = 0L,
        val realizedPnlMdc: Long = 0L,
        val adlCapped: Boolean = false,
        val liquidatedCount: Int = 0,
    )

    data class StockIpoResult(
        val success: Boolean,
        val code: String,
        val message: String,
        val offerId: Int? = null,
        val symbol: String? = null,
        val allocatedShares: Long = 0L,
        val spentMdc: Long = 0L,
        val refundedMdc: Long = 0L,
    )

    fun safeRoundHalfUpMdcOrNull(qty: Long, priceMilli: Long): Long? {
        if (qty <= 0L || priceMilli <= 0L) return 0L
        return runCatching {
            BigDecimal.valueOf(qty)
                .multiply(BigDecimal.valueOf(priceMilli, 3))
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
        }.getOrNull()
    }

    fun roundHalfUpMdc(qty: Long, priceMilli: Long): Long {
        if (qty <= 0L || priceMilli <= 0L) return 0L
        return BigDecimal.valueOf(qty)
            .multiply(BigDecimal.valueOf(priceMilli, 3))
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
    }

    fun roundMilliToIntMdc(milliValue: Long): Long {
        if (milliValue == 0L) return 0L
        return BigDecimal.valueOf(milliValue, 3)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
    }

    fun roundHalfUpFeeMdc(notionalMdc: Long, feeBps: Int, minFeeMdc: Long = 1L): Long {
        if (notionalMdc <= 0L) return 0L
        val rawFee = BigDecimal.valueOf(notionalMdc)
            .multiply(BigDecimal.valueOf(feeBps.coerceAtLeast(0).toLong()))
            .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
            .longValueExact()
        return maxOf(minFeeMdc.coerceAtLeast(0L), rawFee)
    }

    private fun computeLimitBoundsMilli(prevCloseMilli: Long, limitBps: Int = 1000): Pair<Long, Long> {
        val down = ((prevCloseMilli * (10_000L - limitBps)) / 10_000L).coerceAtLeast(1_000L)
        val up = ((prevCloseMilli * (10_000L + limitBps)) / 10_000L).coerceAtLeast(down + 1L)
        return down to up
    }

    private fun computeMakerQuotesMilli(
        anchorPriceMilli: Long,
        prevCloseMilli: Long,
        makerShares: Long,
        totalShares: Long,
        baseSpreadBps: Int = 50,
        limitBps: Int = 1000,
    ): Pair<Long, Long> {
        val (limitDown, limitUp) = computeLimitBoundsMilli(prevCloseMilli, limitBps)
        val targetMaker = (totalShares.coerceAtLeast(1L) * 60L) / 100L
        val skewRatio = (targetMaker - makerShares).toDouble() / totalShares.coerceAtLeast(1L).toDouble()
        val shiftBps = (skewRatio * 400.0).roundToLong().coerceIn(-300L, 300L)
        val halfSpreadBps = (baseSpreadBps.toLong() + abs(shiftBps) / 2L).coerceIn(25L, 350L)
        val mid = (anchorPriceMilli * (10_000L + shiftBps)) / 10_000L
        var bid = ((mid * (10_000L - halfSpreadBps)) / 10_000L).coerceIn(limitDown, limitUp)
        var ask = ((mid * (10_000L + halfSpreadBps)) / 10_000L).coerceIn(limitDown, limitUp)
        if (bid >= ask && limitUp > limitDown) {
            if (ask < limitUp) ask = (bid + 1L).coerceAtMost(limitUp)
            else if (bid > limitDown) bid = (ask - 1L).coerceAtLeast(limitDown)
        }
        return bid to ask
    }

    /**
     * 计算玩家必须保留在主钱包的最低当前 MDC 门槛（严格对齐 trustPromotion.kts）：
     * - 未锁定且非原生 admin 的 3+ 级：保留 101 MDC（对应 points > 100）
     * - 未锁定且非原生 admin 的 3 级：保留 51 MDC（对应 points > 50）
     * - 其余等级或已锁定：保留 0 MDC
     */
    private fun computeStockWalletFloorInTx(
        uid: String,
        isNativeAdmin: Boolean = false,
        effectiveLevelCode: String? = null,
    ): Int {
        if (isNativeAdmin || !isPersistentAccountUid(uid)) return 0
        val row = TrustProfiles.select(TrustProfiles.manualLevelCode, TrustProfiles.levelLocked)
            .where { TrustProfiles.id eq uid }.firstOrNull()
        val locked = row?.get(TrustProfiles.levelLocked) ?: false
        if (locked) return 0
        val dbLevel = row?.get(TrustProfiles.manualLevelCode)
        val resolvedCode = if (trustLevelOrderForStorage(effectiveLevelCode) > trustLevelOrderForStorage(dbLevel)) {
            effectiveLevelCode
        } else {
            dbLevel
        }
        return when (resolvedCode?.trim()?.lowercase()) {
            "3++", "3pp", "3plusplus", "4", "admin", "4+admin", "4admin" -> 0
            "3+", "3p", "3plus" -> 101
            "3" -> 51
            else -> 0
        }
    }

    /**
     * 股票业务表并发锁序约定：
     * - 全局多表/交易/新闻/风控/删号清理路径统一先锁 `StockMarketState("global")`，再按 `uid` 升序锁定 `TrustProfiles` 与 `StockAccounts`，最后才读写 `StockSymbols` 与子表；
     * - 仅影响单用户的银证划转（`transferStockCashIn` / `transferStockCashOut`）锁定对应 `uid` 的 `TrustProfiles` + `StockAccounts` 并配合单行原子 SQL；`accumulateStockRoundMillis` 仅对 `StockMarketState` 做单行原子累加。
     */
    private fun lockGlobalStockMarketInTx(): Instant {
        StockMarketState.insertIgnore {
            it[StockMarketState.id] = "global"
            it[StockMarketState.tradingDay] = 1
        }
        val prevUpdated = StockMarketState.select(StockMarketState.updatedAt)
            .where { StockMarketState.id eq "global" }
            .forUpdate()
            .first()[StockMarketState.updatedAt]
        val nowTs = now()
        val effectiveTs = if (nowTs.isAfter(prevUpdated)) nowTs else prevUpdated
        StockMarketState.update({ StockMarketState.id eq "global" }) {
            it[updatedAt] = effectiveTs
        }
        captureStockDayInTx(effectiveTs)
        return effectiveTs
    }

    // 持有市场全局锁时，在当天第一笔变动前记录隔夜价格。交易日切换不会重置。
    private fun captureStockDayInTx(ts: Instant) {
        val start = shanghaiTodayStartInstant(ts)
        if (StockAudits.select(StockAudits.id).where {
                (StockAudits.action eq "DAY_BASE") and (StockAudits.createdAt greaterEq start)
            }.limit(1).any()) return
        StockSymbols.selectAll().where { StockSymbols.isIndex eq false }.forEach { row ->
            StockAudits.insert {
                it[action] = "DAY_BASE"
                it[uid] = "system"
                it[symbol] = row[StockSymbols.id].value
                it[priceMilli] = row[StockSymbols.lastPriceMilli]
                it[qty] = computeStockMarkPriceMilli(row[StockSymbols.anchorPriceMilli])
                it[createdAt] = ts
            }
        }
    }

    private class StockDayResult {
        var net = 0L
        var floating = 0L
    }

    // 先由收盘持股和当日流水反推期初股数，再按成交顺序重算剩余持仓均价。
    private fun StockDayResult.addSpot(
        held: Long, price: Long, base: Long, fills: List<ResultRow>,
    ) {
        val initial = (held - fills.sumOf { row ->
            val n = row[StockAudits.qty]
            if (row[StockAudits.action] == "SELL_FILL") -n else n
        }).coerceAtLeast(0L)
        var shares = initial
        var costBd = BigDecimal.valueOf(initial).multiply(BigDecimal.valueOf(base))
        for (row in fills) {
            val n = row[StockAudits.qty]
            val cash = row[StockAudits.mdcDelta]
            net += cash
            if (row[StockAudits.action] == "SELL_FILL") {
                if (shares > 0L) {
                    val remShares = (shares - n).coerceAtLeast(0L)
                    costBd = costBd.multiply(BigDecimal.valueOf(remShares))
                        .divide(BigDecimal.valueOf(shares), 0, RoundingMode.HALF_UP)
                }
                shares = (shares - n).coerceAtLeast(0L)
            } else {
                // 吃单可跨多个价位，审计价只代表最后一笔，故用实际成交总额。
                val fillNotionalMdc = (-cash - row[StockAudits.feeMdc]).coerceAtLeast(0L)
                costBd = costBd.add(BigDecimal.valueOf(fillNotionalMdc).multiply(BigDecimal.valueOf(1000L)))
                shares += n
            }
        }
        net += roundHalfUpMdc(held, price) - roundHalfUpMdc(initial, base)
        val floatingMilliBd = BigDecimal.valueOf(held).multiply(BigDecimal.valueOf(price)).subtract(costBd)
        floating += floatingMilliBd.movePointLeft(3).setScale(0, RoundingMode.HALF_UP).longValueExact()
    }

    fun stockDayRanks(loss: Boolean, nameLimit: Int): List<LeaderboardEntry> = transaction {
        // 与写入方按相同顺序取锁，避免成交和持仓来自两个不同的时点。
        StockMarketState.selectAll().where { StockMarketState.id eq "global" }.forUpdate().firstOrNull()
        val start = shanghaiTodayStartInstant()
        val prices = StockSymbols.selectAll().associateBy { it[StockSymbols.id].value }
        val events = StockAudits.selectAll().where {
            (StockAudits.createdAt greaterEq start) and
                (StockAudits.action inList listOf("DAY_BASE", "BUY_FILL", "SELL_FILL", "IPO_ALLOC", "MARGIN_OPEN"))
        }.orderBy(StockAudits.id to SortOrder.ASC).toList()
        val bases = events.filter { it[StockAudits.action] == "DAY_BASE" }.associateBy { it[StockAudits.symbol] }
        if (bases.isEmpty()) return@transaction emptyList()
        // 首次安装时没有此前的午夜快照，从首个基准点之后（按自增 ID + 时间戳严格保序）开始统计。
        val since = bases.values.first()[StockAudits.createdAt]
        val baseMaxId = bases.values.maxOf { it[StockAudits.id].value }
        val results = mutableMapOf<String, StockDayResult>()
        val fills = events.filter { it[StockAudits.id].value > baseMaxId && isPersistentAccountUid(it[StockAudits.uid]) }
            .filter { row ->
                if (row[StockAudits.action] != "MARGIN_OPEN") return@filter true
                results.getOrPut(row[StockAudits.uid]) { StockDayResult() }.net -= row[StockAudits.feeMdc]
                false
            }.groupBy { it[StockAudits.uid] to it[StockAudits.symbol].orEmpty() }
        val positions = StockPositions.selectAll().where { StockPositions.totalShares greater 0L }
            .associate { (it[StockPositions.uid] to it[StockPositions.symbol]) to it[StockPositions.totalShares] }
        for (key in positions.keys + fills.keys) {
            val (uid, sym) = key
            if (!isPersistentAccountUid(uid)) continue
            val price = prices[sym]?.get(StockSymbols.lastPriceMilli) ?: continue
            results.getOrPut(uid) { StockDayResult() }.addSpot(
                positions[key] ?: 0L, price, bases[sym]?.get(StockAudits.priceMilli) ?: price, fills[key].orEmpty()
            )
        }
        StockMarginPositions.selectAll().where {
            (StockMarginPositions.status eq "OPEN") or (StockMarginPositions.closedAt greaterEq since)
        }.forEach { row ->
            val uid = row[StockMarginPositions.uid]
            if (!isPersistentAccountUid(uid)) return@forEach
            val sym = row[StockMarginPositions.symbol]
            val anchor = prices[sym]?.get(StockSymbols.anchorPriceMilli) ?: return@forEach
            fun pnl(mark: Long) = computeStockMarginPnlPreviewMdc(
                row[StockMarginPositions.side], row[StockMarginPositions.notionalMdc],
                row[StockMarginPositions.entryPriceMilli], mark
            ).coerceAtLeast(-row[StockMarginPositions.marginMdc])
            val mark = computeStockMarkPriceMilli(anchor)
            val prior = if (row[StockMarginPositions.createdAt] < since) pnl(bases[sym]?.get(StockAudits.qty) ?: mark) else 0L
            val result = results.getOrPut(uid) { StockDayResult() }
            if (row[StockMarginPositions.status] == "OPEN") {
                val change = pnl(mark) - prior
                result.floating += change
                result.net += change
            } else result.net += row[StockMarginPositions.realizedPnlMdc] - prior
        }
        val scores = results.mapValues { (_, r) -> if (loss) -r.net else r.floating }
            .filterValues { it > 0 }.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
        val names = PlayerSubjects.select(PlayerSubjects.id, PlayerSubjects.lastName)
            .where { PlayerSubjects.id inList scores.take(nameLimit).map { it.key } }
            .associate { it[PlayerSubjects.id].value to it[PlayerSubjects.lastName] }
        scores.map { (uid, amount) -> LeaderboardEntry(uid, names[uid], amount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
    }

    private fun lockStockSubjectsSortedInTx(vararg uids: String, ts: Instant = now()) {
        uids.asSequence()
            .map { it.trim() }
            .filter { isPersistentAccountUid(it) }
            .distinct()
            .sorted()
            .forEach { uid ->
                ensureTrustProfile(uid)
                TrustProfiles.update({ TrustProfiles.id eq uid }) {
                    it[updatedAt] = ts
                }
                StockAccounts.insertIgnore {
                    it[StockAccounts.id] = uid
                }
                StockAccounts.update({ StockAccounts.id eq uid }) {
                    it[updatedAt] = ts
                }
            }
    }

    private fun ensureStockAccountInTx(uid: String) {
        if (!isPersistentAccountUid(uid)) return
        StockAccounts.insertIgnore {
            it[StockAccounts.id] = uid
        }
    }

    fun resolveStockMarginTier(leverage: Int): StockMarginTier? = when (leverage) {
        in 1..10 -> StockMarginTier(1, 10, 5_000L, 20)
        in 11..100 -> StockMarginTier(11, 100, 500L, 30)
        in 101..500 -> StockMarginTier(101, 500, 100L, 40)
        in 501..1000 -> StockMarginTier(501, 1000, 50L, 50)
        else -> null
    }

    fun effectiveStockLimitBps(
        isIndex: Boolean,
        ipoListedDay: Int,
        tradingDay: Int,
        normalLimitBps: Int = 1000,
        ipoDay1LimitBps: Int = 2000,
    ): Int = if (!isIndex && ipoListedDay > 0 && tradingDay == ipoListedDay) ipoDay1LimitBps else normalLimitBps

    /**
     * 杠杆与强平统一采用基本面锚定价 `anchorPriceMilli` 作为标记价，彻底与现货单笔成交价 `lastPriceMilli` 脱钩，
     * 从根源上阻断单账号 1 股买卖做市点差或双方对敲瞬时拨动标记价套取保险池与定点爆破他人仓位。
     */
    fun computeStockMarkPriceMilli(anchorPriceMilli: Long): Long =
        anchorPriceMilli.coerceAtLeast(10_000L)

    fun computeStockMarginEstLiqPriceMilli(
        side: String,
        entryPriceMilli: Long,
        leverage: Int,
        maintPct: Int,
    ): Long {
        val lev = leverage.coerceAtLeast(1).toDouble()
        val moveRatio = (100.0 - maintPct.coerceIn(1, 95)) / (100.0 * lev)
        return if (side.equals("LONG", ignoreCase = true)) {
            (entryPriceMilli * (1.0 - moveRatio)).roundToLong().coerceAtLeast(1L)
        } else {
            (entryPriceMilli * (1.0 + moveRatio)).roundToLong().coerceAtLeast(1L)
        }
    }

    private fun computeRawMarginPnlBd(
        side: String,
        notionalMdc: Long,
        entryPriceMilli: Long,
        markPriceMilli: Long,
    ): BigDecimal {
        val diff = if (side.equals("LONG", ignoreCase = true)) {
            markPriceMilli - entryPriceMilli
        } else {
            entryPriceMilli - markPriceMilli
        }
        return BigDecimal.valueOf(notionalMdc)
            .multiply(BigDecimal.valueOf(diff))
            .divide(BigDecimal.valueOf(entryPriceMilli.coerceAtLeast(1L)), 6, RoundingMode.HALF_UP)
    }

    fun computeStockMarginPnlPreviewMdc(
        side: String,
        notionalMdc: Long,
        entryPriceMilli: Long,
        markPriceMilli: Long,
    ): Long {
        if (notionalMdc <= 0L || entryPriceMilli <= 0L) return 0L
        return computeRawMarginPnlBd(side, notionalMdc, entryPriceMilli, markPriceMilli)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
    }

    private fun updateStockAccountIpInTx(uid: String, clientIp: String, ts: Instant = now()) {
        val cleanIp = clientIp.trim().take(64)
        if (!isPersistentAccountUid(uid) || cleanIp.isEmpty()) return
        StockAccounts.update({ StockAccounts.id eq uid }) {
            it[lastIp] = cleanIp
            it[lastIpUpdatedAt] = ts
            it[updatedAt] = ts
        }
    }

    private fun findRecentSharedIpUidsInTx(
        uid: String,
        clientIp: String,
        candidates: Collection<String>,
        cutoff: Instant,
    ): Set<String> {
        val distinctCandidates = candidates.asSequence()
            .filter { isPersistentAccountUid(it) && it != uid }
            .distinct()
            .toList()
        if (distinctCandidates.isEmpty()) return emptySet()

        val takerIps = linkedSetOf<String>()
        clientIp.trim().take(64).takeIf { it.isNotEmpty() }?.let { takerIps += it }
        StockAccounts.select(StockAccounts.lastIp, StockAccounts.lastIpUpdatedAt)
            .where { StockAccounts.id eq uid }
            .firstOrNull()
            ?.let { row ->
                val ip = row[StockAccounts.lastIp].trim()
                val ipAt = row[StockAccounts.lastIpUpdatedAt]
                if (ip.isNotEmpty() && ipAt != null && !ipAt.isBefore(cutoff)) takerIps += ip
            }
        val takerAccId = accountIdFromSubjectUid(uid)
        if (takerAccId != null) {
            IpAccountBindings.select(IpAccountBindings.id, IpAccountBindings.lastSeenAt)
                .where { (IpAccountBindings.account eq takerAccId) and (IpAccountBindings.lastSeenAt greaterEq cutoff) }
                .forEach { row ->
                    row[IpAccountBindings.id].value.trim().takeIf { it.isNotEmpty() }?.let { takerIps += it }
                }
        }
        if (takerIps.isEmpty()) return emptySet()

        val matched = linkedSetOf<String>()
        StockAccounts.select(StockAccounts.id, StockAccounts.lastIp, StockAccounts.lastIpUpdatedAt)
            .where { StockAccounts.id inList distinctCandidates }
            .forEach { row ->
                val cUid = row[StockAccounts.id].value
                val ip = row[StockAccounts.lastIp].trim()
                val ipAt = row[StockAccounts.lastIpUpdatedAt]
                if (ip in takerIps && ipAt != null && !ipAt.isBefore(cutoff)) {
                    matched += cUid
                }
            }
        val candAccMap = distinctCandidates.mapNotNull { cUid ->
            accountIdFromSubjectUid(cUid)?.let { accId -> accId to cUid }
        }.toMap()
        if (candAccMap.isNotEmpty()) {
            IpAccountBindings.select(IpAccountBindings.account, IpAccountBindings.id, IpAccountBindings.lastSeenAt)
                .where {
                    (IpAccountBindings.account inList candAccMap.keys.toList()) and
                        (IpAccountBindings.id inList takerIps.toList()) and
                        (IpAccountBindings.lastSeenAt greaterEq cutoff)
                }
                .forEach { row ->
                    candAccMap[row[IpAccountBindings.account].value]?.let { matched += it }
                }
        }
        return matched
    }

    fun hasActiveStockCommitments(uid: String): Boolean = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction false
        val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.firstOrNull()
        if (acc != null && (acc[StockAccounts.availableMdc] > 0L || acc[StockAccounts.frozenMdc] > 0L)) {
            return@transaction true
        }
        val hasPos = StockPositions.selectAll().where {
            (StockPositions.uid eq uid) and (StockPositions.totalShares greater 0L)
        }.any()
        if (hasPos) return@transaction true
        val hasOrder = StockOrders.selectAll().where {
            (StockOrders.uid eq uid) and (StockOrders.status inList listOf("OPEN", "PARTIAL"))
        }.any()
        if (hasOrder) return@transaction true
        val hasMargin = StockMarginPositions.selectAll().where {
            (StockMarginPositions.uid eq uid) and (StockMarginPositions.status eq "OPEN")
        }.any()
        if (hasMargin) return@transaction true
        StockIpoSubs.selectAll().where {
            (StockIpoSubs.uid eq uid) and (StockIpoSubs.status eq "PENDING")
        }.any()
    }

    private fun cleanupStockSubjectInTx(subjectUid: String) {
        if (!isPersistentAccountUid(subjectUid)) return
        val ts = now()
        val heldPositions = StockPositions.selectAll().where { StockPositions.uid eq subjectUid }.toList()
        heldPositions.forEach { pos ->
            val shares = pos[StockPositions.totalShares]
            val sym = pos[StockPositions.symbol]
            if (shares > 0L) {
                StockSymbols.update({ StockSymbols.id eq sym }) {
                    with(SqlExpressionBuilder) {
                        it.update(makerShares, makerShares + shares)
                    }
                    it[updatedAt] = ts
                }
            }
        }
        val forfeitedMarginMdc = StockMarginPositions.selectAll().where {
            (StockMarginPositions.uid eq subjectUid) and (StockMarginPositions.status eq "OPEN")
        }.sumOf { it[StockMarginPositions.marginMdc] }
        if (forfeitedMarginMdc > 0L) {
            StockMarketState.update({ StockMarketState.id eq "global" }) {
                with(SqlExpressionBuilder) {
                    it.update(insurancePoolMdc, insurancePoolMdc + forfeitedMarginMdc)
                }
                it[updatedAt] = ts
            }
        }
        StockMarginPositions.deleteWhere { StockMarginPositions.uid eq subjectUid }
        val pendingSubs = StockIpoSubs.selectAll().where {
            (StockIpoSubs.uid eq subjectUid) and (StockIpoSubs.status eq "PENDING")
        }.toList()
        pendingSubs.forEach { sub ->
            val offerId = sub[StockIpoSubs.offerId]
            val amt = sub[StockIpoSubs.committedMdc].coerceAtLeast(0L)
            if (amt > 0L) {
                val offerRow = StockIpoOffers.select(StockIpoOffers.totalSubscribedMdc)
                    .where { StockIpoOffers.id eq offerId }.firstOrNull()
                if (offerRow != null) {
                    StockIpoOffers.update({ StockIpoOffers.id eq offerId }) {
                        it[totalSubscribedMdc] = (offerRow[totalSubscribedMdc] - amt).coerceAtLeast(0L)
                    }
                }
            }
        }
        StockIpoSubs.deleteWhere { StockIpoSubs.uid eq subjectUid }
        StockOrders.deleteWhere { StockOrders.uid eq subjectUid }
        StockPositions.deleteWhere { StockPositions.uid eq subjectUid }
        StockAccounts.deleteWhere { StockAccounts.id eq subjectUid }
        StockAudits.update({ StockAudits.uid eq subjectUid }) {
            it[StockAudits.uid] = "deleted:account"
        }
    }

    private fun ResultRow.toStockSymbolRecord(
        tradingDay: Int = 1,
        limitBps: Int = 1000,
        ipoLimitBps: Int = 2000,
        baseSpreadBps: Int = 50,
    ): StockSymbolRecord {
        val isIdx = get(StockSymbols.isIndex)
        val ipoDay = get(StockSymbols.ipoListedDay)
        val effLimitBps = effectiveStockLimitBps(isIdx, ipoDay, tradingDay, limitBps, ipoLimitBps)
        val prevClose = get(StockSymbols.prevCloseMilli)
        val anchor = get(StockSymbols.anchorPriceMilli)
        val total = get(StockSymbols.totalShares)
        val maker = get(StockSymbols.makerShares)
        val (limitDown, limitUp) = computeLimitBoundsMilli(prevClose, effLimitBps)
        val (makerBid, makerAsk) = if (isIdx) {
            get(StockSymbols.lastPriceMilli) to get(StockSymbols.lastPriceMilli)
        } else {
            computeMakerQuotesMilli(anchor, prevClose, maker, total, baseSpreadBps, effLimitBps)
        }
        return StockSymbolRecord(
            symbol = get(StockSymbols.id).value,
            name = get(StockSymbols.name),
            sector = get(StockSymbols.sector),
            isIndex = isIdx,
            totalShares = total,
            makerShares = maker,
            basePriceMilli = get(StockSymbols.basePriceMilli),
            lastPriceMilli = get(StockSymbols.lastPriceMilli),
            anchorPriceMilli = anchor,
            prevCloseMilli = prevClose,
            dayOpenMilli = get(StockSymbols.dayOpenMilli),
            dayHighMilli = get(StockSymbols.dayHighMilli),
            dayLowMilli = get(StockSymbols.dayLowMilli),
            dayVolume = get(StockSymbols.dayVolume),
            dayTurnoverMdc = get(StockSymbols.dayTurnoverMdc),
            status = get(StockSymbols.status),
            limitDownMilli = limitDown,
            limitUpMilli = limitUp,
            makerBidMilli = makerBid,
            makerAskMilli = makerAsk,
            ipoListedDay = ipoDay,
        )
    }

    private fun ResultRow.toStockMarginPositionRecord(): StockMarginPositionRecord {
        val side = get(StockMarginPositions.side)
        val entry = get(StockMarginPositions.entryPriceMilli)
        val lev = get(StockMarginPositions.leverage)
        val maint = get(StockMarginPositions.maintPct)
        return StockMarginPositionRecord(
            id = get(StockMarginPositions.id).value,
            uid = get(StockMarginPositions.uid),
            symbol = get(StockMarginPositions.symbol),
            side = side,
            leverage = lev,
            marginMdc = get(StockMarginPositions.marginMdc),
            notionalMdc = get(StockMarginPositions.notionalMdc),
            entryPriceMilli = entry,
            estLiqPriceMilli = computeStockMarginEstLiqPriceMilli(side, entry, lev, maint),
            openedDay = get(StockMarginPositions.openedDay),
            maintPct = maint,
            status = get(StockMarginPositions.status),
            closePriceMilli = get(StockMarginPositions.closePriceMilli),
            realizedPnlMdc = get(StockMarginPositions.realizedPnlMdc),
            settlePayoutMdc = get(StockMarginPositions.settlePayoutMdc),
            closedReason = get(StockMarginPositions.closedReason),
            createdAt = get(StockMarginPositions.createdAt),
            closedAt = get(StockMarginPositions.closedAt),
        )
    }

    private fun ResultRow.toStockNewsRecord() = StockNewsRecord(
        id = get(StockNews.id).value,
        tradingDay = get(StockNews.tradingDay),
        symbol = get(StockNews.symbol),
        headline = get(StockNews.headline),
        impactBps = get(StockNews.impactBps),
        oldAnchorMilli = get(StockNews.oldAnchorMilli),
        newAnchorMilli = get(StockNews.newAnchorMilli),
        source = get(StockNews.origin),
        createdAt = get(StockNews.createdAt),
    )

    private fun ResultRow.toStockIpoOfferRecord() = StockIpoOfferRecord(
        id = get(StockIpoOffers.id).value,
        symbol = get(StockIpoOffers.symbol),
        name = get(StockIpoOffers.name),
        sector = get(StockIpoOffers.sector),
        issuePriceMilli = get(StockIpoOffers.issuePriceMilli),
        offerShares = get(StockIpoOffers.offerShares),
        totalShares = get(StockIpoOffers.totalShares),
        startDay = get(StockIpoOffers.startDay),
        endDay = get(StockIpoOffers.endDay),
        status = get(StockIpoOffers.status),
        listedDay = get(StockIpoOffers.listedDay),
        totalSubscribedMdc = get(StockIpoOffers.totalSubscribedMdc),
        createdAt = get(StockIpoOffers.createdAt),
        settledAt = get(StockIpoOffers.settledAt),
    )

    private fun ResultRow.toStockOrderRecord() = StockOrderRecord(
        id = get(StockOrders.id).value,
        uid = get(StockOrders.uid),
        playerName = get(StockOrders.playerName),
        symbol = get(StockOrders.symbol),
        side = get(StockOrders.side),
        orderType = get(StockOrders.orderType),
        limitPriceMilli = get(StockOrders.limitPriceMilli),
        qty = get(StockOrders.qty),
        filledQty = get(StockOrders.filledQty),
        filledNotionalMdc = get(StockOrders.filledNotionalMdc),
        feeChargedMdc = get(StockOrders.feeChargedMdc),
        frozenRemainingMdc = get(StockOrders.frozenRemainingMdc),
        status = get(StockOrders.status),
        tradingDay = get(StockOrders.tradingDay),
        createdAt = get(StockOrders.createdAt),
    )

    private fun recomputeCompositeIndexInTx(tradingDay: Int, ts: Instant = now()): Long {
        val components = StockSymbols.selectAll().where { StockSymbols.isIndex eq false }.toList()
        if (components.isEmpty()) return 100_000L
        var baseCap = 0.0
        var curCap = 0.0
        var anchorCap = 0.0
        components.forEach { row ->
            val shares = row[StockSymbols.totalShares].coerceAtLeast(1L).toDouble()
            baseCap += shares * row[StockSymbols.basePriceMilli].coerceAtLeast(1L).toDouble()
            curCap += shares * row[StockSymbols.lastPriceMilli].coerceAtLeast(1L).toDouble()
            anchorCap += shares * row[StockSymbols.anchorPriceMilli].coerceAtLeast(1L).toDouble()
        }
        val idxMilli = if (baseCap > 0.0) ((curCap / baseCap) * 100_000.0).roundToLong().coerceAtLeast(1_000L) else 100_000L
        val idxAnchorMilli = if (baseCap > 0.0) ((anchorCap / baseCap) * 100_000.0).roundToLong().coerceAtLeast(1_000L) else 100_000L
        val idxRow = StockSymbols.selectAll().where { StockSymbols.id eq "MDTIDX" }.firstOrNull()
        if (idxRow != null) {
            val high = maxOf(idxRow[StockSymbols.dayHighMilli], idxMilli)
            val low = minOf(idxRow[StockSymbols.dayLowMilli], idxMilli)
            val totalVol = components.sumOf { it[StockSymbols.dayVolume] }
            val totalTurn = components.sumOf { it[StockSymbols.dayTurnoverMdc] }
            StockSymbols.update({ StockSymbols.id eq "MDTIDX" }) {
                it[lastPriceMilli] = idxMilli
                it[anchorPriceMilli] = idxAnchorMilli
                it[dayHighMilli] = high
                it[dayLowMilli] = low
                it[dayVolume] = totalVol
                it[dayTurnoverMdc] = totalTurn
                it[updatedAt] = ts
            }
            upsertStockBarInTx(
                symbol = "MDTIDX",
                tradingDay = tradingDay,
                openMilli = idxRow[StockSymbols.dayOpenMilli],
                highMilli = high,
                lowMilli = low,
                closeMilli = idxMilli,
                volume = totalVol,
                turnoverMdc = totalTurn,
                ts = ts,
            )
        }
        return idxMilli
    }

    private fun upsertStockBarInTx(
        symbol: String,
        tradingDay: Int,
        openMilli: Long,
        highMilli: Long,
        lowMilli: Long,
        closeMilli: Long,
        volume: Long,
        turnoverMdc: Long,
        ts: Instant = now(),
    ) {
        val existing = StockBars.selectAll().where {
            (StockBars.symbol eq symbol) and (StockBars.tradingDay eq tradingDay)
        }.firstOrNull()
        if (existing == null) {
            StockBars.insertIgnore {
                it[StockBars.symbol] = symbol
                it[StockBars.tradingDay] = tradingDay
                it[StockBars.openMilli] = openMilli
                it[StockBars.highMilli] = highMilli
                it[StockBars.lowMilli] = lowMilli
                it[StockBars.closeMilli] = closeMilli
                it[StockBars.volume] = volume
                it[StockBars.turnoverMdc] = turnoverMdc
                it[StockBars.recordedAt] = ts
            }
        } else {
            StockBars.update({ (StockBars.symbol eq symbol) and (StockBars.tradingDay eq tradingDay) }) {
                it[StockBars.highMilli] = maxOf(existing[StockBars.highMilli], highMilli)
                it[StockBars.lowMilli] = minOf(existing[StockBars.lowMilli], lowMilli)
                it[StockBars.closeMilli] = closeMilli
                it[StockBars.volume] = volume
                it[StockBars.turnoverMdc] = turnoverMdc
                it[StockBars.recordedAt] = ts
            }
        }
    }

    fun ensureStockMarketInitialized(
        seeds: List<StockSymbolSeed>,
        limitBps: Int = 1000,
        baseSpreadBps: Int = 50,
        makerDailyCapMdc: Long = 50_000L,
    ): StockMarketSnapshot = transactionWithDeadlockRetry {
        val ts = now()
        StockMarketState.insertIgnore {
            it[StockMarketState.id] = "global"
            it[StockMarketState.tradingDay] = 1
        }
        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.first()
        val curDay = stateRow[StockMarketState.tradingDay]

        seeds.forEach { seed ->
            StockSymbols.insertIgnore {
                it[StockSymbols.id] = seed.symbol
                it[StockSymbols.name] = seed.name
                it[StockSymbols.sector] = seed.sector
                it[StockSymbols.isIndex] = seed.isIndex
                it[StockSymbols.totalShares] = seed.totalShares
                it[StockSymbols.makerShares] = seed.makerShares
                it[StockSymbols.basePriceMilli] = seed.basePriceMilli
                it[StockSymbols.lastPriceMilli] = seed.basePriceMilli
                it[StockSymbols.anchorPriceMilli] = seed.basePriceMilli
                it[StockSymbols.prevCloseMilli] = seed.basePriceMilli
                it[StockSymbols.dayOpenMilli] = seed.basePriceMilli
                it[StockSymbols.dayHighMilli] = seed.basePriceMilli
                it[StockSymbols.dayLowMilli] = seed.basePriceMilli
                it[StockSymbols.updatedAt] = ts
            }
            val legacyName = when (seed.symbol) {
                "LOTT" -> "欧皇彩票集团"
                "KRMI" -> "久留美博弈银行"
                else -> null
            }
            if (legacyName != null) {
                // 旧库幂等更名：仅当仍为历史旧名时同步为当前种子的新名称与板块。
                StockSymbols.update({
                    (StockSymbols.id eq seed.symbol) and (StockSymbols.name eq legacyName)
                }) {
                    it[StockSymbols.name] = seed.name
                    it[StockSymbols.sector] = seed.sector
                    it[StockSymbols.updatedAt] = ts
                }
            }
            val barMissing = !StockBars.selectAll().where {
                (StockBars.symbol eq seed.symbol) and (StockBars.tradingDay eq curDay)
            }.any()
            if (barMissing) {
                val symRow = StockSymbols.selectAll().where { StockSymbols.id eq seed.symbol }.first()
                upsertStockBarInTx(
                    symbol = seed.symbol,
                    tradingDay = curDay,
                    openMilli = symRow[StockSymbols.dayOpenMilli],
                    highMilli = symRow[StockSymbols.dayHighMilli],
                    lowMilli = symRow[StockSymbols.dayLowMilli],
                    closeMilli = symRow[StockSymbols.lastPriceMilli],
                    volume = symRow[StockSymbols.dayVolume],
                    turnoverMdc = symRow[StockSymbols.dayTurnoverMdc],
                    ts = ts,
                )
            }
        }
        recomputeCompositeIndexInTx(curDay, ts)
        loadStockMarketSnapshotInTx(limitBps, baseSpreadBps, makerDailyCapMdc)
    }

    private fun loadStockMarketSnapshotInTx(
        limitBps: Int = 1000,
        baseSpreadBps: Int = 50,
        makerDailyCapMdc: Long = 50_000L,
    ): StockMarketSnapshot {
        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
        val tradingDay = stateRow?.get(StockMarketState.tradingDay) ?: 1
        val activeRoundMillis = stateRow?.get(StockMarketState.activeRoundMillis) ?: 0L
        val lastMakerDay = stateRow?.get(StockMarketState.lastMakerDay) ?: tradingDay
        val makerNetSpent = if (lastMakerDay == tradingDay) stateRow?.get(StockMarketState.makerDailyNetSpentMdc) ?: 0L else 0L
        val insurancePool = stateRow?.get(StockMarketState.insurancePoolMdc) ?: 0L
        val burnedFee = stateRow?.get(StockMarketState.burnedFeeMdc) ?: 0L

        val symbols = StockSymbols.selectAll()
            .orderBy(StockSymbols.isIndex to SortOrder.DESC, StockSymbols.id to SortOrder.ASC)
            .map { it.toStockSymbolRecord(tradingDay = tradingDay, limitBps = limitBps, baseSpreadBps = baseSpreadBps) }

        val openOrders = StockOrders.selectAll()
            .where { StockOrders.status inList listOf("OPEN", "PARTIAL") }
            .map { it.toStockOrderRecord() }

        val bidsMap = linkedMapOf<String, List<StockOrderBookLevel>>()
        val asksMap = linkedMapOf<String, List<StockOrderBookLevel>>()
        val remainingMakerBudgetMdc = (makerDailyCapMdc - makerNetSpent).coerceAtLeast(0L)
        symbols.filter { !it.isIndex }.forEach { sym ->
            val symOrders = openOrders.filter { it.symbol == sym.symbol && it.remainingQty > 0L }
            val playerBids = symOrders.filter { it.side == "BUY" }
                .groupBy { it.limitPriceMilli }
                .map { (p, list) -> StockOrderBookLevel(p, list.sumOf { it.remainingQty }, list.size, isMaker = false) }
                .toMutableList()
            val makerBidQty = if (sym.makerBidMilli > 0L && remainingMakerBudgetMdc > 0L) {
                ((remainingMakerBudgetMdc * 1000L) / sym.makerBidMilli).coerceAtMost(sym.totalShares)
            } else {
                0L
            }
            if (makerBidQty > 0L) {
                playerBids += StockOrderBookLevel(sym.makerBidMilli, makerBidQty, 1, isMaker = true)
            }
            bidsMap[sym.symbol] = playerBids
                .sortedWith(compareByDescending<StockOrderBookLevel> { it.priceMilli }.thenBy { it.isMaker })
                .take(5)

            val playerAsks = symOrders.filter { it.side == "SELL" }
                .groupBy { it.limitPriceMilli }
                .map { (p, list) -> StockOrderBookLevel(p, list.sumOf { it.remainingQty }, list.size, isMaker = false) }
                .toMutableList()
            if (sym.makerShares > 0L) {
                playerAsks += StockOrderBookLevel(sym.makerAskMilli, sym.makerShares, 1, isMaker = true)
            }
            asksMap[sym.symbol] = playerAsks
                .sortedWith(compareBy<StockOrderBookLevel> { it.priceMilli }.thenBy { it.isMaker })
                .take(5)
        }

        val minDay = (tradingDay - 23).coerceAtLeast(1)
        val barsMap = StockBars.selectAll()
            .where { StockBars.tradingDay greaterEq minDay }
            .orderBy(StockBars.tradingDay to SortOrder.ASC)
            .map {
                StockBarRecord(
                    symbol = it[StockBars.symbol],
                    tradingDay = it[StockBars.tradingDay],
                    openMilli = it[StockBars.openMilli],
                    highMilli = it[StockBars.highMilli],
                    lowMilli = it[StockBars.lowMilli],
                    closeMilli = it[StockBars.closeMilli],
                    volume = it[StockBars.volume],
                    turnoverMdc = it[StockBars.turnoverMdc],
                )
            }
            .groupBy { it.symbol }

        val openIpos = StockIpoOffers.selectAll()
            .where { StockIpoOffers.status eq "OPEN" }
            .orderBy(StockIpoOffers.id to SortOrder.DESC)
            .limit(8)
            .map { it.toStockIpoOfferRecord() }
        val settledIpos = StockIpoOffers.selectAll()
            .where { StockIpoOffers.status eq "SETTLED" }
            .orderBy(StockIpoOffers.id to SortOrder.DESC)
            .limit(3)
            .map { it.toStockIpoOfferRecord() }
        val newsList = StockNews.selectAll()
            .orderBy(StockNews.id to SortOrder.DESC)
            .limit(15)
            .map { it.toStockNewsRecord() }

        return StockMarketSnapshot(
            tradingDay = tradingDay,
            activeRoundMillis = activeRoundMillis,
            makerDailyNetSpentMdc = makerNetSpent,
            insurancePoolMdc = insurancePool,
            burnedFeeMdc = burnedFee,
            symbols = symbols,
            bidsBySymbol = bidsMap,
            asksBySymbol = asksMap,
            barsBySymbol = barsMap,
            openIpos = openIpos + settledIpos,
            recentNews = newsList,
        )
    }

    fun getStockMarketSnapshot(
        limitBps: Int = 1000,
        baseSpreadBps: Int = 50,
        makerDailyCapMdc: Long = 50_000L,
    ): StockMarketSnapshot = transaction {
        loadStockMarketSnapshotInTx(limitBps, baseSpreadBps, makerDailyCapMdc)
    }

    fun getPlayerStockSnapshot(
        uid: String,
        dailyCapMdc: Long,
        dayKey: String,
        isNativeAdmin: Boolean = false,
        effectiveLevelCode: String? = null,
        dailyTransferOutCapMdc: Long = 10_000L,
        transferOutCooldownSeconds: Int = 300,
    ): PlayerStockSnapshot = transaction {
        if (!isPersistentAccountUid(uid)) return@transaction PlayerStockSnapshot(uid = uid)
        val nowTs = now()
        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
        val tradingDay = stateRow?.get(StockMarketState.tradingDay) ?: 1
        val walletMdc = TrustProfiles.select(TrustProfiles.currentPoints)
            .where { TrustProfiles.id eq uid }.firstOrNull()?.get(TrustProfiles.currentPoints) ?: 0
        val floorMdc = computeStockWalletFloorInTx(uid, isNativeAdmin, effectiveLevelCode)
        val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.firstOrNull()
        val dailyUsed = if (acc != null && acc[StockAccounts.transferDayKey] == dayKey) acc[StockAccounts.dailyTransferInMdc] else 0L
        val dailyOutUsed = if (acc != null && acc[StockAccounts.transferDayKey] == dayKey) acc[StockAccounts.dailyTransferOutMdc] else 0L
        val dailyRemaining = if (dailyCapMdc <= 0L) 0L else (dailyCapMdc - dailyUsed).coerceAtLeast(0L)
        val dailyOutRemaining = if (dailyTransferOutCapMdc <= 0L) 0L else (dailyTransferOutCapMdc - dailyOutUsed).coerceAtLeast(0L)
        val transferOutCooldownRemaining = if (transferOutCooldownSeconds > 0) {
            val lastOutAt = acc?.get(StockAccounts.lastTransferOutAt)
            if (lastOutAt != null) {
                val elapsedSec = ChronoUnit.SECONDS.between(lastOutAt, nowTs).coerceAtLeast(0L)
                (transferOutCooldownSeconds.toLong() - elapsedSec).coerceAtLeast(0L)
            } else {
                0L
            }
        } else {
            0L
        }
        val walletOverFloor = (walletMdc - floorMdc).coerceAtLeast(0).toLong()
        val maxTransferIn = minOf(walletOverFloor, dailyRemaining)

        val positions = StockPositions.selectAll()
            .where { (StockPositions.uid eq uid) and (StockPositions.totalShares greater 0L) }
            .orderBy(StockPositions.symbol to SortOrder.ASC)
            .map {
                StockPositionRecord(
                    symbol = it[StockPositions.symbol],
                    totalShares = it[StockPositions.totalShares],
                    frozenShares = it[StockPositions.frozenShares],
                    t1LockedShares = it[StockPositions.t1LockedShares],
                    unlockDay = it[StockPositions.unlockDay],
                    avgCostMilli = it[StockPositions.avgCostMilli],
                )
            }
        val openOrders = StockOrders.selectAll()
            .where { (StockOrders.uid eq uid) and (StockOrders.status inList listOf("OPEN", "PARTIAL")) }
            .orderBy(StockOrders.id to SortOrder.DESC)
            .map { it.toStockOrderRecord() }
        val audits = StockAudits.selectAll()
            .where { StockAudits.uid eq uid }
            .orderBy(StockAudits.id to SortOrder.DESC)
            .limit(30)
            .map {
                StockAuditRecord(
                    id = it[StockAudits.id].value,
                    action = it[StockAudits.action],
                    uid = it[StockAudits.uid],
                    symbol = it[StockAudits.symbol],
                    qty = it[StockAudits.qty],
                    priceMilli = it[StockAudits.priceMilli],
                    mdcDelta = it[StockAudits.mdcDelta],
                    feeMdc = it[StockAudits.feeMdc],
                    detail = it[StockAudits.detail],
                    createdAt = it[StockAudits.createdAt],
                )
            }
        val openMargins = StockMarginPositions.selectAll()
            .where { (StockMarginPositions.uid eq uid) and (StockMarginPositions.status eq "OPEN") }
            .orderBy(StockMarginPositions.id to SortOrder.DESC)
            .map { it.toStockMarginPositionRecord() }
        val recentClosedMargins = StockMarginPositions.selectAll()
            .where { (StockMarginPositions.uid eq uid) and (StockMarginPositions.status neq "OPEN") }
            .orderBy(StockMarginPositions.id to SortOrder.DESC)
            .limit(8)
            .map { it.toStockMarginPositionRecord() }
        val subRows = StockIpoSubs.selectAll()
            .where { StockIpoSubs.uid eq uid }
            .orderBy(StockIpoSubs.id to SortOrder.DESC)
            .limit(12)
            .toList()
        val subOfferMap = if (subRows.isEmpty()) {
            emptyMap()
        } else {
            val offerIds = subRows.map { it[StockIpoSubs.offerId] }.distinct()
            StockIpoOffers.select(StockIpoOffers.id, StockIpoOffers.symbol)
                .where { StockIpoOffers.id inList offerIds }
                .associate { it[StockIpoOffers.id].value to it[StockIpoOffers.symbol] }
        }
        val ipoSubs = subRows.map {
            val oid = it[StockIpoSubs.offerId]
            StockIpoSubRecord(
                id = it[StockIpoSubs.id].value,
                offerId = oid,
                symbol = subOfferMap[oid] ?: "#$oid",
                uid = it[StockIpoSubs.uid],
                playerName = it[StockIpoSubs.playerName],
                committedMdc = it[StockIpoSubs.committedMdc],
                allocatedShares = it[StockIpoSubs.allocatedShares],
                spentMdc = it[StockIpoSubs.spentMdc],
                refundedMdc = it[StockIpoSubs.refundedMdc],
                status = it[StockIpoSubs.status],
                createdAt = it[StockIpoSubs.createdAt],
            )
        }
        PlayerStockSnapshot(
            uid = uid,
            walletMdc = walletMdc,
            walletFloorMdc = floorMdc,
            maxTransferInMdc = maxTransferIn,
            dailyTransferInMdc = dailyUsed,
            dailyTransferRemainingMdc = dailyRemaining,
            dailyTransferOutMdc = dailyOutUsed,
            dailyTransferOutRemainingMdc = dailyOutRemaining,
            transferOutCooldownRemainingSec = transferOutCooldownRemaining,
            stockAvailableMdc = acc?.get(StockAccounts.availableMdc) ?: 0L,
            stockFrozenMdc = acc?.get(StockAccounts.frozenMdc) ?: 0L,
            totalFeesPaidMdc = acc?.get(StockAccounts.totalFeesPaidMdc) ?: 0L,
            tradingDay = tradingDay,
            positions = positions,
            openOrders = openOrders,
            recentAudits = audits,
            marginPositions = openMargins + recentClosedMargins,
            ipoSubs = ipoSubs,
        )
    }

    fun transferStockCashIn(
        uid: String,
        amountMdc: Int,
        dailyCapMdc: Long,
        dayKey: String,
        isNativeAdmin: Boolean = false,
        effectiveLevelCode: String? = null,
        clientIp: String = "",
    ): StockTransferResult {
        if (!isPersistentAccountUid(uid)) {
            return StockTransferResult(false, "guest", "请先注册并登录正式账号。")
        }
        if (amountMdc <= 0) {
            return StockTransferResult(false, "invalid_amount", "转入金额必须为正整数。")
        }
        return transactionWithDeadlockRetry {
            val ts = now()
            lockStockSubjectsSortedInTx(uid, ts = ts)
            updateStockAccountIpInTx(uid, clientIp, ts)
            val walletBefore = TrustProfiles.select(TrustProfiles.currentPoints)
                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            val floorMdc = computeStockWalletFloorInTx(uid, isNativeAdmin, effectiveLevelCode)
            val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
            val curAvail = acc[StockAccounts.availableMdc]
            val sameTransferDay = acc[StockAccounts.transferDayKey] == dayKey
            val dailyUsed = if (sameTransferDay) acc[StockAccounts.dailyTransferInMdc] else 0L
            val dailyOutUsed = if (sameTransferDay) acc[StockAccounts.dailyTransferOutMdc] else 0L

            if (dailyUsed + amountMdc.toLong() > dailyCapMdc) {
                val left = (dailyCapMdc - dailyUsed).coerceAtLeast(0L)
                return@transactionWithDeadlockRetry StockTransferResult(
                    success = false,
                    code = "daily_cap_exceeded",
                    message = "超出今日银证转入上限（今日剩余可转入 $left MDC）。",
                    walletBefore = walletBefore,
                    walletAfter = walletBefore,
                    walletFloor = floorMdc,
                    stockAvailableAfter = curAvail,
                )
            }
            val maxByFloor = (walletBefore - floorMdc).coerceAtLeast(0)
            if (amountMdc > maxByFloor) {
                val msg = if (floorMdc > 0) {
                    "为防止触发信任等级下滑（爆仓后仍维持当前等级），主钱包至少须保留 $floorMdc MDC；当前最多可转入 $maxByFloor MDC。"
                } else {
                    "主钱包 MDC 不足（当前 $walletBefore MDC）。"
                }
                return@transactionWithDeadlockRetry StockTransferResult(
                    success = false,
                    code = "wallet_floor_or_balance",
                    message = msg,
                    walletBefore = walletBefore,
                    walletAfter = walletBefore,
                    walletFloor = floorMdc,
                    stockAvailableAfter = curAvail,
                )
            }
            if (!debitCurrentTrustPointsInTx(uid, amountMdc)) {
                return@transactionWithDeadlockRetry StockTransferResult(
                    success = false,
                    code = "debit_failed",
                    message = "主钱包扣款失败，请重试。",
                    walletBefore = walletBefore,
                    walletAfter = walletBefore,
                    walletFloor = floorMdc,
                    stockAvailableAfter = curAvail,
                )
            }
            val walletAfter = TrustProfiles.select(TrustProfiles.currentPoints)
                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            StockAccounts.update({ StockAccounts.id eq uid }) {
                with(SqlExpressionBuilder) {
                    it.update(StockAccounts.availableMdc, StockAccounts.availableMdc + amountMdc.toLong())
                }
                it[StockAccounts.transferDayKey] = dayKey
                it[StockAccounts.dailyTransferInMdc] = dailyUsed + amountMdc.toLong()
                it[StockAccounts.dailyTransferOutMdc] = dailyOutUsed
                it[StockAccounts.updatedAt] = ts
            }
            val newAvail = StockAccounts.select(StockAccounts.availableMdc)
                .where { StockAccounts.id eq uid }.first()[StockAccounts.availableMdc]
            StockAudits.insert {
                it[action] = "TRANSFER_IN"
                it[StockAudits.uid] = uid
                it[symbol] = null
                it[qty] = 0L
                it[priceMilli] = 0L
                it[mdcDelta] = amountMdc.toLong()
                it[feeMdc] = 0L
                it[detail] = "walletFloor=$floorMdc,walletAfter=$walletAfter"
                it[createdAt] = ts
            }
            StockTransferResult(
                success = true,
                code = "ok",
                message = "成功从主钱包转入 $amountMdc MDC 至证券账户。",
                walletBefore = walletBefore,
                walletAfter = walletAfter,
                walletFloor = floorMdc,
                stockAvailableAfter = newAvail,
            )
        }
    }

    fun transferStockCashOut(
        uid: String,
        amountMdc: Int,
        clientIp: String = "",
        dailyOutCapMdc: Long = 10_000L,
        cooldownSeconds: Int = 300,
        bypassLimits: Boolean = false,
    ): StockTransferResult {
        if (!isPersistentAccountUid(uid)) {
            return StockTransferResult(false, "guest", "请先注册并登录正式账号。")
        }
        if (amountMdc <= 0) {
            return StockTransferResult(false, "invalid_amount", "转出金额必须为正整数。")
        }
        return transactionWithDeadlockRetry {
            val ts = now()
            lockStockSubjectsSortedInTx(uid, ts = ts)
            updateStockAccountIpInTx(uid, clientIp, ts)
            val walletBefore = TrustProfiles.select(TrustProfiles.currentPoints)
                .where { TrustProfiles.id eq uid }.first()[TrustProfiles.currentPoints]
            val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
            val curAvail = acc[StockAccounts.availableMdc]
            val todayKey = shanghaiDateString(ts)
            val sameTransferDay = acc[StockAccounts.transferDayKey] == todayKey
            val usedOutToday = if (sameTransferDay) acc[StockAccounts.dailyTransferOutMdc] else 0L
            val usedInToday = if (sameTransferDay) acc[StockAccounts.dailyTransferInMdc] else 0L
            if (!sameTransferDay) {
                StockAccounts.update({ StockAccounts.id eq uid }) {
                    it[StockAccounts.transferDayKey] = todayKey
                    it[StockAccounts.dailyTransferInMdc] = 0L
                    it[StockAccounts.dailyTransferOutMdc] = 0L
                    it[StockAccounts.updatedAt] = ts
                }
            }
            if (!bypassLimits) {
                val lastOutAt = acc[StockAccounts.lastTransferOutAt]
                if (cooldownSeconds > 0 && lastOutAt != null) {
                    val elapsedSec = ChronoUnit.SECONDS.between(lastOutAt, ts).coerceAtLeast(0L)
                    if (elapsedSec < cooldownSeconds.toLong()) {
                        val remSec = (cooldownSeconds.toLong() - elapsedSec).coerceAtLeast(0L)
                        return@transactionWithDeadlockRetry StockTransferResult(
                            success = false,
                            code = "out_cooldown",
                            message = "转出冷却中，请 ${remSec} 秒后再试。",
                            walletBefore = walletBefore,
                            walletAfter = walletBefore,
                            stockAvailableAfter = curAvail,
                        )
                    }
                }
                if (dailyOutCapMdc > 0L && usedOutToday + amountMdc.toLong() > dailyOutCapMdc) {
                    return@transactionWithDeadlockRetry StockTransferResult(
                        success = false,
                        code = "daily_out_cap",
                        message = "超出单日银证转出上限（今日已转出 $usedOutToday / $dailyOutCapMdc MDC）。",
                        walletBefore = walletBefore,
                        walletAfter = walletBefore,
                        stockAvailableAfter = curAvail,
                    )
                }
            }
            if (curAvail < amountMdc.toLong()) {
                return@transactionWithDeadlockRetry StockTransferResult(
                    success = false,
                    code = "insufficient_stock_cash",
                    message = "证券可用资金不足（可用 $curAvail MDC）。",
                    walletBefore = walletBefore,
                    walletAfter = walletBefore,
                    stockAvailableAfter = curAvail,
                )
            }
            StockAccounts.update({ StockAccounts.id eq uid }) {
                with(SqlExpressionBuilder) {
                    it.update(StockAccounts.availableMdc, StockAccounts.availableMdc - amountMdc.toLong())
                }
                it[StockAccounts.transferDayKey] = todayKey
                it[StockAccounts.dailyTransferInMdc] = usedInToday
                it[StockAccounts.dailyTransferOutMdc] = usedOutToday + amountMdc.toLong()
                it[StockAccounts.lastTransferOutAt] = ts
                it[StockAccounts.updatedAt] = ts
            }
            val newAvail = StockAccounts.select(StockAccounts.availableMdc)
                .where { StockAccounts.id eq uid }.first()[StockAccounts.availableMdc]
            val walletAfter = creditCurrentTrustPointsInTx(uid, amountMdc)
            StockAudits.insert {
                it[action] = "TRANSFER_OUT"
                it[StockAudits.uid] = uid
                it[symbol] = null
                it[qty] = 0L
                it[priceMilli] = 0L
                it[mdcDelta] = -amountMdc.toLong()
                it[feeMdc] = 0L
                it[detail] = "walletAfter=$walletAfter,stockAvail=$newAvail"
                it[createdAt] = ts
            }
            StockTransferResult(
                success = true,
                code = "ok",
                message = "已从证券账户转出 $amountMdc MDC 回主钱包（仅计入当前MDC）。",
                walletBefore = walletBefore,
                walletAfter = walletAfter,
                stockAvailableAfter = newAvail,
            )
        }
    }

    fun placeSpotStockOrder(
        uid: String,
        playerName: String,
        symbol: String,
        side: String,
        orderType: String,
        limitPriceMilli: Long,
        qty: Long,
        feeBps: Int = 20,
        minFeeMdc: Long = 1L,
        minNotionalMdc: Long = 100L,
        maxHoldingPctBps: Int = 1500,
        makerDailyCapMdc: Long = 50_000L,
        makerBaseSpreadBps: Int = 50,
        limitBps: Int = 1000,
        bigTradeMdcThreshold: Long = 5_000L,
        clientReqId: String = "",
        ipoLimitBps: Int = 2000,
        maxOpenOrdersPerSymbol: Int = 10,
        clientIp: String = "",
        allowPlayerOrderBookMatching: Boolean = false,
        maxLimitDeviationBps: Int = 200,
    ): StockOrderResult {
        if (!isPersistentAccountUid(uid)) {
            return StockOrderResult(false, "guest", "请先注册并登录正式账号。")
        }
        val normSide = side.trim().uppercase()
        val normType = orderType.trim().uppercase()
        val normSymbol = symbol.trim().uppercase()
        if (normSide !in setOf("BUY", "SELL") || normType !in setOf("LIMIT", "MARKET") || qty !in 1L..10_000_000L) {
            return StockOrderResult(false, "invalid_params", "下单股数需在 1 ~ 10,000,000 之间且参数合法。")
        }
        if (normType == "LIMIT" && limitPriceMilli !in 1L..10_000_000_000L) {
            return StockOrderResult(false, "invalid_params", "委托价格超出允许范围。")
        }
        val cleanName = playerName.trim().take(64).ifBlank { uid }
        val cleanReqId = clientReqId.trim().take(64)

        return transactionWithDeadlockRetry {
            val ts = lockGlobalStockMarketInTx()
            if (cleanReqId.isNotEmpty()) {
                val dup = StockOrders.selectAll().where {
                    (StockOrders.uid eq uid) and (StockOrders.clientReqId eq cleanReqId)
                }.firstOrNull()
                if (dup != null) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        success = true,
                        code = "duplicate_idempotent",
                        message = "订单已处理（#${dup[StockOrders.id].value}）。",
                        orderId = dup[StockOrders.id].value,
                        filledQty = dup[StockOrders.filledQty],
                        remainingQty = (dup[StockOrders.qty] - dup[StockOrders.filledQty]).coerceAtLeast(0L),
                        totalNotionalMdc = dup[StockOrders.filledNotionalMdc],
                        totalFeeMdc = dup[StockOrders.feeChargedMdc],
                    )
                }
            }

            val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
                ?: return@transactionWithDeadlockRetry StockOrderResult(false, "not_initialized", "股票市场尚未初始化。")
            val tradingDay = stateRow[StockMarketState.tradingDay]
            var makerNetSpent = if (stateRow[StockMarketState.lastMakerDay] == tradingDay) {
                stateRow[StockMarketState.makerDailyNetSpentMdc]
            } else {
                0L
            }
            if (stateRow[StockMarketState.lastMakerDay] != tradingDay) {
                StockMarketState.update({ StockMarketState.id eq "global" }) {
                    it[lastMakerDay] = tradingDay
                    it[makerDailyNetSpentMdc] = 0L
                    it[updatedAt] = ts
                }
            }

            val symRow = StockSymbols.selectAll().where { StockSymbols.id eq normSymbol }.firstOrNull()
                ?: return@transactionWithDeadlockRetry StockOrderResult(false, "unknown_symbol", "未知股票代码：$normSymbol")
            if (symRow[StockSymbols.isIndex] || symRow[StockSymbols.status] != "ACTIVE") {
                return@transactionWithDeadlockRetry StockOrderResult(false, "not_tradable", "${symRow[StockSymbols.name]} 当前不可交易。")
            }
            if (normType == "LIMIT" && allowPlayerOrderBookMatching) {
                val activeOrderCount = StockOrders.selectAll().where {
                    (StockOrders.uid eq uid) and
                        (StockOrders.symbol eq normSymbol) and
                        (StockOrders.status inList listOf("OPEN", "PARTIAL"))
                }.count()
                if (activeOrderCount >= maxOpenOrdersPerSymbol.coerceAtLeast(1).toLong()) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "open_order_cap",
                        "单只股票最多同时保留 $maxOpenOrdersPerSymbol 笔活跃限价挂单，请先撤单后再试。",
                    )
                }
            }

            val totalShares = symRow[StockSymbols.totalShares].coerceAtLeast(1L)
            var makerShares = symRow[StockSymbols.makerShares].coerceAtLeast(0L)
            val prevCloseMilli = symRow[StockSymbols.prevCloseMilli]
            val anchorMilli = symRow[StockSymbols.anchorPriceMilli]
            if (normType == "LIMIT" && maxLimitDeviationBps > 0) {
                val clampedDevBps = maxLimitDeviationBps.coerceIn(1, 5_000)
                val anchorBd = BigDecimal.valueOf(anchorMilli.coerceAtLeast(1L))
                val tenThousandBd = BigDecimal.valueOf(10_000L)
                val rawMinDev = anchorBd
                    .multiply(BigDecimal.valueOf(10_000L - clampedDevBps.toLong()))
                    .divide(tenThousandBd, 0, RoundingMode.DOWN)
                    .toLong()
                val rawMaxDev = anchorBd
                    .multiply(BigDecimal.valueOf(10_000L + clampedDevBps.toLong()))
                    .divide(tenThousandBd, 0, RoundingMode.DOWN)
                    .min(BigDecimal.valueOf(Long.MAX_VALUE))
                    .toLong()
                val minDev = rawMinDev.coerceAtLeast(1L)
                val maxDev = rawMaxDev.coerceAtLeast(minDev)
                if (limitPriceMilli !in minDev..maxDev) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "price_deviation",
                        "委托价偏离系统基准价超过 ±${clampedDevBps / 100.0}%，请调整价格后重试。",
                    )
                }
            }
            val effLimitBps = effectiveStockLimitBps(
                isIndex = symRow[StockSymbols.isIndex],
                ipoListedDay = symRow[StockSymbols.ipoListedDay],
                tradingDay = tradingDay,
                normalLimitBps = limitBps,
                ipoDay1LimitBps = ipoLimitBps,
            )
            val (limitDownMilli, limitUpMilli) = computeLimitBoundsMilli(prevCloseMilli, effLimitBps)
            val (makerBidMilli, makerAskMilli) = computeMakerQuotesMilli(
                anchorPriceMilli = anchorMilli,
                prevCloseMilli = prevCloseMilli,
                makerShares = makerShares,
                totalShares = totalShares,
                baseSpreadBps = makerBaseSpreadBps,
                limitBps = effLimitBps,
            )

            val effectiveLimitMilli = if (normType == "LIMIT") {
                if (limitPriceMilli !in limitDownMilli..limitUpMilli) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "out_of_limit_band",
                        "限价超出今日涨跌停区间（${limitDownMilli / 1000.0} ~ ${limitUpMilli / 1000.0} MDC）。",
                    )
                }
                limitPriceMilli
            } else {
                if (normSide == "BUY") limitUpMilli else limitDownMilli
            }

            val restingOpposite: List<StockOrderRecord>
            val washSkippedCount: Int
            if (allowPlayerOrderBookMatching) {
                // 仅在显式开启玩家间撮合时定位对手盘（须在有效涨跌停区间内），并过滤 24 小时同 IP 自成交嫌疑单。
                val oppositeSide = if (normSide == "BUY") "SELL" else "BUY"
                val candidateOpposite = StockOrders.selectAll().where {
                    (StockOrders.symbol eq normSymbol) and
                        (StockOrders.status inList listOf("OPEN", "PARTIAL")) and
                        (StockOrders.side eq oppositeSide) and
                        (StockOrders.uid neq uid) and
                        (StockOrders.limitPriceMilli greaterEq limitDownMilli) and
                        (StockOrders.limitPriceMilli lessEq limitUpMilli) and
                        if (normSide == "BUY") (StockOrders.limitPriceMilli lessEq effectiveLimitMilli)
                        else (StockOrders.limitPriceMilli greaterEq effectiveLimitMilli)
                }.orderBy(
                    StockOrders.limitPriceMilli to if (normSide == "BUY") SortOrder.ASC else SortOrder.DESC,
                    StockOrders.id to SortOrder.ASC,
                ).map { it.toStockOrderRecord() }

                val blockedWashUids = findRecentSharedIpUidsInTx(
                    uid = uid,
                    clientIp = clientIp,
                    candidates = candidateOpposite.map { it.uid },
                    cutoff = ts.minusSeconds(86_400L),
                )
                restingOpposite = candidateOpposite.filter { it.uid !in blockedWashUids }
                washSkippedCount = candidateOpposite.size - restingOpposite.size
            } else {
                // 默认关闭玩家间对手盘撮合，彻底不查询也不撮合其他玩家挂单，只允许系统做市商报价成交。
                restingOpposite = emptyList()
                washSkippedCount = 0
            }

            val allInvolvedUids = (listOf(uid) + restingOpposite.map { it.uid }).distinct()
            lockStockSubjectsSortedInTx(*allInvolvedUids.toTypedArray(), ts = ts)
            updateStockAccountIpInTx(uid, clientIp, ts)

            val takerAcc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
            var takerAvailMdc = takerAcc[StockAccounts.availableMdc]
            var takerFrozenMdc = takerAcc[StockAccounts.frozenMdc]

            val takerPosRow = StockPositions.selectAll().where {
                (StockPositions.uid eq uid) and (StockPositions.symbol eq normSymbol)
            }.firstOrNull()
            var takerTotalShares = takerPosRow?.get(StockPositions.totalShares) ?: 0L
            var takerFrozenShares = takerPosRow?.get(StockPositions.frozenShares) ?: 0L
            var takerT1Locked = takerPosRow?.let {
                if (tradingDay >= it[StockPositions.unlockDay]) 0L else it[StockPositions.t1LockedShares]
            } ?: 0L
            var takerUnlockDay = takerPosRow?.get(StockPositions.unlockDay) ?: tradingDay
            var takerAvgCostMilli = takerPosRow?.get(StockPositions.avgCostMilli) ?: 0L

            if (normSide == "BUY") {
                val maxHoldingShares = (totalShares * maxHoldingPctBps.toLong()) / 10_000L
                val existingOpenBuyQty = StockOrders.selectAll().where {
                    (StockOrders.uid eq uid) and
                        (StockOrders.symbol eq normSymbol) and
                        (StockOrders.side eq "BUY") and
                        (StockOrders.status inList listOf("OPEN", "PARTIAL"))
                }.sumOf { (it[StockOrders.qty] - it[StockOrders.filledQty]).coerceAtLeast(0L) }
                if (takerTotalShares + existingOpenBuyQty + qty > maxHoldingShares) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "holding_cap_exceeded",
                        "超出单人单股最大持仓上限（最多持有 $maxHoldingShares 股，含挂单）。",
                    )
                }
            } else {
                val sellable = (takerTotalShares - takerT1Locked - takerFrozenShares).coerceAtLeast(0L)
                if (sellable < qty) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "insufficient_sellable_shares",
                        "可卖股数不足（可卖 $sellable 股，T+1 锁仓 $takerT1Locked 股，挂单冻结 $takerFrozenShares 股）。",
                    )
                }
            }

            val refPriceForMinCheck = if (normType == "LIMIT") {
                effectiveLimitMilli
            } else if (normSide == "BUY") {
                restingOpposite.firstOrNull()?.limitPriceMilli?.coerceAtMost(makerAskMilli) ?: makerAskMilli
            } else {
                restingOpposite.firstOrNull()?.limitPriceMilli?.coerceAtLeast(makerBidMilli) ?: makerBidMilli
            }
            val estOrderNotional = safeRoundHalfUpMdcOrNull(qty, refPriceForMinCheck)
                ?: return@transactionWithDeadlockRetry StockOrderResult(false, "overflow", "订单预估金额超出上限，请减少股数。")
            if (estOrderNotional < minNotionalMdc) {
                return@transactionWithDeadlockRetry StockOrderResult(
                    false,
                    "below_min_notional",
                    "单笔最小成交额须不低于 $minNotionalMdc MDC（当前预估 $estOrderNotional MDC）。",
                )
            }

            // 限价买单预冻结含分拆舍入缓冲，撤单或全额成交时原数退还剩余冻结资金，确保绝对不欠账不漏钱。
            val initialMaxFreezeMdc = if (normSide == "BUY" && normType == "LIMIT") {
                val baseMaxNotional = roundHalfUpMdc(qty, effectiveLimitMilli)
                val splitBuffer = if (effectiveLimitMilli % 1000L == 0L) 0L else (qty + 1L) / 2L
                val maxFee = roundHalfUpFeeMdc(baseMaxNotional + splitBuffer, feeBps, minFeeMdc)
                val need = baseMaxNotional + splitBuffer + maxFee
                if (takerAvailMdc < need) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "insufficient_stock_cash",
                        "证券可用资金不足（限价冻结需 $need MDC，可用 $takerAvailMdc MDC）。",
                    )
                }
                need
            } else {
                0L
            }

            if (normSide == "BUY" && normType == "MARKET") {
                val minOneShareCost = roundHalfUpMdc(1L, refPriceForMinCheck) + minFeeMdc
                if (takerAvailMdc < minOneShareCost) {
                    return@transactionWithDeadlockRetry StockOrderResult(
                        false,
                        "insufficient_stock_cash",
                        "证券可用资金不足（可用 $takerAvailMdc MDC）。",
                    )
                }
            }

            var remainingQty = qty
            var cumFilledQty = 0L
            var cumFilledNotionalMdc = 0L
            var cumFeeChargedMdc = 0L
            var frozenBudgetLeft = initialMaxFreezeMdc
            if (initialMaxFreezeMdc > 0L) {
                takerAvailMdc -= initialMaxFreezeMdc
                takerFrozenMdc += initialMaxFreezeMdc
            }
            var lastExecPriceMilli = symRow[StockSymbols.lastPriceMilli]
            var dayHighMilli = symRow[StockSymbols.dayHighMilli]
            var dayLowMilli = symRow[StockSymbols.dayLowMilli]
            var dayVolume = symRow[StockSymbols.dayVolume]
            var dayTurnoverMdc = symRow[StockSymbols.dayTurnoverMdc]
            var insurancePoolAdd = 0L
            var burnedFeeAdd = 0L

            fun applyFillAccounting(fillQty: Long, execPriceMilli: Long, makerOrder: StockOrderRecord?): Boolean {
                val fillNotional = roundHalfUpMdc(fillQty, execPriceMilli)
                val newTakerCumNotional = cumFilledNotionalMdc + fillNotional
                val newTakerTargetFee = roundHalfUpFeeMdc(newTakerCumNotional, feeBps, minFeeMdc)
                var takerFeeThis = (newTakerTargetFee - cumFeeChargedMdc).coerceAtLeast(0L)

                if (normSide == "BUY") {
                    val totalDebit = fillNotional + takerFeeThis
                    if (normType == "LIMIT") {
                        if (frozenBudgetLeft < totalDebit) return false
                        frozenBudgetLeft -= totalDebit
                        takerFrozenMdc -= totalDebit
                    } else {
                        if (takerAvailMdc < totalDebit) return false
                        takerAvailMdc -= totalDebit
                    }
                    val prevTotalShares = takerTotalShares
                    val newTotalShares = prevTotalShares + fillQty
                    takerAvgCostMilli = if (newTotalShares > 0L) {
                        ((prevTotalShares * takerAvgCostMilli) + (fillQty * execPriceMilli)) / newTotalShares
                    } else {
                        0L
                    }
                    takerTotalShares = newTotalShares
                    takerT1Locked += fillQty
                    takerUnlockDay = tradingDay + 1
                } else {
                    if (takerFeeThis > fillNotional) takerFeeThis = fillNotional
                    takerTotalShares -= fillQty
                    takerAvailMdc += (fillNotional - takerFeeThis)
                }

                cumFilledQty += fillQty
                cumFilledNotionalMdc = newTakerCumNotional
                cumFeeChargedMdc += takerFeeThis

                var makerFeeThis = 0L
                if (makerOrder != null) {
                    val mNewCumNotional = makerOrder.filledNotionalMdc + fillNotional
                    val mTargetFee = roundHalfUpFeeMdc(mNewCumNotional, feeBps, minFeeMdc)
                    makerFeeThis = (mTargetFee - makerOrder.feeChargedMdc).coerceAtLeast(0L)
                    val mNewFilledQty = makerOrder.filledQty + fillQty
                    val mFullyFilled = mNewFilledQty >= makerOrder.qty
                    val mAccRow = StockAccounts.selectAll().where { StockAccounts.id eq makerOrder.uid }.first()
                    var mAvail = mAccRow[StockAccounts.availableMdc]
                    var mFrozen = mAccRow[StockAccounts.frozenMdc]
                    var mFeePaid = mAccRow[StockAccounts.totalFeesPaidMdc]

                    if (makerOrder.side == "BUY") {
                        val mDebit = (fillNotional + makerFeeThis).coerceAtMost(makerOrder.frozenRemainingMdc)
                        val mActualFee = (mDebit - fillNotional).coerceAtLeast(0L)
                        makerFeeThis = mActualFee
                        var mRemFreeze = makerOrder.frozenRemainingMdc - mDebit
                        mFrozen = (mFrozen - mDebit).coerceAtLeast(0L)
                        if (mFullyFilled && mRemFreeze > 0L) {
                            mAvail += mRemFreeze
                            mFrozen = (mFrozen - mRemFreeze).coerceAtLeast(0L)
                            mRemFreeze = 0L
                        }
                        mFeePaid += makerFeeThis
                        StockAccounts.update({ StockAccounts.id eq makerOrder.uid }) {
                            it[availableMdc] = mAvail
                            it[frozenMdc] = mFrozen
                            it[totalFeesPaidMdc] = mFeePaid
                            it[updatedAt] = ts
                        }
                        val mPos = StockPositions.selectAll().where {
                            (StockPositions.uid eq makerOrder.uid) and (StockPositions.symbol eq normSymbol)
                        }.firstOrNull()
                        val oldPosShares = mPos?.get(StockPositions.totalShares) ?: 0L
                        val oldT1 = mPos?.let {
                            if (tradingDay >= it[StockPositions.unlockDay]) 0L else it[StockPositions.t1LockedShares]
                        } ?: 0L
                        val oldAvg = mPos?.get(StockPositions.avgCostMilli) ?: 0L
                        val newPosShares = oldPosShares + fillQty
                        val newAvg = ((oldPosShares * oldAvg) + (fillQty * execPriceMilli)) / newPosShares
                        if (mPos == null) {
                            StockPositions.insert {
                                it[StockPositions.uid] = makerOrder.uid
                                it[StockPositions.symbol] = normSymbol
                                it[StockPositions.totalShares] = newPosShares
                                it[StockPositions.frozenShares] = 0L
                                it[StockPositions.t1LockedShares] = fillQty
                                it[StockPositions.unlockDay] = tradingDay + 1
                                it[StockPositions.avgCostMilli] = newAvg
                                it[StockPositions.updatedAt] = ts
                            }
                        } else {
                            StockPositions.update({ StockPositions.id eq mPos[StockPositions.id] }) {
                                it[StockPositions.totalShares] = newPosShares
                                it[StockPositions.t1LockedShares] = oldT1 + fillQty
                                it[StockPositions.unlockDay] = tradingDay + 1
                                it[StockPositions.avgCostMilli] = newAvg
                                it[StockPositions.updatedAt] = ts
                            }
                        }
                        StockOrders.update({ StockOrders.id eq makerOrder.id }) {
                            it[filledQty] = mNewFilledQty
                            it[filledNotionalMdc] = mNewCumNotional
                            it[feeChargedMdc] = makerOrder.feeChargedMdc + makerFeeThis
                            it[frozenRemainingMdc] = mRemFreeze
                            it[status] = if (mFullyFilled) "FILLED" else "PARTIAL"
                            it[updatedAt] = ts
                        }
                        StockAudits.insert {
                            it[action] = "BUY_FILL"
                            it[StockAudits.uid] = makerOrder.uid
                            it[StockAudits.symbol] = normSymbol
                            it[StockAudits.qty] = fillQty
                            it[priceMilli] = execPriceMilli
                            it[mdcDelta] = -(fillNotional + makerFeeThis)
                            it[feeMdc] = makerFeeThis
                            it[detail] = "orderId=${makerOrder.id},role=MAKER,gross=$fillNotional"
                            it[createdAt] = ts
                        }
                    } else {
                        if (makerFeeThis > fillNotional) makerFeeThis = fillNotional
                        mAvail += (fillNotional - makerFeeThis)
                        mFeePaid += makerFeeThis
                        StockAccounts.update({ StockAccounts.id eq makerOrder.uid }) {
                            it[availableMdc] = mAvail
                            it[totalFeesPaidMdc] = mFeePaid
                            it[updatedAt] = ts
                        }
                        val mPos = StockPositions.selectAll().where {
                            (StockPositions.uid eq makerOrder.uid) and (StockPositions.symbol eq normSymbol)
                        }.first()
                        StockPositions.update({ StockPositions.id eq mPos[StockPositions.id] }) {
                            it[StockPositions.totalShares] = (mPos[StockPositions.totalShares] - fillQty).coerceAtLeast(0L)
                            it[StockPositions.frozenShares] = (mPos[StockPositions.frozenShares] - fillQty).coerceAtLeast(0L)
                            it[StockPositions.updatedAt] = ts
                        }
                        StockOrders.update({ StockOrders.id eq makerOrder.id }) {
                            it[filledQty] = mNewFilledQty
                            it[filledNotionalMdc] = mNewCumNotional
                            it[feeChargedMdc] = makerOrder.feeChargedMdc + makerFeeThis
                            it[status] = if (mFullyFilled) "FILLED" else "PARTIAL"
                            it[updatedAt] = ts
                        }
                        StockAudits.insert {
                            it[action] = "SELL_FILL"
                            it[StockAudits.uid] = makerOrder.uid
                            it[StockAudits.symbol] = normSymbol
                            it[StockAudits.qty] = fillQty
                            it[priceMilli] = execPriceMilli
                            it[mdcDelta] = fillNotional - makerFeeThis
                            it[feeMdc] = makerFeeThis
                            it[detail] = "orderId=${makerOrder.id},role=MAKER"
                            it[createdAt] = ts
                        }
                    }
                } else {
                    if (normSide == "BUY") {
                        makerShares = (makerShares - fillQty).coerceAtLeast(0L)
                        makerNetSpent -= fillNotional
                    } else {
                        makerShares += fillQty
                        makerNetSpent += fillNotional
                    }
                }

                val totalFeeStep = takerFeeThis + makerFeeThis
                val toPool = totalFeeStep / 2L
                insurancePoolAdd += toPool
                burnedFeeAdd += (totalFeeStep - toPool)
                lastExecPriceMilli = execPriceMilli
                dayHighMilli = maxOf(dayHighMilli, execPriceMilli)
                dayLowMilli = minOf(dayLowMilli, execPriceMilli)
                dayVolume += fillQty
                dayTurnoverMdc += fillNotional
                return true
            }

            fun maxAffordableBuyQty(requestedQty: Long, execPriceMilli: Long): Long {
                if (requestedQty <= 0L) return 0L
                if (normSide != "BUY" || normType != "MARKET") return requestedQty
                var lo = 0L
                var hi = requestedQty
                while (lo < hi) {
                    val mid = (lo + hi + 1L) / 2L
                    val fn = roundHalfUpMdc(mid, execPriceMilli)
                    val tf = (roundHalfUpFeeMdc(cumFilledNotionalMdc + fn, feeBps, minFeeMdc) - cumFeeChargedMdc).coerceAtLeast(0L)
                    if (takerAvailMdc >= fn + tf) lo = mid else hi = mid - 1L
                }
                return lo
            }

            val immediateOnlyLimit = !allowPlayerOrderBookMatching && normType == "LIMIT"
            // 第一阶段：仅在允许玩家间撮合时遍历对手盘挂单；关闭时 restingOpposite 为空，不会撮合任何玩家挂单。
            for (opp in restingOpposite) {
                if (remainingQty <= 0L) break
                if (normSide == "BUY" && opp.limitPriceMilli > makerAskMilli && makerShares > 0L) {
                    val makerFill = maxAffordableBuyQty(minOf(remainingQty, makerShares), makerAskMilli)
                    if (makerFill > 0L && applyFillAccounting(makerFill, makerAskMilli, null)) {
                        remainingQty -= makerFill
                    }
                }
                if (normSide == "SELL" && opp.limitPriceMilli < makerBidMilli && makerDailyCapMdc - makerNetSpent > 0L) {
                    val maxByCap = ((makerDailyCapMdc - makerNetSpent) * 1000L) / makerBidMilli.coerceAtLeast(1L)
                    val makerFill = minOf(remainingQty, maxByCap)
                    if (makerFill > 0L && applyFillAccounting(makerFill, makerBidMilli, null)) {
                        remainingQty -= makerFill
                    }
                }
                if (remainingQty <= 0L) break
                val canFill = minOf(remainingQty, opp.remainingQty)
                val actualFill = maxAffordableBuyQty(canFill, opp.limitPriceMilli)
                if (actualFill <= 0L) break
                if (!applyFillAccounting(actualFill, opp.limitPriceMilli, opp)) break
                remainingQty -= actualFill
            }

            // 第二阶段：剩余数量若满足做市商报价，则由系统做市商兜底成交
            if (remainingQty > 0L) {
                if (normSide == "BUY" && makerShares > 0L && effectiveLimitMilli >= makerAskMilli) {
                    val makerFill = maxAffordableBuyQty(minOf(remainingQty, makerShares), makerAskMilli)
                    if (makerFill > 0L && applyFillAccounting(makerFill, makerAskMilli, null)) {
                        remainingQty -= makerFill
                    }
                } else if (normSide == "SELL" && effectiveLimitMilli <= makerBidMilli) {
                    val budgetLeft = (makerDailyCapMdc - makerNetSpent).coerceAtLeast(0L)
                    val maxByCap = if (budgetLeft > 0L) (budgetLeft * 1000L) / makerBidMilli.coerceAtLeast(1L) else 0L
                    val makerFill = minOf(remainingQty, maxByCap)
                    if (makerFill > 0L && applyFillAccounting(makerFill, makerBidMilli, null)) {
                        remainingQty -= makerFill
                    }
                }
            }

            if (cumFilledQty == 0L && normType == "MARKET") {
                return@transactionWithDeadlockRetry StockOrderResult(
                    false,
                    "no_liquidity_or_balance",
                    "当前无匹配流动性或可用资金不足，市价单未成交。",
                )
            }
            if (cumFilledQty == 0L && immediateOnlyLimit) {
                return@transactionWithDeadlockRetry StockOrderResult(
                    false,
                    "player_matching_disabled",
                    "当前已关闭玩家间限价挂单撮合，仅支持按系统基准报价即时成交",
                )
            }

            // 第三阶段：处理挂单或结算多余冻结资金
            val finalStatus: String
            var finalFreezeHeld = 0L
            var cancelledRemainingQty = 0L
            if (remainingQty > 0L && normType == "LIMIT" && allowPlayerOrderBookMatching) {
                finalStatus = if (cumFilledQty > 0L) "PARTIAL" else "OPEN"
                if (normSide == "BUY") {
                    val remNotional = roundHalfUpMdc(remainingQty, effectiveLimitMilli)
                    val remBuffer = if (effectiveLimitMilli % 1000L == 0L) 0L else (remainingQty + 1L) / 2L
                    val targetTotalFee = roundHalfUpFeeMdc(cumFilledNotionalMdc + remNotional + remBuffer, feeBps, minFeeMdc)
                    val neededRemFreeze = remNotional + remBuffer + (targetTotalFee - cumFeeChargedMdc).coerceAtLeast(0L)
                    if (frozenBudgetLeft > neededRemFreeze) {
                        val refund = frozenBudgetLeft - neededRemFreeze
                        takerAvailMdc += refund
                        takerFrozenMdc = (takerFrozenMdc - refund).coerceAtLeast(0L)
                        frozenBudgetLeft = neededRemFreeze
                    }
                    finalFreezeHeld = frozenBudgetLeft
                } else {
                    takerFrozenShares += remainingQty
                }
            } else {
                finalStatus = if (cumFilledQty > 0L) "FILLED" else "CANCELLED"
                if (frozenBudgetLeft > 0L) {
                    takerAvailMdc += frozenBudgetLeft
                    takerFrozenMdc = (takerFrozenMdc - frozenBudgetLeft).coerceAtLeast(0L)
                    frozenBudgetLeft = 0L
                }
                if (immediateOnlyLimit) {
                    // 关闭玩家间撮合时，限价单未成交部分直接取消，不进入玩家限价挂单簿。
                    cancelledRemainingQty = remainingQty
                    remainingQty = 0L
                } else {
                    remainingQty = if (normType == "MARKET") 0L else remainingQty
                }
            }

            val insertedOrderId = StockOrders.insertAndGetId {
                it[StockOrders.uid] = uid
                it[StockOrders.playerName] = cleanName
                it[StockOrders.symbol] = normSymbol
                it[StockOrders.side] = normSide
                it[StockOrders.orderType] = normType
                it[StockOrders.limitPriceMilli] = effectiveLimitMilli
                it[StockOrders.qty] = if (normType == "MARKET" || immediateOnlyLimit) cumFilledQty else qty
                it[StockOrders.filledQty] = cumFilledQty
                it[StockOrders.filledNotionalMdc] = cumFilledNotionalMdc
                it[StockOrders.feeChargedMdc] = cumFeeChargedMdc
                it[StockOrders.frozenRemainingMdc] = finalFreezeHeld
                it[StockOrders.status] = finalStatus
                it[StockOrders.tradingDay] = tradingDay
                it[StockOrders.clientReqId] = cleanReqId
                it[StockOrders.createdAt] = ts
                it[StockOrders.updatedAt] = ts
            }.value

            StockAccounts.update({ StockAccounts.id eq uid }) {
                it[availableMdc] = takerAvailMdc
                it[frozenMdc] = takerFrozenMdc
                with(SqlExpressionBuilder) {
                    it.update(totalFeesPaidMdc, totalFeesPaidMdc + cumFeeChargedMdc)
                }
                it[updatedAt] = ts
            }

            if (takerPosRow == null && takerTotalShares > 0L) {
                StockPositions.insert {
                    it[StockPositions.uid] = uid
                    it[StockPositions.symbol] = normSymbol
                    it[StockPositions.totalShares] = takerTotalShares
                    it[StockPositions.frozenShares] = takerFrozenShares
                    it[StockPositions.t1LockedShares] = takerT1Locked
                    it[StockPositions.unlockDay] = takerUnlockDay
                    it[StockPositions.avgCostMilli] = takerAvgCostMilli
                    it[StockPositions.updatedAt] = ts
                }
            } else if (takerPosRow != null) {
                StockPositions.update({ StockPositions.id eq takerPosRow[StockPositions.id] }) {
                    it[StockPositions.totalShares] = takerTotalShares
                    it[StockPositions.frozenShares] = takerFrozenShares
                    it[StockPositions.t1LockedShares] = takerT1Locked
                    it[StockPositions.unlockDay] = takerUnlockDay
                    it[StockPositions.avgCostMilli] = takerAvgCostMilli
                    it[StockPositions.updatedAt] = ts
                }
            }

            if (cumFilledQty > 0L) {
                StockSymbols.update({ StockSymbols.id eq normSymbol }) {
                    it[StockSymbols.makerShares] = makerShares
                    it[StockSymbols.lastPriceMilli] = lastExecPriceMilli
                    it[StockSymbols.dayHighMilli] = dayHighMilli
                    it[StockSymbols.dayLowMilli] = dayLowMilli
                    it[StockSymbols.dayVolume] = dayVolume
                    it[StockSymbols.dayTurnoverMdc] = dayTurnoverMdc
                    it[StockSymbols.updatedAt] = ts
                }
                StockMarketState.update({ StockMarketState.id eq "global" }) {
                    it[makerDailyNetSpentMdc] = makerNetSpent
                    with(SqlExpressionBuilder) {
                        it.update(insurancePoolMdc, insurancePoolMdc + insurancePoolAdd)
                        it.update(burnedFeeMdc, burnedFeeMdc + burnedFeeAdd)
                    }
                    it[updatedAt] = ts
                }
                upsertStockBarInTx(
                    symbol = normSymbol,
                    tradingDay = tradingDay,
                    openMilli = symRow[StockSymbols.dayOpenMilli],
                    highMilli = dayHighMilli,
                    lowMilli = dayLowMilli,
                    closeMilli = lastExecPriceMilli,
                    volume = dayVolume,
                    turnoverMdc = dayTurnoverMdc,
                    ts = ts,
                )
                recomputeCompositeIndexInTx(tradingDay, ts)
                StockAudits.insert {
                    it[action] = if (normSide == "BUY") "BUY_FILL" else "SELL_FILL"
                    it[StockAudits.uid] = uid
                    it[StockAudits.symbol] = normSymbol
                    it[StockAudits.qty] = cumFilledQty
                    it[priceMilli] = lastExecPriceMilli
                    it[mdcDelta] = if (normSide == "BUY") -(cumFilledNotionalMdc + cumFeeChargedMdc) else (cumFilledNotionalMdc - cumFeeChargedMdc)
                    it[feeMdc] = cumFeeChargedMdc
                    it[detail] = "orderId=$insertedOrderId,role=TAKER,type=$normType,gross=$cumFilledNotionalMdc"
                    it[createdAt] = ts
                }
            }
            if (washSkippedCount > 0) {
                StockAudits.insert {
                    it[action] = "WASH_SKIP"
                    it[StockAudits.uid] = uid
                    it[StockAudits.symbol] = normSymbol
                    it[StockAudits.qty] = washSkippedCount.toLong()
                    it[priceMilli] = lastExecPriceMilli
                    it[mdcDelta] = 0L
                    it[feeMdc] = 0L
                    it[detail] = "orderId=$insertedOrderId,sameIp24hSkipped=$washSkippedCount"
                    it[createdAt] = ts
                }
            }
            val sweepNotices = emptyList<StockLiquidationNotice>()

            val hitLimitState = when {
                cumFilledQty > 0L && lastExecPriceMilli >= limitUpMilli -> "UP"
                cumFilledQty > 0L && lastExecPriceMilli <= limitDownMilli -> "DOWN"
                else -> null
            }
            val avgExecMilli = if (cumFilledQty > 0L) (cumFilledNotionalMdc * 1000L) / cumFilledQty else 0L
            val summaryMsg = buildString {
                if (cumFilledQty > 0L) {
                    append("${if (normSide == "BUY") "买入" else "卖出"}成交 $cumFilledQty 股 $normSymbol")
                    append("（成交额 $cumFilledNotionalMdc MDC，手续费 $cumFeeChargedMdc MDC）")
                }
                if (remainingQty > 0L && normType == "LIMIT") {
                    if (isNotEmpty()) append("；")
                    append("剩余 $remainingQty 股已挂限价单 #$insertedOrderId")
                }
                if (cancelledRemainingQty > 0L) {
                    if (isNotEmpty()) append("；")
                    append("未成交 $cancelledRemainingQty 股已自动取消（当前已关闭玩家间限价挂单撮合）")
                }
                if (washSkippedCount > 0) {
                    if (isNotEmpty()) append("；")
                    append("已跳过 $washSkippedCount 笔同IP风控挂单")
                }
            }
            StockOrderResult(
                success = true,
                code = "ok",
                message = summaryMsg,
                orderId = insertedOrderId,
                filledQty = cumFilledQty,
                remainingQty = if (normType == "LIMIT") remainingQty else 0L,
                totalNotionalMdc = cumFilledNotionalMdc,
                totalFeeMdc = cumFeeChargedMdc,
                avgFillPriceMilli = avgExecMilli,
                bigTradeSymbol = normSymbol.takeIf { cumFilledNotionalMdc >= bigTradeMdcThreshold },
                hitLimitState = hitLimitState,
                washSkippedCount = washSkippedCount,
                liquidatedCount = sweepNotices.size,
                liquidatedNotices = sweepNotices,
            )
        }
    }

    fun cancelStockOrder(uid: String, orderId: Int): StockTransferResult {
        if (!isPersistentAccountUid(uid)) {
            return StockTransferResult(false, "guest", "请先登录正式账号。")
        }
        return transactionWithDeadlockRetry {
            val ts = lockGlobalStockMarketInTx()
            lockStockSubjectsSortedInTx(uid, ts = ts)
            val orderRow = StockOrders.selectAll().where {
                (StockOrders.id eq orderId) and (StockOrders.uid eq uid)
            }.firstOrNull() ?: return@transactionWithDeadlockRetry StockTransferResult(false, "not_found", "未找到该挂单。")
            val status = orderRow[StockOrders.status]
            if (status !in setOf("OPEN", "PARTIAL")) {
                return@transactionWithDeadlockRetry StockTransferResult(false, "already_closed", "该订单已完结或已撤销。")
            }
            val side = orderRow[StockOrders.side]
            val symbol = orderRow[StockOrders.symbol]
            val remQty = (orderRow[StockOrders.qty] - orderRow[StockOrders.filledQty]).coerceAtLeast(0L)
            val remFrozenCash = orderRow[StockOrders.frozenRemainingMdc]

            val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
            var avail = acc[StockAccounts.availableMdc]
            var frozen = acc[StockAccounts.frozenMdc]
            if (side == "BUY" && remFrozenCash > 0L) {
                avail += remFrozenCash
                frozen = (frozen - remFrozenCash).coerceAtLeast(0L)
                StockAccounts.update({ StockAccounts.id eq uid }) {
                    it[availableMdc] = avail
                    it[frozenMdc] = frozen
                    it[updatedAt] = ts
                }
            } else if (side == "SELL" && remQty > 0L) {
                val pos = StockPositions.selectAll().where {
                    (StockPositions.uid eq uid) and (StockPositions.symbol eq symbol)
                }.firstOrNull()
                if (pos != null) {
                    StockPositions.update({ StockPositions.id eq pos[StockPositions.id] }) {
                        it[frozenShares] = (pos[StockPositions.frozenShares] - remQty).coerceAtLeast(0L)
                        it[updatedAt] = ts
                    }
                }
            }

            StockOrders.update({ StockOrders.id eq orderId }) {
                it[StockOrders.status] = "CANCELLED"
                it[StockOrders.frozenRemainingMdc] = 0L
                it[StockOrders.updatedAt] = ts
            }
            StockAudits.insert {
                it[action] = "ORDER_CANCEL"
                it[StockAudits.uid] = uid
                it[StockAudits.symbol] = symbol
                it[qty] = remQty
                it[priceMilli] = orderRow[StockOrders.limitPriceMilli]
                it[mdcDelta] = remFrozenCash
                it[feeMdc] = 0L
                it[detail] = "orderId=$orderId,side=$side"
                it[createdAt] = ts
            }
            StockTransferResult(
                success = true,
                code = "ok",
                message = "已撤销挂单 #$orderId（退还资金 $remFrozenCash MDC / 解冻股份 $remQty 股）。",
                stockAvailableAfter = avail,
            )
        }
    }

    fun accumulateStockRoundMillis(addMillis: Long): Long = transaction {
        if (addMillis <= 0L) {
            return@transaction StockMarketState.selectAll().where { StockMarketState.id eq "global" }
                .firstOrNull()?.get(StockMarketState.activeRoundMillis) ?: 0L
        }
        val ts = now()
        StockMarketState.insertIgnore { it[id] = "global" }
        StockMarketState.update({ StockMarketState.id eq "global" }) {
            with(SqlExpressionBuilder) {
                it.update(activeRoundMillis, activeRoundMillis + addMillis)
            }
            it[updatedAt] = ts
        }
        StockMarketState.selectAll().where { StockMarketState.id eq "global" }
            .first()[StockMarketState.activeRoundMillis]
    }

    private fun settleMarginRowInTx(
        row: ResultRow,
        markPriceMilli: Long,
        targetStatus: String,
        closedReason: String,
        marginFeeBps: Int,
        minFeeMdc: Long,
        maxDailyMarginProfitMdc: Long = 1_500L,
        ts: Instant,
    ): StockMarginResult {
        val posId = row[StockMarginPositions.id].value
        val uid = row[StockMarginPositions.uid]
        val sym = row[StockMarginPositions.symbol]
        val side = row[StockMarginPositions.side]
        val lev = row[StockMarginPositions.leverage]
        val margin = row[StockMarginPositions.marginMdc]
        val notional = row[StockMarginPositions.notionalMdc]
        val entryMilli = row[StockMarginPositions.entryPriceMilli]
        val maintPct = row[StockMarginPositions.maintPct]

        val rawPnlBd = computeRawMarginPnlBd(side, notional, entryMilli, markPriceMilli)
        val equityBd = BigDecimal.valueOf(margin).add(rawPnlBd)
        val maintBd = BigDecimal.valueOf(margin)
            .multiply(BigDecimal.valueOf(maintPct.toLong()))
            .divide(BigDecimal.valueOf(100L), 6, RoundingMode.HALF_UP)

        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.first()
        val poolBefore = stateRow[StockMarketState.insurancePoolMdc].coerceAtLeast(0L)

        if (equityBd <= maintBd) {
            StockMarginPositions.update({ StockMarginPositions.id eq posId }) {
                it[StockMarginPositions.status] = "LIQUIDATED"
                it[closePriceMilli] = markPriceMilli
                it[realizedPnlMdc] = -margin
                it[settlePayoutMdc] = 0L
                it[StockMarginPositions.closedReason] = closedReason
                it[closedAt] = ts
            }
            StockMarketState.update({ StockMarketState.id eq "global" }) {
                it[insurancePoolMdc] = poolBefore + margin
                it[updatedAt] = ts
            }
            StockAudits.insert {
                it[action] = "MARGIN_LIQ"
                it[StockAudits.uid] = uid
                it[StockAudits.symbol] = sym
                it[qty] = lev.toLong()
                it[priceMilli] = markPriceMilli
                it[mdcDelta] = -margin
                it[feeMdc] = 0L
                it[detail] = "posId=$posId,$side,${lev}x,margin=$margin,zeroNegBal"
                it[createdAt] = ts
            }
            return StockMarginResult(
                success = true,
                code = "liquidated",
                message = "$sym ${lev}x 仓位已触发强平爆仓，保证金 $margin MDC 已划入风险池（零穿仓）。",
                positionId = posId,
                marginMdc = margin,
                notionalMdc = notional,
                payoutMdc = 0L,
                realizedPnlMdc = -margin,
            )
        }

        val todayKey = shanghaiDateString(ts)
        val accRow = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
        val prevProfitDay = accRow[StockAccounts.marginProfitDayKey]
        val usedProfitToday = if (prevProfitDay == todayKey) {
            accRow[StockAccounts.dailyMarginNetProfitMdc].coerceAtLeast(0L)
        } else {
            0L
        }
        val remainingDailyCap = if (maxDailyMarginProfitMdc > 0L) {
            (maxDailyMarginProfitMdc - usedProfitToday).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val rawPnlInt = rawPnlBd.setScale(0, RoundingMode.HALF_UP).longValueExact()
        val poolOrDailyCap = minOf(poolBefore, remainingDailyCap)
        val effectivePnl = if (rawPnlInt > 0L) minOf(rawPnlInt, poolOrDailyCap) else rawPnlInt
        val adlCapped = rawPnlInt > 0L && rawPnlInt > poolBefore && poolBefore <= remainingDailyCap
        val dailyProfitCapped = rawPnlInt > 0L && !adlCapped && rawPnlInt > remainingDailyCap
        val grossEquity = (margin + effectivePnl).coerceAtLeast(0L)
        val maxFeeCap = maxOf(minFeeMdc, (margin * 20L) / 100L)
        val rawCloseFee = roundHalfUpFeeMdc(notional, marginFeeBps, minFeeMdc).coerceAtMost(maxFeeCap)
        val actualCloseFee = rawCloseFee.coerceAtMost(grossEquity)
        val payout = (grossEquity - actualCloseFee).coerceAtLeast(0L)
        val feeBurned = actualCloseFee / 2L
        val poolAfter = (poolBefore + margin - payout - feeBurned).coerceAtLeast(0L)
        val netPnl = payout - margin
        val newUsedProfitToday = if (netPnl > 0L) usedProfitToday + netPnl else usedProfitToday

        StockMarginPositions.update({ StockMarginPositions.id eq posId }) {
            it[StockMarginPositions.status] = targetStatus
            it[closePriceMilli] = markPriceMilli
            it[realizedPnlMdc] = netPnl
            it[settlePayoutMdc] = payout
            it[StockMarginPositions.closedReason] = when {
                adlCapped -> "$closedReason:ADL"
                dailyProfitCapped -> "$closedReason:DAILY_CAP"
                else -> closedReason
            }
            it[closedAt] = ts
        }
        StockAccounts.update({ StockAccounts.id eq uid }) {
            with(SqlExpressionBuilder) {
                it.update(availableMdc, availableMdc + payout)
                it.update(totalFeesPaidMdc, totalFeesPaidMdc + actualCloseFee)
            }
            it[marginProfitDayKey] = todayKey
            it[dailyMarginNetProfitMdc] = newUsedProfitToday
            it[updatedAt] = ts
        }
        StockMarketState.update({ StockMarketState.id eq "global" }) {
            it[insurancePoolMdc] = poolAfter
            with(SqlExpressionBuilder) {
                it.update(burnedFeeMdc, burnedFeeMdc + feeBurned)
            }
            it[updatedAt] = ts
        }
        StockAudits.insert {
            it[action] = if (targetStatus == "DAY_SETTLED") "MARGIN_DAY" else "MARGIN_CLOSE"
            it[StockAudits.uid] = uid
            it[StockAudits.symbol] = sym
            it[qty] = lev.toLong()
            it[priceMilli] = markPriceMilli
            it[mdcDelta] = payout
            it[feeMdc] = actualCloseFee
            it[detail] = "posId=$posId,netPnl=$netPnl,adl=$adlCapped,dailyCap=$dailyProfitCapped"
            it[createdAt] = ts
        }
        val capTag = when {
            adlCapped -> "（触发保险池ADL封顶赔付）"
            dailyProfitCapped -> "（已触及单日风险池净盈利上限 $maxDailyMarginProfitMdc MDC）"
            else -> ""
        }
        return StockMarginResult(
            success = true,
            code = "ok",
            message = "$sym ${lev}x 已平仓$capTag：返还 $payout MDC（净盈亏 ${if (netPnl >= 0) "+$netPnl" else "$netPnl"} MDC，平仓费 $actualCloseFee MDC）。",
            positionId = posId,
            marginMdc = margin,
            notionalMdc = notional,
            feeMdc = actualCloseFee,
            payoutMdc = payout,
            realizedPnlMdc = netPnl,
            adlCapped = adlCapped || dailyProfitCapped,
        )
    }

    private fun runStockMarginLiquidationSweepInTx(
        targetSymbols: Set<String>? = null,
        autoCloseAboveLev10: Boolean = false,
        marginFeeBps: Int = 2,
        minFeeMdc: Long = 1L,
        maxDailyMarginProfitMdc: Long = 1_500L,
        ts: Instant = now(),
    ): Pair<Int, List<StockLiquidationNotice>> {
        val openRows = StockMarginPositions.selectAll().where {
            val base = (StockMarginPositions.status eq "OPEN")
            if (targetSymbols != null && targetSymbols.isNotEmpty()) {
                base and (StockMarginPositions.symbol inList targetSymbols.toList())
            } else {
                base
            }
        }.orderBy(StockMarginPositions.id to SortOrder.ASC).toList()
        if (openRows.isEmpty()) return 0 to emptyList()

        val symsNeeded = openRows.map { it[StockMarginPositions.symbol] }.distinct()
        val markMap = StockSymbols.selectAll().where { StockSymbols.id inList symsNeeded }
            .associate {
                it[StockSymbols.id].value to computeStockMarkPriceMilli(
                    it[StockSymbols.anchorPriceMilli],
                )
            }

        var autoClosedCount = 0
        val liqNotices = mutableListOf<StockLiquidationNotice>()
        openRows.forEach { row ->
            val sym = row[StockMarginPositions.symbol]
            val mark = markMap[sym] ?: row[StockMarginPositions.entryPriceMilli]
            val rawPnlBd = computeRawMarginPnlBd(
                row[StockMarginPositions.side],
                row[StockMarginPositions.notionalMdc],
                row[StockMarginPositions.entryPriceMilli],
                mark,
            )
            val margin = row[StockMarginPositions.marginMdc]
            val equityBd = BigDecimal.valueOf(margin).add(rawPnlBd)
            val maintBd = BigDecimal.valueOf(margin)
                .multiply(BigDecimal.valueOf(row[StockMarginPositions.maintPct].toLong()))
                .divide(BigDecimal.valueOf(100L), 6, RoundingMode.HALF_UP)
            val shouldLiq = equityBd <= maintBd
            val lev = row[StockMarginPositions.leverage]
            if (shouldLiq) {
                val r = settleMarginRowInTx(
                    row = row,
                    markPriceMilli = mark,
                    targetStatus = "LIQUIDATED",
                    closedReason = "SWEEP_LIQUIDATION",
                    marginFeeBps = marginFeeBps,
                    minFeeMdc = minFeeMdc,
                    maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
                    ts = ts,
                )
                if (r.code == "liquidated") {
                    liqNotices += StockLiquidationNotice(
                        uid = row[StockMarginPositions.uid],
                        summary = "$sym ${row[StockMarginPositions.side]} ${lev}x (保证金 ${margin} MDC)",
                    )
                }
            } else if (autoCloseAboveLev10 && lev > 10) {
                settleMarginRowInTx(
                    row = row,
                    markPriceMilli = mark,
                    targetStatus = "DAY_SETTLED",
                    closedReason = "DAY_ROLLOVER_AUTO",
                    marginFeeBps = marginFeeBps,
                    minFeeMdc = minFeeMdc,
                    maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
                    ts = ts,
                )
                autoClosedCount++
            }
        }
        return autoClosedCount to liqNotices
    }

    fun runStockMarginLiquidationSweep(
        targetSymbols: Set<String>? = null,
        marginFeeBps: Int = 2,
        minFeeMdc: Long = 1L,
        maxDailyMarginProfitMdc: Long = 1_500L,
    ): List<StockLiquidationNotice> = transactionWithDeadlockRetry {
        val open = (StockMarginPositions.status eq "OPEN").let { base ->
            if (targetSymbols.isNullOrEmpty()) base else base and (StockMarginPositions.symbol inList targetSymbols)
        }
        // Do not take a write lock or create a daily quote baseline for an empty sweep.
        if (StockMarginPositions.select(StockMarginPositions.id).where { open }.limit(1).empty()) {
            return@transactionWithDeadlockRetry emptyList()
        }
        val ts = lockGlobalStockMarketInTx()
        val openUids = StockMarginPositions.select(StockMarginPositions.uid).withDistinct().where { open }
            .map { it[StockMarginPositions.uid] }
        if (openUids.isEmpty()) return@transactionWithDeadlockRetry emptyList()
        lockStockSubjectsSortedInTx(*openUids.toTypedArray(), ts = ts)
        runStockMarginLiquidationSweepInTx(
            targetSymbols = targetSymbols,
            autoCloseAboveLev10 = false,
            marginFeeBps = marginFeeBps,
            minFeeMdc = minFeeMdc,
            maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
            ts = ts,
        ).second
    }

    fun openStockMarginPosition(
        uid: String,
        symbol: String,
        side: String,
        leverage: Int,
        marginMdc: Long,
        marginFeeBps: Int = 2,
        minFeeMdc: Long = 1L,
        maxSymbolNotionalMdc: Long = 50_000L,
        minMarginMdc: Long = 10L,
        maxOpenPositions: Int = 10,
        clientIp: String = "",
    ): StockMarginResult {
        if (!isPersistentAccountUid(uid)) {
            return StockMarginResult(false, "guest", "请先注册并登录正式账号。")
        }
        val normSym = symbol.trim().uppercase()
        val normSide = side.trim().uppercase()
        if (normSide !in setOf("LONG", "SHORT")) {
            return StockMarginResult(false, "invalid_side", "杠杆方向须为 LONG（做多）或 SHORT（做空）。")
        }
        val tier = resolveStockMarginTier(leverage)
            ?: return StockMarginResult(false, "invalid_leverage", "杠杆倍率须处于 1x ~ 1000x 之间。")
        if (marginMdc < minMarginMdc) {
            return StockMarginResult(false, "min_margin", "单笔开仓保证金至少为 $minMarginMdc MDC。")
        }
        if (marginMdc > tier.maxMarginMdc) {
            return StockMarginResult(
                false,
                "tier_margin_cap",
                "${tier.minLeverage}-${tier.maxLeverage}x 档位单股最大保证金上限为 ${tier.maxMarginMdc} MDC（含同档位已有仓位）。",
            )
        }
        val notionalMdc = runCatching { Math.multiplyExact(marginMdc, leverage.toLong()) }.getOrNull()
            ?: return StockMarginResult(false, "notional_cap", "开仓名义价值超出系统数值上限。")
        if (notionalMdc > maxSymbolNotionalMdc) {
            return StockMarginResult(false, "notional_cap", "单股开仓名义价值上限为 $maxSymbolNotionalMdc MDC。")
        }

        return transactionWithDeadlockRetry {
            val ts = lockGlobalStockMarketInTx()
            val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
                ?: return@transactionWithDeadlockRetry StockMarginResult(false, "not_initialized", "股票市场尚未初始化。")
            val tradingDay = stateRow[StockMarketState.tradingDay]
            val symRow = StockSymbols.selectAll().where { StockSymbols.id eq normSym }.firstOrNull()
                ?: return@transactionWithDeadlockRetry StockMarginResult(false, "unknown_symbol", "未知股票代码：$normSym")
            if (symRow[StockSymbols.isIndex] || symRow[StockSymbols.status] != "ACTIVE") {
                return@transactionWithDeadlockRetry StockMarginResult(false, "not_tradable", "${symRow[StockSymbols.name]} 不支持杠杆交易。")
            }
            if (symRow[StockSymbols.ipoListedDay] > 0 && symRow[StockSymbols.ipoListedDay] == tradingDay) {
                return@transactionWithDeadlockRetry StockMarginResult(false, "ipo_day1_forbidden", "$normSym 今日为 IPO 上市首日，禁止开杠杆及做空。")
            }

            lockStockSubjectsSortedInTx(uid, ts = ts)
            updateStockAccountIpInTx(uid, clientIp, ts)

            val allOpen = StockMarginPositions.selectAll().where {
                (StockMarginPositions.uid eq uid) and (StockMarginPositions.status eq "OPEN")
            }.toList()
            if (allOpen.size >= maxOpenPositions) {
                return@transactionWithDeadlockRetry StockMarginResult(false, "max_positions", "最多同时持有 $maxOpenPositions 笔杠杆仓位。")
            }
            val symOpen = allOpen.filter { it[StockMarginPositions.symbol] == normSym }
            val sameTierMargin = symOpen.filter { it[StockMarginPositions.leverage] in tier.minLeverage..tier.maxLeverage }
                .sumOf { it[StockMarginPositions.marginMdc] }
            if (sameTierMargin + marginMdc > tier.maxMarginMdc) {
                return@transactionWithDeadlockRetry StockMarginResult(
                    false,
                    "tier_margin_cap",
                    "$normSym 在 ${tier.minLeverage}-${tier.maxLeverage}x 档位累计保证金已达 $sameTierMargin/${tier.maxMarginMdc} MDC。",
                )
            }
            val curSymNotional = symOpen.sumOf { it[StockMarginPositions.notionalMdc] }
            if (curSymNotional + notionalMdc > maxSymbolNotionalMdc) {
                return@transactionWithDeadlockRetry StockMarginResult(
                    false,
                    "notional_cap",
                    "$normSym 累计杠杆名义价值（当前 $curSymNotional + $notionalMdc）超出上限 $maxSymbolNotionalMdc MDC。",
                )
            }

            val maxFeeCap = maxOf(minFeeMdc, (marginMdc * 20L) / 100L)
            val openFee = roundHalfUpFeeMdc(notionalMdc, marginFeeBps, minFeeMdc).coerceAtMost(maxFeeCap)
            val totalDebit = marginMdc + openFee

            val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
            val curAvail = acc[StockAccounts.availableMdc]
            if (curAvail < totalDebit) {
                return@transactionWithDeadlockRetry StockMarginResult(
                    false,
                    "insufficient_stock_cash",
                    "证券可用资金不足（需保证金 $marginMdc + 手续费 $openFee = $totalDebit MDC，可用 $curAvail MDC）。",
                )
            }

            val entryMark = computeStockMarkPriceMilli(
                symRow[StockSymbols.anchorPriceMilli],
            )
            val feeBurn = openFee / 2L
            val feeToPool = openFee - feeBurn

            StockAccounts.update({ StockAccounts.id eq uid }) {
                it[availableMdc] = curAvail - totalDebit
                with(SqlExpressionBuilder) {
                    it.update(totalFeesPaidMdc, totalFeesPaidMdc + openFee)
                }
                it[updatedAt] = ts
            }
            StockMarketState.update({ StockMarketState.id eq "global" }) {
                with(SqlExpressionBuilder) {
                    it.update(insurancePoolMdc, insurancePoolMdc + feeToPool)
                    it.update(burnedFeeMdc, burnedFeeMdc + feeBurn)
                }
                it[updatedAt] = ts
            }
            val posId = StockMarginPositions.insertAndGetId {
                it[StockMarginPositions.uid] = uid
                it[StockMarginPositions.symbol] = normSym
                it[StockMarginPositions.side] = normSide
                it[StockMarginPositions.leverage] = leverage
                it[StockMarginPositions.marginMdc] = marginMdc
                it[StockMarginPositions.notionalMdc] = notionalMdc
                it[StockMarginPositions.entryPriceMilli] = entryMark
                it[StockMarginPositions.openedDay] = tradingDay
                it[StockMarginPositions.maintPct] = tier.maintPct
                it[StockMarginPositions.status] = "OPEN"
                it[StockMarginPositions.createdAt] = ts
            }.value
            StockAudits.insert {
                it[action] = "MARGIN_OPEN"
                it[StockAudits.uid] = uid
                it[StockAudits.symbol] = normSym
                it[qty] = leverage.toLong()
                it[priceMilli] = entryMark
                it[mdcDelta] = -totalDebit
                it[feeMdc] = openFee
                it[detail] = "posId=$posId,$normSide,${leverage}x,margin=$marginMdc,notional=$notionalMdc"
                it[createdAt] = ts
            }
            val sideLabel = if (normSide == "LONG") "做多" else "做空"
            StockMarginResult(
                success = true,
                code = "ok",
                message = "已开立 #$posId $normSym ${leverage}x $sideLabel 逐仓仓位：保证金 $marginMdc MDC，名义价值 $notionalMdc MDC，手续费 $openFee MDC。",
                positionId = posId,
                marginMdc = marginMdc,
                notionalMdc = notionalMdc,
                feeMdc = openFee,
            )
        }
    }

    fun closeStockMarginPosition(
        uid: String,
        positionId: Int,
        marginFeeBps: Int = 2,
        minFeeMdc: Long = 1L,
        minHoldMillis: Long = 120_000L,
        maxDailyMarginProfitMdc: Long = 1_500L,
    ): StockMarginResult {
        if (!isPersistentAccountUid(uid)) {
            return StockMarginResult(false, "guest", "请先注册并登录正式账号。")
        }
        return transactionWithDeadlockRetry {
            val ts = lockGlobalStockMarketInTx()
            lockStockSubjectsSortedInTx(uid, ts = ts)
            val row = StockMarginPositions.selectAll().where {
                (StockMarginPositions.id eq positionId) and (StockMarginPositions.uid eq uid)
            }.firstOrNull() ?: return@transactionWithDeadlockRetry StockMarginResult(false, "not_found", "未找到杠杆仓位 #$positionId。")
            if (row[StockMarginPositions.status] != "OPEN") {
                return@transactionWithDeadlockRetry StockMarginResult(false, "already_closed", "杠杆仓位 #$positionId 已结算或已强平。")
            }
            if (minHoldMillis > 0L) {
                val heldMs = (ts.toEpochMilli() - row[StockMarginPositions.createdAt].toEpochMilli()).coerceAtLeast(0L)
                if (heldMs < minHoldMillis) {
                    val remSec = ((minHoldMillis - heldMs) + 999L) / 1000L
                    return@transactionWithDeadlockRetry StockMarginResult(
                        false,
                        "hold_cooldown",
                        "杠杆开仓需至少持仓 ${minHoldMillis / 1000L} 秒才可手动平仓（还需 ${remSec}s）。",
                    )
                }
            }
            val symRow = StockSymbols.selectAll().where { StockSymbols.id eq row[StockMarginPositions.symbol] }.firstOrNull()
            val mark = if (symRow != null) {
                computeStockMarkPriceMilli(symRow[StockSymbols.anchorPriceMilli])
            } else {
                row[StockMarginPositions.entryPriceMilli]
            }
            settleMarginRowInTx(
                row = row,
                markPriceMilli = mark,
                targetStatus = "CLOSED",
                closedReason = "MANUAL_CLOSE",
                marginFeeBps = marginFeeBps,
                minFeeMdc = minFeeMdc,
                maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
                ts = ts,
            )
        }
    }

    private fun recordStockNewsInTx(
        tradingDay: Int,
        symbol: String,
        headline: String,
        impactBps: Int,
        source: String,
        ts: Instant,
    ): StockNewsRecord? {
        val normSym = symbol.trim().uppercase()
        val symRow = StockSymbols.selectAll().where {
            (StockSymbols.id eq normSym) and (StockSymbols.isIndex eq false) and (StockSymbols.status eq "ACTIVE")
        }.firstOrNull() ?: return null
        val clampedBps = impactBps.coerceIn(-500, 500)
        val oldAnchor = symRow[StockSymbols.anchorPriceMilli].coerceAtLeast(10_000L)
        val basePrice = symRow[StockSymbols.basePriceMilli].coerceAtLeast(10_000L)
        val minAnchor = (basePrice / 2L).coerceAtLeast(10_000L)
        val maxAnchor = (basePrice * 3L).coerceAtLeast(minAnchor)
        val newAnchor = ((oldAnchor * (10_000L + clampedBps)) / 10_000L).coerceIn(minAnchor, maxAnchor)
        StockSymbols.update({ StockSymbols.id eq normSym }) {
            it[anchorPriceMilli] = newAnchor
            it[updatedAt] = ts
        }
        recomputeCompositeIndexInTx(tradingDay, ts)
        val cleanHeadline = headline.trim().take(128)
        val cleanSource = source.trim().take(24).ifBlank { "AUTO" }
        val newsId = StockNews.insertAndGetId {
            it[StockNews.tradingDay] = tradingDay
            it[StockNews.symbol] = normSym
            it[StockNews.headline] = cleanHeadline
            it[StockNews.impactBps] = clampedBps
            it[StockNews.oldAnchorMilli] = oldAnchor
            it[StockNews.newAnchorMilli] = newAnchor
            it[StockNews.origin] = cleanSource
            it[StockNews.createdAt] = ts
        }.value
        StockAudits.insert {
            it[action] = "STOCK_NEWS"
            it[uid] = "system:stock"
            it[StockAudits.symbol] = normSym
            it[qty] = clampedBps.toLong()
            it[priceMilli] = newAnchor
            it[mdcDelta] = 0L
            it[feeMdc] = 0L
            it[detail] = cleanHeadline.take(200)
            it[createdAt] = ts
        }
        return StockNewsRecord(
            id = newsId,
            tradingDay = tradingDay,
            symbol = normSym,
            headline = cleanHeadline,
            impactBps = clampedBps,
            oldAnchorMilli = oldAnchor,
            newAnchorMilli = newAnchor,
            source = cleanSource,
            createdAt = ts,
        )
    }

    fun recordStockNews(
        symbol: String,
        headline: String,
        impactBps: Int,
        source: String = "AUTO",
    ): StockNewsRecord? = transactionWithDeadlockRetry {
        val ts = lockGlobalStockMarketInTx()
        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
            ?: return@transactionWithDeadlockRetry null
        recordStockNewsInTx(
            tradingDay = stateRow[StockMarketState.tradingDay],
            symbol = symbol,
            headline = headline,
            impactBps = impactBps,
            source = source,
            ts = ts,
        )
    }

    fun createStockIpoOffer(
        symbol: String,
        name: String,
        sector: String,
        issuePriceMilli: Long,
        offerShares: Long,
        durationDays: Int = 1,
    ): StockIpoResult {
        val normSym = symbol.trim().uppercase()
        if (!normSym.matches(Regex("^[A-Z0-9]{2,12}$"))) {
            return StockIpoResult(false, "invalid_symbol", "IPO 代码需为 2~12 位大写字母或数字。")
        }
        if (issuePriceMilli !in 10_000L..10_000_000_000L) {
            return StockIpoResult(false, "invalid_price", "IPO 发行价须处于 10.000 ~ 10,000,000.000 MDC 之间。")
        }
        if (offerShares !in 100L..100_000_000L) {
            return StockIpoResult(false, "invalid_shares", "IPO 发行股数须处于 100 ~ 100,000,000 股之间。")
        }
        if (safeRoundHalfUpMdcOrNull(offerShares, issuePriceMilli) == null) {
            return StockIpoResult(false, "overflow", "IPO 发行总市值超出计算上限。")
        }
        val cleanName = name.trim().take(48).ifBlank { "$normSym 科创" }
        val cleanSector = sector.trim().take(32).ifBlank { "新股IPO" }
        val totalSupply = offerShares * 2L

        return transactionWithDeadlockRetry {
            val ts = now()
            val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
                ?: return@transactionWithDeadlockRetry StockIpoResult(false, "not_initialized", "股票市场尚未初始化。")
            val curDay = stateRow[StockMarketState.tradingDay]
            if (StockSymbols.selectAll().where { StockSymbols.id eq normSym }.any()) {
                return@transactionWithDeadlockRetry StockIpoResult(false, "symbol_exists", "股票代码 $normSym 已上市。")
            }
            if (StockIpoOffers.selectAll().where { (StockIpoOffers.symbol eq normSym) and (StockIpoOffers.status eq "OPEN") }.any()) {
                return@transactionWithDeadlockRetry StockIpoResult(false, "ipo_exists", "股票代码 $normSym 已有正在招股的 IPO。")
            }
            val endDay = curDay + durationDays.coerceIn(1, 7)
            val offerId = StockIpoOffers.insertAndGetId {
                it[StockIpoOffers.symbol] = normSym
                it[StockIpoOffers.name] = cleanName
                it[StockIpoOffers.sector] = cleanSector
                it[StockIpoOffers.issuePriceMilli] = issuePriceMilli
                it[StockIpoOffers.offerShares] = offerShares
                it[StockIpoOffers.totalShares] = totalSupply
                it[StockIpoOffers.startDay] = curDay
                it[StockIpoOffers.endDay] = endDay
                it[StockIpoOffers.status] = "OPEN"
                it[StockIpoOffers.createdAt] = ts
            }.value
            StockNews.insert {
                it[StockNews.tradingDay] = curDay
                it[StockNews.symbol] = normSym
                it[StockNews.headline] = "新股招股：$normSym ($cleanName) 发行价 ${roundMilliToIntMdc(issuePriceMilli)} MDC，第 $endDay 交易日配售上市！"
                it[StockNews.impactBps] = 0
                it[StockNews.oldAnchorMilli] = issuePriceMilli
                it[StockNews.newAnchorMilli] = issuePriceMilli
                it[StockNews.origin] = "IPO"
                it[StockNews.createdAt] = ts
            }
            StockIpoResult(
                success = true,
                code = "ok",
                message = "已开启 IPO #$offerId：$normSym ($cleanName)，发行 $offerShares 股，第 $endDay 交易日上市。",
                offerId = offerId,
                symbol = normSym,
            )
        }
    }

    fun subscribeStockIpo(
        uid: String,
        playerName: String,
        offerId: Int,
        amountMdc: Long,
        minSubMdc: Long = 100L,
        clientIp: String = "",
    ): StockIpoResult {
        if (!isPersistentAccountUid(uid)) {
            return StockIpoResult(false, "guest", "请先注册并登录正式账号。")
        }
        if (amountMdc !in minSubMdc..100_000_000_000L) {
            return StockIpoResult(false, "min_sub", "单笔 IPO 申购认缴金额须在 $minSubMdc ~ 100,000,000,000 MDC 之间。")
        }
        val cleanName = playerName.trim().take(64).ifBlank { uid }
        return transactionWithDeadlockRetry {
            val ts = lockGlobalStockMarketInTx()
            val offerRow = StockIpoOffers.selectAll().where { StockIpoOffers.id eq offerId }.firstOrNull()
                ?: return@transactionWithDeadlockRetry StockIpoResult(false, "not_found", "未找到 IPO 发行标的 #$offerId。")
            if (offerRow[StockIpoOffers.status] != "OPEN") {
                return@transactionWithDeadlockRetry StockIpoResult(false, "offer_closed", "该 IPO 已结束申购。")
            }
            val sym = offerRow[StockIpoOffers.symbol]
            val issueMilli = offerRow[StockIpoOffers.issuePriceMilli]
            val offerShares = offerRow[StockIpoOffers.offerShares]
            val maxPlayerCommit = roundHalfUpMdc(offerShares, issueMilli).coerceAtLeast(minSubMdc)

            lockStockSubjectsSortedInTx(uid, ts = ts)
            updateStockAccountIpInTx(uid, clientIp, ts)

            val existingSub = StockIpoSubs.selectAll().where {
                (StockIpoSubs.offerId eq offerId) and (StockIpoSubs.uid eq uid) and (StockIpoSubs.status eq "PENDING")
            }.firstOrNull()
            val prevCommit = existingSub?.get(StockIpoSubs.committedMdc) ?: 0L
            if (prevCommit + amountMdc > maxPlayerCommit) {
                return@transactionWithDeadlockRetry StockIpoResult(
                    false,
                    "sub_cap_exceeded",
                    "个人单只 IPO 认缴总额不得超过当期公开发行市值（上限 $maxPlayerCommit MDC）。",
                )
            }
            val acc = StockAccounts.selectAll().where { StockAccounts.id eq uid }.first()
            val curAvail = acc[StockAccounts.availableMdc]
            val curFrozen = acc[StockAccounts.frozenMdc]
            if (curAvail < amountMdc) {
                return@transactionWithDeadlockRetry StockIpoResult(
                    false,
                    "insufficient_stock_cash",
                    "证券可用资金不足（需冻结 $amountMdc MDC，当前可用 $curAvail MDC）。",
                )
            }

            StockAccounts.update({ StockAccounts.id eq uid }) {
                it[availableMdc] = curAvail - amountMdc
                it[frozenMdc] = curFrozen + amountMdc
                it[updatedAt] = ts
            }
            if (existingSub == null) {
                StockIpoSubs.insert {
                    it[StockIpoSubs.offerId] = offerId
                    it[StockIpoSubs.uid] = uid
                    it[StockIpoSubs.playerName] = cleanName
                    it[StockIpoSubs.committedMdc] = amountMdc
                    it[StockIpoSubs.status] = "PENDING"
                    it[StockIpoSubs.createdAt] = ts
                    it[StockIpoSubs.updatedAt] = ts
                }
            } else {
                StockIpoSubs.update({ StockIpoSubs.id eq existingSub[StockIpoSubs.id] }) {
                    it[committedMdc] = prevCommit + amountMdc
                    it[StockIpoSubs.playerName] = cleanName
                    it[updatedAt] = ts
                }
            }
            StockIpoOffers.update({ StockIpoOffers.id eq offerId }) {
                with(SqlExpressionBuilder) {
                    it.update(totalSubscribedMdc, totalSubscribedMdc + amountMdc)
                }
            }
            StockAudits.insert {
                it[action] = "IPO_SUB"
                it[StockAudits.uid] = uid
                it[StockAudits.symbol] = sym
                it[qty] = 0L
                it[priceMilli] = issueMilli
                it[mdcDelta] = -amountMdc
                it[feeMdc] = 0L
                it[detail] = "offerId=$offerId,frozen=$amountMdc"
                it[createdAt] = ts
            }
            StockIpoResult(
                success = true,
                code = "ok",
                message = "已冻结 $amountMdc MDC 参与新股 $sym 申购（待配售结果）。",
                offerId = offerId,
                symbol = sym,
            )
        }
    }

    private fun settleStockIpoOfferInTx(offerRow: ResultRow, listingDay: Int, ts: Instant): StockIpoResult {
        val offerId = offerRow[StockIpoOffers.id].value
        val sym = offerRow[StockIpoOffers.symbol]
        val symName = offerRow[StockIpoOffers.name]
        val sector = offerRow[StockIpoOffers.sector]
        val issueMilli = offerRow[StockIpoOffers.issuePriceMilli]
        val offerShares = offerRow[StockIpoOffers.offerShares]
        val totalSupply = offerRow[StockIpoOffers.totalShares]

        val subs = StockIpoSubs.selectAll().where {
            (StockIpoSubs.offerId eq offerId) and (StockIpoSubs.status eq "PENDING")
        }.orderBy(StockIpoSubs.id to SortOrder.ASC).toList()

        data class SubCalc(
            val subId: Int,
            val uid: String,
            val committedMdc: Long,
            val maxShares: Long,
            var allocShares: Long,
            val fracScore: Double,
        )

        val calcs = subs.map { row ->
            val committed = row[StockIpoSubs.committedMdc].coerceAtLeast(0L)
            var maxSh = BigDecimal.valueOf(committed)
                .multiply(BigDecimal.valueOf(1000L))
                .divide(BigDecimal.valueOf(issueMilli.coerceAtLeast(1L)), 0, RoundingMode.DOWN)
                .toLong()
                .coerceAtLeast(0L)
            while (maxSh > 0L && roundHalfUpMdc(maxSh, issueMilli) > committed) {
                maxSh--
            }
            SubCalc(row[StockIpoSubs.id].value, row[StockIpoSubs.uid], committed, maxSh, 0L, 0.0)
        }

        val totalMaxReq = calcs.sumOf { it.maxShares }
        val totalCommitted = calcs.sumOf { it.committedMdc }.coerceAtLeast(1L)
        val allocatedCalcs = if (totalMaxReq <= offerShares) {
            calcs.map { c -> c.copy(allocShares = c.maxShares) }
        } else {
            val tmp = calcs.map { c ->
                val exact = offerShares.toDouble() * c.committedMdc.toDouble() / totalCommitted.toDouble()
                val baseAlloc = exact.toLong().coerceIn(0L, c.maxShares)
                c.copy(allocShares = baseAlloc, fracScore = exact - baseAlloc)
            }
            var rem = (offerShares - tmp.sumOf { it.allocShares }).coerceAtLeast(0L)
            val orderedForLottery = tmp.sortedWith(
                compareByDescending<SubCalc> { it.fracScore }
                    .thenBy { sha256Hex("$offerId:${it.uid}") },
            )
            for (item in orderedForLottery) {
                if (rem <= 0L) break
                if (item.allocShares < item.maxShares) {
                    item.allocShares += 1L
                    rem--
                }
            }
            tmp
        }

        var totalAllocatedShares = 0L
        var totalSpentAllMdc = 0L
        var totalRefundedAllMdc = 0L

        allocatedCalcs.forEach { calc ->
            val alloc = calc.allocShares.coerceAtLeast(0L)
            val spent = if (alloc > 0L) roundHalfUpMdc(alloc, issueMilli).coerceAtMost(calc.committedMdc) else 0L
            val refund = (calc.committedMdc - spent).coerceAtLeast(0L)
            totalAllocatedShares += alloc
            totalSpentAllMdc += spent
            totalRefundedAllMdc += refund

            val acc = StockAccounts.selectAll().where { StockAccounts.id eq calc.uid }.first()
            StockAccounts.update({ StockAccounts.id eq calc.uid }) {
                it[frozenMdc] = (acc[frozenMdc] - calc.committedMdc).coerceAtLeast(0L)
                it[availableMdc] = acc[availableMdc] + refund
                it[updatedAt] = ts
            }

            if (alloc > 0L) {
                val pos = StockPositions.selectAll().where {
                    (StockPositions.uid eq calc.uid) and (StockPositions.symbol eq sym)
                }.firstOrNull()
                if (pos == null) {
                    StockPositions.insert {
                        it[StockPositions.uid] = calc.uid
                        it[StockPositions.symbol] = sym
                        it[totalShares] = alloc
                        it[frozenShares] = 0L
                        it[t1LockedShares] = 0L
                        it[unlockDay] = listingDay
                        it[avgCostMilli] = issueMilli
                        it[updatedAt] = ts
                    }
                } else {
                    val prevSh = pos[StockPositions.totalShares]
                    val newSh = prevSh + alloc
                    val newAvg = ((prevSh * pos[StockPositions.avgCostMilli]) + (alloc * issueMilli)) / newSh.coerceAtLeast(1L)
                    StockPositions.update({ StockPositions.id eq pos[StockPositions.id] }) {
                        it[totalShares] = newSh
                        it[avgCostMilli] = newAvg
                        it[updatedAt] = ts
                    }
                }
            }

            StockIpoSubs.update({ StockIpoSubs.id eq calc.subId }) {
                it[allocatedShares] = alloc
                it[spentMdc] = spent
                it[refundedMdc] = refund
                it[status] = if (alloc > 0L) "ALLOCATED" else "REFUNDED"
                it[updatedAt] = ts
            }
            StockAudits.insert {
                it[action] = "IPO_ALLOC"
                it[StockAudits.uid] = calc.uid
                it[StockAudits.symbol] = sym
                it[qty] = alloc
                it[priceMilli] = issueMilli
                it[mdcDelta] = refund - calc.committedMdc
                it[feeMdc] = 0L
                it[detail] = "offerId=$offerId,spent=$spent,refund=$refund"
                it[createdAt] = ts
            }
        }

        val poolReserve = (totalSpentAllMdc * 10L) / 100L
        val issuerSink = totalSpentAllMdc - poolReserve
        if (totalSpentAllMdc > 0L) {
            StockMarketState.update({ StockMarketState.id eq "global" }) {
                with(SqlExpressionBuilder) {
                    it.update(insurancePoolMdc, insurancePoolMdc + poolReserve)
                    it.update(burnedFeeMdc, burnedFeeMdc + issuerSink)
                }
                it[updatedAt] = ts
            }
        }

        val finalMakerShares = (totalSupply - totalAllocatedShares).coerceAtLeast(0L)
        StockSymbols.insertIgnore {
            it[StockSymbols.id] = sym
            it[StockSymbols.name] = symName
            it[StockSymbols.sector] = sector
            it[StockSymbols.isIndex] = false
            it[StockSymbols.totalShares] = totalSupply
            it[StockSymbols.makerShares] = finalMakerShares
            it[StockSymbols.basePriceMilli] = issueMilli
            it[StockSymbols.lastPriceMilli] = issueMilli
            it[StockSymbols.anchorPriceMilli] = issueMilli
            it[StockSymbols.prevCloseMilli] = issueMilli
            it[StockSymbols.dayOpenMilli] = issueMilli
            it[StockSymbols.dayHighMilli] = issueMilli
            it[StockSymbols.dayLowMilli] = issueMilli
            it[StockSymbols.ipoListedDay] = listingDay
            it[StockSymbols.updatedAt] = ts
        }
        upsertStockBarInTx(sym, listingDay, issueMilli, issueMilli, issueMilli, issueMilli, 0L, 0L, ts)
        StockIpoOffers.update({ StockIpoOffers.id eq offerId }) {
            it[status] = "SETTLED"
            it[listedDay] = listingDay
            it[settledAt] = ts
        }
        StockNews.insert {
            it[StockNews.tradingDay] = listingDay
            it[StockNews.symbol] = sym
            it[StockNews.headline] = "新股上市：$sym ($symName) 今日正式上市交易（配售 $totalAllocatedShares 股，首日 ±20% 限幅）！"
            it[StockNews.impactBps] = 0
            it[StockNews.oldAnchorMilli] = issueMilli
            it[StockNews.newAnchorMilli] = issueMilli
            it[StockNews.origin] = "IPO"
            it[StockNews.createdAt] = ts
        }
        recomputeCompositeIndexInTx(listingDay, ts)

        return StockIpoResult(
            success = true,
            code = "ok",
            message = "IPO #$offerId ($sym) 已于第 $listingDay 交易日挂牌上市：配售 $totalAllocatedShares 股，退款 $totalRefundedAllMdc MDC。",
            offerId = offerId,
            symbol = sym,
            allocatedShares = totalAllocatedShares,
            spentMdc = totalSpentAllMdc,
            refundedMdc = totalRefundedAllMdc,
        )
    }

    fun settleStockIpoOffer(offerId: Int): StockIpoResult = transactionWithDeadlockRetry {
        val ts = lockGlobalStockMarketInTx()
        val offerRow = StockIpoOffers.selectAll().where { StockIpoOffers.id eq offerId }.firstOrNull()
            ?: return@transactionWithDeadlockRetry StockIpoResult(false, "not_found", "未找到 IPO #$offerId。")
        if (offerRow[StockIpoOffers.status] != "OPEN") {
            return@transactionWithDeadlockRetry StockIpoResult(false, "already_settled", "IPO #$offerId 已结束或已上市。")
        }
        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.firstOrNull()
            ?: return@transactionWithDeadlockRetry StockIpoResult(false, "not_initialized", "股票市场尚未初始化。")
        val curDay = stateRow[StockMarketState.tradingDay]
        val subUids = StockIpoSubs.select(StockIpoSubs.uid)
            .where { (StockIpoSubs.offerId eq offerId) and (StockIpoSubs.status eq "PENDING") }
            .map { it[StockIpoSubs.uid] }
        lockStockSubjectsSortedInTx(*subUids.toTypedArray(), ts = ts)
        settleStockIpoOfferInTx(offerRow, curDay, ts)
    }

    fun advanceStockTradingDay(
        anchorTargetMilliBySymbol: Map<String, Long>,
        minEffectiveRoundMillis: Long = 15L * 60_000L,
        forceAdvance: Boolean = false,
        limitBps: Int = 1000,
        ipoLimitBps: Int = 2000,
        marginFeeBps: Int = 2,
        minMarginFeeMdc: Long = 1L,
        maxDailyMarginProfitMdc: Long = 1_500L,
    ): StockDayRolloverResult = transactionWithDeadlockRetry {
        val ts = lockGlobalStockMarketInTx()
        val stateRow = StockMarketState.selectAll().where { StockMarketState.id eq "global" }.first()
        val curDay = stateRow[StockMarketState.tradingDay]
        val curAccumulated = stateRow[StockMarketState.activeRoundMillis]
        if (!forceAdvance && curAccumulated < minEffectiveRoundMillis) {
            val idxRow = StockSymbols.selectAll().where { StockSymbols.id eq "MDTIDX" }.firstOrNull()
            val idxVal = idxRow?.get(StockSymbols.lastPriceMilli) ?: 100_000L
            val prevIdx = idxRow?.get(StockSymbols.prevCloseMilli) ?: idxVal
            val pct = if (prevIdx > 0L) (idxVal - prevIdx) * 100.0 / prevIdx else 0.0
            return@transactionWithDeadlockRetry StockDayRolloverResult(false, curDay, curAccumulated, idxVal, pct)
        }

        val newDay = curDay + 1
        // 锁定即将日结强平/自动平仓的杠杆持仓玩家、到期 IPO 申购玩家以及所有在途挂单玩家，杜绝死锁与丢更新
        val openMarginUids = StockMarginPositions.select(StockMarginPositions.uid)
            .where { StockMarginPositions.status eq "OPEN" }
            .map { it[StockMarginPositions.uid] }
        val dueIpos = StockIpoOffers.selectAll().where {
            (StockIpoOffers.status eq "OPEN") and (StockIpoOffers.endDay lessEq newDay)
        }.toList()
        val dueIpoIds = dueIpos.map { it[StockIpoOffers.id].value }
        val dueIpoUids = if (dueIpoIds.isEmpty()) {
            emptyList()
        } else {
            StockIpoSubs.select(StockIpoSubs.uid)
                .where { (StockIpoSubs.offerId inList dueIpoIds) and (StockIpoSubs.status eq "PENDING") }
                .map { it[StockIpoSubs.uid] }
        }
        val openOrderUids = StockOrders.select(StockOrders.uid)
            .where { StockOrders.status inList listOf("OPEN", "PARTIAL") }
            .map { it[StockOrders.uid] }
        lockStockSubjectsSortedInTx(*(openMarginUids + dueIpoUids + openOrderUids).distinct().toTypedArray(), ts = ts)

        // 先按当期基本面推进各上市股票锚定价，再按新基本面标记价强平与日结 >10x 高倍杠杆仓位
        val stocks = StockSymbols.selectAll().where { StockSymbols.isIndex eq false }.toList()
        stocks.forEach { row ->
            val sym = row[StockSymbols.id].value
            val prevLast = row[StockSymbols.lastPriceMilli]
            val newAnchor = (anchorTargetMilliBySymbol[sym] ?: row[StockSymbols.anchorPriceMilli]).coerceAtLeast(10_000L)
            StockSymbols.update({ StockSymbols.id eq sym }) {
                it[prevCloseMilli] = prevLast
                it[anchorPriceMilli] = newAnchor
                it[dayOpenMilli] = prevLast
                it[dayHighMilli] = prevLast
                it[dayLowMilli] = prevLast
                it[dayVolume] = 0L
                it[dayTurnoverMdc] = 0L
                it[updatedAt] = ts
            }
            upsertStockBarInTx(sym, newDay, prevLast, prevLast, prevLast, prevLast, 0L, 0L, ts)
        }

        val (autoClosedCount, liqList) = runStockMarginLiquidationSweepInTx(
            targetSymbols = null,
            autoCloseAboveLev10 = true,
            marginFeeBps = marginFeeBps,
            minFeeMdc = minMarginFeeMdc,
            maxDailyMarginProfitMdc = maxDailyMarginProfitMdc,
            ts = ts,
        )

        // 仅清理仍带 T+1 锁仓数的跨日持仓，避免每日扫描全历史 0 锁仓行
        StockPositions.update({ (StockPositions.unlockDay lessEq newDay) and (StockPositions.t1LockedShares greater 0L) }) {
            it[t1LockedShares] = 0L
            it[updatedAt] = ts
        }

        val settledIpoSyms = mutableListOf<String>()
        dueIpos.forEach { offerRow ->
            val res = settleStockIpoOfferInTx(offerRow, newDay, ts)
            if (res.success && res.symbol != null) settledIpoSyms += res.symbol
        }

        // 日结强制撤销超出新交易日涨跌停区间的隔夜残留限价挂单，并原数退还冻结资金或解锁股份
        val newBandsBySym = StockSymbols.selectAll().where { StockSymbols.isIndex eq false }.associate { sRow ->
            val sym = sRow[StockSymbols.id].value
            val effBps = effectiveStockLimitBps(
                isIndex = false,
                ipoListedDay = sRow[StockSymbols.ipoListedDay],
                tradingDay = newDay,
                normalLimitBps = limitBps,
                ipoDay1LimitBps = ipoLimitBps,
            )
            sym to computeLimitBoundsMilli(sRow[StockSymbols.prevCloseMilli], effBps)
        }
        val activeResting = StockOrders.selectAll()
            .where { StockOrders.status inList listOf("OPEN", "PARTIAL") }
            .toList()
        activeResting.forEach { oRow ->
            val sym = oRow[StockOrders.symbol]
            val band = newBandsBySym[sym] ?: return@forEach
            val ordPrice = oRow[StockOrders.limitPriceMilli]
            if (ordPrice in band.first..band.second) return@forEach

            val ordId = oRow[StockOrders.id].value
            val oUid = oRow[StockOrders.uid]
            val oSide = oRow[StockOrders.side]
            val remQty = (oRow[StockOrders.qty] - oRow[StockOrders.filledQty]).coerceAtLeast(0L)
            val remFrozenCash = oRow[StockOrders.frozenRemainingMdc]

            if (oSide == "BUY" && remFrozenCash > 0L) {
                StockAccounts.update({ StockAccounts.id eq oUid }) {
                    with(SqlExpressionBuilder) {
                        it.update(StockAccounts.availableMdc, StockAccounts.availableMdc + remFrozenCash)
                        it.update(StockAccounts.frozenMdc, StockAccounts.frozenMdc - remFrozenCash)
                    }
                    it[StockAccounts.updatedAt] = ts
                }
            } else if (oSide == "SELL" && remQty > 0L) {
                val pos = StockPositions.selectAll().where {
                    (StockPositions.uid eq oUid) and (StockPositions.symbol eq sym)
                }.firstOrNull()
                if (pos != null) {
                    StockPositions.update({ StockPositions.id eq pos[StockPositions.id] }) {
                        it[StockPositions.frozenShares] = (pos[StockPositions.frozenShares] - remQty).coerceAtLeast(0L)
                        it[StockPositions.updatedAt] = ts
                    }
                }
            }
            StockOrders.update({ StockOrders.id eq ordId }) {
                it[StockOrders.status] = "CANCELLED"
                it[StockOrders.frozenRemainingMdc] = 0L
                it[StockOrders.updatedAt] = ts
            }
            StockAudits.insert {
                it[action] = "ORDER_CANCEL"
                it[StockAudits.uid] = oUid
                it[StockAudits.symbol] = sym
                it[StockAudits.qty] = remQty
                it[priceMilli] = ordPrice
                it[mdcDelta] = remFrozenCash
                it[feeMdc] = 0L
                it[detail] = "orderId=$ordId,reason=DAY_LIMIT_EXPIRED,day=$newDay"
                it[createdAt] = ts
            }
        }

        val idxRow = StockSymbols.selectAll().where { StockSymbols.id eq "MDTIDX" }.firstOrNull()
        val oldIdxPrev = idxRow?.get(StockSymbols.lastPriceMilli) ?: 100_000L
        if (idxRow != null) {
            StockSymbols.update({ StockSymbols.id eq "MDTIDX" }) {
                it[prevCloseMilli] = oldIdxPrev
                it[dayOpenMilli] = oldIdxPrev
                it[dayHighMilli] = oldIdxPrev
                it[dayLowMilli] = oldIdxPrev
                it[dayVolume] = 0L
                it[dayTurnoverMdc] = 0L
                it[updatedAt] = ts
            }
        }
        val newIdx = recomputeCompositeIndexInTx(newDay, ts)

        StockMarketState.update({ StockMarketState.id eq "global" }) {
            it[tradingDay] = newDay
            it[activeRoundMillis] = 0L
            it[lastMakerDay] = newDay
            it[makerDailyNetSpentMdc] = 0L
            it[updatedAt] = ts
        }
        StockAudits.insert {
            it[action] = "DAY_CLOSE"
            it[uid] = "system:stock"
            it[symbol] = "MDTIDX"
            it[qty] = 0L
            it[priceMilli] = newIdx
            it[mdcDelta] = 0L
            it[feeMdc] = 0L
            it[detail] = "day=$curDay->$newDay,elapsedMs=$curAccumulated,autoLev=$autoClosedCount,liq=${liqList.size}"
            it[createdAt] = ts
        }
        val auditCutoff = ts.minusSeconds(KEEP_STOCK_AUDITS_DAYS * 86_400L)
        StockAudits.deleteWhere { StockAudits.createdAt less auditCutoff }
        val pct = if (oldIdxPrev > 0L) (newIdx - oldIdxPrev) * 100.0 / oldIdxPrev else 0.0
        StockDayRolloverResult(
            advanced = true,
            newTradingDay = newDay,
            activeRoundMillis = 0L,
            indexMilli = newIdx,
            indexChangePct = pct,
            autoClosedMarginCount = autoClosedCount,
            liquidatedMarginCount = liqList.size,
            liquidatedNotices = liqList,
            settledIpoSymbols = settledIpoSyms,
        )
    }
}
