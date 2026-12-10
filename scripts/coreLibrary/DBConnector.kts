@file:Depends("coreLibrary/db")
@file:Import("com.zaxxer:HikariCP:5.1.0", mavenDependsSingle = true)

package coreLibrary

import cf.wayzer.placehold.PlaceHoldApi.with
import cf.wayzer.scriptAgent.util.DependencyManager
import cf.wayzer.scriptAgent.util.Services
import cf.wayzer.scriptAgent.util.maven.Dependency
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import coreLib.db.DBApi
import coreLibrary.lib.PermissionApi
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.DatabaseConfig
import org.jetbrains.exposed.sql.ExperimentalKeywordApi
import org.jetbrains.exposed.sql.transactions.transaction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import kotlin.system.measureTimeMillis

private val DEFAULT_H2_MAVEN = "com.h2database:h2:2.0.206"
private val DEFAULT_H2_DRIVER = "org.h2.Driver"
private val DEFAULT_PG_MAVEN = "org.postgresql:postgresql:42.7.5"
private val DEFAULT_PG_DRIVER = "org.postgresql.Driver"

val driverMaven by config.key(DEFAULT_H2_MAVEN, "驱动程序maven包（PG推荐 org.postgresql:postgresql:42.7.5）")
val driver by config.key(DEFAULT_H2_DRIVER, "驱动程序类名（PG为 org.postgresql.Driver）")
val url by config.key("jdbc:h2:H2DB_PATH;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE", "数据库连接uri", "特殊变量H2DB_PATH 指向data/h2DB.db")
val user by config.key("", "用户名")
val password by config.key("", "密码")
val preserveKeywordCasing by config.key(true, "是否保留关键字大小写, 老用户请设置为false")
val poolMaximumPoolSize by config.key(10, "HikariCP连接池最大连接数（单服PG建议10）")
val poolMinimumIdle by config.key(2, "HikariCP连接池最小空闲连接数（单服PG建议2）")
val poolConnectionTimeoutMs by config.key(5000L, "HikariCP获取连接超时(ms)")
val poolIdleTimeoutMs by config.key(600000L, "HikariCP空闲连接超时(ms)")
val poolMaxLifetimeMs by config.key(1800000L, "HikariCP连接最大生命周期(ms)")
val poolLeakDetectionThresholdMs by config.key(10000L, "HikariCP连接泄漏检测阈值(ms)，0关闭")
var h2KeepAliveMinutes by config.key(5, "H2文件数据库保活间隔(分钟)，<=0关闭。针对云服磁盘/块存储休眠后首次读写卡顿")
var h2DiskWarmupEnabled by config.key(true, "是否启用H2磁盘预热/保活。用于云服磁盘休眠，不是TPS优化器")

//Postgres example
// driverMaven: org.postgresql:postgresql:42.7.5
// driver: org.postgresql.Driver
// url: jdbc:postgresql://127.0.0.1:5432/mdtdo
// user: mdtdo_app
// password: your_password

private data class DatabasePingResult(
    val success: Boolean,
    val costMillis: Long = 0L,
    val message: String,
)

@Volatile private var activeDatabase: Database? = null
@Volatile private var activeDataSource: HikariDataSource? = null
@Volatile private var activeDatabaseIsH2 = false
@Volatile private var lastH2PingAt = 0L
@Volatile private var lastH2PingCostMillis = 0L
@Volatile private var lastH2PingError: String? = null
private val h2PingInProgress = AtomicBoolean(false)

private fun resolveDriverMaven(jdbcUrl: String, configuredMaven: String): String {
    val trimmed = configuredMaven.trim()
    val lowerUrl = jdbcUrl.lowercase()
    return when {
        lowerUrl.startsWith("jdbc:postgresql:") && (trimmed.isEmpty() || trimmed == DEFAULT_H2_MAVEN) -> DEFAULT_PG_MAVEN
        lowerUrl.startsWith("jdbc:h2:") && (trimmed.isEmpty() || trimmed == DEFAULT_PG_MAVEN) -> DEFAULT_H2_MAVEN
        else -> trimmed
    }
}

private fun resolveDriverClass(jdbcUrl: String, configuredDriver: String): String {
    val trimmed = configuredDriver.trim()
    val lowerUrl = jdbcUrl.lowercase()
    return when {
        lowerUrl.startsWith("jdbc:postgresql:") && (trimmed.isEmpty() || trimmed == DEFAULT_H2_DRIVER) -> DEFAULT_PG_DRIVER
        lowerUrl.startsWith("jdbc:h2:") && (trimmed.isEmpty() || trimmed == DEFAULT_PG_DRIVER) -> DEFAULT_H2_DRIVER
        else -> trimmed
    }
}

private fun normalizeJdbcUrl(raw: String): String {
    val lower = raw.lowercase()
    if (!lower.startsWith("jdbc:h2:")) return raw

    val parts = raw.split(';')
    val optionNames = parts.drop(1)
        .mapNotNull {
            val name = it.substringBefore('=', "").trim()
            if (name.isEmpty()) null else name.uppercase()
        }
        .toSet()
    val extra = mutableListOf<String>()
    // Exposed 0.59 only supports H2 INSERT IGNORE in MySQL compatibility mode.
    if ("MODE" !in optionNames) extra += "MODE=MySQL"
    if ("DB_CLOSE_DELAY" !in optionNames) extra += "DB_CLOSE_DELAY=-1"
    if ("DB_CLOSE_ON_EXIT" !in optionNames) extra += "DB_CLOSE_ON_EXIT=FALSE"
    if (extra.isEmpty()) return raw
    return raw.trimEnd(';') + ";" + extra.joinToString(";")
}

private fun pingDatabase(db: Database, reason: String): DatabasePingResult {
    if (!h2PingInProgress.compareAndSet(false, true)) {
        return DatabasePingResult(false, message = "已有一次H2预热/保活正在执行")
    }
    return try {
        val cost = measureTimeMillis {
            transaction(db) {
                exec("SELECT 1")
            }
        }
        lastH2PingAt = System.currentTimeMillis()
        lastH2PingCostMillis = cost
        lastH2PingError = null
        if (cost > 1000L) {
            logger.warning("[数据库] H2 $reason 耗时 ${cost}ms；若频繁出现，优先检查VPS磁盘IO/杀毒/网盘同步，或考虑迁移PostgreSQL。")
        }
        DatabasePingResult(true, cost, "$reason 完成")
    } catch (e: Throwable) {
        lastH2PingError = e.message ?: e.javaClass.simpleName
        logger.log(Level.WARNING, "[数据库] H2 $reason 失败", e)
        DatabasePingResult(false, message = "$reason 失败：${lastH2PingError}")
    } finally {
        h2PingInProgress.set(false)
    }
}

private fun diskWarmupStatusText(): String {
    val h2State = when {
        activeDatabase == null -> "[yellow]数据库尚未就绪"
        !activeDatabaseIsH2 -> "[gray]当前不是H2文件数据库，无需磁盘预热"
        else -> "[green]H2已连接"
    }
    val lastText = if (lastH2PingAt <= 0L) {
        "[gray]本次启动尚未执行"
    } else {
        val agoSeconds = (System.currentTimeMillis() - lastH2PingAt).coerceAtLeast(0L) / 1000L
        "[white]${agoSeconds}秒前，耗时 ${lastH2PingCostMillis}ms"
    }
    return """
        |[cyan]H2磁盘预热/保活：${if (h2DiskWarmupEnabled && h2KeepAliveMinutes > 0) "[green]开启" else "[red]关闭"}
        |[cyan]保活间隔：[white]${h2KeepAliveMinutes}分钟
        |[cyan]连接状态：$h2State
        |[cyan]最近执行：$lastText
        |[cyan]最近错误：${lastH2PingError?.let { "[red]$it" } ?: "[green]无"}
        |[gray]该功能仅用 SELECT 1 避免部分云服磁盘/块存储休眠后首次数据库读写卡顿，不是TPS优化器。
    """.trimMargin()
}

private suspend fun runH2KeepAliveLoop(db: Database) {
    if (h2DiskWarmupEnabled && h2KeepAliveMinutes > 0) pingDatabase(db, "启动预热")
    while (true) {
        delay(10_000L)
        if (!h2DiskWarmupEnabled || h2KeepAliveMinutes <= 0) continue
        val intervalMillis = h2KeepAliveMinutes.coerceAtLeast(1).toLong() * 60_000L
        val now = System.currentTimeMillis()
        if (lastH2PingAt <= 0L || now - lastH2PingAt >= intervalMillis) {
            pingDatabase(db, "保活")
        }
    }
}

onEnable {
    var createdPool: HikariDataSource? = null
    try {
        val jdbcUrl = normalizeJdbcUrl(url.replace("H2DB_PATH", Config.dataDir.resolve("h2DB.db").absolutePath))
        val isH2 = jdbcUrl.lowercase().startsWith("jdbc:h2:")
        val isPg = jdbcUrl.lowercase().startsWith("jdbc:postgresql:")
        val effectiveDriverMaven = resolveDriverMaven(jdbcUrl, driverMaven)
        val effectiveDriver = resolveDriverClass(jdbcUrl, driver)
        val scriptClassLoader = thisScript.javaClass.classLoader

        logger.info("[数据库] 开始加载驱动依赖: $effectiveDriverMaven")
        DependencyManager {
            require(Dependency.parse(effectiveDriverMaven))
            loadToClassLoader(scriptClassLoader)
        }

        val maxPool = poolMaximumPoolSize.coerceIn(1, 50)
        val minIdle = poolMinimumIdle.coerceIn(0, maxPool)
        val connTimeout = poolConnectionTimeoutMs.coerceAtLeast(1000L)
        val idleTimeout = poolIdleTimeoutMs.coerceAtLeast(30_000L)
        val maxLife = poolMaxLifetimeMs.coerceAtLeast(60_000L)
        val leakThreshold = poolLeakDetectionThresholdMs.coerceAtLeast(0L)

        val cfgUser = user
        val cfgPassword = password

        // 驱动与 HikariCP 仅加载到连接器自身 ClassLoader，严禁污染 coreLibrary/db。
        // 初始化池时临时绑定 TCCL，确保 HikariConfig 能加载动态下载到脚本 ClassLoader 的 Driver。
        val prevTccl = Thread.currentThread().contextClassLoader
        val dataSource = try {
            Thread.currentThread().contextClassLoader = scriptClassLoader
            Class.forName(effectiveDriver, true, scriptClassLoader)
            val hikariConfig = HikariConfig().apply {
                poolName = "mdt-db-pool"
                setJdbcUrl(jdbcUrl)
                setDriverClassName(effectiveDriver)
                setUsername(cfgUser)
                setPassword(cfgPassword)
                setMaximumPoolSize(maxPool)
                setMinimumIdle(minIdle)
                setConnectionTimeout(connTimeout)
                setIdleTimeout(idleTimeout)
                setMaxLifetime(maxLife)
                setLeakDetectionThreshold(leakThreshold)
                if (isPg) {
                    addDataSourceProperty("ApplicationName", "MDT-DO-Server")
                }
            }
            HikariDataSource(hikariConfig)
        } finally {
            Thread.currentThread().contextClassLoader = prevTccl
        }
        createdPool = dataSource

        val preserveCase = preserveKeywordCasing
        logger.info("[数据库] 连接池已建立(${if (isPg) "PostgreSQL" else if (isH2) "H2" else "JDBC"}): ${jdbcUrl.substringBefore(';')}, maxPool=$maxPool, minIdle=$minIdle")
        val db = Database.connect(
            datasource = dataSource,
            databaseConfig = DatabaseConfig {
                @OptIn(ExperimentalKeywordApi::class)
                preserveKeywordCasing = preserveCase
            }
        )

        logger.info("[数据库] 连接池就绪，开始检查表结构")
        DBApi.initDB(db)
        Services.provide(db)
        activeDataSource = dataSource
        activeDatabase = db
        activeDatabaseIsH2 = isH2
        logger.info("[数据库] SA 3.4 Database Provider 已注册")

        if (isH2) launch(Dispatchers.IO) { runH2KeepAliveLoop(db) }
    } catch (e: Throwable) {
        createdPool?.let { runCatching { it.close() } }
        activeDataSource = null
        activeDatabase = null
        activeDatabaseIsH2 = false
        logger.log(Level.SEVERE, "[数据库] 初始化失败，停止启用依赖数据库的脚本", e)
        throw e
    }
}

onDisable {
    activeDatabase = null
    activeDatabaseIsH2 = false
    activeDataSource?.let { pool ->
        runCatching { pool.close() }
            .onFailure { logger.log(Level.WARNING, "[数据库] 关闭 HikariCP 连接池异常", it) }
    }
    activeDataSource = null
}

command("diskwarmup", "管理指令：控制云服H2磁盘预热/保活，减少磁盘休眠后首次读写卡顿") {
    aliases = listOf("h2warmup", "dbwarmup", "diskkeepalive", "磁盘预热", "数据库保活")
    usage = "[status|on|off|now|interval <1~1440分钟>]"
    permission = "coreLibrary.admin.diskWarmup"
    body {
        when (arg.firstOrNull()?.lowercase()) {
            null, "status", "状态" -> reply(diskWarmupStatusText().with())
            "on", "enable", "开", "开启" -> {
                if (h2KeepAliveMinutes <= 0) h2KeepAliveMinutes = 5
                h2DiskWarmupEnabled = true
                val db = activeDatabase
                val result = if (db != null && activeDatabaseIsH2) {
                    withContext(Dispatchers.IO) { pingDatabase(db, "手动启用预热") }
                } else null
                reply(("[green]已开启H2磁盘预热/保活，间隔 ${h2KeepAliveMinutes}分钟。" +
                        (result?.let { "\n${if (it.success) "[green]" else "[yellow]"}${it.message}${if (it.success) "，耗时 ${it.costMillis}ms" else ""}" }
                            ?: "\n[yellow]当前非H2或数据库尚未就绪，开关已保存。")).with())
            }
            "off", "disable", "关", "关闭" -> {
                h2DiskWarmupEnabled = false
                reply("[yellow]已关闭H2磁盘周期预热/保活；数据库连接本身不会关闭。".with())
            }
            "now", "ping", "立即", "预热" -> {
                val db = activeDatabase ?: returnReply("[red]数据库尚未就绪。".with())
                if (!activeDatabaseIsH2) returnReply("[yellow]当前不是H2文件数据库，无需执行磁盘预热。".with())
                val result = withContext(Dispatchers.IO) { pingDatabase(db, "手动预热") }
                reply("${if (result.success) "[green]" else "[red]"}${result.message}${if (result.success) "，耗时 ${result.costMillis}ms" else ""}".with())
            }
            "interval", "minutes", "间隔" -> {
                val minutes = arg.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..1440 }
                    ?: returnReply("[red]用法：/diskwarmup interval <1~1440分钟>".with())
                h2KeepAliveMinutes = minutes
                reply("[green]H2磁盘预热/保活间隔已设为 [white]${minutes}分钟[green]；下一轮动态生效。".with())
            }
            else -> replyUsage()
        }
    }
}

PermissionApi.registerDefault("coreLibrary.admin.diskWarmup", group = "@admin")
