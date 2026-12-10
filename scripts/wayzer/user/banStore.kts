@file:Depends("wayzer/user/ban")
@file:Depends("coreLibrary/db", "数据库储存")

package wayzer.user

import arc.util.serialization.Base64Coder
import coreLib.db.DBApi
import coreLibrary.lib.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.dao.id.IntIdTable
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.SqlExpressionBuilder.notInSubQuery
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.javatime.CurrentTimestamp
import org.jetbrains.exposed.sql.javatime.timestamp
import org.jetbrains.exposed.sql.transactions.transaction as exposedTransaction
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.logging.Logger

object Table : IntIdTable("PlayerBanV2"), DBApi.WithUpgrade {
    override val version: Int = 2
    val ids = text("ids", eagerLoading = true)
    val reason = text("reason", eagerLoading = true)
    val operator = text("operator").nullable()
    val createTime = timestamp("createTime").defaultExpression(CurrentTimestamp)
    val endTime = timestamp("endTime").defaultExpression(CurrentTimestamp)
    val endTimeIdx = index(isUnique = false, endTime)
}

object BanIdsTable : IntIdTable("PlayerBanIds") {
    val ban = reference("ban_id", Table, ReferenceOption.CASCADE)
    val targetId = varchar("target_id", 128).index()
    val shortId = varchar("short_id", 16).index()
    val unique = uniqueIndex(ban, targetId)
}
DBApi.registerTable(Table, BanIdsTable)

object ServiceImpl : Ban.PlayerBanStore {
    private val slowDbWarnMs = 200L
    private val verySlowDbWarnMs = 1000L
    private val dbLogger = Logger.getLogger("wayzer.user.banStore")
    private val md5Digest = MessageDigest.getInstance("md5")!!

    private fun readResolve(): Any = ServiceImpl

    private fun slowDbCaller(): String =
        Thread.currentThread().stackTrace.firstOrNull {
            it.className == ServiceImpl::class.java.name && it.methodName !in setOf("transaction", "slowDbCaller")
        }?.methodName ?: "unknown"

    private fun mainThreadViolationStack(): String =
        Thread.currentThread().stackTrace
            .asSequence()
            .filter { frame ->
                val cls = frame.className
                !cls.startsWith("java.lang.Thread") &&
                    cls != ServiceImpl::class.java.name &&
                    !cls.startsWith("org.jetbrains.exposed.") &&
                    !cls.startsWith("kotlin.") &&
                    !cls.startsWith("kotlinx.")
            }
            .take(6)
            .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            .ifBlank { "unknown" }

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
            if (costMs >= slowDbWarnMs) {
                val level = if (costMs >= verySlowDbWarnMs) "严重慢事务" else "慢事务"
                val failed = error?.let { " failed=${it.javaClass.simpleName}: ${it.message}" } ?: ""
                dbLogger.warning("[数据库] $level: ${slowDbCaller()} cost=${costMs}ms thread=$threadName$failed")
            }
        }
    }

    private fun ResultRow.toBan() = Ban.PlayerBan(
        get(Table.id).value,
        ids = get(Table.ids).split("$").toSet(),
        reason = get(Table.reason),
        operator = get(Table.operator),
        createTime = get(Table.createTime),
        endTime = get(Table.endTime)
    )

    private fun shortStrForLookup(str: String): String {
        fun md5Md5(bs: ByteArray) = synchronized(md5Digest) {
            md5Digest.update(md5Digest.digest(bs))
            md5Digest.digest(bs)
        }

        val bs = md5Md5(str.toByteArray())
        return Base64Coder.encode(bs).sliceArray(0..2).map {
            when (it) {
                'k' -> 'K'
                'S' -> 's'
                'l' -> 'L'
                '+' -> 'A'
                '/' -> 'B'
                else -> it
            }
        }.joinToString("")
    }

    private fun getById(id: Int) = transaction {
        Table.selectAll().where { Table.id eq id }.firstOrNull()?.toBan()
    }

    private fun insertBanIdsInTx(banEntity: EntityID<Int>, rawIds: Iterable<String>) {
        val cleanIds = rawIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.isEmpty()) return
        BanIdsTable.batchInsert(cleanIds, ignore = true) { target ->
            this[BanIdsTable.ban] = banEntity
            this[BanIdsTable.targetId] = target.take(128)
            this[BanIdsTable.shortId] = shortStrForLookup(target).take(16)
        }
    }

    fun backfillMissingBanIds(): Int = transaction {
        val missingRows = Table.select(Table.id, Table.ids)
            .where { Table.id notInSubQuery BanIdsTable.select(BanIdsTable.ban) }
            .toList()
        missingRows.forEach { row ->
            insertBanIdsInTx(row[Table.id], row[Table.ids].split('$'))
        }
        missingRows.size
    }

    override fun create(ids: Set<String>, duration: Duration, reason: String, operator: String?): Ban.PlayerBan =
        transaction {
            val cleanIds = ids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val banId = Table.insertAndGetId {
                it[Table.ids] = cleanIds.joinToString("$", "$", "$")
                it[Table.endTime] = Instant.now() + duration
                it[Table.operator] = operator
                it[Table.reason] = reason
            }
            insertBanIdsInTx(banId, cleanIds)
            getById(banId.value)!!
        }

    override fun findNotEnd(id: String): Ban.PlayerBan? {
        val fixed = id.trim()
        if (fixed.isEmpty()) return null
        return transaction {
            Table.join(BanIdsTable, JoinType.INNER, onColumn = Table.id, otherColumn = BanIdsTable.ban)
                .select(Table.columns)
                .where { (BanIdsTable.targetId eq fixed) and Table.endTime.greater(CurrentTimestamp) }
                .orderBy(Table.endTime to SortOrder.DESC)
                .limit(1)
                .firstOrNull()
                ?.toBan()
        }
    }

    override fun findNotEndByShortId(shortId: String): Ban.PlayerBan? = transaction {
        val fixed = shortId.trim()
        if (fixed.isEmpty()) return@transaction null
        Table.join(BanIdsTable, JoinType.INNER, onColumn = Table.id, otherColumn = BanIdsTable.ban)
            .select(Table.columns)
            .where {
                ((BanIdsTable.shortId eq fixed) or (BanIdsTable.targetId eq fixed)) and
                    Table.endTime.greater(CurrentTimestamp)
            }
            .orderBy(Table.endTime to SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.toBan()
    }

    override fun listActive(): List<Ban.PlayerBan> = transaction {
        Table.selectAll().where { Table.endTime.greater(CurrentTimestamp) }
            .orderBy(Table.endTime to SortOrder.ASC)
            .map { it.toBan() }
    }

    override fun delete(record: Int): Ban.PlayerBan? = transaction {
        getById(record)?.also {
            BanIdsTable.deleteWhere { BanIdsTable.ban eq EntityID(record, Table) }
            Table.deleteWhere { id eq record }
        }
    }
}

val rpcService = contextScript<coreLibrary.extApi.RpcService>()

onEnable {
    rpcService.register<Ban.PlayerBanStore> { ServiceImpl }
    launch(Dispatchers.IO) {
        runCatching {
            val repaired = ServiceImpl.backfillMissingBanIds()
            if (repaired > 0) logger.info("[封禁存储] 已异步补齐 $repaired 条历史封禁记录的 PlayerBanIds 索引")
        }.onFailure {
            logger.warning("[封禁存储] 异步补齐 PlayerBanIds 失败: ${it.message}")
        }
    }
}
