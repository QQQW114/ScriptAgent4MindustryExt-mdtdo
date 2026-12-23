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
import org.jetbrains.exposed.sql.CustomFunction
import org.jetbrains.exposed.sql.DecimalColumnType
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
import org.jetbrains.exposed.sql.Op
import java.math.BigInteger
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

    /** 社区模拟盘 v2 全局状态表（单行 global，记录脉冲序号、累计对局时长与水池/销毁统计）。 */
    object StockV2State : IdTable<String>("MdtStockV2State"), WithUpgrade {
        override val version: Int = 4
        val personalRiskLimit = long("personal_risk_limit").default(10000L)
        val personalRiskDailyRestore = long("personal_risk_daily_restore").default(1000L)
        val openingPaused = bool("opening_paused").default(false)
        override val id: Column<EntityID<String>> = varchar("key", 32).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val pulseSeq = long("pulse_seq").default(0L)
        val activeRoundMillis = long("active_round_millis").default(0L)
        val payoutPoolMdc = long("payout_pool_mdc").default(0L)
        val refillRatioOverridePct = integer("refill_ratio_override_pct").nullable()
        val totalDailyInjectedMdc = long("total_daily_injected_mdc").default(0L)
        val poolFloorDayKey = varchar("pool_floor_day_key", 16).default("")
        val totalBurnedMdc = long("total_burned_mdc").default(0L)
        val totalRecycledMdc = long("total_recycled_mdc").default(0L)
        val recentEventsJson = text("recent_events_json").default("[]")
        val depletedBySummary = text("depleted_by_summary").default("")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    object StockV2PersonalRiskAudit : IntIdTable("MdtStockV2PersonalRiskAudit") {
        val uid = varchar("uid", UID_LENGTH).index()
        val beforeMdc = long("before_mdc").nullable()
        val afterMdc = long("after_mdc")
        val reason = varchar("reason", 24)
        val changedAt = timestamp("changed_at").defaultExpression(CurrentTimestamp)
    }

    object StockV2OpeningPauseAudit : IntIdTable("MdtStockV2OpeningPauseAudit") {
        val actorUid = varchar("actor_uid", UID_LENGTH)
        val previousPaused = bool("previous_paused")
        val newPaused = bool("new_paused")
        val changedAt = timestamp("changed_at").defaultExpression(CurrentTimestamp)
    }

    object StockV2PoolDailyGrants : IdTable<String>("MdtStockV2PoolDailyGrants") {
        override val id: Column<EntityID<String>> = varchar("shanghai_day", 16).entityId()
        override val primaryKey = PrimaryKey(id)
        val beforeMdc = long("balance_before")
        val grantMdc = long("grant_mdc")
        val afterMdc = long("balance_after")
        val grantedAt = timestamp("granted_at").defaultExpression(CurrentTimestamp)
    }

    /** 手动设定公共池绝对余额；与日补和交易回流分账。 */
    object StockV2PoolBalanceAudit : IntIdTable("MdtStockV2PoolBalanceAudit") {
        val poolKey = varchar("pool_key", 16).default(STOCK_V2_GLOBAL_KEY)
        val actorUid = varchar("actor_uid", UID_LENGTH)
        val beforeMdc = long("balance_before")
        val afterMdc = long("balance_after")
        val changedAt = timestamp("changed_at").defaultExpression(CurrentTimestamp)
    }

    object StockV2PoolRatioAudit : IntIdTable("MdtStockV2PoolRatioAudit"), WithUpgrade {
        override val version = 2
        val poolKey = varchar("pool_key", 16).default(STOCK_V2_GLOBAL_KEY)
        val actorUid = varchar("actor_uid", UID_LENGTH)
        val previousOverride = integer("previous_override").nullable()
        val newOverride = integer("new_override")
        val changedAt = timestamp("changed_at").defaultExpression(CurrentTimestamp)
    }

    /** 社区模拟盘 v2 标的表（8 只标的，价格统一用整数毫 MDC 存储，1 MDC = 1000 mMDC）。 */
    object StockV2Symbols : IdTable<String>("MdtStockV2Symbols"), WithUpgrade {
        override val version: Int = 2
        val listingGeneration = long("listing_generation").default(1L)
        val delistedAt = timestamp("delisted_at").nullable()
        override val id: Column<EntityID<String>> = varchar("symbol", 16).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val name = varchar("name", 48)
        val tierRequired = varchar("tier_required", 16).default("FREE")
        val basePriceMilli = long("base_price_milli")
        val lastPriceMilli = long("last_price_milli")
        val prevPriceMilli = long("prev_price_milli")
        val dayOpenMilli = long("day_open_milli")
        val dayKey = varchar("day_key", 16).default("")
        val barsCompact = text("bars_compact").default("")
        val drawQueueCompact = text("draw_queue_compact").default("")
        val lastEventText = varchar("last_event_text", 128).default("")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** Append-only retained terminal chart, one row per completed listing, never replayed as live bars. */
    object StockV2ListingArchive : IdTable<String>("MdtStockV2ListingArchive") {
        override val id: Column<EntityID<String>> = varchar("listing_key", 40).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val symbol = varchar("symbol", 16)
        val listingGeneration = long("listing_generation")
        val delistedAt = timestamp("delisted_at")
        val relistedAt = timestamp("relisted_at")
        val newBaseMilli = long("new_base_milli")
        val terminalBars = text("terminal_bars")
        val terminalEvent = varchar("terminal_event", 128)
    }

    /** 社区模拟盘 v2 玩家账户表（资金、AI 订阅、5h 滑动配额与后悔卡状态）。 */
    object StockV2Accounts : IdTable<String>("MdtStockV2Accounts"), WithUpgrade {
        override val version: Int = 3
        val personalRiskBalance = long("personal_risk_balance").nullable()
        val personalRiskDay = varchar("personal_risk_day", 16).default("")
        val debtOpenEvents5h = text("debt_open_events_5h").default("")
        override val id: Column<EntityID<String>> = varchar("uid", UID_LENGTH).entityId()
        override val primaryKey: PrimaryKey = PrimaryKey(id)
        val cashMdc = long("cash_mdc").default(0L)
        val planTier = varchar("plan_tier", 16).default("FREE")
        val planCycle = varchar("plan_cycle", 16).default("NONE")
        val planExpiresAt = timestamp("plan_expires_at").nullable().default(null)
        val freeRegretLeft = integer("free_regret_left").default(0)
        val paidRegretUsed = integer("paid_regret_used").default(0)
        val quotaTransferEvents = text("quota_transfer_events").default("")
        val quotaTradeEvents = text("quota_trade_events").default("")
        val pnlEvents5h = text("pnl_events_5h").default("")
        val dayKey = varchar("day_key", 16).default("")
        val dayNetProfitMdc = long("day_net_profit_mdc").default(0L)
        val totalSpentSubMdc = long("total_spent_sub_mdc").default(0L)
        val lastIp = varchar("last_ip", 64).default("")
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
    }

    /** 社区模拟盘 v2 现货持仓表（禁用级联外键）。 */
    object StockV2Holdings : IntIdTable("MdtStockV2Holdings"), WithUpgrade {
        override val version: Int = 2
        val poolKey = varchar("pool_key", 16).default("global")
        val uid = varchar("uid", UID_LENGTH)
        val symbol = varchar("symbol", 16)
        val shares = long("shares").default(0L)
        val avgCostMilli = long("avg_cost_milli").default(0L)
        val unlockPulse = long("unlock_pulse").default(0L)
        val updatedAt = timestamp("updated_at").defaultExpression(CurrentTimestamp)
        val uniqueHolding = uniqueIndex(uid, symbol)
        val symbolIdx = index(isUnique = false, symbol)
    }

    /** 社区模拟盘 v2 双向倍率单与近期已结算白话简记表（禁用级联外键，按 uid 仅留最新 30 条已结算记录）。 */
    object StockV2Positions : IntIdTable("MdtStockV2Positions"), WithUpgrade {
        override val version: Int = 4
        val listingGeneration = long("listing_generation").default(1L)
        val poolKey = varchar("pool_key", 16).default("global")
        // Database default deliberately differs from new-contract default: unmigrated positions keep the old tax.
        val profitSurchargeBps = integer("profit_surcharge_bps").default(0)
        val uid = varchar("uid", UID_LENGTH).index()
        val symbol = varchar("symbol", 16).index()
        val kind = varchar("kind", 16).default("LEVERAGE")
        val side = varchar("side", 8).default("LONG")
        val leverage = integer("leverage").default(1)
        val marginMdc = long("margin_mdc")
        val entryPriceMilli = long("entry_price_milli")
        val liqPriceMilli = long("liq_price_milli").default(0L)
        val takeProfitPct = integer("take_profit_pct").default(0)
        val stopLossPct = integer("stop_loss_pct").default(0)
        val openedPulse = long("opened_pulse").default(0L)
        val expirePulse = long("expire_pulse").default(0L)
        val status = varchar("status", 16).default("OPEN").index()
        val closePriceMilli = long("close_price_milli").default(0L)
        val realizedPnlMdc = long("realized_pnl_mdc").default(0L)
        val payoutMdc = long("payout_mdc").default(0L)
        val feeMdc = long("fee_mdc").default(0L)
        val regretUsed = bool("regret_used").default(false)
        val regretRefundMdc = long("regret_refund_mdc").default(0L)
        val note = varchar("note", 128).default("")
        val createdAt = timestamp("created_at").defaultExpression(CurrentTimestamp)
        val settledAt = timestamp("settled_at").nullable().default(null).index()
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
        StockV2State,
        StockV2Symbols,
        StockV2ListingArchive,
        StockV2Accounts,
        StockV2Holdings,
        StockV2Positions,
        StockV2PoolDailyGrants,
        StockV2PoolRatioAudit,
        StockV2PoolBalanceAudit,
        StockV2OpeningPauseAudit,
        StockV2PersonalRiskAudit,
        StockV2Restitution.Journal,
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
        deleteStockV2PlayerDataInTx(subjectUid)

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

    enum class DeleteAccountOutcome {
        DELETED,
        NOT_FOUND,
        HAS_STOCK_COMMITMENTS,
    }

    private fun lockAndCollectAccountSubjectUidsInTx(accountId: Int, accountEntity: EntityID<Int>): List<String> {
        val accountSubjectUid = accountSubjectUid(accountId)
        val boundGameUids = PlayerSubjects.selectAll().where { PlayerSubjects.account eq accountEntity }
            .map { it[PlayerSubjects.id].value }
        val allSubjectUids = (listOf(accountSubjectUid) + boundGameUids).distinct().sorted()
        if (allSubjectUids.isNotEmpty()) {
            // 严格遵守全模块无环锁序：Accounts(id) -> TrustProfiles(uid 升序) -> StockV2Accounts(uid 升序)
            TrustProfiles.select(TrustProfiles.id)
                .where { TrustProfiles.id inList allSubjectUids }
                .orderBy(TrustProfiles.id to SortOrder.ASC)
                .forUpdate()
                .toList()
            StockV2Accounts.select(StockV2Accounts.id)
                .where { StockV2Accounts.id inList allSubjectUids }
                .orderBy(StockV2Accounts.id to SortOrder.ASC)
                .forUpdate()
                .toList()
        }
        return allSubjectUids
    }

    private fun deleteAccountBusinessDataInTx(
        accountId: Int,
        accountEntity: EntityID<Int>,
        accountQq: String? = null,
        precomputedSubjectUids: List<String>? = null,
    ) {
        val accountSubjectUid = accountSubjectUid(accountId)
        val allSubjectUids = precomputedSubjectUids ?: run {
            val boundGameUids = PlayerSubjects.selectAll().where { PlayerSubjects.account eq accountEntity }
                .map { it[PlayerSubjects.id].value }
            (listOf(accountSubjectUid) + boundGameUids).distinct().sorted()
        }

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

    fun deleteAccount(accountId: Int, rejectIfHasStockCommitments: Boolean = false): Boolean =
        deleteAccountWithOutcome(accountId, rejectIfHasStockCommitments) == DeleteAccountOutcome.DELETED

    fun deleteAccountWithOutcome(
        accountId: Int,
        rejectIfHasStockCommitments: Boolean = false,
    ): DeleteAccountOutcome = transactionWithDeadlockRetry {
        val accountRow = Accounts.selectAll().where { Accounts.id eq accountId }.forUpdate().firstOrNull()
            ?: return@transactionWithDeadlockRetry DeleteAccountOutcome.NOT_FOUND
        val accountEntity = accountRow[Accounts.id]
        val allSubjectUids = lockAndCollectAccountSubjectUidsInTx(accountId, accountEntity)
        if (rejectIfHasStockCommitments && allSubjectUids.any { hasActiveStockV2CommitmentsInTx(it) }) {
            return@transactionWithDeadlockRetry DeleteAccountOutcome.HAS_STOCK_COMMITMENTS
        }
        deleteAccountBusinessDataInTx(accountId, accountEntity, accountRow[Accounts.username], allSubjectUids)
        AccountBindings.deleteWhere { AccountBindings.account eq accountEntity }
        if (Accounts.deleteWhere { Accounts.id eq accountId } > 0) {
            DeleteAccountOutcome.DELETED
        } else {
            DeleteAccountOutcome.NOT_FOUND
        }
    }

    fun deleteAccountByQq(qq: String): AccountRecord? = transactionWithDeadlockRetry {
        val accountRow = Accounts.selectAll().where { Accounts.username eq qq }.forUpdate().firstOrNull()
            ?: return@transactionWithDeadlockRetry null
        val account = accountRow.toAccountRecord()
        val accountEntity = accountRow[Accounts.id]
        val allSubjectUids = lockAndCollectAccountSubjectUidsInTx(account.id, accountEntity)
        deleteAccountBusinessDataInTx(account.id, accountEntity, account.qq, allSubjectUids)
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
        "4-", "4m", "4minus", "3+++" -> 39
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
        // 防零费仓位套利：久留美模式若主钱包低于最大可能赔付额(100x基准)且模拟盘持有资金/持仓，阻止利用模拟盘藏钱规避扣款
        if (mode.equals("KURUMI", ignoreCase = true) && baseMdc > 0 && balanceBefore < baseMdc * 100 && hasActiveStockV2CommitmentsInTx(uid)) {
            SignInDailyRecords.deleteWhere {
                (SignInDailyRecords.signDate eq signDate) and (SignInDailyRecords.uid eq uid)
            }
            return@transaction SignInDailyAttemptResult(
                status = "stock_vault_blocked",
                balanceBefore = balanceBefore,
                balanceAfter = balanceBefore,
            )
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

    // ==================== 社区模拟盘 v2 存储与原子账务 ====================

    private const val STOCK_V2_GLOBAL_KEY = "global"
    enum class StockPool(val key: String, val label: String) {
        NORMAL("global","普通池"), STAFF("staff","管理池");
        companion object {
            fun fromKey(key: String): StockPool = values().first { it.key == key }
            fun fromCommand(arg: String): StockPool? = when(arg.trim().lowercase()) {
                "normal","global","普通","普通池" -> NORMAL
                "staff","管理","管理池" -> STAFF
                else -> null
            }
        }
    }

    private const val STOCK_V2_WINDOW_SECONDS = 18_000L
    private const val STOCK_V2_MAX_SETTLED_KEEP = 30
    private const val STOCK_V2_MAX_RECENT_EVENTS = 20

    data class StockV2SymbolSeed(
        val symbol: String,
        val name: String,
        val tierRequired: String = "FREE",
        val basePriceMilli: Long,
    )

    data class StockV2StateRecord(
        val pulseSeq: Long,
        val activeRoundMillis: Long,
        val payoutPoolMdc: Long,
        val poolFloorDayKey: String,
        val totalBurnedMdc: Long,
        val totalRecycledMdc: Long,
        val recentEventsJson: String,
        val updatedAt: Instant,
        val refillRatioOverridePct: Int? = null,
        val totalDailyInjectedMdc: Long = 0L,
        val openingPaused: Boolean = false,
        val depletedBySummary: String = "",
    )

    data class StockV2SymbolRecord(
        val symbol: String,
        val name: String,
        val tierRequired: String,
        val basePriceMilli: Long,
        val lastPriceMilli: Long,
        val prevPriceMilli: Long,
        val dayOpenMilli: Long,
        val dayKey: String,
        val barsCompact: String,
        val drawQueueCompact: String,
        val lastEventText: String,
        val updatedAt: Instant,
        val listingGeneration: Long = 1L,
        val delistedAt: Instant? = null,
    )

    data class StockV2AccountRecord(
        val uid: String,
        val cashMdc: Long,
        val planTier: String,
        val planCycle: String,
        val planExpiresAt: Instant?,
        val freeRegretLeft: Int,
        val paidRegretUsed: Int,
        val quotaTransferEvents: String,
        val quotaTradeEvents: String,
        val pnlEvents5h: String,
        val dayKey: String,
        val dayNetProfitMdc: Long,
        val totalSpentSubMdc: Long,
        val lastIp: String,
        val updatedAt: Instant,
    )

    data class StockV2HoldingRecord(
        val id: Int,
        val uid: String,
        val symbol: String,
        val shares: Long,
        val avgCostMilli: Long,
        val unlockPulse: Long,
        val updatedAt: Instant,
        val pool: StockPool = StockPool.NORMAL,
    )

    data class StockV2PositionRecord(
        val id: Int,
        val uid: String,
        val symbol: String,
        val kind: String,
        val side: String,
        val leverage: Int,
        val marginMdc: Long,
        val entryPriceMilli: Long,
        val liqPriceMilli: Long,
        val takeProfitPct: Int,
        val stopLossPct: Int,
        val openedPulse: Long,
        val expirePulse: Long,
        val status: String,
        val closePriceMilli: Long,
        val realizedPnlMdc: Long,
        val payoutMdc: Long,
        val feeMdc: Long,
        val regretUsed: Boolean,
        val regretRefundMdc: Long,
        val note: String,
        val createdAt: Instant,
        val settledAt: Instant?,
        val profitSurchargeBps: Int = 0,
        val pool: StockPool = StockPool.NORMAL,
    )

    data class StockV2MarketSnapshot(
        val state: StockV2StateRecord,
        val symbols: List<StockV2SymbolRecord>,
        val netLongBySymbol: Map<String, Long>,
        val openLeverageCount: Int,
        val spotSharesBySymbol: Map<String, Long> = emptyMap(),
        val grossLongBySymbol: Map<String, Long> = emptyMap(),
        val grossShortBySymbol: Map<String, Long> = emptyMap(),
        val staffState: StockV2StateRecord = StockV2StateRecord(0L, 0L, 0L, "", 0L, 0L, "[]", Instant.EPOCH),
    ) {
        fun poolState(pool: StockPool): StockV2StateRecord = if (pool == StockPool.NORMAL) state else staffState
    }

    data class StockV2PlayerSnapshot(
        val uid: String,
        val walletCurrentMdc: Int,
        val walletFloorMdc: Int,
        val activeSentRedPacketMdc: Long,
        val account: StockV2AccountRecord,
        val holdings: List<StockV2HoldingRecord>,
        val openPositions: List<StockV2PositionRecord>,
        val recentSettled: List<StockV2PositionRecord>,
        val personalRiskBalanceMdc: Long = 10000L,
        val personalRiskReservedMdc: BigInteger? = null,
        val openingPaused: Boolean = false,
    )

    data class StockV2TierPolicy(
        val transferCap5h: Long,
        val tradeCap5h: Long,
        val maxLeverage: Int,
        val maxMarginMdc: Long,
        val maxConcurrentOpen: Int,
        val supportsRegret: Boolean = false,
        val paidRegretLimit: Int = 0,
    )

    data class StockV2CashOpResult(
        val ok: Boolean,
        val message: String,
        val amountMdc: Int = 0,
        val walletAfter: Int = 0,
        val cashAfter: Long = 0L,
        val quotaUsed5h: Long = 0L,
    )

    data class StockV2SubResult(
        val ok: Boolean,
        val message: String,
        val planTier: String = "FREE",
        val planCycle: String = "NONE",
        val planExpiresAt: Instant? = null,
        val freeRegretLeft: Int = 0,
        val paidRegretUsed: Int = 0,
        val cashDelta: Long = 0L,
        val cashAfter: Long = 0L,
        val walletDelta: Int = 0,
        val walletAfter: Int = 0,
        val netWorthMdc: Long = 0L,
    )

    data class StockV2TradeResult(
        val ok: Boolean,
        val message: String,
        val symbol: String = "",
        val priceMilli: Long = 0L,
        val shares: Long = 0L,
        val amountMdc: Long = 0L,
        val feeMdc: Long = 0L,
        val realizedPnlMdc: Long = 0L,
        val payoutMdc: Long = 0L,
        val cashAfter: Long = 0L,
        val positionId: Int = 0,
        val status: String = "",
        val poolCapped: Boolean = false,
        val side: String = "",
        val leverage: Int = 0,
    )

    data class StockV2RegretResult(
        val ok: Boolean,
        val message: String,
        val positionId: Int = 0,
        val refundMdc: Long = 0L,
        val eligibleLossMdc: Long = 0L,
        val recentPositiveGain5h: Long = 0L,
        val usedPaidCard: Boolean = false,
        val cardPriceMdc: Long = 0L,
        val cashAfter: Long = 0L,
        val walletDelta: Int = 0,
        val walletAfter: Int = 0,
        val freeRegretLeft: Int = 0,
        val paidRegretUsed: Int = 0,
    )

    data class StockV2PulseSymbolUpdate(
        val symbol: String,
        val openMilli: Long,
        val highMilli: Long,
        val lowMilli: Long,
        val closeMilli: Long,
        val lastPriceMilli: Long,
        val prevPriceMilli: Long,
        val dayOpenMilli: Long,
        val dayKey: String,
        val barsCompact: String,
        val drawQueueCompact: String,
        val lastEventText: String,
        val listingGeneration: Long = 1L,
    )

    data class StockV2SettlementNotice(
        val positionId: Int,
        val uid: String,
        val symbol: String,
        val side: String,
        val leverage: Int,
        val status: String,
        val marginMdc: Long,
        val entryPriceMilli: Long,
        val closePriceMilli: Long,
        val realizedPnlMdc: Long,
        val payoutMdc: Long,
        val feeMdc: Long,
        val poolCapped: Boolean,
        val candleOpenMilli: Long = 0L,
        val candleHighMilli: Long = 0L,
        val candleLowMilli: Long = 0L,
        val candleCloseMilli: Long = 0L,
    )

    data class StockV2PulseCommitResult(
        val pulseSeq: Long,
        val activeRoundMillis: Long,
        val payoutPoolMdc: Long,
        val totalBurnedMdc: Long,
        val totalRecycledMdc: Long,
        val recentEventsJson: String,
        val settlements: List<StockV2SettlementNotice>,
    )

    data class StockV2BoardEntry(
        val uid: String,
        val name: String,
        val valueMdc: Long,
        val planTier: String = "FREE",
    )

    data class StockV2TradeRankEntry(
        val positionId: Int,
        val uid: String,
        val name: String,
        val symbol: String,
        val kind: String,
        val side: String,
        val leverage: Int,
        val status: String,
        val marginMdc: Long,
        val realizedPnlMdc: Long,
        val settledAt: Instant,
    )

    data class StockV2InternalBoards(
        val todayProfitTop: List<StockV2BoardEntry>,
        val topSubscribers: List<StockV2BoardEntry>,
        val singleLossTop: List<StockV2TradeRankEntry> = emptyList(),
        val singleTradeTop: List<StockV2TradeRankEntry> = emptyList(),
    )

    private fun stockV2TierOrder(tier: String?): Int = when (tier?.trim()?.uppercase()) {
        "FREE" -> 0
        "GO" -> 1
        "PLUS" -> 2
        "PRO" -> 3
        "ULTRA" -> 4
        else -> 0
    }

    private fun roundHalfUpSharesValueMdc(shares: Long, priceMilli: Long): Long {
        if (shares <= 0L || priceMilli <= 0L) return 0L
        return BigDecimal.valueOf(shares)
            .multiply(BigDecimal.valueOf(priceMilli))
            .divide(BigDecimal.valueOf(1000L), 0, RoundingMode.HALF_UP)
            .toLong()
    }

    private fun roundCeilSharesValueMdc(shares: Long, priceMilli: Long): Long {
        if (shares <= 0L || priceMilli <= 0L) return 0L
        return BigDecimal.valueOf(shares)
            .multiply(BigDecimal.valueOf(priceMilli))
            .divide(BigDecimal.valueOf(1000L), 0, RoundingMode.CEILING)
            .toLong()
    }

    private fun roundFloorSharesValueMdc(shares: Long, priceMilli: Long): Long {
        if (shares <= 0L || priceMilli <= 0L) return 0L
        return BigDecimal.valueOf(shares)
            .multiply(BigDecimal.valueOf(priceMilli))
            .divide(BigDecimal.valueOf(1000L), 0, RoundingMode.FLOOR)
            .toLong()
    }

    private fun computeStockV2RawPnlMdc(
        marginMdc: Long,
        leverage: Int,
        side: String,
        entryPriceMilli: Long,
        closePriceMilli: Long,
    ): Long = StockV2PoolMath.leverageRaw(marginMdc, leverage, side, entryPriceMilli, closePriceMilli)

    private fun parseStockV2WindowEvents(raw: String, nowEpochSec: Long): MutableList<Pair<Long, Long>> {
        if (raw.isBlank()) return mutableListOf()
        val cutoff = nowEpochSec - STOCK_V2_WINDOW_SECONDS
        val out = mutableListOf<Pair<Long, Long>>()
        raw.split(',').forEach { token ->
            val trimmed = token.trim()
            if (trimmed.isEmpty()) return@forEach
            val idx = trimmed.indexOf(':')
            if (idx <= 0 || idx >= trimmed.lastIndex) return@forEach
            val ts = trimmed.substring(0, idx).toLongOrNull() ?: return@forEach
            val value = trimmed.substring(idx + 1).toLongOrNull() ?: return@forEach
            if (ts > cutoff) {
                out += ts to value
            }
        }
        return out
    }

    private fun encodeStockV2WindowEvents(events: List<Pair<Long, Long>>): String {
        if (events.isEmpty()) return ""
        return events.joinToString(",") { "${it.first}:${it.second}" }
    }

    private fun appendStockV2WindowEvent(raw: String, nowEpochSec: Long, value: Long): String {
        val list = parseStockV2WindowEvents(raw, nowEpochSec)
        if (value != 0L) {
            list += nowEpochSec to value
        }
        return encodeStockV2WindowEvents(list)
    }

    private fun sumStockV2PositiveEvents(raw: String, nowEpochSec: Long): Long {
        var total = 0L
        parseStockV2WindowEvents(raw, nowEpochSec).forEach { (_, v) ->
            if (v > 0L) total += v
        }
        return total
    }

    private fun sumStockV2AllEvents(raw: String, nowEpochSec: Long): Long {
        var total = 0L
        parseStockV2WindowEvents(raw, nowEpochSec).forEach { (_, v) ->
            total += v
        }
        return total
    }

    private fun escapeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun parseTopLevelJsonArrayElements(raw: String?): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.length < 2 || text.first() != '[' || text.last() != ']') return emptyList()
        val inner = text.substring(1, text.length - 1).trim()
        if (inner.isEmpty()) return emptyList()
        val items = mutableListOf<String>()
        var depth = 0
        var inString = false
        var escape = false
        var start = 0
        for (i in inner.indices) {
            val ch = inner[i]
            if (inString) {
                if (escape) {
                    escape = false
                } else if (ch == '\\') {
                    escape = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> if (depth > 0) depth--
                ',' -> if (depth == 0) {
                    val part = inner.substring(start, i).trim()
                    if (part.isNotEmpty()) items += part
                    start = i + 1
                }
            }
        }
        val tail = inner.substring(start).trim()
        if (tail.isNotEmpty()) items += tail
        return items
    }

    private fun mergeStockV2RecentEventsJson(
        existingJson: String,
        appendedJson: String?,
        extraItems: List<String>,
        maxItems: Int = STOCK_V2_MAX_RECENT_EVENTS,
    ): String {
        val merged = mutableListOf<String>()
        merged += parseTopLevelJsonArrayElements(existingJson)
        merged += parseTopLevelJsonArrayElements(appendedJson)
        merged += extraItems.filter { it.isNotBlank() }
        val kept = if (merged.size > maxItems) merged.subList(merged.size - maxItems, merged.size) else merged
        return "[" + kept.joinToString(",") + "]"
    }

    private fun ResultRow.toStockV2StateRecord() = StockV2StateRecord(
        pulseSeq = this[StockV2State.pulseSeq],
        activeRoundMillis = this[StockV2State.activeRoundMillis],
        payoutPoolMdc = this[StockV2State.payoutPoolMdc],
        poolFloorDayKey = this[StockV2State.poolFloorDayKey],
        totalBurnedMdc = this[StockV2State.totalBurnedMdc],
        totalRecycledMdc = this[StockV2State.totalRecycledMdc],
        recentEventsJson = this[StockV2State.recentEventsJson],
        updatedAt = this[StockV2State.updatedAt],
        refillRatioOverridePct = this[StockV2State.refillRatioOverridePct],
        totalDailyInjectedMdc = this[StockV2State.totalDailyInjectedMdc],
        openingPaused = this[StockV2State.openingPaused],
        depletedBySummary = this[StockV2State.depletedBySummary],
    )

    private val STOCK_COLOR_TAG_REGEX = Regex("\\[[^\\]]*\\]")
    private val STOCK_DEPLETED_TIME_FMT = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .withZone(java.time.ZoneId.of("Asia/Shanghai"))

    private fun resolveStockActorLabelInTx(uid: String): String {
        val raw = uid.trim()
        if (raw.isEmpty() || raw.equals("console", ignoreCase = true)) return "控制台"
        val lastName = PlayerSubjects.select(PlayerSubjects.lastName)
            .where { PlayerSubjects.id eq raw }
            .firstOrNull()?.get(PlayerSubjects.lastName)
            ?.replace(STOCK_COLOR_TAG_REGEX, "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (lastName != null) return lastName
        if (raw.startsWith("account:")) {
            val accId = raw.removePrefix("account:").toIntOrNull()
            if (accId != null) {
                val uname = Accounts.select(Accounts.username)
                    .where { Accounts.id eq accId }
                    .firstOrNull()?.get(Accounts.username)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                if (uname != null) return uname
            }
        }
        return raw
    }

    private fun nextDepletedSummaryInTx(
        existing: String,
        beforeBal: Long,
        afterBal: Long,
        actorUid: String,
        actionDesc: String,
        ts: Instant,
    ): String {
        if (afterBal > 0L) return ""
        if (beforeBal <= 0L && afterBal >= beforeBal) return existing
        val actor = resolveStockActorLabelInTx(actorUid)
        val timeStr = STOCK_DEPLETED_TIME_FMT.format(ts)
        val entry = "$timeStr | $actor | $actionDesc（水池 $beforeBal -> $afterBal MDC）"
        val lines = existing.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        lines.add(entry)
        val kept = if (lines.size <= 8) lines else listOf(lines.first()) + lines.takeLast(7)
        return kept.joinToString("\n")
    }

    private fun ResultRow.toStockV2SymbolRecord() = StockV2SymbolRecord(
        symbol = this[StockV2Symbols.id].value,
        name = this[StockV2Symbols.name],
        tierRequired = this[StockV2Symbols.tierRequired],
        basePriceMilli = this[StockV2Symbols.basePriceMilli],
        lastPriceMilli = this[StockV2Symbols.lastPriceMilli],
        prevPriceMilli = this[StockV2Symbols.prevPriceMilli],
        dayOpenMilli = this[StockV2Symbols.dayOpenMilli],
        dayKey = this[StockV2Symbols.dayKey],
        barsCompact = this[StockV2Symbols.barsCompact],
        drawQueueCompact = this[StockV2Symbols.drawQueueCompact],
        lastEventText = this[StockV2Symbols.lastEventText],
        updatedAt = this[StockV2Symbols.updatedAt],
        listingGeneration = this[StockV2Symbols.listingGeneration],
        delistedAt = this[StockV2Symbols.delistedAt],
    )

    private fun ResultRow.toStockV2AccountRecord() = StockV2AccountRecord(
        uid = this[StockV2Accounts.id].value,
        cashMdc = this[StockV2Accounts.cashMdc],
        planTier = this[StockV2Accounts.planTier],
        planCycle = this[StockV2Accounts.planCycle],
        planExpiresAt = this[StockV2Accounts.planExpiresAt],
        freeRegretLeft = this[StockV2Accounts.freeRegretLeft],
        paidRegretUsed = this[StockV2Accounts.paidRegretUsed],
        quotaTransferEvents = this[StockV2Accounts.quotaTransferEvents],
        quotaTradeEvents = this[StockV2Accounts.quotaTradeEvents],
        pnlEvents5h = this[StockV2Accounts.pnlEvents5h],
        dayKey = this[StockV2Accounts.dayKey],
        dayNetProfitMdc = this[StockV2Accounts.dayNetProfitMdc],
        totalSpentSubMdc = this[StockV2Accounts.totalSpentSubMdc],
        lastIp = this[StockV2Accounts.lastIp],
        updatedAt = this[StockV2Accounts.updatedAt],
    )

    private fun ResultRow.toStockV2HoldingRecord() = StockV2HoldingRecord(
        id = this[StockV2Holdings.id].value,
        uid = this[StockV2Holdings.uid],
        pool = StockPool.fromKey(this[StockV2Holdings.poolKey]),
        symbol = this[StockV2Holdings.symbol],
        shares = this[StockV2Holdings.shares],
        avgCostMilli = this[StockV2Holdings.avgCostMilli],
        unlockPulse = this[StockV2Holdings.unlockPulse],
        updatedAt = this[StockV2Holdings.updatedAt],
    )

    private fun ResultRow.toStockV2PositionRecord() = StockV2PositionRecord(
        id = this[StockV2Positions.id].value,
        uid = this[StockV2Positions.uid],
        pool = StockPool.fromKey(this[StockV2Positions.poolKey]),
        symbol = this[StockV2Positions.symbol],
        kind = this[StockV2Positions.kind],
        side = this[StockV2Positions.side],
        leverage = this[StockV2Positions.leverage],
        marginMdc = this[StockV2Positions.marginMdc],
        entryPriceMilli = this[StockV2Positions.entryPriceMilli],
        liqPriceMilli = this[StockV2Positions.liqPriceMilli],
        takeProfitPct = this[StockV2Positions.takeProfitPct],
        stopLossPct = this[StockV2Positions.stopLossPct],
        openedPulse = this[StockV2Positions.openedPulse],
        expirePulse = this[StockV2Positions.expirePulse],
        status = this[StockV2Positions.status],
        closePriceMilli = this[StockV2Positions.closePriceMilli],
        realizedPnlMdc = this[StockV2Positions.realizedPnlMdc],
        payoutMdc = this[StockV2Positions.payoutMdc],
        feeMdc = this[StockV2Positions.feeMdc],
        regretUsed = this[StockV2Positions.regretUsed],
        regretRefundMdc = this[StockV2Positions.regretRefundMdc],
        note = this[StockV2Positions.note],
        createdAt = this[StockV2Positions.createdAt],
        settledAt = this[StockV2Positions.settledAt],
        profitSurchargeBps = this[StockV2Positions.profitSurchargeBps],
    )

    /**
     * 计算玩家必须保留在主钱包的最低当前 MDC 门槛（严格对齐 trustPromotion.kts）：
     * - 未锁定且非原生 admin 的 3+ 级：保留 101 MDC（对应 points > 100）
     * - 未锁定且非原生 admin 的 3 级：保留 51 MDC（对应 points > 50）
     * - 3++ / 4- / 4 / 已锁定 / 其余等级：保留 0 MDC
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
            "3++", "3pp", "3plusplus", "4-", "4m", "4minus", "3+++", "4", "admin", "4+admin", "4admin" -> 0
            "3+", "3p", "3plus" -> 101
            "3" -> 51
            else -> 0
        }
    }

    @Volatile private var stockV2DailyTopUpLimitMdc = 1_000L
    @Volatile private var stockV2PersonalRiskLimitMdc = 10_000L
    @Volatile private var stockV2PersonalRiskDailyRestoreMdc = 1_000L
    @Volatile private var stockV2PersonalRiskFloorMdc = -30_000L

    /** Local config is read by stockMarket; cross-node daily idempotence is recorded in the database. */
    fun stockPoolPolicy(dailyTopUpLimitMdc: Long) {
        require(dailyTopUpLimitMdc >= 0L)
        stockV2DailyTopUpLimitMdc = dailyTopUpLimitMdc
    }

    private fun ensureStockV2StateRowInTx(pool: StockPool = StockPool.NORMAL) {
        StockV2State.insertIgnore {
            it[id] = pool.key
            it[payoutPoolMdc] = 0L
            it[poolFloorDayKey] = ""
        }
    }

    /** All finance mutations lock global before account and position rows. Never erase a negative balance. */
    private fun lockStockV2StateInTx(
        defaultFloorMdc: Long = 1_000L,
        todayKey: String = "",
        ts: Instant = now(),
        pool: StockPool = StockPool.NORMAL,
    ): ResultRow {
        ensureStockV2StateRowInTx()
        fun readLocked(which: StockPool) = StockV2State.selectAll().where { StockV2State.id eq which.key }.forUpdate().first()
        val global = readLocked(StockPool.NORMAL) // serialize every writer before accounts/positions or the staff row
        val row = if (pool == StockPool.NORMAL) global else {
            ensureStockV2StateRowInTx(pool)
            readLocked(pool)
        }
        val day = todayKey.trim()
        require(day.isEmpty() || (day.length == 10 && java.time.LocalDate.parse(day).toString() == day))
        // Shanghai ISO dates order lexicographically. Ignore a stale pre-midnight request after rollover.
        if (day.isNotEmpty() && day > row[StockV2State.poolFloorDayKey]) {
            val balance = row[StockV2State.payoutPoolMdc]
            val grant = StockV2PoolMath.dailyGrant(balance, defaultFloorMdc.coerceAtLeast(0L), stockV2DailyTopUpLimitMdc)
            val fundedBalance = Math.addExact(balance, grant)
            StockV2PoolDailyGrants.insert {
                it[id] = if (pool == StockPool.NORMAL) day else "staff:$day"
                it[beforeMdc] = balance
                it[grantMdc] = grant
                it[afterMdc] = fundedBalance
                it[grantedAt] = ts
            }
            StockV2State.update({ StockV2State.id eq pool.key }) {
                it[payoutPoolMdc] = fundedBalance
                it[totalDailyInjectedMdc] = Math.addExact(row[StockV2State.totalDailyInjectedMdc], grant)
                it[poolFloorDayKey] = day
                if (fundedBalance > 0L) it[depletedBySummary] = ""
                it[updatedAt] = ts
            }
            return readLocked(pool)
        }
        return row
    }

    /** Only a core-4/console caller may set the absolute balance; leave plenty of headroom for subsequent arithmetic. */
    const val STOCK_POOL_MANUAL_LIMIT = 1_000_000_000L

    fun setStockPoolBalance(actor: String, target: Long, defaultFloorMdc: Long, ts: Instant = now(), pool: StockPool = StockPool.NORMAL): Long =
        transactionWithDeadlockRetry {
            require(actor.isNotBlank() && actor.length <= UID_LENGTH && target in -STOCK_POOL_MANUAL_LIMIT..STOCK_POOL_MANUAL_LIMIT)
            // Settle any due grant first; a fresh-day status or pulse must not immediately overwrite the requested level.
            val stateRow = lockStockV2StateInTx(defaultFloorMdc, shanghaiDateString(ts), ts, pool)
            val old = stateRow[StockV2State.payoutPoolMdc]
            val nextDepleted = nextDepletedSummaryInTx(stateRow[StockV2State.depletedBySummary], old, target, actor, "管理员调整水池", ts)
            StockV2State.update({ StockV2State.id eq pool.key }) {
                it[payoutPoolMdc] = target
                it[depletedBySummary] = nextDepleted
                it[updatedAt] = ts
            }
            StockV2PoolBalanceAudit.insert {
                it[poolKey] = pool.key
                it[actorUid] = actor
                it[beforeMdc] = old
                it[afterMdc] = target
                it[changedAt] = ts
            }
            old
        }

    /** Caller must pass the existing level-4/console permission gate before invoking. */
    fun setStockPoolRefillOverride(actor: String, pct: Int, pool: StockPool = StockPool.NORMAL): Int? = transactionWithDeadlockRetry {
        require(actor.isNotBlank() && actor.length <= UID_LENGTH && pct in 0..100)
        val old = lockStockV2StateInTx(pool = pool)[StockV2State.refillRatioOverridePct]
        StockV2State.update({ StockV2State.id eq pool.key }) {
            it[refillRatioOverridePct] = pct
            it[updatedAt] = now()
        }
        StockV2PoolRatioAudit.insert {
            it[poolKey] = pool.key
            it[actorUid] = actor
            it[previousOverride] = old
            it[newOverride] = pct
        }
        old
    }

    /** 供同包补偿模块使用：带死锁重试的事务入口。 */
    fun <T> inStockTransaction(block: Transaction.() -> T): T = transactionWithDeadlockRetry(block = block)

    /** 供同包补偿模块使用：锁定全局水池并先按上海自然日结算当日补给，防止先补差再触发当日补给多拨。 */
    fun lockStockV2StateForRestitutionInTx(
        defaultFloorMdc: Long,
        todayKey: String,
        ts: Instant = now(),
        pool: StockPool = StockPool.NORMAL,
    ): Long = lockStockV2StateInTx(defaultFloorMdc, todayKey, ts, pool)[StockV2State.payoutPoolMdc]

    /** 供同包补偿模块使用：按无环锁序锁定正式账号生命周期行，防止与删号并发。 */
    fun lockStockAccountLifecycleInTx(uid: String): Boolean = lockAccountLifecycleInTx(uid)

    /** 锁定正式账号生命周期行 Accounts(id)，防止与删号并发写出孤儿模拟盘行；账号不存在返回 false。 */
    private fun lockAccountLifecycleInTx(uid: String): Boolean {
        val accountId = accountIdFromSubjectUid(uid) ?: return false
        return Accounts.select(Accounts.id)
            .where { Accounts.id eq accountId }
            .forUpdate()
            .any()
    }

    /** 读取当前全局脉冲序号（不加行锁；优先直接读已有行，避免在持单用户锁时执行 insertIgnore）。 */
    private fun readStockV2PulseSeqInTx(): Long {
        val existing = StockV2State.select(StockV2State.pulseSeq)
            .where { StockV2State.id eq STOCK_V2_GLOBAL_KEY }
            .firstOrNull()
        if (existing != null) return existing[StockV2State.pulseSeq]
        ensureStockV2StateRowInTx()
        return StockV2State.select(StockV2State.pulseSeq)
            .where { StockV2State.id eq STOCK_V2_GLOBAL_KEY }
            .first()[StockV2State.pulseSeq]
    }

    /** Per-day grant and initialization share the same locked transition as all trades. */
    private fun ensurePoolFloorInTx(todayKey: String, defaultFloorMdc: Long, ts: Instant = now()) {
        lockStockV2StateInTx(defaultFloorMdc, todayKey, ts)
    }

    /** The enclosing transaction locked global first. Split at the balance after any profit debit. */
    private fun recycleToPoolInTx(
        amountMdc: Long,
        refillRatioPct: Int,
        todayKey: String,
        defaultFloorMdc: Long,
        ts: Instant = now(),
        pool: StockPool = StockPool.NORMAL,
    ) {
        if (amountMdc <= 0L) return
        val state = lockStockV2StateInTx(defaultFloorMdc, todayKey, ts, pool)
        val balance = state[StockV2State.payoutPoolMdc]
        val normalPct = state[StockV2State.refillRatioOverridePct] ?: refillRatioPct.coerceIn(0, 100)
        val split = StockV2PoolMath.split(balance, amountMdc, normalPct)
        StockV2State.update({ StockV2State.id eq pool.key }) {
            it[payoutPoolMdc] = Math.addExact(balance, split.toPool)
            it[totalBurnedMdc] = Math.addExact(state[StockV2State.totalBurnedMdc], split.burned)
            it[totalRecycledMdc] = Math.addExact(state[StockV2State.totalRecycledMdc], amountMdc)
            it[updatedAt] = ts
        }
    }

    /** Deduct the full gross gain; the exchange, never the player's wallet, may be in debt. */
    private fun payTradingProfitInTx(profit: Long, ts: Instant, pool: StockPool = StockPool.NORMAL) {
        if (profit <= 0L) return
        val state = lockStockV2StateInTx(ts = ts, pool = pool)
        StockV2State.update({ StockV2State.id eq pool.key }) {
            it[payoutPoolMdc] = Math.subtractExact(state[StockV2State.payoutPoolMdc], profit)
            it[updatedAt] = ts
        }
    }

    private fun lockStockV2AccountInTx(uid: String): ResultRow {
        StockV2Accounts.insertIgnore {
            it[id] = uid
        }
        return StockV2Accounts.selectAll()
            .where { StockV2Accounts.id eq uid }
            .forUpdate()
            .first()
    }

    /** 锁定单用户主钱包 TrustProfiles 行（不修改业务数值）。 */
    private fun lockTrustProfileForStockInTx(uid: String, ts: Instant = now()): String? {
        ensureTrustProfile(uid)
        val role = TrustProfiles.select(TrustProfiles.manualLevelCode)
            .where { TrustProfiles.id eq uid }
            .forUpdate()
            .first()[TrustProfiles.manualLevelCode]
        TrustProfiles.update({ TrustProfiles.id eq uid }) {
            it[updatedAt] = ts
        }
        return role
    }

    private const val STOCK_POOL_ROLE_CHANGED = "身份等级已变化，请重新打开菜单确认；未扣款或创建订单"

    /** 纯内存计算账户套餐到期状态与上海自然日累计收益投影（绝不写库）。 */
    private fun projectNormalizedStockV2Account(
        rec: StockV2AccountRecord,
        todayKey: String?,
        nowEpochSec: Long,
    ): StockV2AccountRecord {
        val expired = rec.planTier != "FREE" &&
            rec.planExpiresAt != null &&
            rec.planExpiresAt.epochSecond <= nowEpochSec
        val normDayKey = todayKey?.trim()?.take(16)
        val dayChanged = !normDayKey.isNullOrEmpty() && rec.dayKey != normDayKey
        if (!expired && !dayChanged) return rec
        return rec.copy(
            planTier = if (expired) "FREE" else rec.planTier,
            planCycle = if (expired) "NONE" else rec.planCycle,
            planExpiresAt = if (expired) null else rec.planExpiresAt,
            freeRegretLeft = if (expired) 0 else rec.freeRegretLeft,
            paidRegretUsed = if (expired) 0 else rec.paidRegretUsed,
            dayKey = if (dayChanged) normDayKey!! else rec.dayKey,
            dayNetProfitMdc = if (dayChanged) 0L else rec.dayNetProfitMdc,
        )
    }

    /** 读取并按需校正账户套餐到期状态与上海自然日累计收益（仅限已持 forUpdate() 行锁的写事务调用）。 */
    private fun normalizeStockV2AccountInTx(
        row: ResultRow,
        todayKey: String?,
        nowEpochSec: Long,
        ts: Instant = now(),
    ): StockV2AccountRecord {
        val rec = row.toStockV2AccountRecord()
        val projected = projectNormalizedStockV2Account(rec, todayKey, nowEpochSec)
        if (projected == rec) return rec
        StockV2Accounts.update({ StockV2Accounts.id eq rec.uid }) {
            it[planTier] = projected.planTier
            it[planCycle] = projected.planCycle
            it[planExpiresAt] = projected.planExpiresAt
            it[freeRegretLeft] = projected.freeRegretLeft
            it[paidRegretUsed] = projected.paidRegretUsed
            it[dayKey] = projected.dayKey
            it[dayNetProfitMdc] = projected.dayNetProfitMdc
            it[updatedAt] = ts
        }
        return projected.copy(updatedAt = ts)
    }

    /** 裁剪单用户已结算记录（status != OPEN），仅保留最新 30 条（settledAt DESC, id DESC）。 */
    private fun pruneStockV2SettledPositionsInTx(uid: String, keep: Int = STOCK_V2_MAX_SETTLED_KEEP) {
        val settledIds = StockV2Positions.select(StockV2Positions.id)
            .where { (StockV2Positions.uid eq uid) and (StockV2Positions.status neq "OPEN") }
            .orderBy(StockV2Positions.settledAt to SortOrder.DESC, StockV2Positions.id to SortOrder.DESC)
            .map { it[StockV2Positions.id].value }
        if (settledIds.size <= keep) return
        val toDelete = settledIds.drop(keep)
        StockV2Positions.deleteWhere { StockV2Positions.id inList toDelete }
    }

    private fun getPlayerActiveSentRedPacketRemainingMdcInTx(uid: String): Long {
        if (!isPersistentAccountUid(uid)) return 0L
        val sumExpr = RedPackets.remainingAmount.sum()
        // MdtRedPackets.status 实际存储小写 "active"
        return RedPackets.select(sumExpr)
            .where { (RedPackets.senderUid eq uid) and (RedPackets.status eq "active") }
            .firstOrNull()
            ?.get(sumExpr)
            ?.toLong()
            ?.coerceAtLeast(0L)
            ?: 0L
    }

    private fun readWalletCurrentMdcInTx(uid: String): Int {
        if (!isPersistentAccountUid(uid)) return 0
        return TrustProfiles.select(TrustProfiles.currentPoints)
            .where { TrustProfiles.id eq uid }
            .firstOrNull()
            ?.get(TrustProfiles.currentPoints)
            ?: 0
    }

    private fun clampMarketMetric(value: BigDecimal): Long = value
        .coerceIn(BigDecimal.valueOf(Long.MIN_VALUE), BigDecimal.valueOf(Long.MAX_VALUE)).longValueExact()

    private fun loadStockV2MarketSnapshotInTx(): StockV2MarketSnapshot {
        ensureStockV2StateRowInTx()
        val states = StockV2State.selectAll()
            .where { (StockV2State.id eq STOCK_V2_GLOBAL_KEY) or (StockV2State.id eq StockPool.STAFF.key) }
            .associate { it[StockV2State.id].value to it.toStockV2StateRecord() }
        val state = states.getValue(StockPool.NORMAL.key)
        val staff = states[StockPool.STAFF.key] ?: StockV2StateRecord(0L, 0L, 0L, "", 0L, 0L, "[]", Instant.EPOCH)
        val symbols = StockV2Symbols.selectAll()
            .orderBy(StockV2Symbols.basePriceMilli to SortOrder.ASC, StockV2Symbols.id to SortOrder.ASC)
            .map { it.toStockV2SymbolRecord() }
        val p = StockV2Positions
        // PostgreSQL and H2 return a wider numeric for SUM(BIGINT); never first narrow it to Long.
        val marginSum = CustomFunction("SUM", DecimalColumnType(38, 0), p.marginMdc)
        val countExpr = p.id.count()
        val longBy = mutableMapOf<String, BigDecimal>()
        val shortBy = mutableMapOf<String, BigDecimal>()
        var openLevCount = 0L
        p.select(p.symbol, p.side, p.leverage, marginSum, countExpr)
            .where { (p.kind eq "LEVERAGE") and (p.status eq "OPEN") }
            .groupBy(p.symbol, p.side, p.leverage)
            .forEach { row ->
                openLevCount = StockV2DebtRisk.plusGross(openLevCount, row[countExpr])
                val sym = row[p.symbol]
                val amount = row[marginSum].multiply(BigDecimal.valueOf(row[p.leverage].toLong()))
                val by = if (row[p.side] == "SHORT") shortBy else longBy
                by[sym] = (by[sym] ?: BigDecimal.ZERO).add(amount)
            }
        val h = StockV2Holdings
        val sharesSum = CustomFunction("SUM", DecimalColumnType(38, 0), h.shares)
        val spotShares = h.select(h.symbol, sharesSum).where { h.shares greater 0L }.groupBy(h.symbol)
            .associate { it[h.symbol] to clampMarketMetric(it[sharesSum]) }
        return StockV2MarketSnapshot(
            state = state, staffState = staff, symbols = symbols,
            netLongBySymbol = (longBy.keys + shortBy.keys).associateWith {
                clampMarketMetric((longBy[it] ?: BigDecimal.ZERO).subtract(shortBy[it] ?: BigDecimal.ZERO))
            },
            openLeverageCount = openLevCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            spotSharesBySymbol = spotShares,
            grossLongBySymbol = longBy.mapValues { clampMarketMetric(it.value) },
            grossShortBySymbol = shortBy.mapValues { clampMarketMetric(it.value) },
        )
    }

    private fun computePlayerNetWorthMdcInTx(uid: String, walletCurrentMdc: Int, cashMdc: Long): Long {
        val priceBySymbol = StockV2Symbols.select(StockV2Symbols.id, StockV2Symbols.lastPriceMilli)
            .associate { it[StockV2Symbols.id].value to it[StockV2Symbols.lastPriceMilli] }
        var holdingValue = 0L
        StockV2Holdings.select(StockV2Holdings.symbol, StockV2Holdings.shares)
            .where { (StockV2Holdings.uid eq uid) and (StockV2Holdings.shares greater 0L) }
            .forEach { row ->
                val price = priceBySymbol[row[StockV2Holdings.symbol]] ?: 0L
                holdingValue += roundFloorSharesValueMdc(row[StockV2Holdings.shares], price)
            }
        var openMargin = 0L
        var openUnrealizedGain = 0L
        StockV2Positions.select(
            StockV2Positions.symbol,
            StockV2Positions.side,
            StockV2Positions.leverage,
            StockV2Positions.marginMdc,
            StockV2Positions.entryPriceMilli,
        )
            .where {
                (StockV2Positions.uid eq uid) and
                    (StockV2Positions.kind eq "LEVERAGE") and
                    (StockV2Positions.status eq "OPEN")
            }
            .forEach { row ->
                val margin = row[StockV2Positions.marginMdc].coerceAtLeast(0L)
                openMargin += margin
                val curPrice = priceBySymbol[row[StockV2Positions.symbol]] ?: row[StockV2Positions.entryPriceMilli]
                val rawPnl = computeStockV2RawPnlMdc(
                    marginMdc = margin,
                    leverage = row[StockV2Positions.leverage],
                    side = row[StockV2Positions.side],
                    entryPriceMilli = row[StockV2Positions.entryPriceMilli],
                    closePriceMilli = curPrice,
                )
                if (rawPnl > 0L) openUnrealizedGain += rawPnl
            }
        val redPacket = getPlayerActiveSentRedPacketRemainingMdcInTx(uid)
        return walletCurrentMdc.toLong().coerceAtLeast(0L) + cashMdc.coerceAtLeast(0L) + holdingValue + openMargin + openUnrealizedGain + redPacket
    }

    /** 1. 确保全局状态行与 8 只标的种子已初始化，并返回完整行情快照。 */
    fun ensureStockV2Initialized(
        seeds: List<StockV2SymbolSeed>,
        defaultPoolFloorMdc: Long,
        todayKey: String,
    ): StockV2MarketSnapshot = transaction {
        val ts = now()
        val day = todayKey.trim().take(16)
        ensurePoolFloorInTx(day, defaultPoolFloorMdc, ts)
        lockStockV2StateInTx(defaultPoolFloorMdc, day, ts, StockPool.STAFF)
        seeds.forEach { seed ->
            val sym = seed.symbol.trim().uppercase().take(16)
            val base = seed.basePriceMilli.coerceAtLeast(1_000L)
            val inserted = StockV2Symbols.insertIgnore {
                it[id] = sym
                it[name] = seed.name.take(48)
                it[tierRequired] = seed.tierRequired.trim().uppercase().take(16)
                it[basePriceMilli] = base
                it[lastPriceMilli] = base
                it[prevPriceMilli] = base
                it[dayOpenMilli] = base
                it[dayKey] = day
                it[updatedAt] = ts
            }
            if (inserted.insertedCount == 0) {
                StockV2Symbols.update({ StockV2Symbols.id eq sym }) {
                    it[name] = seed.name.take(48)
                    it[tierRequired] = seed.tierRequired.trim().uppercase().take(16)
                    it[basePriceMilli] = base
                }
            }
        }
        loadStockV2MarketSnapshotInTx()
    }

    /** 2. 读取行情快照（含全局状态、标的列表、各股净多头与活跃倍率单数）。 */
    fun loadStockV2MarketSnapshot(): StockV2MarketSnapshot = transaction {
        loadStockV2MarketSnapshotInTx()
    }

    /** 个人风险账本已关闭；保留签名避免兼容破坏，不再读写数据库。 */
    fun observeStockV2PersonalRiskDay(uid: String, ts: Instant = now()): Boolean = false

    /** 3. 读取单玩家完整快照（纯内存只读投影已到期订阅与跨日收益，不写库）。 */
    fun loadPlayerStockV2Snapshot(
        uid: String,
        isNativeAdmin: Boolean,
        effectiveLevelCode: String?,
        todayKey: String,
        nowEpochSec: Long,
    ): StockV2PlayerSnapshot = transaction {
        val ts = now()
        val wallet = readWalletCurrentMdcInTx(uid)
        val floor = computeStockWalletFloorInTx(uid, isNativeAdmin, effectiveLevelCode)
        val redPacket = getPlayerActiveSentRedPacketRemainingMdcInTx(uid)
        val rawAccount = StockV2Accounts.selectAll().where { StockV2Accounts.id eq uid }.firstOrNull()
        val account = if (rawAccount != null) {
            projectNormalizedStockV2Account(rawAccount.toStockV2AccountRecord(), todayKey, nowEpochSec)
        } else {
            StockV2AccountRecord(
                uid = uid,
                cashMdc = 0L,
                planTier = "FREE",
                planCycle = "NONE",
                planExpiresAt = null,
                freeRegretLeft = 0,
                paidRegretUsed = 0,
                quotaTransferEvents = "",
                quotaTradeEvents = "",
                pnlEvents5h = "",
                dayKey = todayKey.take(16),
                dayNetProfitMdc = 0L,
                totalSpentSubMdc = 0L,
                lastIp = "",
                updatedAt = ts,
            )
        }
        val holdings = StockV2Holdings.selectAll()
            .where { (StockV2Holdings.uid eq uid) and (StockV2Holdings.shares greater 0L) }
            .orderBy(StockV2Holdings.symbol to SortOrder.ASC)
            .map { it.toStockV2HoldingRecord() }
        val openPositions = StockV2Positions.selectAll()
            .where { (StockV2Positions.uid eq uid) and (StockV2Positions.status eq "OPEN") }
            .orderBy(StockV2Positions.id to SortOrder.DESC)
            .map { it.toStockV2PositionRecord() }
        val recentSettled = StockV2Positions.selectAll()
            .where { (StockV2Positions.uid eq uid) and (StockV2Positions.status neq "OPEN") }
            .orderBy(StockV2Positions.settledAt to SortOrder.DESC, StockV2Positions.id to SortOrder.DESC)
            .limit(STOCK_V2_MAX_SETTLED_KEEP)
            .map { it.toStockV2PositionRecord() }
        val personalSettings = StockV2State.selectAll().where { StockV2State.id eq STOCK_V2_GLOBAL_KEY }.firstOrNull()
        StockV2PlayerSnapshot(
            uid = uid,
            walletCurrentMdc = wallet,
            walletFloorMdc = floor,
            activeSentRedPacketMdc = redPacket,
            account = account,
            holdings = holdings,
            openPositions = openPositions,
            recentSettled = recentSettled,
            personalRiskBalanceMdc = 0L,
            personalRiskReservedMdc = BigInteger.ZERO,
            openingPaused = personalSettings?.get(StockV2State.openingPaused) ?: false,
        )
    }

    /** 4. 查询玩家已发出且仍活跃（status = "active"）的红包剩余 MDC 总额。 */
    fun getPlayerActiveSentRedPacketRemainingMdc(uid: String): Long = transaction {
        getPlayerActiveSentRedPacketRemainingMdcInTx(uid)
    }

    /** 5. 从主钱包转入模拟盘（锁内按实时档位校验 5h 划转配额与保级底仓，不锁全局表）。 */
    fun transferStockV2CashIn(
        uid: String,
        amountMdc: Int,
        isNativeAdmin: Boolean,
        effectiveLevelCode: String?,
        transferQuotaCapForTier: (String) -> Long,
        nowEpochSec: Long,
        ip: String,
    ): StockV2CashOpResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2CashOpResult(false, "请先登录正式账号")
        if (amountMdc <= 0) return@transactionWithDeadlockRetry StockV2CashOpResult(false, "转入金额必须大于 0")
        val ts = now()
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2CashOpResult(false, "账号不存在或已注销")
        lockTrustProfileForStockInTx(uid, ts)
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), null, nowEpochSec, ts)
        val used = sumStockV2AllEvents(account.quotaTransferEvents, nowEpochSec)
        val cap = transferQuotaCapForTier(account.planTier).coerceAtLeast(0L)
        if (used + amountMdc.toLong() > cap) {
            return@transactionWithDeadlockRetry StockV2CashOpResult(
                ok = false,
                message = "超出 5 小时划转额度（已用 $used / 上限 $cap MDC）",
                cashAfter = account.cashMdc,
                walletAfter = readWalletCurrentMdcInTx(uid),
                quotaUsed5h = used,
            )
        }
        val floor = computeStockWalletFloorInTx(uid, isNativeAdmin, effectiveLevelCode)
        val debited = debitCurrentTrustPointsInTx(uid, amountMdc, allowStaffSubject = false, minRemainingPoints = floor)
        val walletAfter = readWalletCurrentMdcInTx(uid)
        if (!debited) {
            val avail = (walletAfter - floor).coerceAtLeast(0)
            return@transactionWithDeadlockRetry StockV2CashOpResult(
                ok = false,
                message = if (floor > 0) "主钱包可转入余额不足（当前 $walletAfter，需保留保级底仓 $floor，可转 $avail MDC）"
                else "主钱包余额不足（当前 $walletAfter MDC）",
                cashAfter = account.cashMdc,
                walletAfter = walletAfter,
                quotaUsed5h = used,
            )
        }
        val newCash = account.cashMdc + amountMdc.toLong()
        val newEvents = appendStockV2WindowEvent(account.quotaTransferEvents, nowEpochSec, amountMdc.toLong())
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[quotaTransferEvents] = newEvents
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        StockV2CashOpResult(
            ok = true,
            message = "成功转入 $amountMdc MDC",
            amountMdc = amountMdc,
            walletAfter = walletAfter,
            cashAfter = newCash,
            quotaUsed5h = used + amountMdc.toLong(),
        )
    }

    /** 6. 从模拟盘转出回主钱包（只增 current_points，绝不增 total_points，锁内按实时档位校验 5h 划转配额；停用退场态可跳过配额）。 */
    fun transferStockV2CashOut(
        uid: String,
        amountMdc: Int,
        transferQuotaCapForTier: (String) -> Long,
        nowEpochSec: Long,
        ip: String,
        bypassQuota: Boolean = false,
    ): StockV2CashOpResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2CashOpResult(false, "请先登录正式账号")
        if (amountMdc <= 0) return@transactionWithDeadlockRetry StockV2CashOpResult(false, "转出金额必须大于 0")
        val ts = now()
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2CashOpResult(false, "账号不存在或已注销")
        lockTrustProfileForStockInTx(uid, ts)
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), null, nowEpochSec, ts)
        if (account.cashMdc < amountMdc.toLong()) {
            return@transactionWithDeadlockRetry StockV2CashOpResult(
                ok = false,
                message = "模拟盘可用现金不足（当前 ${account.cashMdc} MDC）",
                cashAfter = account.cashMdc,
                walletAfter = readWalletCurrentMdcInTx(uid),
            )
        }
        val used = sumStockV2AllEvents(account.quotaTransferEvents, nowEpochSec)
        val cap = transferQuotaCapForTier(account.planTier).coerceAtLeast(0L)
        if (!bypassQuota && used + amountMdc.toLong() > cap) {
            return@transactionWithDeadlockRetry StockV2CashOpResult(
                ok = false,
                message = "超出 5 小时划转额度（已用 $used / 上限 $cap MDC）",
                cashAfter = account.cashMdc,
                walletAfter = readWalletCurrentMdcInTx(uid),
                quotaUsed5h = used,
            )
        }
        val newCash = account.cashMdc - amountMdc.toLong()
        val newEvents = appendStockV2WindowEvent(account.quotaTransferEvents, nowEpochSec, amountMdc.toLong())
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[quotaTransferEvents] = newEvents
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        val walletAfter = creditCurrentTrustPointsInTx(uid, amountMdc)
        StockV2CashOpResult(
            ok = true,
            message = "成功转出 $amountMdc MDC 至主钱包",
            amountMdc = amountMdc,
            walletAfter = walletAfter,
            cashAfter = newCash,
            quotaUsed5h = used + amountMdc.toLong(),
        )
    }

    /** 7. 购买/升档/转月卡/续费 AI 五档订阅（单事务跨钱包原子扣款 + 锁内状态机与实时计价校验 + 水池 40%/60% 拆分）。 */
    fun purchaseStockV2Subscription(
        uid: String,
        targetTier: String,
        targetCycle: String,
        durationSeconds: Long,
        priceCalc: (Long) -> Long,
        minNetWorthMdc: Long,
        isNativeAdmin: Boolean,
        effectiveLevelCode: String?,
        grantFreeRegret: Boolean,
        refillRatioPct: Int,
        poolFloorMdc: Long,
        todayKey: String,
        nowEpochSec: Long,
        ip: String,
        expectedPriceMdc: Long? = null,
        pool: StockPool = StockPool.NORMAL,
        poolMatchesRole: ((String?) -> Boolean)? = null,
    ): StockV2SubResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2SubResult(false, "请先登录正式账号")
        val normTier = targetTier.trim().uppercase()
        val normCycle = targetCycle.trim().uppercase()
        if (stockV2TierOrder(normTier) <= 0 || normCycle !in setOf("DAY", "WEEK", "MONTH") || durationSeconds <= 0L) {
            return@transactionWithDeadlockRetry StockV2SubResult(false, "无效的订阅套餐参数")
        }
        val ts = now()
        lockStockV2StateInTx(ts = ts, pool = pool)
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2SubResult(false, "账号不存在或已注销")
        val lockedRole = lockTrustProfileForStockInTx(uid, ts)
        if (poolMatchesRole != null && !poolMatchesRole(lockedRole)) {
            return@transactionWithDeadlockRetry StockV2SubResult(false, STOCK_POOL_ROLE_CHANGED)
        }
        lockStockV2StateInTx(poolFloorMdc, todayKey, ts, pool)
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), todayKey, nowEpochSec, ts)
        val walletBefore = readWalletCurrentMdcInTx(uid)
        val netWorth = computePlayerNetWorthMdcInTx(uid, walletBefore, account.cashMdc)
        if (netWorth < minNetWorthMdc) {
            return@transactionWithDeadlockRetry StockV2SubResult(
                ok = false,
                message = "全口径总资产不足（当前 $netWorth / 需达 $minNetWorthMdc MDC）",
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
                netWorthMdc = netWorth,
            )
        }
        val actualPriceMdc = priceCalc(netWorth)
        if (actualPriceMdc <= 0L) {
            return@transactionWithDeadlockRetry StockV2SubResult(
                ok = false,
                message = "无效的订阅套餐价格",
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
                netWorthMdc = netWorth,
            )
        }
        if (expectedPriceMdc != null && actualPriceMdc != expectedPriceMdc) {
            return@transactionWithDeadlockRetry StockV2SubResult(
                ok = false,
                message = "订阅价格已变动（$expectedPriceMdc → $actualPriceMdc MDC），请重新确认",
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
                netWorthMdc = netWorth,
            )
        }
        val curOrder = stockV2TierOrder(account.planTier)
        val targetOrder = stockV2TierOrder(normTier)
        if (curOrder > targetOrder) {
            return@transactionWithDeadlockRetry StockV2SubResult(
                ok = false,
                message = "当前套餐 ${account.planTier} 高于目标档位 $normTier，到期后方可降档",
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
                netWorthMdc = netWorth,
            )
        }
        val isSameTierActive = curOrder == targetOrder && curOrder > 0
        val isCycleUpgradeToMonth = isSameTierActive && account.planCycle != "MONTH" && normCycle == "MONTH"
        val isMonthRenewal = isSameTierActive && account.planCycle == "MONTH" && normCycle == "MONTH"
        if (isSameTierActive && !isCycleUpgradeToMonth && !isMonthRenewal) {
            return@transactionWithDeadlockRetry StockV2SubResult(
                ok = false,
                message = "当前已是 ${account.planTier} 有效套餐，到期前不支持同档叠加日卡/周卡；如需长期使用请直接升级月卡",
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
                netWorthMdc = netWorth,
            )
        }
        if (isMonthRenewal) {
            val expSec = account.planExpiresAt?.epochSecond ?: 0L
            val remainingSec = expSec - nowEpochSec
            if (remainingSec > 7L * 86_400L) {
                return@transactionWithDeadlockRetry StockV2SubResult(
                    ok = false,
                    message = "同档月卡仅剩不足或等于 7 天时才可续费",
                    cashAfter = account.cashMdc,
                    walletAfter = walletBefore,
                    netWorthMdc = netWorth,
                )
            }
        }
        val fromCash = account.cashMdc.coerceAtLeast(0L).coerceAtMost(actualPriceMdc)
        val fromWallet = actualPriceMdc - fromCash
        val floor = computeStockWalletFloorInTx(uid, isNativeAdmin, effectiveLevelCode)
        var walletAfter = walletBefore
        if (fromWallet > 0L) {
            if (fromWallet > Int.MAX_VALUE.toLong()) {
                return@transactionWithDeadlockRetry StockV2SubResult(false, "主钱包余额不足", cashAfter = account.cashMdc, walletAfter = walletBefore, netWorthMdc = netWorth)
            }
            val ok = debitCurrentTrustPointsInTx(uid, fromWallet.toInt(), allowStaffSubject = false, minRemainingPoints = floor)
            walletAfter = readWalletCurrentMdcInTx(uid)
            if (!ok) {
                val avail = (walletAfter - floor).coerceAtLeast(0)
                return@transactionWithDeadlockRetry StockV2SubResult(
                    ok = false,
                    message = "总余额不足：需 $actualPriceMdc MDC（模拟盘 ${account.cashMdc}，主钱包可用 $avail）",
                    cashAfter = account.cashMdc,
                    walletAfter = walletAfter,
                    netWorthMdc = netWorth,
                )
            }
        }
        val newCash = account.cashMdc - fromCash
        val baseExpireSec = if (isMonthRenewal && account.planExpiresAt != null && account.planExpiresAt.epochSecond > nowEpochSec) {
            account.planExpiresAt.epochSecond
        } else {
            nowEpochSec
        }
        val newExpiresAt = Instant.ofEpochSecond(baseExpireSec + durationSeconds)
        val newFreeRegret = if (grantFreeRegret) 1 else 0
        // 仅月卡（开通/升档/续费）或过期后重订才重置加购计数；同有效期内日/周卡切档不可反复刷加购上限
        val wasExpiredOrFree = account.planTier == "FREE" || account.planExpiresAt == null || !account.planExpiresAt.isAfter(Instant.ofEpochSecond(nowEpochSec))
        val newPaidRegret = if (normCycle == "MONTH" || wasExpiredOrFree) 0 else account.paidRegretUsed
        val newTotalSpentSub = account.totalSpentSubMdc + actualPriceMdc
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[planTier] = normTier.take(16)
            it[planCycle] = normCycle.take(16)
            it[planExpiresAt] = newExpiresAt
            it[freeRegretLeft] = newFreeRegret
            it[paidRegretUsed] = newPaidRegret
            it[totalSpentSubMdc] = newTotalSpentSub
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        recycleToPoolInTx(actualPriceMdc, refillRatioPct, todayKey, poolFloorMdc, ts, pool)
        StockV2SubResult(
            ok = true,
            message = when {
                isMonthRenewal -> "续费 $normTier 月卡成功"
                isCycleUpgradeToMonth -> "升级 $normTier 月卡成功"
                else -> "订阅 $normTier 成功"
            },
            planTier = normTier,
            planCycle = normCycle,
            planExpiresAt = newExpiresAt,
            freeRegretLeft = newFreeRegret,
            paidRegretUsed = newPaidRegret,
            cashDelta = -fromCash,
            cashAfter = newCash,
            walletDelta = -fromWallet.toInt(),
            walletAfter = walletAfter,
            netWorthMdc = netWorth,
        )
    }

    const val STOCK_V2_RELIST_SECONDS = 1_800L
    const val STOCK_V2_MIN_BASE_PRICE_MILLI = 1_000L
    const val STOCK_V2_MAX_BASE_PRICE_MILLI = 10_000_000L
    const val STOCK_V2_MAX_SYMBOLS = 24
    private val STOCK_V2_SYMBOL_CODE_REGEX = Regex("^[A-Z][A-Z0-9]{1,7}$")
    private val STOCK_V2_VALID_TIERS = setOf("FREE", "GO", "PLUS", "PRO", "ULTRA")

    data class StockV2CreateSymbolResult(
        val ok: Boolean,
        val message: String,
        val symbol: String = "",
        val name: String = "",
        val tierRequired: String = "FREE",
        val basePriceMilli: Long = 0L,
    )

    data class StockV2RelistResult(
        val ok: Boolean,
        val message: String,
        val listingGeneration: Long = 0L,
        val newBaseMilli: Long = 0L,
    )

    /** Admin create a new tradable stock symbol directly in DB, immediately listed at basePriceMilli. */
    fun createStockV2Symbol(
        symbol: String,
        name: String,
        basePriceMilli: Long,
        tierRequired: String = "FREE",
        asOf: Instant = now(),
    ): StockV2CreateSymbolResult = transactionWithDeadlockRetry {
        val sym = symbol.trim().uppercase()
        if (!STOCK_V2_SYMBOL_CODE_REGEX.matches(sym)) {
            return@transactionWithDeadlockRetry StockV2CreateSymbolResult(
                false,
                "股票代码格式无效（需 2–8 位大写字母/数字，且以字母开头，如 SILC、NEW1）。",
            )
        }
        val cleanName = name.trim()
        if (cleanName.isEmpty() || cleanName.length > 16 || cleanName.any { it == '\n' || it == '\r' || it == '[' || it == ']' }) {
            return@transactionWithDeadlockRetry StockV2CreateSymbolResult(
                false,
                "股票名称无效（需 1–16 字，且不能包含换行或 [ ] 色标符号）。",
            )
        }
        if (basePriceMilli !in STOCK_V2_MIN_BASE_PRICE_MILLI..STOCK_V2_MAX_BASE_PRICE_MILLI) {
            return@transactionWithDeadlockRetry StockV2CreateSymbolResult(
                false,
                "发行价需在 1.00 ~ 10000.00 MDC 之间。",
            )
        }
        val normTier = tierRequired.trim().uppercase().ifEmpty { "FREE" }
        if (normTier !in STOCK_V2_VALID_TIERS) {
            return@transactionWithDeadlockRetry StockV2CreateSymbolResult(
                false,
                "未知准入档位：$tierRequired（仅支持 FREE / GO / PLUS / PRO / ULTRA）。",
            )
        }
        val s = StockV2Symbols
        lockStockV2StateInTx(ts = asOf)
        if (s.select(s.id).where { s.id eq sym }.limit(1).any()) {
            return@transactionWithDeadlockRetry StockV2CreateSymbolResult(false, "标的 $sym 已存在，不能重复新增。")
        }
        val totalCount = s.selectAll().count()
        if (totalCount >= STOCK_V2_MAX_SYMBOLS) {
            return@transactionWithDeadlockRetry StockV2CreateSymbolResult(false, "标的数已达上限（最多 $STOCK_V2_MAX_SYMBOLS 只）。")
        }
        val day = shanghaiDateString(asOf)
        s.insert {
            it[id] = sym
            it[s.name] = cleanName
            it[s.tierRequired] = normTier
            it[s.basePriceMilli] = basePriceMilli
            it[lastPriceMilli] = basePriceMilli
            it[prevPriceMilli] = basePriceMilli
            it[dayOpenMilli] = basePriceMilli
            it[dayKey] = day
            it[barsCompact] = ""
            it[drawQueueCompact] = ""
            it[lastEventText] = "新股发行上市，按发行价开盘"
            it[updatedAt] = asOf
        }
        StockV2CreateSymbolResult(
            ok = true,
            message = "新股 $cleanName ($sym) 已发行上市。",
            symbol = sym,
            name = cleanName,
            tierRequired = normTier,
            basePriceMilli = basePriceMilli,
        )
    }

    /** The interval is wall time, independent of pulse count, uptime, market hours or the day boundary. */
    fun relistDueStockV2Symbols(asOf: Instant = now()): Int = transactionWithDeadlockRetry {
        relistDueStockV2SymbolsInTx(asOf)
    }

    /** Admin immediate relist: bypasses the 30-minute cooldown while preserving all position/archive/generation guards. */
    fun forceRelistStockV2Symbol(
        symbol: String,
        expectedGeneration: Long? = null,
        asOf: Instant = now(),
    ): StockV2RelistResult = transactionWithDeadlockRetry {
        val sym = symbol.trim().uppercase()
        val s = StockV2Symbols
        lockStockV2StateInTx(ts = asOf)
        val row = s.selectAll().where { s.id eq sym }.forUpdate().firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2RelistResult(false, "未找到标的：$sym")
        if (expectedGeneration != null && row[s.listingGeneration] != expectedGeneration) {
            return@transactionWithDeadlockRetry StockV2RelistResult(false, "$sym 上市代际已变，请刷新后重试。")
        }
        if (row[s.lastPriceMilli] != 0L) {
            return@transactionWithDeadlockRetry StockV2RelistResult(false, "$sym 当前已在市，无需重新上市。")
        }
        relistSingleSymbolInTx(row, asOf, bypassCooldown = true)
    }

    private fun relistDueStockV2SymbolsInTx(asOf: Instant): Int {
        val s = StockV2Symbols
        // Same lock as admissions and settlement. Reading an empty/live market must not mint a daily grant.
        lockStockV2StateInTx(ts = asOf)
        var count = 0
        val rows = s.selectAll().where { s.lastPriceMilli eq 0L }.orderBy(s.id to SortOrder.ASC).forUpdate().toList()
        for (row in rows) {
            if (relistSingleSymbolInTx(row, asOf, bypassCooldown = false).ok) count++
        }
        return count
    }

    private fun relistSingleSymbolInTx(
        row: ResultRow,
        asOf: Instant,
        bypassCooldown: Boolean,
    ): StockV2RelistResult {
        val s = StockV2Symbols
        val h = StockV2Holdings
        val p = StockV2Positions
        val a = StockV2ListingArchive
        val sym = row[s.id].value
        val since = row[s.delistedAt]
        if (!bypassCooldown) {
            if (since == null) {
                // Imported zero quote with no reliable timestamp: start a full wait, never infer it from updated_at.
                s.update({ (s.id eq sym) and (s.lastPriceMilli eq 0L) and s.delistedAt.isNull() }) {
                    it[delistedAt] = asOf
                }
                return StockV2RelistResult(false, "$sym 正在确认退市时间。")
            }
            if (asOf.isBefore(since.plusSeconds(STOCK_V2_RELIST_SECONDS))) {
                return StockV2RelistResult(false, "$sym 仍在退市冷却中。")
            }
        }
        val gen = row[s.listingGeneration]
        val base = row[s.basePriceMilli]
        if (base <= 0L || gen <= 0L || gen == Long.MAX_VALUE) {
            return StockV2RelistResult(false, "$sym 发行价或代际异常，无法重新上市。")
        }
        if (h.select(h.id).where { (h.symbol eq sym) and (h.shares neq 0L) }.limit(1).any()) {
            return StockV2RelistResult(false, "$sym 仍有未结清现货持仓，禁止重新上市。")
        }
        if (p.select(p.id).where { (p.symbol eq sym) and (p.kind eq "LEVERAGE") and (p.status eq "OPEN") }.limit(1).any()) {
            return StockV2RelistResult(false, "$sym 仍有未平仓杠杆单，禁止重新上市。")
        }
        val key = "$sym:$gen"
        // If an independently restored database has conflicting history, isolate that ticker rather than overwrite it.
        if (a.select(a.id).where { a.id eq key }.limit(1).any()) {
            return StockV2RelistResult(false, "$sym 上期归档记录冲突，已拦截重新上市。")
        }
        val nextGen = gen + 1L
        val changed = s.update({ (s.id eq sym) and (s.lastPriceMilli eq 0L) and (s.listingGeneration eq gen) }) {
            it[listingGeneration] = nextGen
            it[delistedAt] = null
            it[lastPriceMilli] = base
            it[prevPriceMilli] = base
            it[dayOpenMilli] = base
            it[dayKey] = shanghaiDateString(asOf)
            it[barsCompact] = ""
            it[drawQueueCompact] = ""
            it[lastEventText] = "重新上市，按发行价开盘"
            it[updatedAt] = asOf
        }
        if (changed != 1) {
            return StockV2RelistResult(false, "$sym 状态已变化，未重新上市。")
        }
        a.insert {
            it[id] = key; it[symbol] = sym; it[listingGeneration] = gen
            it[delistedAt] = since ?: asOf; it[relistedAt] = asOf; it[newBaseMilli] = base
            it[terminalBars] = row[s.barsCompact]; it[terminalEvent] = row[s.lastEventText]
        }
        return StockV2RelistResult(true, "$sym 已重新上市。", listingGeneration = nextGen, newBaseMilli = base)
    }

    private fun stockV2BoundaryReason(row: ResultRow, direction: String): String? {
        val s = StockV2Symbols
        if (row[s.lastPriceMilli] == 0L) return "标的已归零退市，不能新增现货或杠杆；已有仓位可结算"
        if (row[s.basePriceMilli] <= 0L) return "标的报价异常，暂停新增风险；已有仓位仍可退出"
        return null
    }

    /** Read all open obligations under the same global -> selected pool locks as trade and settlement.
     * A replacement lot is counted at its post-buy cost, never added on top of its pre-buy exposure.
     * Missing legacy quotes/invalid obligations block new risk, not exits. No user or IP identifiers leave this scope. */
    private fun stockV2ReservedInTx(pool: StockPool?, replacementUid: String? = null, replacementSymbol: String? = null, onlyUid: String? = null): BigInteger? {
        val s = StockV2Symbols
        val ceilings = s.select(s.id, s.basePriceMilli, s.lastPriceMilli).associate { row ->
            val base = row[s.basePriceMilli]
            val last = row[s.lastPriceMilli]
            row[s.id].value to when { last == 0L -> 0L; base <= 0L || last < 0L -> null; else -> maxOf(last,StockV2DebtRisk.priceBounds(base).high) }
        }
        var total = BigInteger.ZERO
        val h = StockV2Holdings
        for (row in h.select(h.uid,h.symbol,h.shares,h.avgCostMilli).where { if (onlyUid != null) h.uid eq onlyUid else h.poolKey eq requireNotNull(pool).key }) {
            val sym = row[h.symbol]
            val shares = row[h.shares]
            if (shares == 0L) continue
            if (shares < 0L || row[h.avgCostMilli] <= 0L) return null
            val ceiling = ceilings[sym] ?: return null
            if (row[h.uid] == replacementUid && sym == replacementSymbol) continue
            total = total.add(StockV2DebtRisk.spotReserve(shares,row[h.avgCostMilli],ceiling))
        }
        val p = StockV2Positions
        for (row in p.select(p.marginMdc,p.leverage).where { (if (onlyUid != null) p.uid eq onlyUid else p.poolKey eq requireNotNull(pool).key) and (p.status eq "OPEN") and (p.kind eq "LEVERAGE") }) {
            val margin = row[p.marginMdc]
            val lev = row[p.leverage]
            if (margin <= 0L || lev < 2) return null
            total = total.add(BigInteger.valueOf(StockV2PoolMath.leverageCap(margin,lev)))
        }
        return total
    }

    // Virtual account budget: no wallet or actual payout-pool entries are written here.
    private fun riskSettingsInTx(): ResultRow = StockV2State.selectAll()
        .where { StockV2State.id eq STOCK_V2_GLOBAL_KEY }.first()

    private fun resolvePersonalRiskDay(todayKey: String, ts: Instant): String =
        todayKey.trim().ifEmpty { shanghaiDateString(ts) }

    private fun auditPersonalRiskInTx(uid: String, before: Long?, after: Long, reason: String, ts: Instant) {
        StockV2PersonalRiskAudit.insert {
            it[StockV2PersonalRiskAudit.uid] = uid
            it[beforeMdc] = before
            it[afterMdc] = after
            it[StockV2PersonalRiskAudit.reason] = reason
            it[changedAt] = ts
        }
    }

    private fun personalRiskBalanceInTx(uid: String, row: ResultRow?, ts: Instant, persist: Boolean, todayKey: String = ""): Long {
        val limit = stockV2PersonalRiskLimitMdc
        val floor = stockV2PersonalRiskFloorMdc
        val today = resolvePersonalRiskDay(todayKey, ts)
        val prior = row?.get(StockV2Accounts.personalRiskBalance)
        val priorDay = row?.get(StockV2Accounts.personalRiskDay).orEmpty()
        // Restore once on a later observed Shanghai date, never for missed dates or a backwards clock.
        val grant = if (prior != null && priorDay.isNotEmpty() && today > priorDay) stockV2PersonalRiskDailyRestoreMdc else 0L
        val balance = BigInteger.valueOf(prior ?: limit).add(BigInteger.valueOf(grant))
            .min(BigInteger.valueOf(limit))
            .max(BigInteger.valueOf(floor)).longValueExact()
        if (persist && (prior != balance || priorDay < today)) {
            StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
                it[personalRiskBalance] = balance
                it[personalRiskDay] = maxOf(priorDay, today)
            }
            val reason = if (prior == null) "INITIAL" else if (priorDay < today) "DAY_REFRESH" else "LIMIT_CLAMP"
            auditPersonalRiskInTx(uid, prior, balance, reason, ts)
        }
        return balance
    }

    private fun persistPersonalRiskIfNeededInTx(uid: String, ts: Instant, todayKey: String = "") {
        val account = StockV2Accounts.selectAll().where { StockV2Accounts.id eq uid }.first()
        personalRiskBalanceInTx(uid, account, ts, true, todayKey)
    }

    private fun adjustPersonalRiskInTx(uid: String, pnl: Long, ts: Instant, reason: String = "SETTLEMENT", todayKey: String = "") {
        val limit = stockV2PersonalRiskLimitMdc
        val floor = stockV2PersonalRiskFloorMdc
        val account = StockV2Accounts.selectAll().where { StockV2Accounts.id eq uid }.first()
        val existing = personalRiskBalanceInTx(uid, account, ts, true, todayKey)
        val balance = BigInteger.valueOf(existing).subtract(BigInteger.valueOf(pnl))
            .min(BigInteger.valueOf(limit))
            .max(BigInteger.valueOf(floor)).longValueExact()
        if (balance != existing) {
            StockV2Accounts.update({ StockV2Accounts.id eq uid }) { it[personalRiskBalance] = balance }
            auditPersonalRiskInTx(uid, existing, balance, reason, ts)
        }
    }

    private fun personalRiskRejectInTx(uid: String, addition: BigInteger, ts: Instant, replacementSymbol: String? = null, todayKey: String = ""): String? {
        val settings = riskSettingsInTx()
        if (settings[StockV2State.openingPaused]) return "全服已暂停新增仓位；已有仓位仍可退出"
        val account = StockV2Accounts.selectAll().where { StockV2Accounts.id eq uid }.first()
        val balance = personalRiskBalanceInTx(uid, account, ts, false, todayKey)
        val reserved = stockV2ReservedInTx(null, uid, replacementSymbol, onlyUid = uid)
            ?: return "个人风险账本需核对；已有仓位仍可退出"
        if (reserved.add(addition) > BigInteger.valueOf(balance)) return "个人可用风险额度不足；已有仓位仍可退出"
        return null
    }

    /** The caller must enforce core-admin permission before changing the persisted pause. */
    fun setStockV2OpeningPaused(actor: String, paused: Boolean, ts: Instant = now()): Boolean = transactionWithDeadlockRetry {
        require(actor.isNotBlank() && actor.length <= UID_LENGTH)
        val old = lockStockV2StateInTx()[StockV2State.openingPaused]
        if (old != paused) {
            StockV2State.update({ StockV2State.id eq STOCK_V2_GLOBAL_KEY }) { it[openingPaused] = paused }
            StockV2OpeningPauseAudit.insert {
                it[actorUid] = actor; it[previousPaused] = old; it[newPaused] = paused; it[changedAt] = ts
            }
        }
        old
    }

    /** Process-local personal risk parameters synced from stockMarket config; avoids cross-server DB clobbering. */
    fun configureStockV2PersonalRisk(limit: Long, restore: Long, floor: Long = stockV2PersonalRiskFloorMdc) {
        require(limit in 0L..1_000_000_000L && restore in 0L..limit && floor in -1_000_000_000L..0L)
        stockV2PersonalRiskLimitMdc = limit
        stockV2PersonalRiskDailyRestoreMdc = restore
        stockV2PersonalRiskFloorMdc = floor
    }

    fun stockV2PersonalRiskStatus(): String = transactionWithDeadlockRetry {
        val paused = lockStockV2StateInTx()[StockV2State.openingPaused]
        val pauseText = if (paused) "全服暂停新增仓位" else "正常开放"
        "新仓总开关=$pauseText（个人风险账本与全池毛风险预留已关闭）"
    }

    private fun stockV2BudgetRejectInTx(pool: StockPool, balance: Long, allowance: Long, addition: BigInteger,
        replacementUid: String? = null, replacementSymbol: String? = null): String? {
        // 全池承诺毛风险机制已关闭。
        return null
    }

    /** Caller is read-only; does not settle a daily grant. Fetch pools in standard lock order. */
    fun stockV2RiskStatus(pool: StockPool, allowance: Long): String = transactionWithDeadlockRetry {
        val balance = lockStockV2StateInTx(pool = pool)[StockV2State.payoutPoolMdc]
        val h = StockV2Holdings
        var spotCost = 0L
        for (row in h.select(h.shares, h.avgCostMilli).where { (h.poolKey eq pool.key) and (h.shares greater 0L) }) {
            spotCost = Math.addExact(spotCost, roundCeilSharesValueMdc(row[h.shares], row[h.avgCostMilli]))
        }
        val p = StockV2Positions
        var levMargin = 0L
        for (row in p.select(p.marginMdc).where { (p.poolKey eq pool.key) and (p.kind eq "LEVERAGE") and (p.status eq "OPEN") }) {
            levMargin = Math.addExact(levMargin, row[p.marginMdc])
        }
        val stateText = if (balance > 0L) "正常开放（可开杠杆、现货正常赎回）" else "水池≤0（暂停新开杠杆，强行卖出现货仅得 0 MDC）"
        "余额 $balance MDC · 在途现货成本 $spotCost · 在途杠杆保证金 $levMargin · $stateText"
    }

    /** 8. 现货买入（锁内按实时档位校验准入、持仓上限、5h 成交额、现金余额；写入 1 脉冲防秒刷锁）。 */
    fun executeStockV2SpotBuy(
        uid: String,
        symbol: String,
        shares: Long,
        maxHoldingShares: Long,
        requiredTierOrder: Int,
        policyForTier: (String) -> StockV2TierPolicy,
        nowEpochSec: Long,
        ip: String,
        pool: StockPool = StockPool.NORMAL,
        todayKey: String = "",
        poolDebtAllowanceMdc: Long = StockV2DebtRisk.DEFAULT_POOL_ALLOWANCE,
        expectedGeneration: Long = 1L,
        poolMatchesRole: ((String?) -> Boolean)? = null,
    ): StockV2TradeResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "请先登录正式账号")
        if (shares <= 0L) return@transactionWithDeadlockRetry StockV2TradeResult(false, "买入股数必须大于 0")
        val sym = symbol.trim().uppercase()
        val ts = now()
        lockStockV2StateInTx(ts = ts, pool = pool)
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "账号不存在或已注销", symbol = sym)
        if (poolMatchesRole != null && !poolMatchesRole(lockTrustProfileForStockInTx(uid, ts))) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, STOCK_POOL_ROLE_CHANGED, symbol = sym)
        }
        val state = lockStockV2StateInTx(todayKey = todayKey, ts = ts, pool = pool)
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), null, nowEpochSec, ts)
        val symRow = StockV2Symbols.select(StockV2Symbols.lastPriceMilli, StockV2Symbols.tierRequired, StockV2Symbols.basePriceMilli, StockV2Symbols.prevPriceMilli, StockV2Symbols.listingGeneration)
            .where { StockV2Symbols.id eq sym }
            .firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2TradeResult(false, "标的不存在：$sym", symbol = sym, cashAfter = account.cashMdc)
        if (symRow[StockV2Symbols.listingGeneration] != expectedGeneration) return@transactionWithDeadlockRetry StockV2TradeResult(false,"已重新上市，请刷新报价并重新确认",symbol=sym)
        val effRequiredOrder = maxOf(requiredTierOrder, stockV2TierOrder(symRow[StockV2Symbols.tierRequired]))
        if (stockV2TierOrder(account.planTier) < effRequiredOrder) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "当前套餐档位不足，请先升级订阅", symbol = sym, cashAfter = account.cashMdc)
        }
        val priceMilli = symRow[StockV2Symbols.lastPriceMilli]
        stockV2BoundaryReason(symRow,"LONG")?.let { return@transactionWithDeadlockRetry StockV2TradeResult(false,it,symbol=sym,cashAfter=account.cashMdc) }
        val currentPulse = readStockV2PulseSeqInTx()
        val holdingRow = StockV2Holdings.selectAll()
            .where { (StockV2Holdings.uid eq uid) and (StockV2Holdings.symbol eq sym) }
            .firstOrNull()
        val existingShares = holdingRow?.get(StockV2Holdings.shares) ?: 0L
        // One weighted-average row per uid/symbol: never merge costs or payouts across pools.
        if (holdingRow != null && existingShares > 0L && StockPool.fromKey(holdingRow[StockV2Holdings.poolKey]) != pool) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "该标的仍有原水池持仓；可卖出，全部卖完后才能在当前水池重新买入", symbol = sym, cashAfter = account.cashMdc)
        }
        val existingAvg = holdingRow?.get(StockV2Holdings.avgCostMilli) ?: 0L
        if (shares > (maxHoldingShares - existingShares).coerceAtLeast(0L)) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "超出单股持仓上限（当前 $existingShares / 上限 $maxHoldingShares 股）",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        val newShares = existingShares + shares
        // 买入向上取整、卖出向下取整，杜绝单股拆单舍入套利
        val cost = roundCeilSharesValueMdc(shares, priceMilli).coerceAtLeast(1L)
        val used = sumStockV2AllEvents(account.quotaTradeEvents, nowEpochSec)
        val cap = policyForTier(account.planTier).tradeCap5h.coerceAtLeast(0L)
        if (used > cap || cost > cap - used) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "超出 5 小时成交额度（已用 $used / 上限 $cap MDC）",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        if (account.cashMdc < cost) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "模拟盘现金不足（需 $cost / 当前 ${account.cashMdc} MDC）",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        if (riskSettingsInTx()[StockV2State.openingPaused]) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "全服已暂停新增仓位；已有仓位仍可退出", symbol = sym, cashAfter = account.cashMdc)
        }
        val newAvgMilli = BigDecimal.valueOf(existingShares).multiply(BigDecimal.valueOf(existingAvg))
            .add(BigDecimal.valueOf(shares).multiply(BigDecimal.valueOf(priceMilli)))
            .divide(BigDecimal.valueOf(newShares), 0, RoundingMode.HALF_UP)
            .toLong()
        val newCash = account.cashMdc - cost
        val newTradeEvents = appendStockV2WindowEvent(account.quotaTradeEvents, nowEpochSec, cost)
        val newPoolBal = Math.addExact(state[StockV2State.payoutPoolMdc], cost)
        StockV2State.update({ StockV2State.id eq pool.key }) {
            it[payoutPoolMdc] = newPoolBal
            if (newPoolBal > 0L) it[depletedBySummary] = ""
            it[updatedAt] = ts
        }
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[quotaTradeEvents] = newTradeEvents
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        val unlockPulse = currentPulse + 1L
        if (holdingRow == null) {
            StockV2Holdings.insert {
                it[StockV2Holdings.uid] = uid
                it[StockV2Holdings.symbol] = sym
                it[StockV2Holdings.poolKey] = pool.key
                it[StockV2Holdings.shares] = newShares
                it[avgCostMilli] = newAvgMilli
                it[StockV2Holdings.unlockPulse] = unlockPulse
                it[updatedAt] = ts
            }
        } else {
            StockV2Holdings.update({ StockV2Holdings.id eq holdingRow[StockV2Holdings.id] }) {
                it[StockV2Holdings.poolKey] = pool.key
                it[StockV2Holdings.shares] = newShares
                it[avgCostMilli] = newAvgMilli
                it[StockV2Holdings.unlockPulse] = unlockPulse
                it[updatedAt] = ts
            }
        }
        StockV2TradeResult(
            ok = true,
            message = "买入 $sym $shares 股，花费 $cost MDC",
            symbol = sym,
            priceMilli = priceMilli,
            shares = shares,
            amountMdc = cost,
            cashAfter = newCash,
            status = "FILLED",
        )
    }

    /** 9. 现货卖出（不消耗 5h 成交额、不受降级限制；按整仓市值阶梯计税防拆单；交易足额兑付）。 */
    fun executeStockV2SpotSell(
        uid: String,
        symbol: String,
        shares: Long,
        feeCalc: (grossMdc: Long, bracketBasisMdc: Long) -> Long,
        refillRatioPct: Int,
        poolFloorMdc: Long,
        todayKey: String,
        nowEpochSec: Long,
        ip: String,
        noteBuilder: (Long, Long, Long) -> String,
        bypassUnlockPulse: Boolean = false,
        expectedGeneration: Long = 1L,
    ): StockV2TradeResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "请先登录正式账号")
        if (shares <= 0L) return@transactionWithDeadlockRetry StockV2TradeResult(false, "卖出股数必须大于 0")
        val sym = symbol.trim().uppercase()
        val ts = now()
        lockStockV2StateInTx(ts = ts, pool = StockPool.STAFF) // global then staff, without a daily grant
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "账号不存在或已注销", symbol = sym)
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), todayKey, nowEpochSec, ts)
        val symRow = StockV2Symbols.select(StockV2Symbols.lastPriceMilli,StockV2Symbols.listingGeneration)
            .where { StockV2Symbols.id eq sym }
            .firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2TradeResult(false, "标的不存在：$sym", symbol = sym, cashAfter = account.cashMdc)
        if (symRow[StockV2Symbols.listingGeneration] != expectedGeneration) return@transactionWithDeadlockRetry StockV2TradeResult(false,"已重新上市，请刷新持仓",symbol=sym)
        val priceMilli = symRow[StockV2Symbols.lastPriceMilli]
        val currentPulse = readStockV2PulseSeqInTx()
        val holdingRow = StockV2Holdings.selectAll()
            .where { (StockV2Holdings.uid eq uid) and (StockV2Holdings.symbol eq sym) }
            .firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2TradeResult(false, "未持有 $sym", symbol = sym, cashAfter = account.cashMdc)
        val pool = StockPool.fromKey(holdingRow[StockV2Holdings.poolKey])
        val poolState = lockStockV2StateInTx(poolFloorMdc, todayKey, ts, pool)
        val curShares = holdingRow[StockV2Holdings.shares]
        val avgCostMilli = holdingRow[StockV2Holdings.avgCostMilli]
        val unlockPulse = holdingRow[StockV2Holdings.unlockPulse]
        if (curShares < shares) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "持仓不足（当前 $curShares 股）", symbol = sym, cashAfter = account.cashMdc)
        }
        if (priceMilli > 0L && !bypassUnlockPulse && currentPulse < unlockPulse) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "新买入持仓需等待 1 根脉冲解锁后才可卖出", symbol = sym, cashAfter = account.cashMdc)
        }
        val gross = roundFloorSharesValueMdc(shares, priceMilli)
        val fullHoldingGross = roundFloorSharesValueMdc(curShares, priceMilli)
        val costBasis = roundCeilSharesValueMdc(curShares, avgCostMilli) -
            roundCeilSharesValueMdc(curShares - shares, avgCostMilli)
        val poolBalBefore = poolState[StockV2State.payoutPoolMdc]
        val poolBlocked = poolBalBefore <= 0L
        val fee: Long
        val net: Long
        val realizedPnl: Long
        val recycledStat: Long
        if (poolBlocked) {
            // 水池为负或为零时强行卖出现货无法赎回，仅得 0 MDC；需等水池转正后再正常结算。
            fee = 0L
            net = 0L
            realizedPnl = -costBasis
            recycledStat = costBasis
        } else {
            fee = if (gross == 0L) 0L else feeCalc(gross, maxOf(gross, fullHoldingGross)).coerceIn(0L, gross)
            val settlement = StockV2PoolMath.spot(gross, costBasis, fee)
            net = settlement.netProceeds
            realizedPnl = net - costBasis
            recycledStat = settlement.recycle
            // 买入本金已全额进池；卖出时直接从水池扣除净回款（允许本次将水池打成负数），税费与亏损 100% 留池不销毁。
            val poolBalAfter = Math.subtractExact(poolBalBefore, net)
            val nextDepleted = nextDepletedSummaryInTx(
                poolState[StockV2State.depletedBySummary],
                poolBalBefore,
                poolBalAfter,
                uid,
                "卖出现货 $sym ×${shares}股（实得 $net MDC）",
                ts,
            )
            StockV2State.update({ StockV2State.id eq pool.key }) {
                it[payoutPoolMdc] = poolBalAfter
                it[totalRecycledMdc] = Math.addExact(poolState[StockV2State.totalRecycledMdc], recycledStat)
                it[depletedBySummary] = nextDepleted
                it[updatedAt] = ts
            }
        }
        val newCash = Math.addExact(account.cashMdc, net)
        val newPnlEvents = appendStockV2WindowEvent(account.pnlEvents5h, nowEpochSec, realizedPnl)
        val newDayProfit = account.dayNetProfitMdc + realizedPnl
        val remaining = curShares - shares
        if (remaining <= 0L) {
            StockV2Holdings.deleteWhere { StockV2Holdings.id eq holdingRow[StockV2Holdings.id] }
        } else {
            StockV2Holdings.update({ StockV2Holdings.id eq holdingRow[StockV2Holdings.id] }) {
                it[StockV2Holdings.shares] = remaining
                it[updatedAt] = ts
            }
        }
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[pnlEvents5h] = newPnlEvents
            it[dayNetProfitMdc] = newDayProfit
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        val noteText = if (poolBlocked) {
            "水池为负强行卖出 $sym ${shares}股，无法赎回，实得 0 MDC（成本 $costBasis MDC 留池）"
        } else {
            noteBuilder(shares, gross, realizedPnl)
        }
        val logId = StockV2Positions.insertAndGetId {
            it[StockV2Positions.uid] = uid
            it[StockV2Positions.symbol] = sym
            it[StockV2Positions.poolKey] = pool.key
            it[listingGeneration] = expectedGeneration
            it[kind] = "SPOT_LOG"
            it[side] = "SELL"
            it[leverage] = 1
            it[marginMdc] = gross
            it[entryPriceMilli] = avgCostMilli
            it[status] = "CLOSED"
            it[closePriceMilli] = priceMilli
            it[realizedPnlMdc] = realizedPnl
            it[payoutMdc] = net
            it[feeMdc] = fee
            it[note] = noteText.take(128)
            it[createdAt] = ts
            it[settledAt] = ts
        }.value
        pruneStockV2SettledPositionsInTx(uid)
        StockV2TradeResult(
            ok = true,
            message = if (poolBlocked) "水池为负（$poolBalBefore MDC），强行卖出 $sym $shares 股实得 0 MDC（未赎回）" else "卖出 $sym $shares 股，实得 $net MDC（税 $fee）",
            symbol = sym,
            priceMilli = priceMilli,
            shares = shares,
            amountMdc = gross,
            feeMdc = fee,
            realizedPnlMdc = realizedPnl,
            payoutMdc = net,
            cashAfter = newCash,
            positionId = logId,
            status = "CLOSED",
            poolCapped = poolBlocked,
        )
    }

    /** 10. 开立双向倍率单（锁内按实时档位校验准入/倍率/保证金/同时仓位、防同股对冲、5h 成交额与现金余额）。 */
    fun openStockV2LeveragePosition(
        uid: String,
        symbol: String,
        side: String,
        leverage: Int,
        marginMdc: Long,
        cushion: Double,
        takeProfitPct: Int,
        stopLossPct: Int,
        maxPulses: Long,
        requiredTierOrder: Int,
        singlePerSymbol: Boolean,
        policyForTier: (String) -> StockV2TierPolicy,
        nowEpochSec: Long,
        ip: String,
        profitSurchargeBps: Int = 50,
        debtPolicy: StockV2DebtRisk.Policy = StockV2DebtRisk.Policy(),
        pool: StockPool = StockPool.NORMAL,
        todayKey: String = "",
        poolDebtAllowanceMdc: Long = StockV2DebtRisk.DEFAULT_POOL_ALLOWANCE,
        expectedGeneration: Long = 1L,
        poolMatchesRole: ((String?) -> Boolean)? = null,
    ): StockV2TradeResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "请先登录正式账号")
        val sym = symbol.trim().uppercase()
        val normSide = side.trim().uppercase()
        if (normSide != "LONG" && normSide != "SHORT") {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "无效方向：$side", symbol = sym)
        }
        if (leverage < 2 || marginMdc <= 0L) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "倍率或保证金参数无效", symbol = sym)
        }
        if (profitSurchargeBps !in 0..100) return@transactionWithDeadlockRetry StockV2TradeResult(false, "开仓盈利附加税设置无效", symbol = sym)
        val ts = now()
        // Same order as every settlement: pool -> account -> positions. Serializes different players too.
        lockStockV2StateInTx(ts = ts, pool = pool)
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "账号不存在或已注销", symbol = sym)
        if (poolMatchesRole != null && !poolMatchesRole(lockTrustProfileForStockInTx(uid, ts))) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, STOCK_POOL_ROLE_CHANGED, symbol = sym)
        }
        val state = lockStockV2StateInTx(todayKey = todayKey, ts = ts, pool = pool)
        if (riskSettingsInTx()[StockV2State.openingPaused]) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "全服已暂停新增仓位；已有仓位仍可退出", symbol = sym)
        }
        if (state[StockV2State.payoutPoolMdc] <= 0L) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                false,
                "当前${pool.label}余额为负或为零（${state[StockV2State.payoutPoolMdc]} MDC），不允许新开杠杆；已有杠杆单仍可正常平仓",
                symbol = sym,
            )
        }
        val accountRow = lockStockV2AccountInTx(uid)
        val account = normalizeStockV2AccountInTx(accountRow, null, nowEpochSec, ts)
        val symRow = StockV2Symbols.select(StockV2Symbols.lastPriceMilli, StockV2Symbols.tierRequired, StockV2Symbols.basePriceMilli, StockV2Symbols.prevPriceMilli, StockV2Symbols.listingGeneration)
            .where { StockV2Symbols.id eq sym }
            .firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2TradeResult(false, "标的不存在：$sym", symbol = sym, cashAfter = account.cashMdc)
        if (symRow[StockV2Symbols.listingGeneration] != expectedGeneration) return@transactionWithDeadlockRetry StockV2TradeResult(false,"已重新上市，请刷新报价并重新确认",symbol=sym)
        val effRequiredOrder = maxOf(requiredTierOrder, stockV2TierOrder(symRow[StockV2Symbols.tierRequired]))
        if (stockV2TierOrder(account.planTier) < effRequiredOrder) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "当前套餐档位不足，请先升级订阅", symbol = sym, cashAfter = account.cashMdc)
        }
        val policy = policyForTier(account.planTier)
        if (policy.maxConcurrentOpen <= 0 || policy.maxLeverage < 2) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "当前套餐（${account.planTier}）不支持双向倍率单", symbol = sym, cashAfter = account.cashMdc)
        }
        if (leverage > policy.maxLeverage) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "当前套餐最高仅支持 ${policy.maxLeverage}x 倍率",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        if (marginMdc > policy.maxMarginMdc) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "当前套餐单笔保证金上限为 ${policy.maxMarginMdc} MDC",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        val openRows = StockV2Positions.select(StockV2Positions.symbol, StockV2Positions.side, StockV2Positions.marginMdc, StockV2Positions.leverage)
            .where {
                (StockV2Positions.uid eq uid) and
                    (StockV2Positions.kind eq "LEVERAGE") and
                    (StockV2Positions.status eq "OPEN")
            }
            .toList()
        if (openRows.size >= policy.maxConcurrentOpen) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "已达同时持仓上限（${openRows.size} / ${policy.maxConcurrentOpen} 笔）",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        val sameSymbolRows = openRows.filter { it[StockV2Positions.symbol] == sym }
        if (singlePerSymbol && sameSymbolRows.isNotEmpty()) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "同一标的仅允许持有 1 笔活跃倍率单", symbol = sym, cashAfter = account.cashMdc)
        }
        if (sameSymbolRows.any { it[StockV2Positions.side] != normSide }) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "禁止同一标的多空双开对冲", symbol = sym, cashAfter = account.cashMdc)
        }
        // 同 IP 跨账号反向对冲拦截（防止双号多空互敲刷水池/后悔卡）
        val normIp = ip.trim().take(64)
        if (normIp.isNotEmpty() && normIp != "127.0.0.1" && normIp != "0:0:0:0:0:0:0:1") {
            val sameIpUids = StockV2Accounts.select(StockV2Accounts.id)
                .where { (StockV2Accounts.lastIp eq normIp) and (StockV2Accounts.id neq uid) }
                .map { it[StockV2Accounts.id].value }
            if (sameIpUids.isNotEmpty()) {
                val hasOppositeOnSameIp = StockV2Positions.select(StockV2Positions.id)
                    .where {
                        (StockV2Positions.uid inList sameIpUids) and
                            (StockV2Positions.symbol eq sym) and
                            (StockV2Positions.kind eq "LEVERAGE") and
                            (StockV2Positions.status eq "OPEN") and
                            (StockV2Positions.side neq normSide)
                    }
                    .limit(1)
                    .any()
                if (hasOppositeOnSameIp) {
                    return@transactionWithDeadlockRetry StockV2TradeResult(
                        ok = false,
                        message = "检测到同网络环境存在该标的反向杠杆仓位，禁止多空对冲套利",
                        symbol = sym,
                        cashAfter = account.cashMdc,
                    )
                }
            }
        }
        val used = sumStockV2AllEvents(account.quotaTradeEvents, nowEpochSec)
        val cap = policy.tradeCap5h.coerceAtLeast(0L)
        if (used > cap || marginMdc > cap - used) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "超出 5 小时成交额度（已用 $used / 上限 $cap MDC）",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        if (account.cashMdc < marginMdc) {
            return@transactionWithDeadlockRetry StockV2TradeResult(
                ok = false,
                message = "模拟盘现金不足（需 $marginMdc / 当前 ${account.cashMdc} MDC）",
                symbol = sym,
                cashAfter = account.cashMdc,
            )
        }
        stockV2BoundaryReason(symRow,normSide)?.let { return@transactionWithDeadlockRetry StockV2TradeResult(false,it,symbol=sym,cashAfter=account.cashMdc) }
        val entryPriceMilli = symRow[StockV2Symbols.lastPriceMilli]
        val liqPriceMilli = StockV2DebtRisk.liquidationPriceMilli(entryPriceMilli, normSide, leverage, cushion)
        val currentPulse = readStockV2PulseSeqInTx()
        val expirePulse = currentPulse + maxPulses.coerceAtLeast(1L)
        val newCash = account.cashMdc - marginMdc
        val newTradeEvents = appendStockV2WindowEvent(account.quotaTradeEvents, nowEpochSec, marginMdc)
        // 开仓保证金全额投入对应水池，平仓/结算时直接从水池返还。
        val newPoolBal = Math.addExact(state[StockV2State.payoutPoolMdc], marginMdc)
        StockV2State.update({ StockV2State.id eq pool.key }) {
            it[payoutPoolMdc] = newPoolBal
            if (newPoolBal > 0L) it[depletedBySummary] = ""
            it[updatedAt] = ts
        }
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[quotaTradeEvents] = newTradeEvents
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        val posId = StockV2Positions.insertAndGetId {
            it[StockV2Positions.uid] = uid
            it[StockV2Positions.symbol] = sym
            it[StockV2Positions.poolKey] = pool.key
            it[listingGeneration] = expectedGeneration
            it[kind] = "LEVERAGE"
            it[StockV2Positions.side] = normSide
            it[StockV2Positions.leverage] = leverage
            it[StockV2Positions.profitSurchargeBps] = profitSurchargeBps
            it[StockV2Positions.marginMdc] = marginMdc
            it[StockV2Positions.entryPriceMilli] = entryPriceMilli
            it[StockV2Positions.liqPriceMilli] = liqPriceMilli
            it[StockV2Positions.takeProfitPct] = takeProfitPct.coerceAtLeast(0)
            it[StockV2Positions.stopLossPct] = stopLossPct.coerceAtLeast(0)
            it[openedPulse] = currentPulse
            it[StockV2Positions.expirePulse] = expirePulse
            it[status] = "OPEN"
            it[createdAt] = ts
        }.value
        StockV2TradeResult(
            ok = true,
            message = "开仓成功：$sym ${if (normSide == "LONG") "买涨" else "买跌"} ${leverage}x，保证金 $marginMdc MDC",
            symbol = sym,
            priceMilli = entryPriceMilli,
            amountMdc = marginMdc,
            cashAfter = newCash,
            positionId = posId,
            status = "OPEN",
            side = normSide,
            leverage = leverage,
        )
    }

    /** 11. 手动平仓双向倍率单（不消耗 5h 成交额；校验 1 脉冲防秒平；停用退场态可跳过；盈利足额兑付）。 */
    fun closeStockV2LeveragePosition(
        uid: String,
        positionId: Int,
        taxCalc: (Long) -> Long,
        refillRatioPct: Int,
        poolFloorMdc: Long,
        todayKey: String,
        nowEpochSec: Long,
        ip: String,
        noteBuilder: (String, Long, Long, Long) -> String,
        bypassMinHoldPulse: Boolean = false,
    ): StockV2TradeResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "请先登录正式账号")
        val ts = now()
        lockStockV2StateInTx(ts = ts, pool = StockPool.STAFF) // global then staff, without a daily grant
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2TradeResult(false, "账号不存在或已注销")
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), todayKey, nowEpochSec, ts)
        val posRow = StockV2Positions.selectAll()
            .where { StockV2Positions.id eq positionId }
            .forUpdate()
            .firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2TradeResult(false, "仓位不存在", cashAfter = account.cashMdc)
        if (posRow[StockV2Positions.uid] != uid) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "无权操作他人仓位", cashAfter = account.cashMdc)
        }
        if (posRow[StockV2Positions.kind] != "LEVERAGE" || posRow[StockV2Positions.status] != "OPEN") {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "该仓位已结算", cashAfter = account.cashMdc)
        }
        val pool = StockPool.fromKey(posRow[StockV2Positions.poolKey])
        val poolState = lockStockV2StateInTx(poolFloorMdc, todayKey, ts, pool)
        val currentPulse = readStockV2PulseSeqInTx()
        if (!bypassMinHoldPulse && currentPulse < posRow[StockV2Positions.openedPulse] + 1L) {
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "开仓当根脉冲不可平仓，请等待下一次跳动", cashAfter = account.cashMdc)
        }
        val sym = posRow[StockV2Positions.symbol]
        val side = posRow[StockV2Positions.side]
        val leverage = posRow[StockV2Positions.leverage]
        val margin = posRow[StockV2Positions.marginMdc]
        val entryMilli = posRow[StockV2Positions.entryPriceMilli]
        val closeMilli = StockV2Symbols.select(StockV2Symbols.lastPriceMilli)
            .where { StockV2Symbols.id eq sym }
            .firstOrNull()?.get(StockV2Symbols.lastPriceMilli)
            ?: entryMilli
        val rawPnl = computeStockV2RawPnlMdc(margin, leverage, side, entryMilli, closeMilli)
        val surcharge = posRow[StockV2Positions.profitSurchargeBps]
        val quote = StockV2PoolMath.leverageQuote(rawPnl, margin) { gross ->
            if (surcharge == 0) taxCalc(gross) else StockV2DebtRisk.profitTax(gross, surcharge)
        }
        val realizedPnl = quote.net
        val fee = quote.fee
        val payout = Math.addExact(margin, realizedPnl)
        val recycleAmount = if (rawPnl > 0L) fee else -realizedPnl
        // 水池为正时已开的杠杆单，平仓时无论水池是否已为负均正常全额结算；保证金已在开仓时进池，税费与亏损 100% 留池不销毁。
        val poolBalBefore = poolState[StockV2State.payoutPoolMdc]
        val poolBalAfter = Math.subtractExact(poolBalBefore, payout)
        val sideLabel = if (side == "SHORT") "买跌" else "买涨"
        val nextDepleted = nextDepletedSummaryInTx(
            poolState[StockV2State.depletedBySummary],
            poolBalBefore,
            poolBalAfter,
            uid,
            "平仓杠杆 $sym ${leverage}x $sideLabel（实得 $payout MDC）",
            ts,
        )
        StockV2State.update({ StockV2State.id eq pool.key }) {
            it[payoutPoolMdc] = poolBalAfter
            it[totalRecycledMdc] = Math.addExact(poolState[StockV2State.totalRecycledMdc], recycleAmount)
            it[depletedBySummary] = nextDepleted
            it[updatedAt] = ts
        }
        val newCash = Math.addExact(account.cashMdc, payout)
        val newPnlEvents = appendStockV2WindowEvent(account.pnlEvents5h, nowEpochSec, realizedPnl)
        val newDayProfit = account.dayNetProfitMdc + realizedPnl
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[pnlEvents5h] = newPnlEvents
            it[dayNetProfitMdc] = newDayProfit
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        val updated = StockV2Positions.update({ (StockV2Positions.id eq positionId) and (StockV2Positions.status eq "OPEN") }) {
            it[status] = "CLOSED"
            it[closePriceMilli] = closeMilli
            it[realizedPnlMdc] = realizedPnl
            it[payoutMdc] = payout
            it[feeMdc] = fee
            it[note] = (noteBuilder(sym, closeMilli, realizedPnl, payout)).take(128)
            it[settledAt] = ts
        }
        if (updated != 1) {
            rollback()
            return@transactionWithDeadlockRetry StockV2TradeResult(false, "该仓位已结算", cashAfter = account.cashMdc)
        }
        pruneStockV2SettledPositionsInTx(uid)
        StockV2TradeResult(
            ok = true,
            message = "平仓成功，退回 $payout MDC",
            symbol = sym,
            priceMilli = closeMilli,
            amountMdc = margin,
            feeMdc = fee,
            realizedPnlMdc = realizedPnl,
            payoutMdc = payout,
            cashAfter = newCash,
            positionId = positionId,
            status = "CLOSED",
            poolCapped = false,
            side = side,
            leverage = leverage,
        )
    }

    /** 12. 使用免费后悔卡或临时加购后悔卡（锁内重核档位/周期上限/未平仓浮盈扣减 + 水池硬封顶全额扣池 + 加购费 100% 销毁）。 */
    fun applyStockV2RegretCard(
        uid: String,
        positionId: Int,
        usePaidCard: Boolean,
        policyForTier: (String) -> StockV2TierPolicy,
        windowSeconds: Long,
        refundCalc: (tierCode: String, eligibleLoss: Long, orderLoss: Long) -> Long,
        paidPriceCalc: (tierCode: String, netWorthMdc: Long, orderLoss: Long) -> Long,
        isNativeAdmin: Boolean,
        effectiveLevelCode: String?,
        refillRatioPct: Int,
        poolFloorMdc: Long,
        todayKey: String,
        nowEpochSec: Long,
        ip: String,
        expectedCardPriceMdc: Long? = null,
        allowanceForPool: (StockPool) -> Long = { StockV2DebtRisk.DEFAULT_POOL_ALLOWANCE },
        paidLimitForCycle: (tierCode: String, cycleCode: String) -> Int = { t, _ -> policyForTier(t).paidRegretLimit },
    ): StockV2RegretResult = transactionWithDeadlockRetry {
        if (!isPersistentAccountUid(uid)) return@transactionWithDeadlockRetry StockV2RegretResult(false, "请先登录正式账号")
        val ts = now()
        // 严格遵守全模块锁序：StockV2State -> Accounts -> TrustProfiles -> StockV2Accounts -> StockV2Positions
        lockStockV2StateInTx(ts = ts, pool = StockPool.STAFF) // global then staff, without a daily grant
        if (!lockAccountLifecycleInTx(uid)) return@transactionWithDeadlockRetry StockV2RegretResult(false, "账号不存在或已注销")
        if (usePaidCard) {
            lockTrustProfileForStockInTx(uid, ts)
        }
        val account = normalizeStockV2AccountInTx(lockStockV2AccountInTx(uid), todayKey, nowEpochSec, ts)
        val walletBefore = readWalletCurrentMdcInTx(uid)
        val policy = policyForTier(account.planTier)
        if (!policy.supportsRegret) {
            return@transactionWithDeadlockRetry StockV2RegretResult(
                ok = false,
                message = "当前套餐（${account.planTier}）不支持后悔卡或已到期",
                positionId = positionId,
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
            )
        }
        val posRow = StockV2Positions.selectAll()
            .where { StockV2Positions.id eq positionId }
            .forUpdate()
            .firstOrNull()
            ?: return@transactionWithDeadlockRetry StockV2RegretResult(false, "记录不存在", cashAfter = account.cashMdc, walletAfter = walletBefore)
        if (posRow[StockV2Positions.uid] != uid) {
            return@transactionWithDeadlockRetry StockV2RegretResult(false, "无权操作他人记录", cashAfter = account.cashMdc, walletAfter = walletBefore)
        }
        if (posRow[StockV2Positions.kind] != "LEVERAGE" || posRow[StockV2Positions.status] == "OPEN") {
            return@transactionWithDeadlockRetry StockV2RegretResult(false, "仅支持已结算的双向倍率单", cashAfter = account.cashMdc, walletAfter = walletBefore)
        }
        val relatedSymbol = StockV2Symbols.select(StockV2Symbols.listingGeneration,StockV2Symbols.lastPriceMilli)
            .where { StockV2Symbols.id eq posRow[StockV2Positions.symbol] }.firstOrNull()
        if (relatedSymbol == null || relatedSymbol[StockV2Symbols.lastPriceMilli] == 0L ||
            relatedSymbol[StockV2Symbols.listingGeneration] != posRow[StockV2Positions.listingGeneration]) {
            return@transactionWithDeadlockRetry StockV2RegretResult(false,"退市或上期历史合约不可使用后悔卡",positionId=positionId)
        }
        val realizedPnl = posRow[StockV2Positions.realizedPnlMdc]
        if (realizedPnl >= 0L) {
            return@transactionWithDeadlockRetry StockV2RegretResult(false, "该笔订单未亏损，无法使用后悔卡", cashAfter = account.cashMdc, walletAfter = walletBefore)
        }
        if (posRow[StockV2Positions.regretUsed]) {
            return@transactionWithDeadlockRetry StockV2RegretResult(false, "该笔订单已使用过后悔卡", cashAfter = account.cashMdc, walletAfter = walletBefore)
        }
        val settledAt = posRow[StockV2Positions.settledAt]
            ?: return@transactionWithDeadlockRetry StockV2RegretResult(false, "缺少结算时间，无法核验时效", cashAfter = account.cashMdc, walletAfter = walletBefore)
        if (nowEpochSec - settledAt.epochSecond > windowSeconds.coerceAtLeast(1L)) {
            return@transactionWithDeadlockRetry StockV2RegretResult(false, "已超过后悔卡有效窗口期", cashAfter = account.cashMdc, walletAfter = walletBefore)
        }
        val orderLoss = abs(realizedPnl)
        val recentPositiveGain5h = sumStockV2PositiveEvents(account.pnlEvents5h, nowEpochSec)
        // 同时扣减当前持仓中的未平仓浮盈，防止先用亏损腿领后悔卡再秒平盈利腿
        val priceBySymbol = StockV2Symbols.select(StockV2Symbols.id, StockV2Symbols.lastPriceMilli)
            .associate { it[StockV2Symbols.id].value to it[StockV2Symbols.lastPriceMilli] }
        var openUnrealizedGain = 0L
        StockV2Positions.select(
            StockV2Positions.symbol,
            StockV2Positions.side,
            StockV2Positions.leverage,
            StockV2Positions.marginMdc,
            StockV2Positions.entryPriceMilli,
        )
            .where {
                (StockV2Positions.uid eq uid) and
                    (StockV2Positions.kind eq "LEVERAGE") and
                    (StockV2Positions.status eq "OPEN")
            }
            .forEach { r ->
                val curP = priceBySymbol[r[StockV2Positions.symbol]] ?: r[StockV2Positions.entryPriceMilli]
                val uPnl = computeStockV2RawPnlMdc(
                    marginMdc = r[StockV2Positions.marginMdc],
                    leverage = r[StockV2Positions.leverage],
                    side = r[StockV2Positions.side],
                    entryPriceMilli = r[StockV2Positions.entryPriceMilli],
                    closePriceMilli = curP,
                )
                if (uPnl > 0L) openUnrealizedGain += uPnl
            }
        val totalGainOffset = recentPositiveGain5h + openUnrealizedGain
        val eligibleLoss = (orderLoss - totalGainOffset).coerceAtLeast(0L)
        if (eligibleLoss <= 0L) {
            return@transactionWithDeadlockRetry StockV2RegretResult(
                ok = false,
                message = "近 5 小时正盈利与当前持仓浮盈（共 $totalGainOffset MDC）已覆盖本笔亏损，无法触发后悔返还",
                positionId = positionId,
                eligibleLossMdc = 0L,
                recentPositiveGain5h = totalGainOffset,
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
            )
        }
        val pool = StockPool.fromKey(posRow[StockV2Positions.poolKey])
        val stateRow = lockStockV2StateInTx(poolFloorMdc, todayKey, ts, pool)
        val curPool = stateRow[StockV2State.payoutPoolMdc].coerceAtLeast(0L)
        val rawRefund = refundCalc(account.planTier, eligibleLoss, orderLoss).coerceIn(0L, orderLoss)
        val available = curPool
        val refund = rawRefund.coerceAtMost(available)
        if (refund <= 0L) {
            val emptyPoolMsg = if (rawRefund > 0L && available <= 0L) "原单所属水池余额不足，暂无法通过后悔卡返还" else "当前可返还金额为 0 MDC，未消耗卡片"
            return@transactionWithDeadlockRetry StockV2RegretResult(
                ok = false,
                message = emptyPoolMsg,
                positionId = positionId,
                eligibleLossMdc = eligibleLoss,
                recentPositiveGain5h = totalGainOffset,
                cashAfter = account.cashMdc,
                walletAfter = walletBefore,
            )
        }
        var fromCash = 0L
        var fromWallet = 0L
        var walletAfter = walletBefore
        var newFreeRegret = account.freeRegretLeft
        var newPaidRegret = account.paidRegretUsed
        var cardPrice = 0L
        if (!usePaidCard) {
            if (account.freeRegretLeft <= 0) {
                return@transactionWithDeadlockRetry StockV2RegretResult(
                    ok = false,
                    message = "当前无可用免费后悔卡",
                    positionId = positionId,
                    cashAfter = account.cashMdc,
                    walletAfter = walletBefore,
                )
            }
            newFreeRegret = account.freeRegretLeft - 1
        } else {
            val maxPaidPerCycle = paidLimitForCycle(account.planTier, account.planCycle)
            if (maxPaidPerCycle <= 0) {
                return@transactionWithDeadlockRetry StockV2RegretResult(
                    ok = false,
                    message = "当前套餐周期（${account.planTier}/${account.planCycle}）不支持临时加购后悔卡，请升级周卡或月卡",
                    positionId = positionId,
                    cashAfter = account.cashMdc,
                    walletAfter = walletBefore,
                )
            }
            if (account.paidRegretUsed >= maxPaidPerCycle) {
                return@transactionWithDeadlockRetry StockV2RegretResult(
                    ok = false,
                    message = "本周期临时加购后悔卡已达上限（$maxPaidPerCycle 张）",
                    positionId = positionId,
                    cashAfter = account.cashMdc,
                    walletAfter = walletBefore,
                )
            }
            val netWorth = computePlayerNetWorthMdcInTx(uid, walletBefore, account.cashMdc)
            cardPrice = paidPriceCalc(account.planTier, netWorth, orderLoss).coerceAtLeast(1L)
            if (expectedCardPriceMdc != null && cardPrice != expectedCardPriceMdc) {
                return@transactionWithDeadlockRetry StockV2RegretResult(
                    ok = false,
                    message = "加购后悔卡价格已变动（$expectedCardPriceMdc → $cardPrice MDC），请重新确认",
                    positionId = positionId,
                    refundMdc = refund,
                    eligibleLossMdc = eligibleLoss,
                    recentPositiveGain5h = totalGainOffset,
                    usedPaidCard = true,
                    cardPriceMdc = cardPrice,
                    cashAfter = account.cashMdc,
                    walletAfter = walletBefore,
                )
            }
            if (cardPrice >= refund) {
                return@transactionWithDeadlockRetry StockV2RegretResult(
                    ok = false,
                    message = "本次加购成本（$cardPrice MDC）高于或等于可返还金额（$refund MDC），已拦截防亏双倍",
                    positionId = positionId,
                    refundMdc = refund,
                    eligibleLossMdc = eligibleLoss,
                    recentPositiveGain5h = totalGainOffset,
                    usedPaidCard = true,
                    cardPriceMdc = cardPrice,
                    cashAfter = account.cashMdc,
                    walletAfter = walletBefore,
                )
            }
            fromCash = account.cashMdc.coerceAtLeast(0L).coerceAtMost(cardPrice)
            fromWallet = cardPrice - fromCash
            if (fromWallet > 0L) {
                if (fromWallet > Int.MAX_VALUE.toLong()) {
                    return@transactionWithDeadlockRetry StockV2RegretResult(false, "主钱包余额不足", cashAfter = account.cashMdc, walletAfter = walletBefore)
                }
                val floor = computeStockWalletFloorInTx(uid, isNativeAdmin, effectiveLevelCode)
                val ok = debitCurrentTrustPointsInTx(uid, fromWallet.toInt(), allowStaffSubject = false, minRemainingPoints = floor)
                walletAfter = readWalletCurrentMdcInTx(uid)
                if (!ok) {
                    val avail = (walletAfter - floor).coerceAtLeast(0)
                    return@transactionWithDeadlockRetry StockV2RegretResult(
                        ok = false,
                        message = "余额不足：加购需 $cardPrice MDC（模拟盘 ${account.cashMdc}，主钱包可用 $avail）",
                        positionId = positionId,
                        cashAfter = account.cashMdc,
                        walletAfter = walletAfter,
                    )
                }
            }
            newPaidRegret = account.paidRegretUsed + 1
        }
        // 返还额严格由原单所属水池全额支出（绝不凭空印钞），加购卡费 100% 永久销毁防刷水池
        val newCash = account.cashMdc - fromCash + refund
        StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
            it[cashMdc] = newCash
            it[freeRegretLeft] = newFreeRegret
            it[paidRegretUsed] = newPaidRegret
            it[lastIp] = ip.take(64)
            it[updatedAt] = ts
        }
        StockV2Positions.update({ StockV2Positions.id eq positionId }) {
            it[regretUsed] = true
            it[regretRefundMdc] = refund
        }
        if (refund > 0L || cardPrice > 0L) {
            val poolBalBefore = stateRow[StockV2State.payoutPoolMdc]
            val delta = Math.subtractExact(cardPrice, refund)
            val poolBalAfter = Math.addExact(poolBalBefore, delta)
            val nextDepleted = nextDepletedSummaryInTx(
                stateRow[StockV2State.depletedBySummary],
                poolBalBefore,
                poolBalAfter,
                uid,
                "使用后悔卡（返还 $refund MDC）",
                ts,
            )
            StockV2State.update({ StockV2State.id eq pool.key }) {
                // 取消销毁：加购费 100% 进池，返还额从原单所属水池支出。
                it[payoutPoolMdc] = poolBalAfter
                it[depletedBySummary] = nextDepleted
                if (cardPrice > 0L) {
                    with(SqlExpressionBuilder) {
                        it.update(totalRecycledMdc, totalRecycledMdc + cardPrice)
                    }
                }
                it[updatedAt] = ts
            }
        }
        val capHint = if (refund < rawRefund) "（受原单所属水池封顶）" else ""
        StockV2RegretResult(
            ok = true,
            message = "后悔卡生效，已挽回 $refund MDC$capHint",
            positionId = positionId,
            refundMdc = refund,
            eligibleLossMdc = eligibleLoss,
            recentPositiveGain5h = totalGainOffset,
            usedPaidCard = usePaidCard,
            cardPriceMdc = cardPrice,
            cashAfter = newCash,
            walletDelta = -fromWallet.toInt(),
            walletAfter = walletAfter,
            freeRegretLeft = newFreeRegret,
            paidRegretUsed = newPaidRegret,
        )
    }

    /** 13. 原子提交一次行情脉冲（锁 StockV2State("global") -> 按 uid 升序锁受影响账户），按 爆仓 -> 自动止盈/止损 -> 到期 结算。 */
    fun commitStockV2Pulse(
        symbolUpdates: List<StockV2PulseSymbolUpdate>,
        activeRoundMillisDelta: Long,
        resetRoundMillis: Boolean,
        appendedEventsJson: String?,
        taxCalc: (Long) -> Long,
        refillRatioPct: Int,
        poolFloorMdc: Long,
        todayKey: String,
        nowEpochSec: Long,
        noteBuilder: (StockV2SettlementNotice) -> String,
        expectedPreviousPulse: Long,
    ): StockV2PulseCommitResult = transactionWithDeadlockRetry {
        val ts = now()
        val day = todayKey.trim().take(16)
        val floor = poolFloorMdc.coerceAtLeast(0L)
        val stateRow = lockStockV2StateInTx(floor, day, ts)
        check(stateRow[StockV2State.pulseSeq] == expectedPreviousPulse) { "行情脉冲版本已变，旧报价不提交" }
        val newPulseSeq = Math.addExact(expectedPreviousPulse,1L)
        val newRoundMillis = if (resetRoundMillis) 0L else (stateRow[StockV2State.activeRoundMillis] + activeRoundMillisDelta).coerceAtLeast(0L)
        // Shared prices/sequence live on global; each source pool has its own signed balance and sink.
        val staffRow = lockStockV2StateInTx(floor, day, ts, StockPool.STAFF)
        class Ledger(row: ResultRow) {
            val ratio = row[StockV2State.refillRatioOverridePct] ?: refillRatioPct.coerceIn(0, 100)
            var balance = row[StockV2State.payoutPoolMdc]
            var burned = row[StockV2State.totalBurnedMdc]
            var recycled = row[StockV2State.totalRecycledMdc]
            var depletedSummary = row[StockV2State.depletedBySummary]
        }
        val normal = Ledger(stateRow)
        val staff = Ledger(staffRow)
        val updateBySymbol = mutableMapOf<String, StockV2PulseSymbolUpdate>()
        symbolUpdates.forEach { requested ->
            val sym = requested.symbol.trim().uppercase()
            require(sym !in updateBySymbol) { "Duplicate quote" }
            val current = StockV2Symbols.select(StockV2Symbols.lastPriceMilli,StockV2Symbols.basePriceMilli,StockV2Symbols.listingGeneration)
                .where { StockV2Symbols.id eq sym }.firstOrNull() ?: return@forEach
            check(current[StockV2Symbols.listingGeneration] == requested.listingGeneration) { "标的已重新上市，旧报价不提交" }
            val last = current[StockV2Symbols.lastPriceMilli]
            // Fence stale snapshots and admin queues even across processes. An already delisted symbol has no next market.
            if (last == 0L) return@forEach
            val upper = maxOf(last, StockV2DebtRisk.priceBounds(current[StockV2Symbols.basePriceMilli]).high)
            require(requested.lastPriceMilli == requested.closeMilli && requested.openMilli in 0L..upper &&
                requested.closeMilli in 0L..upper && requested.lowMilli in 0L..minOf(requested.openMilli,requested.closeMilli) &&
                requested.highMilli in maxOf(requested.openMilli,requested.closeMilli)..upper) { "Invalid market bar" }
            val upd = if (requested.closeMilli == 0L) requested.copy(drawQueueCompact="",lastEventText="收盘归零，标的已退市") else requested
            updateBySymbol[sym] = upd
            StockV2Symbols.update({ StockV2Symbols.id eq sym }) {
                if (upd.lastPriceMilli == 0L) it[delistedAt] = ts
                it[lastPriceMilli] = upd.lastPriceMilli
                it[prevPriceMilli] = last
                it[dayOpenMilli] = upd.dayOpenMilli.coerceAtLeast(0L)
                it[dayKey] = upd.dayKey.take(16)
                it[barsCompact] = upd.barsCompact
                it[drawQueueCompact] = upd.drawQueueCompact
                it[lastEventText] = upd.lastEventText.take(128)
                it[updatedAt] = ts
            }
        }
        val retired = updateBySymbol.filterValues { it.closeMilli == 0L }.keys
        val h = StockV2Holdings
        val writeoffs = if (retired.isEmpty()) emptyList() else h.selectAll().where { (h.symbol inList retired) and (h.shares neq 0L) }
            .orderBy(h.uid to SortOrder.ASC,h.symbol to SortOrder.ASC).toList()
        val openPositions = StockV2Positions.selectAll()
            .where { (StockV2Positions.kind eq "LEVERAGE") and (StockV2Positions.status eq "OPEN") }
            .orderBy(StockV2Positions.id to SortOrder.ASC)
            .map { it.toStockV2PositionRecord() }
        // 先筛选需结算候选单（1. 爆仓 -> 2. 自动止盈/止损 -> 3. 最长持仓到期），再按 uid 升序锁 StockV2Accounts，最后按 id 升序锁 StockV2Positions
        val candidateTriggerById = mutableMapOf<Int, Triple<String, Long, Long>>()
        val candidateUids = writeoffs.mapTo(mutableSetOf()) { it[h.uid] }
        val candidateIds = mutableListOf<Int>()
        openPositions.forEach { pos ->
            val upd = updateBySymbol[pos.symbol] ?: return@forEach
            val isLiq = if (pos.side == "SHORT") {
                // 仅在本轮走势不利（或收平）时，才按该方向的影线判断爆仓。
                upd.closeMilli >= upd.openMilli && upd.highMilli >= pos.liqPriceMilli
            } else {
                upd.closeMilli <= upd.openMilli && upd.lowMilli <= pos.liqPriceMilli
            }
            val rawPnlAtClose = computeStockV2RawPnlMdc(pos.marginMdc, pos.leverage, pos.side, pos.entryPriceMilli, upd.closeMilli)
            val triggerStatus: String
            val closeMilli: Long
            if (isLiq) {
                triggerStatus = "LIQUIDATED"
                closeMilli = pos.liqPriceMilli
            } else if (upd.closeMilli == 0L) {
                triggerStatus = "DELISTED"
                closeMilli = 0L
            } else if (pos.takeProfitPct > 0 && rawPnlAtClose * 100L >= pos.marginMdc * pos.takeProfitPct.toLong()) {
                triggerStatus = "AUTO_TP"
                closeMilli = upd.closeMilli
            } else if (pos.stopLossPct > 0 && rawPnlAtClose * 100L <= -(pos.marginMdc * pos.stopLossPct.toLong())) {
                triggerStatus = "AUTO_SL"
                closeMilli = upd.closeMilli
            } else if (newPulseSeq >= pos.expirePulse) {
                triggerStatus = "EXPIRED"
                closeMilli = upd.closeMilli
            } else {
                return@forEach
            }
            candidateTriggerById[pos.id] = Triple(triggerStatus, closeMilli, rawPnlAtClose)
            candidateUids += pos.uid
            candidateIds += pos.id
        }
        val lockedAccounts = mutableMapOf<String, StockV2AccountRecord>()
        candidateUids.sorted().forEach { uid ->
            val accRow = StockV2Accounts.selectAll()
                .where { StockV2Accounts.id eq uid }
                .forUpdate()
                .firstOrNull()
            if (accRow != null) {
                lockedAccounts[uid] = normalizeStockV2AccountInTx(accRow, day, nowEpochSec, ts)
            }
        }
        val lockedOpenPositions = if (candidateIds.isEmpty()) {
            emptyList()
        } else {
            StockV2Positions.selectAll()
                .where { (StockV2Positions.id inList candidateIds) and (StockV2Positions.status eq "OPEN") }
                .orderBy(StockV2Positions.id to SortOrder.ASC)
                .forUpdate()
                .map { it.toStockV2PositionRecord() }
        }
        val settlements = mutableListOf<StockV2SettlementNotice>()
        val extraEventJsonItems = mutableListOf<String>()
        val accountCashDelta = mutableMapOf<String, Long>()
        val accountPnlList = mutableMapOf<String, MutableList<Long>>()
        // Loss principal was paid into the pool on the original buy: remove the lot once, without refund or double-crediting the pool.
        for (row in writeoffs) {
            val uid = row[h.uid]; val sym = row[h.symbol]; val shares = row[h.shares]
            check(uid in lockedAccounts && shares > 0L && row[h.avgCostMilli] > 0L)
            val pool = StockPool.fromKey(row[h.poolKey])
            val ledger = if (pool == StockPool.NORMAL) normal else staff
            val loss = roundCeilSharesValueMdc(shares,row[h.avgCostMilli])
            ledger.recycled = Math.addExact(ledger.recycled, loss)
            check(h.deleteWhere { h.id eq row[h.id] }==1)
            StockV2Positions.insert {
                it[StockV2Positions.uid]=uid; it[symbol]=sym; it[poolKey]=pool.key
                it[listingGeneration]=updateBySymbol.getValue(sym).listingGeneration
                it[kind]="SPOT_LOG"; it[side]="VOID"; it[leverage]=1; it[marginMdc]=0L
                it[entryPriceMilli]=row[h.avgCostMilli]; it[closePriceMilli]=0L; it[status]="DELISTED"
                it[realizedPnlMdc]=-loss; it[payoutMdc]=0L; it[feeMdc]=0L; it[createdAt]=ts; it[settledAt]=ts
                it[note]="收盘归零退市，$shares 股现货自动作废，买入成本 $loss MDC 已留存原池，本金不退"
            }
            accountPnlList.getOrPut(uid){mutableListOf()}.add(-loss)
        }
        val orderedToSettle = lockedOpenPositions.sortedBy { pos ->
            val trig = candidateTriggerById[pos.id]
            when {
                trig == null -> 2
                trig.first == "LIQUIDATED" || trig.third <= 0L -> 0 // 同脉冲内先结亏损与爆仓，再结盈利
                else -> 1
            }
        }
        orderedToSettle.forEach { pos ->
            if (pos.status != "OPEN" || pos.uid !in lockedAccounts) return@forEach
            val (triggerStatus, closeMilli, rawPnlAtClose) = candidateTriggerById[pos.id] ?: return@forEach
            val ledger = when (pos.pool) { StockPool.NORMAL -> normal; StockPool.STAFF -> staff }
            var nextPoolBalance = ledger.balance
            val nextTotalBurned = ledger.burned
            var nextTotalRecycled = ledger.recycled
            val fee: Long
            val payout: Long
            val realizedPnl: Long
            val recycleAmount: Long
            if (triggerStatus == "LIQUIDATED") {
                fee = 0L
                payout = 0L
                realizedPnl = -pos.marginMdc
                recycleAmount = pos.marginMdc
                // 保证金已在开仓时全额进池，爆仓不再重复加池。
            } else {
                val quote = StockV2PoolMath.leverageQuote(rawPnlAtClose, pos.marginMdc) { gross ->
                    if (pos.profitSurchargeBps == 0) taxCalc(gross) else StockV2DebtRisk.profitTax(gross, pos.profitSurchargeBps)
                }
                fee = quote.fee
                realizedPnl = quote.net
                payout = Math.addExact(pos.marginMdc, realizedPnl)
                recycleAmount = if (rawPnlAtClose > 0L) fee else -realizedPnl
                // 保证金已在开仓时全额进池；平仓/结算直接从水池扣除 payout，税费与亏损 100% 留池不销毁。
                nextPoolBalance = Math.subtractExact(nextPoolBalance, payout)
            }
            if (recycleAmount > 0L) {
                nextTotalRecycled = Math.addExact(nextTotalRecycled, recycleAmount)
            }
            val upd = updateBySymbol[pos.symbol]
            val notice = StockV2SettlementNotice(
                positionId = pos.id,
                uid = pos.uid,
                symbol = pos.symbol,
                side = pos.side,
                leverage = pos.leverage,
                status = triggerStatus,
                marginMdc = pos.marginMdc,
                entryPriceMilli = pos.entryPriceMilli,
                closePriceMilli = closeMilli,
                realizedPnlMdc = realizedPnl,
                payoutMdc = payout,
                feeMdc = fee,
                poolCapped = false,
                candleOpenMilli = upd?.openMilli ?: 0L,
                candleHighMilli = upd?.highMilli ?: 0L,
                candleLowMilli = upd?.lowMilli ?: 0L,
                candleCloseMilli = upd?.closeMilli ?: 0L,
            )
            val updated = StockV2Positions.update({
                (StockV2Positions.id eq pos.id) and (StockV2Positions.status eq "OPEN")
            }) {
                it[status] = triggerStatus
                it[closePriceMilli] = closeMilli
                it[realizedPnlMdc] = realizedPnl
                it[payoutMdc] = payout
                it[feeMdc] = fee
                it[note] = noteBuilder(notice).take(128)
                it[settledAt] = ts
            }
            if (updated != 1) return@forEach
            val prevBal = ledger.balance
            ledger.balance = nextPoolBalance
            ledger.burned = nextTotalBurned
            ledger.recycled = nextTotalRecycled
            if (nextPoolBalance != prevBal) {
                val sideLabel = if (pos.side == "SHORT") "买跌" else "买涨"
                val statusLabel = when (triggerStatus) {
                    "AUTO_TP" -> "自动止盈"
                    "AUTO_SL" -> "自动止损"
                    "EXPIRED" -> "到期结算"
                    else -> "杠杆结算"
                }
                ledger.depletedSummary = nextDepletedSummaryInTx(
                    ledger.depletedSummary,
                    prevBal,
                    nextPoolBalance,
                    pos.uid,
                    "${statusLabel} ${pos.symbol} ${pos.leverage}x $sideLabel（实得 $payout MDC）",
                    ts,
                )
            }
            settlements += notice
            accountCashDelta[pos.uid] = Math.addExact(accountCashDelta[pos.uid] ?: 0L, payout)
            accountPnlList.getOrPut(pos.uid) { mutableListOf() }.add(realizedPnl)
            if (triggerStatus == "LIQUIDATED") {
                val sideLabel = if (pos.side == "SHORT") "买跌" else "买涨"
                val text = "某玩家在 ${pos.symbol} ${pos.leverage}x $sideLabel 触发强平，损失 ${pos.marginMdc} MDC"
                extraEventJsonItems += "{\"type\":\"LIQ\",\"pulse\":$newPulseSeq,\"symbol\":\"${escapeJsonString(pos.symbol)}\",\"leverage\":${pos.leverage},\"margin\":${pos.marginMdc},\"text\":\"${escapeJsonString(text)}\"}"
            }
        }
        // 更新已锁定的受影响账户现金/盈亏记录并裁剪已结算记录
        accountPnlList.keys.sorted().forEach { uid ->
            val acc = lockedAccounts[uid] ?: return@forEach
            val cashDelta = accountCashDelta[uid] ?: 0L
            val pnlEntries = accountPnlList[uid].orEmpty()
            val pnlEvents = parseStockV2WindowEvents(acc.pnlEvents5h, nowEpochSec)
            var dayProfit = acc.dayNetProfitMdc
            pnlEntries.forEach { pnl ->
                if (pnl != 0L) pnlEvents.add(nowEpochSec to pnl)
                dayProfit = Math.addExact(dayProfit,pnl)
            }
            val encodedPnl = encodeStockV2WindowEvents(pnlEvents)
            StockV2Accounts.update({ StockV2Accounts.id eq uid }) {
                it[cashMdc] = Math.addExact(acc.cashMdc, cashDelta)
                it[pnlEvents5h] = encodedPnl
                it[dayNetProfitMdc] = dayProfit
                it[updatedAt] = ts
            }
            pruneStockV2SettledPositionsInTx(uid)
        }
        val mergedEventsJson = mergeStockV2RecentEventsJson(
            existingJson = stateRow[StockV2State.recentEventsJson],
            appendedJson = appendedEventsJson,
            extraItems = extraEventJsonItems,
            maxItems = STOCK_V2_MAX_RECENT_EVENTS,
        )
        StockV2State.update({ StockV2State.id eq STOCK_V2_GLOBAL_KEY }) {
            it[pulseSeq] = newPulseSeq
            it[activeRoundMillis] = newRoundMillis
            it[payoutPoolMdc] = normal.balance
            it[totalBurnedMdc] = normal.burned
            it[totalRecycledMdc] = normal.recycled
            it[recentEventsJson] = mergedEventsJson
            it[depletedBySummary] = normal.depletedSummary
            it[updatedAt] = ts
        }
        if (staff.balance != staffRow[StockV2State.payoutPoolMdc] || staff.recycled != staffRow[StockV2State.totalRecycledMdc] || staff.burned != staffRow[StockV2State.totalBurnedMdc] || staff.depletedSummary != staffRow[StockV2State.depletedBySummary]) {
            StockV2State.update({ StockV2State.id eq StockPool.STAFF.key }) {
                it[payoutPoolMdc] = staff.balance
                it[totalBurnedMdc] = staff.burned
                it[totalRecycledMdc] = staff.recycled
                it[depletedBySummary] = staff.depletedSummary
                it[updatedAt] = ts
            }
        }
        StockV2PulseCommitResult(
            pulseSeq = newPulseSeq,
            activeRoundMillis = newRoundMillis,
            payoutPoolMdc = normal.balance,
            totalBurnedMdc = normal.burned,
            totalRecycledMdc = normal.recycled,
            recentEventsJson = mergedEventsJson,
            settlements = settlements,
        )
    }

    /** 14a. 更新指定标的的手绘预设队列（核心 4 级调试用）。 */
    fun updateStockV2DrawQueue(symbol: String, queueCompact: String, expectedGeneration: Long? = null): Boolean = transactionWithDeadlockRetry {
        val s = StockV2Symbols
        val sym = symbol.trim().uppercase()
        val ts = now()
        lockStockV2StateInTx(ts = ts)
        val row = s.select(s.listingGeneration, s.lastPriceMilli).where { s.id eq sym }.forUpdate().firstOrNull()
            ?: return@transactionWithDeadlockRetry false
        if (expectedGeneration != null && row[s.listingGeneration] != expectedGeneration) return@transactionWithDeadlockRetry false
        if (queueCompact.isNotEmpty() && row[s.lastPriceMilli] <= 0L) return@transactionWithDeadlockRetry false
        s.update({ s.id eq sym }) {
            it[drawQueueCompact] = queueCompact
            it[updatedAt] = ts
        } == 1
    }

    /** Command-line callers act on the current generation. A quoted menu clears all or none. */
    fun clearAllStockV2DrawQueues(expectedGenerations: Map<String, Long>? = null): Boolean = transactionWithDeadlockRetry {
        val s = StockV2Symbols
        val ts = now()
        lockStockV2StateInTx(ts = ts)
        val rows = s.select(s.id, s.listingGeneration, s.drawQueueCompact)
            .orderBy(s.id to SortOrder.ASC).forUpdate().toList()
        val generations = rows.associate { it[s.id].value to it[s.listingGeneration] }
        if (expectedGenerations != null && expectedGenerations != generations) return@transactionWithDeadlockRetry false
        for (row in rows) {
            if (row[s.drawQueueCompact].isEmpty()) continue
            s.update({ s.id eq row[s.id].value }) {
                it[drawQueueCompact] = ""
                it[updatedAt] = ts
            }
        }
        true
    }

    /** 15. 加载 `/stock` 内部趣味榜（今日收益 TopN + 高档订阅排面），仅查 StockV2Accounts 不锁全局表。 */
    fun loadStockV2InternalBoards(todayKey: String, limit: Int = 10): StockV2InternalBoards = transaction {
        val safeLimit = limit.coerceIn(1, 50)
        val day = todayKey.trim().take(16)
        val currentTs = now()
        val profitTop = StockV2Accounts.join(
            PlayerSubjects,
            JoinType.LEFT,
            onColumn = StockV2Accounts.id,
            otherColumn = PlayerSubjects.id,
        )
            .select(StockV2Accounts.id, PlayerSubjects.lastName, StockV2Accounts.dayNetProfitMdc, StockV2Accounts.planTier)
            .where { (StockV2Accounts.dayKey eq day) and (StockV2Accounts.dayNetProfitMdc greater 0L) }
            .orderBy(StockV2Accounts.dayNetProfitMdc to SortOrder.DESC)
            .limit(safeLimit)
            .map { row ->
                val uid = row[StockV2Accounts.id].value
                StockV2BoardEntry(
                    uid = uid,
                    name = row.getOrNull(PlayerSubjects.lastName)?.ifBlank { uid } ?: uid,
                    valueMdc = row[StockV2Accounts.dayNetProfitMdc],
                    planTier = row[StockV2Accounts.planTier],
                )
            }
        val highTiers = listOf("ULTRA", "PRO", "PLUS")
        val subRows = StockV2Accounts.join(
            PlayerSubjects,
            JoinType.LEFT,
            onColumn = StockV2Accounts.id,
            otherColumn = PlayerSubjects.id,
        )
            .select(
                StockV2Accounts.id,
                PlayerSubjects.lastName,
                StockV2Accounts.planTier,
                StockV2Accounts.planExpiresAt,
                StockV2Accounts.totalSpentSubMdc,
            )
            .where { StockV2Accounts.planTier inList highTiers }
            .mapNotNull { row ->
                val exp = row[StockV2Accounts.planExpiresAt]
                if (exp != null && !exp.isAfter(currentTs)) return@mapNotNull null
                val uid = row[StockV2Accounts.id].value
                val tier = row[StockV2Accounts.planTier]
                StockV2BoardEntry(
                    uid = uid,
                    name = row.getOrNull(PlayerSubjects.lastName)?.ifBlank { uid } ?: uid,
                    valueMdc = row[StockV2Accounts.totalSpentSubMdc],
                    planTier = tier,
                )
            }
            .sortedWith(compareByDescending<StockV2BoardEntry> { stockV2TierOrder(it.planTier) }.thenByDescending { it.valueMdc })
            .take(safeLimit)
        val singleLossTop = StockV2Positions.join(
            PlayerSubjects,
            JoinType.LEFT,
            onColumn = StockV2Positions.uid,
            otherColumn = PlayerSubjects.id,
        )
            .select(
                StockV2Positions.id,
                StockV2Positions.uid,
                PlayerSubjects.lastName,
                StockV2Positions.symbol,
                StockV2Positions.kind,
                StockV2Positions.side,
                StockV2Positions.leverage,
                StockV2Positions.status,
                StockV2Positions.marginMdc,
                StockV2Positions.realizedPnlMdc,
                StockV2Positions.settledAt,
                StockV2Positions.createdAt,
            )
            .where { (StockV2Positions.status neq "OPEN") and (StockV2Positions.realizedPnlMdc less 0L) }
            .orderBy(StockV2Positions.realizedPnlMdc to SortOrder.ASC, StockV2Positions.id to SortOrder.DESC)
            .limit(safeLimit.coerceAtLeast(12))
            .map { row ->
                val uid = row[StockV2Positions.uid]
                StockV2TradeRankEntry(
                    positionId = row[StockV2Positions.id].value,
                    uid = uid,
                    name = row.getOrNull(PlayerSubjects.lastName)?.ifBlank { uid } ?: uid,
                    symbol = row[StockV2Positions.symbol],
                    kind = row[StockV2Positions.kind],
                    side = row[StockV2Positions.side],
                    leverage = row[StockV2Positions.leverage],
                    status = row[StockV2Positions.status],
                    marginMdc = row[StockV2Positions.marginMdc],
                    realizedPnlMdc = row[StockV2Positions.realizedPnlMdc],
                    settledAt = row[StockV2Positions.settledAt] ?: row[StockV2Positions.createdAt],
                )
            }
        val singleTradeTop = StockV2Positions.join(
            PlayerSubjects,
            JoinType.LEFT,
            onColumn = StockV2Positions.uid,
            otherColumn = PlayerSubjects.id,
        )
            .select(
                StockV2Positions.id,
                StockV2Positions.uid,
                PlayerSubjects.lastName,
                StockV2Positions.symbol,
                StockV2Positions.kind,
                StockV2Positions.side,
                StockV2Positions.leverage,
                StockV2Positions.status,
                StockV2Positions.marginMdc,
                StockV2Positions.realizedPnlMdc,
                StockV2Positions.settledAt,
                StockV2Positions.createdAt,
            )
            .where { (StockV2Positions.status neq "OPEN") and (StockV2Positions.realizedPnlMdc neq 0L) }
            .orderBy(StockV2Positions.settledAt to SortOrder.DESC, StockV2Positions.id to SortOrder.DESC)
            .limit(safeLimit.coerceAtLeast(12))
            .map { row ->
                val uid = row[StockV2Positions.uid]
                StockV2TradeRankEntry(
                    positionId = row[StockV2Positions.id].value,
                    uid = uid,
                    name = row.getOrNull(PlayerSubjects.lastName)?.ifBlank { uid } ?: uid,
                    symbol = row[StockV2Positions.symbol],
                    kind = row[StockV2Positions.kind],
                    side = row[StockV2Positions.side],
                    leverage = row[StockV2Positions.leverage],
                    status = row[StockV2Positions.status],
                    marginMdc = row[StockV2Positions.marginMdc],
                    realizedPnlMdc = row[StockV2Positions.realizedPnlMdc],
                    settledAt = row[StockV2Positions.settledAt] ?: row[StockV2Positions.createdAt],
                )
            }
        StockV2InternalBoards(
            todayProfitTop = profitTop,
            topSubscribers = subRows,
            singleLossTop = singleLossTop,
            singleTradeTop = singleTradeTop,
        )
    }

    /** 在既有事务中检查单个 subjectUid 是否存在未结清的模拟盘资产。 */
    private fun hasActiveStockV2CommitmentsInTx(uid: String): Boolean {
        val hasCash = StockV2Accounts.select(StockV2Accounts.cashMdc)
            .where { (StockV2Accounts.id eq uid) and (StockV2Accounts.cashMdc greater 0L) }
            .limit(1)
            .any()
        if (hasCash) return true
        val hasHoldings = StockV2Holdings.select(StockV2Holdings.id)
            .where { (StockV2Holdings.uid eq uid) and (StockV2Holdings.shares greater 0L) }
            .limit(1)
            .any()
        if (hasHoldings) return true
        return StockV2Positions.select(StockV2Positions.id)
            .where { (StockV2Positions.uid eq uid) and (StockV2Positions.status eq "OPEN") }
            .limit(1)
            .any()
    }

    /** 16. 检查玩家是否存在未结清的模拟盘资产（现金、持仓或活跃倍率单），供注销账号拦截。 */
    fun hasActiveStockV2Commitments(uid: String): Boolean = transaction {
        hasActiveStockV2CommitmentsInTx(uid)
    }

    /** 17. 在既有事务中删除单用户的模拟盘 v2 业务数据（不锁全局表）。 */
    fun deleteStockV2PlayerDataInTx(uid: String) {
        StockV2Positions.deleteWhere { StockV2Positions.uid eq uid }
        StockV2Holdings.deleteWhere { StockV2Holdings.uid eq uid }
        StockV2PersonalRiskAudit.deleteWhere { StockV2PersonalRiskAudit.uid eq uid }
        StockV2Accounts.deleteWhere { StockV2Accounts.id eq uid }
    }
}
