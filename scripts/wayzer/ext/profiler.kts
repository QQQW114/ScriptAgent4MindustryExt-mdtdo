@file:Depends("wayzer/user/trustLevel", "MDT信任等级")
@file:Import("tools.profiler:async-profiler:4.1", mavenDepends = true)
@file:Import("https://repo1.maven.org/maven2/", mavenRepository = true)

package wayzer.ext

import one.profiler.AsyncProfiler
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.toKotlinDuration

private val trustLevel = contextScript<wayzer.user.TrustLevel>()

private val DEFAULT_EVENT = "cpu"
private val DEFAULT_INTERVAL = "500us"
private val MIN_INTERVAL_US = 100L
private val MAX_INTERVAL_US = 100_000L
private val MAX_RAW_ARG_LENGTH = 128
private val MAX_TOKEN_COUNT = 8

private val ALLOWED_EVENTS = mapOf(
    "cpu" to "cpu",
    "alloc" to "alloc",
    "lock" to "lock",
    "wall" to "wall",
    "itimer" to "itimer",
)

private val INTERVAL_REGEX = Regex("""^([1-9][0-9]*)(us|ms)$""")
private val SAFE_TOKEN_REGEX = Regex("""^[A-Za-z0-9_=]+$""")
private val SAFE_FILENAME_REGEX = Regex("""^[A-Za-z0-9._-]+\.jfr$""")
private val SAFE_USAGE_HINT =
    "用法: /profiler [start|stop|status] [event=cpu|alloc|lock|wall|itimer] [interval=100us~100ms]"

private val SAFE_FILE_TIMESTAMP: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneId.systemDefault())
private val fileSequence = AtomicLong(0L)

val command by config.key(
    "start,jfr,event=cpu,interval=500us",
    "默认采样参数（仅允许 start/jfr/event/interval 白名单，严禁自定义 file/log/libpath；输出路径始终由服务端沙盒控制）"
)

data class ProfilerStartOptions(
    val event: String,
    val interval: String,
)

sealed class ProfilerAction {
    object Toggle : ProfilerAction()
    object Status : ProfilerAction()
    object Stop : ProfilerAction()
    data class Start(val eventOverride: String?, val intervalOverride: String?) : ProfilerAction()
}

private data class ParsedOptionOverrides(
    val event: String?,
    val interval: String?,
)

private class ProfilerSession(
    val options: ProfilerStartOptions,
    val outputFile: File,
    val displayPath: String,
    val startedAt: Instant,
    private val profiler: AsyncProfiler,
) {
    private val stopped = AtomicBoolean(false)

    fun stopOnce(): Throwable? {
        if (!stopped.compareAndSet(false, true)) return null
        return runCatching {
            profiler.execute("stop")
        }.exceptionOrNull()
    }

    val handle: DisposableHandle = DisposableHandle {
        stopOnce()
    }
}

private sealed class StartResult {
    data class Started(val options: ProfilerStartOptions, val displayPath: String) : StartResult()
    data class AlreadyRunning(val options: ProfilerStartOptions, val displayPath: String, val elapsedText: String) : StartResult()
    data class PlatformUnsupported(val detail: String) : StartResult()
    data class Failed(val detail: String) : StartResult()
}

private sealed class StopResult {
    data class Stopped(
        val options: ProfilerStartOptions,
        val displayPath: String,
        val elapsedText: String,
        val warning: String? = null,
    ) : StopResult()

    object NotRunning : StopResult()
}

private val stateLock = Any()

@Volatile
var running: DisposableHandle? = null
    private set

private var activeSession: ProfilerSession? = null

fun canUseProfiler(player: Player?): Boolean =
    player == null || with(trustLevel) { isTrustAdmin(player) }

private fun hasControlChar(text: String): Boolean =
    text.any { it.code < 0x20 || it.code == 0x7F }

private fun hasPathOrTraversalChars(text: String): Boolean =
    '/' in text || '\\' in text || ".." in text

private fun parseInterval(rawValue: String): String {
    val normalized = rawValue.lowercase()
    val match = INTERVAL_REGEX.matchEntire(normalized)
        ?: throw IllegalArgumentException("interval 格式无效，仅支持 100us~100ms（如 interval=500us 或 interval=10ms）")
    val amount = match.groupValues[1].toLongOrNull()
        ?: throw IllegalArgumentException("interval 数值超出范围，仅支持 100us~100ms")
    val unit = match.groupValues[2]
    val micros = when (unit) {
        "us" -> amount
        "ms" -> {
            if (amount > MAX_INTERVAL_US / 1000L) {
                throw IllegalArgumentException("interval 超出允许范围（100us~100ms）")
            }
            amount * 1000L
        }
        else -> throw IllegalArgumentException("interval 单位仅支持 us 或 ms")
    }
    if (micros !in MIN_INTERVAL_US..MAX_INTERVAL_US) {
        throw IllegalArgumentException("interval 超出允许范围（100us~100ms）")
    }
    return "$amount$unit"
}

private fun tokenizeStrict(
    rawParts: List<String>,
    sourceLabel: String,
    allowLegacyFilePlaceholder: Boolean,
): List<String> {
    val totalLen = rawParts.sumOf { it.length }
    if (totalLen > MAX_RAW_ARG_LENGTH) {
        throw IllegalArgumentException("${sourceLabel}过长（上限 $MAX_RAW_ARG_LENGTH 字符）")
    }
    val tokens = mutableListOf<String>()
    for (part in rawParts) {
        if (part.isEmpty()) {
            throw IllegalArgumentException("${sourceLabel}包含空参数")
        }
        if (hasControlChar(part)) {
            throw IllegalArgumentException("${sourceLabel}包含非法控制字符")
        }
        if (hasPathOrTraversalChars(part)) {
            throw IllegalArgumentException("${sourceLabel}禁止包含路径分隔符或上级目录跳转")
        }
        val subTokens = part.split(',')
        for (sub in subTokens) {
            if (sub.isEmpty()) {
                throw IllegalArgumentException("${sourceLabel}包含空分隔段")
            }
            val lower = sub.lowercase()
            if (lower == "file" || lower.startsWith("file=")) {
                if (allowLegacyFilePlaceholder && sub == "file=FILE") {
                    logger.warning("[Profiler] 配置项 command 包含旧版 file=FILE 占位符，已忽略并强制使用受控沙盒输出路径。")
                    continue
                }
                throw IllegalArgumentException("${sourceLabel}禁止指定 file 参数；输出路径始终由服务端沙盒控制")
            }
            if (lower == "log" || lower.startsWith("log=") || lower == "libpath" || lower.startsWith("libpath=")) {
                throw IllegalArgumentException("${sourceLabel}禁止指定 log/libpath 参数")
            }
            if (!SAFE_TOKEN_REGEX.matches(sub)) {
                throw IllegalArgumentException("${sourceLabel}包含非法字符或不支持的语法")
            }
            tokens.add(lower)
        }
    }
    if (tokens.size > MAX_TOKEN_COUNT) {
        throw IllegalArgumentException("${sourceLabel}参数项过多")
    }
    return tokens
}

private fun parseOptionOverrides(optionTokens: List<String>, sourceLabel: String): ParsedOptionOverrides {
    var sawJfr = false
    var event: String? = null
    var interval: String? = null
    for (token in optionTokens) {
        when {
            token == "jfr" -> {
                if (sawJfr) throw IllegalArgumentException("${sourceLabel}重复指定了 jfr")
                sawJfr = true
            }
            token.startsWith("event=") -> {
                if (event != null) throw IllegalArgumentException("${sourceLabel}重复指定了 event")
                val value = token.removePrefix("event=")
                event = ALLOWED_EVENTS[value]
                    ?: throw IllegalArgumentException("${sourceLabel}中的 event 仅支持 cpu|alloc|lock|wall|itimer")
            }
            token.startsWith("interval=") -> {
                if (interval != null) throw IllegalArgumentException("${sourceLabel}重复指定了 interval")
                interval = parseInterval(token.removePrefix("interval="))
            }
            else -> {
                throw IllegalArgumentException("${sourceLabel}包含不在白名单内的参数项")
            }
        }
    }
    return ParsedOptionOverrides(event, interval)
}

fun parseProfilerConfig(rawConfig: String): ProfilerStartOptions {
    if (hasControlChar(rawConfig)) {
        throw IllegalArgumentException("配置项 command 包含非法控制字符")
    }
    if (hasPathOrTraversalChars(rawConfig)) {
        throw IllegalArgumentException("配置项 command 禁止包含路径分隔符或上级目录跳转")
    }
    val trimmed = rawConfig.trim()
    if (trimmed.isEmpty()) {
        return ProfilerStartOptions(DEFAULT_EVENT, DEFAULT_INTERVAL)
    }
    val parts = trimmed.split(Regex(" +"))
    val tokens = tokenizeStrict(parts, sourceLabel = "配置项 command", allowLegacyFilePlaceholder = true)
    if (tokens.isEmpty()) {
        return ProfilerStartOptions(DEFAULT_EVENT, DEFAULT_INTERVAL)
    }
    val optionTokens = if (tokens.first() == "start") tokens.drop(1) else tokens
    val overrides = parseOptionOverrides(optionTokens, sourceLabel = "配置项 command")
    return ProfilerStartOptions(
        event = overrides.event ?: DEFAULT_EVENT,
        interval = overrides.interval ?: DEFAULT_INTERVAL,
    )
}

fun parseProfilerCliArgs(args: List<String>): ProfilerAction {
    if (args.isEmpty()) return ProfilerAction.Toggle
    val tokens = tokenizeStrict(args, sourceLabel = "参数", allowLegacyFilePlaceholder = false)
    if (tokens.isEmpty()) {
        throw IllegalArgumentException("参数不能为空")
    }
    return when (val head = tokens.first()) {
        "status" -> {
            if (tokens.size != 1) {
                throw IllegalArgumentException("status 子命令不接受额外参数")
            }
            ProfilerAction.Status
        }
        "stop" -> {
            if (tokens.size != 1) {
                throw IllegalArgumentException("stop 子命令不接受额外参数")
            }
            ProfilerAction.Stop
        }
        "start" -> {
            val overrides = parseOptionOverrides(tokens.drop(1), sourceLabel = "参数")
            ProfilerAction.Start(overrides.event, overrides.interval)
        }
        else -> {
            if (head == "jfr" || head.startsWith("event=") || head.startsWith("interval=")) {
                val overrides = parseOptionOverrides(tokens, sourceLabel = "参数")
                ProfilerAction.Start(overrides.event, overrides.interval)
            } else {
                throw IllegalArgumentException("不支持的子命令或参数项")
            }
        }
    }
}

fun resolveSafeOutputFile(now: Instant = Instant.now()): Pair<File, String> {
    val profilerDirFile = Config.cacheDir.resolve("profiler")
    if (!profilerDirFile.exists() && !profilerDirFile.mkdirs() && !profilerDirFile.isDirectory) {
        throw IllegalStateException("无法创建采样输出目录")
    }
    if (!profilerDirFile.isDirectory) {
        throw IllegalStateException("采样输出路径不是目录")
    }
    val profilerDirPath = profilerDirFile.toPath().toAbsolutePath().normalize()
    val stamp = SAFE_FILE_TIMESTAMP.format(now)
    var safePath: Path? = null
    var chosenName = ""
    for (attempt in 0..999) {
        val suffix = if (attempt == 0) "" else "-${fileSequence.incrementAndGet()}"
        val fileName = "profiler-$stamp$suffix.jfr"
        require(SAFE_FILENAME_REGEX.matches(fileName) && ".." !in fileName && ':' !in fileName) {
            "生成的采样文件名不合法"
        }
        val resolved = profilerDirPath.resolve(fileName).toAbsolutePath().normalize()
        require(resolved.startsWith(profilerDirPath) && resolved.parent == profilerDirPath) {
            "采样输出路径超出沙盒目录"
        }
        if (!Files.exists(resolved)) {
            safePath = resolved
            chosenName = fileName
            break
        }
    }
    val chosenPath = safePath ?: throw IllegalStateException("无法分配唯一的采样文件名")
    val absPath = chosenPath.toString()
    require(',' !in absPath && '\r' !in absPath && '\n' !in absPath && '\u0000' !in absPath) {
        "服务端缓存目录路径包含 async-profiler 不支持的特殊字符"
    }
    return chosenPath.toFile() to "cache/profiler/$chosenName"
}

private fun buildNativeStartCommand(options: ProfilerStartOptions, safeFile: File): String {
    val validatedEvent = ALLOWED_EVENTS[options.event]
        ?: throw IllegalArgumentException("无效采样事件")
    val validatedInterval = parseInterval(options.interval)
    val profilerDirPath = Config.cacheDir.resolve("profiler").toPath().toAbsolutePath().normalize()
    val normalizedFilePath = safeFile.toPath().toAbsolutePath().normalize()
    require(normalizedFilePath.startsWith(profilerDirPath) && normalizedFilePath.parent == profilerDirPath) {
        "采样输出路径超出沙盒目录"
    }
    val absPath = normalizedFilePath.toString()
    require(',' !in absPath && '\r' !in absPath && '\n' !in absPath && '\u0000' !in absPath) {
        "服务端缓存目录路径包含 async-profiler 不支持的特殊字符"
    }
    return "start,jfr,event=$validatedEvent,interval=$validatedInterval,file=$absPath"
}

private fun formatElapsed(startedAt: Instant): String =
    Duration.between(startedAt, Instant.now()).toKotlinDuration().toString()

private fun cleanupEmptyFile(file: File) {
    runCatching {
        if (file.exists() && file.isFile && file.length() == 0L) {
            file.delete()
        }
    }
}

private fun startSession(options: ProfilerStartOptions): StartResult = synchronized(stateLock) {
    activeSession?.let {
        return StartResult.AlreadyRunning(it.options, it.displayPath, formatElapsed(it.startedAt))
    }

    val (safeFile, displayPath) = try {
        resolveSafeOutputFile()
    } catch (e: Exception) {
        logger.log(Level.WARNING, "[Profiler] 分配沙盒输出文件失败", e)
        return StartResult.Failed(e.message ?: "无法创建安全输出路径")
    }

    val nativeCmd = try {
        buildNativeStartCommand(options, safeFile)
    } catch (e: Exception) {
        logger.log(Level.WARNING, "[Profiler] 构造采样命令失败", e)
        return StartResult.Failed(e.message ?: "采样参数校验失败")
    }

    val profiler = try {
        AsyncProfiler.getInstance()
    } catch (e: UnsupportedOperationException) {
        logger.warning("[Profiler] async-profiler 不支持当前平台: ${e.message ?: e::class.java.simpleName}")
        return StartResult.PlatformUnsupported("当前运行平台不支持 async-profiler 原生库（通常仅支持 Linux/macOS）")
    } catch (e: LinkageError) {
        logger.warning("[Profiler] async-profiler 原生库在当前平台不可用: ${e.message ?: e::class.java.simpleName}")
        return StartResult.PlatformUnsupported("当前运行平台不支持 async-profiler 原生库（通常仅支持 Linux/macOS）")
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        logger.log(Level.WARNING, "[Profiler] 初始化 async-profiler 失败", e)
        return StartResult.Failed("初始化采样器失败（详情见服务端日志）")
    }

    try {
        profiler.execute(nativeCmd)
    } catch (e: UnsupportedOperationException) {
        cleanupEmptyFile(safeFile)
        logger.warning("[Profiler] async-profiler 不支持当前平台: ${e.message ?: e::class.java.simpleName}")
        return StartResult.PlatformUnsupported("当前运行平台不支持 async-profiler 原生库（通常仅支持 Linux/macOS）")
    } catch (e: LinkageError) {
        cleanupEmptyFile(safeFile)
        logger.warning("[Profiler] async-profiler 原生调用不可用: ${e.message ?: e::class.java.simpleName}")
        return StartResult.PlatformUnsupported("当前运行平台不支持 async-profiler 原生库（通常仅支持 Linux/macOS）")
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        cleanupEmptyFile(safeFile)
        logger.log(Level.WARNING, "[Profiler] 启动采样失败", e)
        return StartResult.Failed("启动采样失败（详情见服务端日志）")
    }

    val session = ProfilerSession(options, safeFile, displayPath, Instant.now(), profiler)
    activeSession = session
    running = session.handle
    logger.info("[Profiler] 采样已启动: event=${options.event}, interval=${options.interval}, output=$displayPath")
    return StartResult.Started(options, displayPath)
}

private fun stopSession(fromDisable: Boolean = false): StopResult {
    val session = synchronized(stateLock) {
        val current = activeSession ?: return StopResult.NotRunning
        activeSession = null
        running = null
        current
    }
    val elapsedText = formatElapsed(session.startedAt)
    val stopError = session.stopOnce()
    if (stopError != null) {
        val contextLabel = if (fromDisable) "脚本停用时停止采样异常" else "停止采样异常"
        logger.log(Level.WARNING, "[Profiler] $contextLabel (output=${session.displayPath}, elapsed=$elapsedText)", stopError)
    } else {
        logger.info("[Profiler] 采样已停止: event=${session.options.event}, interval=${session.options.interval}, elapsed=$elapsedText, output=${session.displayPath}")
    }
    return StopResult.Stopped(
        options = session.options,
        displayPath = session.displayPath,
        elapsedText = elapsedText,
        warning = stopError?.let { "停止采样器时发生异常（详情见服务端日志）" },
    )
}

onDisable {
    runCatching {
        stopSession(fromDisable = true)
    }.onFailure {
        logger.log(Level.WARNING, "[Profiler] onDisable 清理采样会话异常", it)
    }
}

command("profiler", "性能采样") {
    requirePermission(dotId)
    usage = "[start|stop|status] [event=cpu|alloc|lock|wall|itimer] [interval=100us~100ms]"
    body {
        if (!canUseProfiler(player)) {
            returnReply("[red]权限不足：/profiler 仅限核心 4 级管理员或控制台执行（4- 常务管理不可使用）。".with())
        }

        val action = try {
            parseProfilerCliArgs(arg)
        } catch (e: IllegalArgumentException) {
            returnReply(
                "[red]参数被拒绝：{reason}。\n[gray]{usage}".with(
                    "reason" to (e.message ?: "参数不合法"),
                    "usage" to SAFE_USAGE_HINT,
                )
            )
        }

        fun replyStopResult(result: StopResult) {
            when (result) {
                is StopResult.NotRunning -> {
                    reply("[yellow]采样器当前未运行。".with())
                }
                is StopResult.Stopped -> {
                    if (result.warning == null) {
                        reply(
                            "[green]采样已停止：event={event}, interval={interval}, 耗时={elapsed}, 输出={output}".with(
                                "event" to result.options.event,
                                "interval" to result.options.interval,
                                "elapsed" to result.elapsedText,
                                "output" to result.displayPath,
                            )
                        )
                    } else {
                        reply(
                            "[yellow]采样句柄已清理，{warn}；耗时={elapsed}, 输出={output}".with(
                                "warn" to result.warning,
                                "elapsed" to result.elapsedText,
                                "output" to result.displayPath,
                            )
                        )
                    }
                }
            }
        }

        fun executeStart(eventOverride: String?, intervalOverride: String?) {
            val baseOptions = try {
                parseProfilerConfig(command)
            } catch (e: IllegalArgumentException) {
                returnReply(
                    "[red]默认采样配置无效：{reason}（请检查 config.conf 中的 wayzer.ext.profiler.command）。".with(
                        "reason" to (e.message ?: "配置不合法"),
                    )
                )
            }
            val finalOptions = ProfilerStartOptions(
                event = eventOverride ?: baseOptions.event,
                interval = intervalOverride ?: baseOptions.interval,
            )
            when (val result = startSession(finalOptions)) {
                is StartResult.Started -> {
                    reply(
                        "[green]采样已启动：event={event}, interval={interval}, 输出={output}".with(
                            "event" to result.options.event,
                            "interval" to result.options.interval,
                            "output" to result.displayPath,
                        )
                    )
                }
                is StartResult.AlreadyRunning -> {
                    reply(
                        "[yellow]采样器已在运行中：event={event}, interval={interval}, 已运行={elapsed}, 输出={output}；请先执行 /profiler stop。".with(
                            "event" to result.options.event,
                            "interval" to result.options.interval,
                            "elapsed" to result.elapsedText,
                            "output" to result.displayPath,
                        )
                    )
                }
                is StartResult.PlatformUnsupported -> {
                    reply("[yellow]{detail}，采样未启动。".with("detail" to result.detail))
                }
                is StartResult.Failed -> {
                    reply("[red]采样启动失败：{detail}".with("detail" to result.detail))
                }
            }
        }

        when (action) {
            is ProfilerAction.Status -> {
                val snapshot = synchronized(stateLock) { activeSession }
                if (snapshot == null) {
                    reply("[gray]采样器当前未运行。{usage}".with("usage" to SAFE_USAGE_HINT))
                } else {
                    reply(
                        "[green]采样器运行中：event={event}, interval={interval}, 已运行={elapsed}, 输出={output}".with(
                            "event" to snapshot.options.event,
                            "interval" to snapshot.options.interval,
                            "elapsed" to formatElapsed(snapshot.startedAt),
                            "output" to snapshot.displayPath,
                        )
                    )
                }
            }
            is ProfilerAction.Stop -> {
                replyStopResult(stopSession())
            }
            is ProfilerAction.Start -> {
                executeStart(action.eventOverride, action.intervalOverride)
            }
            is ProfilerAction.Toggle -> {
                val isRunning = synchronized(stateLock) { activeSession != null }
                if (isRunning) {
                    replyStopResult(stopSession())
                } else {
                    executeStart(null, null)
                }
            }
        }
    }
}
