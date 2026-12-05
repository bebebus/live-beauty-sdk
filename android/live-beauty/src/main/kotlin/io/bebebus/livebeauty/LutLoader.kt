package io.bebebus.livebeauty

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 在后台线程准备 LUT，支持两类来源：
 * 1. 内置资产（`asset://luts/<id>.png`）：直接从 [assets] 读取 PNG 字节（并做小容量字节 LRU 缓存，避免切滤镜重复 IO）
 *    并解码为独立 512×512 ARGB_8888 位图，毫秒级完成；
 * 2. 远程地址（`https://...`）：按 URL 缓存在 [cacheDir]/luts/<sha256>.png，缺失时下载（最多 [MAX_BYTES]，
 *    先写临时文件再改名）再解码校验 512×512。
 * GL 线程用 [take] 取走结果上传并负责 recycle，不在 GL 线程做任何 IO；只保留最近一次请求的结果。
 */
internal class LutLoader(
    private val cacheDir: File?,
    private val assets: AssetManager? = null,
) {
    /** [bitmap] 为 null 表示加载、下载、解码失败或尺寸不对。 */
    class Result(val url: String, val bitmap: Bitmap?)

    private val worker = ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue())
    @Volatile private var requested = ""
    private val ready = AtomicReference<Result?>(null)
    // 仅 worker 线程访问：缓存最近使用过的内置 LUT PNG 原始字节（每张 ~60-110 KB），每次产出全新 Bitmap 防 recycle 冲突。
    private val assetBytesCache = object : LinkedHashMap<String, ByteArray>(ASSET_CACHE_LIMIT + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > ASSET_CACHE_LIMIT
    }

    /** 任何线程：请求准备 [url]；与上次请求相同则忽略。空串只清除请求。 */
    @Synchronized fun request(url: String) {
        if (url == requested) return
        requested = url
        if (url.isEmpty()) return
        try { worker.execute { load(url) } } catch (_: Exception) { publish(Result(url, null)) }
    }

    /**
     * 新的 GL 上下文或失败重试：重新准备（文件已缓存则只解码）。[current] 在锁内读取当前配置，
     * 与配置线程的 [request] 交错时不会把请求改回旧地址。
     */
    @Synchronized fun restart(current: () -> String) { requested = ""; request(current()) }

    private fun load(url: String) {
        if (url != requested) return
        val bitmap = try {
            if (url.startsWith(ASSET_PREFIX)) decodeAsset(url)
            else cached(url)?.let { decodeFile(it) }
        } catch (_: Throwable) { null }
        publish(Result(url, bitmap))
    }

    private fun decodeAsset(url: String): Bitmap? {
        if (!VideoEffectsConfig.ASSET_LUT_PATTERN.matches(url)) return null
        val path = url.removePrefix(ASSET_PREFIX)
        val bytes = assetBytesCache[path] ?: readAssetBytes(path)?.also { assetBytesCache[path] = it } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth != LutPass.SIZE || bounds.outHeight != LutPass.SIZE) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions())
        return validate(bitmap)
    }

    private fun readAssetBytes(path: String): ByteArray? {
        val manager = assets ?: return null
        manager.open(path).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_BYTES) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun cached(url: String): File? {
        if (!isSafeRemoteUrl(url)) return null
        val dir = File(cacheDir ?: return null, "luts").apply { mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = File(dir, "$digest.png")
        if (file.isFile && file.length() in 1..MAX_BYTES) return file
        // v3.9.15 (#5): 禁用自动跟随重定向，逐跳校验 HTTPS、域名与 DNS 解析公网地址，防御 SSRF。
        var currentUrl = url
        for (hop in 0..MAX_REDIRECTS) {
            if (!isSafeRemoteUrl(currentUrl) || !resolvesOnlyPublicAddresses(currentUrl)) return null
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = false
                val code = connection.responseCode
                if (code in 301..303 || code == 307 || code == 308) {
                    if (hop == MAX_REDIRECTS) return null
                    val location = connection.getHeaderField("Location") ?: return null
                    currentUrl = try {
                        URI(currentUrl).resolve(location).toString()
                    } catch (_: Exception) {
                        return null
                    }
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK || connection.url.protocol != "https") return null
                if (connection.contentLengthLong > MAX_BYTES) return null
                val temp = File(dir, "$digest.part")
                connection.inputStream.use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_BYTES) { output.close(); temp.delete(); return null }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                return if (temp.renameTo(file)) file else { temp.delete(); null }
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    private fun decodeFile(file: File): Bitmap? {
        if (file.length() <= 0L || file.length() > MAX_BYTES) {
            file.delete()
            return null
        }
        // v3.9.15 (#5): 解码前先通过 inJustDecodeBounds 核验严格 512×512 尺寸，防图像炸弹 OOM。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth != LutPass.SIZE || bounds.outHeight != LutPass.SIZE) {
            file.delete()
            return null
        }
        val valid = validate(BitmapFactory.decodeFile(file.path, decodeOptions()))
        if (valid == null) file.delete() // 坏文件不留在缓存里
        return valid
    }

    private fun decodeOptions() = BitmapFactory.Options().apply {
        inScaled = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    private fun validate(bitmap: Bitmap?): Bitmap? {
        val valid = bitmap?.takeIf { it.width == LutPass.SIZE && it.height == LutPass.SIZE && it.config == Bitmap.Config.ARGB_8888 }
        if (valid == null) bitmap?.recycle()
        return valid
    }

    private fun publish(result: Result) {
        ready.getAndSet(result)?.bitmap?.let { if (it !== result.bitmap) it.recycle() }
    }

    /** GL 线程：取走 [url] 的结果（调用方负责回收位图）；尚未就绪返回 null。 */
    fun take(url: String): Result? {
        val result = ready.get() ?: return null
        if (result.url != url || !ready.compareAndSet(result, null)) return null
        return result
    }

    companion object {
        const val ASSET_PREFIX = "asset://"
        const val ASSET_CACHE_LIMIT = 4
        const val MAX_BYTES = 2L * 1024 * 1024
        const val TIMEOUT_MS = 10_000
        const val MAX_REDIRECTS = 3

        fun isSafeRemoteUrl(raw: String): Boolean {
            if (raw.isEmpty() || raw.length > 2048 || raw.any { it.isWhitespace() || it.isISOControl() }) {
                return false
            }
            val uri = try { URI(raw) } catch (_: Exception) { return false }
            if (!"https".equals(uri.scheme, ignoreCase = true)) return false
            if (!uri.rawUserInfo.isNullOrEmpty()) return false
            val host = uri.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return false
            if (host.isEmpty()) return false
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
                return false
            }
            val stripped = host.removePrefix("[").removeSuffix("]")
            if (isIpLiteral(stripped)) {
                return try {
                    isPublicAddress(InetAddress.getByName(stripped))
                } catch (_: Exception) {
                    false
                }
            }
            return true
        }

        private fun resolvesOnlyPublicAddresses(raw: String): Boolean {
            val host = try { URI(raw).host } catch (_: Exception) { null } ?: return false
            val addrs = try { InetAddress.getAllByName(host) } catch (_: Exception) { return false }
            return addrs.isNotEmpty() && addrs.all { isPublicAddress(it) }
        }

        private fun isIpLiteral(host: String): Boolean {
            if (host.contains(':')) return true
            val parts = host.split('.')
            if (parts.size != 4) return false
            return parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && (p.toIntOrNull() ?: -1) in 0..255 }
        }

        internal fun isPublicAddress(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress || addr.isMulticastAddress) {
                return false
            }
            when (addr) {
                is Inet4Address -> {
                    val b = addr.address
                    val b0 = b[0].toInt() and 0xFF
                    val b1 = b[1].toInt() and 0xFF
                    if (b0 == 0 || b0 == 10 || b0 == 127) return false
                    if (b0 == 100 && b1 in 64..127) return false // CGNAT 100.64.0.0/10
                    if (b0 == 169 && b1 == 254) return false     // Link-local
                    if (b0 == 172 && b1 in 16..31) return false  // Private
                    if (b0 == 192 && b1 == 168) return false     // Private
                    if (b0 >= 224) return false                  // Multicast / reserved
                }
                is Inet6Address -> {
                    val b = addr.address
                    val b0 = b[0].toInt() and 0xFF
                    if ((b0 and 0xFE) == 0xFC) return false // ULA fc00::/7
                    // IPv4-mapped IPv6 ::ffff:0:0/96
                    val isV4Mapped = (0 until 10).all { b[it].toInt() == 0 } &&
                        (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
                    if (isV4Mapped) {
                        return isPublicAddress(InetAddress.getByAddress(b.copyOfRange(12, 16)))
                    }
                }
            }
            return true
        }
    }
}
