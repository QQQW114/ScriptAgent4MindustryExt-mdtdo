package wayzer.cmds

import arc.graphics.Color
import mindustry.game.Team
import mindustry.type.Item
import java.awt.Image
import java.awt.image.BufferedImage
import java.net.URL
import javax.imageio.ImageIO

//WayZer 版权所有(禁止删除版权声明)

fun draw(x: Int, y: Int, rgb: Int) {
    fun getClosestColor(color: Color): Item {
        fun pow2(x: Float) = x * x
        return content.items().min { item ->
            with(item.color) {
                pow2(r - color.r) + pow2(g - color.g) + pow2(b - color.b)
            }
        }
    }

    fun argb8888ToColor(value: Int): Color {
        val color = Color()
        color.a = (value and -16777216 ushr 24).toFloat() / 255.0f
        color.r = (value and 16711680 ushr 16).toFloat() / 255.0f
        color.g = (value and '\uff00'.code ushr 8).toFloat() / 255.0f
        color.b = (value and 255).toFloat() / 255.0f
        return color
    }

    val color = argb8888ToColor(rgb)
    if (color.a < 0.001) return //Pass alpha pixel
    val closest = getClosestColor(color)
    //debug
//        p.sendMessage("Closest color for [#$color]$color is: [#${closest.color}]${closest.color}")
    world.tiles.getc(x, y).apply {
        if (block() != Blocks.air && block() != Blocks.sorter) return@apply
        setNet(Blocks.sorter, Team.crux, 0)
        Call.tileConfig(null, build, closest)
    }
}

fun BufferedImage.resize(maxSize: Int): BufferedImage {
    var scale = 1
    while (height / scale > maxSize || width / scale > maxSize) scale++
    val height = height / scale
    val width = width / scale
    val scaled = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    scaled.createGraphics().apply {
        drawImage(getScaledInstance(width, height, Image.SCALE_REPLICATE), 0, 0, null)
    }
    return scaled
}

private fun isBlockedPixelAddress(addr: java.net.InetAddress): Boolean {
    if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress || addr.isMulticastAddress
    ) return true
    val bytes = addr.address
    if (bytes.size == 4) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 == 0 || b0 == 10 || b0 == 127) return true
        if (b0 == 100 && b1 in 64..127) return true
        if (b0 == 169 && b1 == 254) return true
        if (b0 == 172 && b1 in 16..31) return true
        if (b0 == 192 && b1 == 168) return true
    } else if (bytes.size == 16) {
        val first = bytes[0].toInt() and 0xFF
        if ((first and 0xFE) == 0xFC) return true
    }
    return false
}

command("pixel", "绘制像素画".with()) {
    usage = "[size=32] <url>"
    type = CommandType.Client
    permission = id.replace("/", ".")
    aliases = listOf("像素画")
    body {
        if (arg.isEmpty()) replyUsage()
        val size = arg.firstOrNull()?.toIntOrNull() ?: 32
        val url = kotlin.runCatching { URL(arg.last()) }.getOrElse {
            returnReply("[red]错误的URL: {error}".with("error" to it.message.orEmpty()))
        }
        val scheme = url.protocol.lowercase()
        if (scheme != "http" && scheme != "https") {
            returnReply("[red]仅允许 http/https 图片链接".with())
        }
        val host = url.host?.trim().orEmpty()
        if (host.isEmpty() || host.equals("localhost", ignoreCase = true)) {
            returnReply("[red]禁止访问本机或非法主机地址".with())
        }
        launch {
            val blocked = withContext(Dispatchers.IO) {
                runCatching {
                    val addrs = java.net.InetAddress.getAllByName(host)
                    addrs.isEmpty() || addrs.any(::isBlockedPixelAddress)
                }.getOrDefault(true)
            }
            if (blocked) {
                reply("[red]禁止访问内网、回环或不可解析的图片地址".with())
                return@launch
            }
            reply("[yellow]准备开始绘制".with())
            var img = withContext(Dispatchers.IO) { ImageIO.read(url) }
                ?: run {
                    reply("[red]读取图片失败，请检查链接是否为有效图片".with())
                    return@launch
                }
            reply("[yellow]原始图片尺寸{w}x{h}".with("w" to img.width, "h" to img.height))
            img = withContext(Dispatchers.Default) { img.resize(size) }
            reply("[yellow]缩放后比例{w}x{h}".with("w" to img.width, "h" to img.height))
            withContext(Dispatchers.game) {
                var i = 0
                var skippedSpawn = 0
                val p = player!!
                for (x in 1..img.width)
                    for (y in 1..img.height) {
                        i++
                        val tx = p.tileX() - img.width / 2 + x
                        val ty = p.tileY() + img.height / 2 - y
                        // 出生点保护（2026-09-27 口径①）：像素画是大范围铺方块（默认 32x32），
                        // 落到 Blocks.spawn 标记上会占住刷怪点，这里整格跳过。
                        if (world.tiles.getc(tx, ty).overlay() === Blocks.spawn) {
                            skippedSpawn++
                        } else {
                            draw(tx, ty, img.getRGB(x - 1, y - 1))
                        }
                        if (i > 10) {
                            i = 0
                            nextTick()
                        }
                    }
                if (skippedSpawn > 0) reply("[yellow]已跳过 {n} 格出生点标记（避免占住刷怪点）".with("n" to skippedSpawn))
            }
            reply("[green]绘制完成".with())
        }
    }
}
