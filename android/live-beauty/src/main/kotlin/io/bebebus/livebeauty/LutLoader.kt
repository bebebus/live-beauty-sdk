package io.bebebus.livebeauty

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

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
    @Volatile private var released = false
    @Volatile private var staleCleaned = false
    private val ready = AtomicReference<Result?>(null)
    // 仅 worker 线程访问：缓存最近使用过的内置 LUT PNG 原始字节（每张 ~60-110 KB），每次产出全新 Bitmap 防 recycle 冲突。
    private val assetBytesCache = object : LinkedHashMap<String, ByteArray>(ASSET_CACHE_LIMIT + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > ASSET_CACHE_LIMIT
    }

    /** 任何线程：请求准备 [url]；与上次请求相同则忽略。空串只清除请求。 */
    @Synchronized fun request(url: String) {
        if (released) return
        if (url == requested) return
        requested = url
        if (url.isEmpty()) return
        try { worker.execute { load(url) } } catch (_: Exception) { publish(Result(url, null)) }
    }

    /**
     * 新的 GL 上下文或失败重试：重新准备（文件已缓存则只解码）。[current] 在锁内读取当前配置，
     * 与配置线程的 [request] 交错时不会把请求改回旧地址。
     */
    @Synchronized fun restart(current: () -> String) {
        if (released) return
        requested = ""
        request(current())
    }

    /** 清空待消费位图与当前请求，不关闭线程池（供可能被重挂的滤镜在 release 时调用）。 */
    @Synchronized fun clearPending() {
        requested = ""
        ready.getAndSet(null)?.bitmap?.recycle()
    }

    /** 终态销毁：回收未消费位图并关闭后台下载线程池，杜绝线程与位图泄漏。 */
    @Synchronized fun release() {
        released = true
        requested = ""
        ready.getAndSet(null)?.bitmap?.recycle()
        worker.shutdownNow()
    }

    internal val isReleased: Boolean get() = released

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
        // v3.9.15 (#5): Pre-check image dimensions before allocating bitmap pixels to block image bombs.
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
        // v3.10.5 (#15): Reclaim orphaned .part download temps left by crashes/process kills once per loader.
        if (!staleCleaned) {
            staleCleaned = true
            cleanOrphanedPartFiles(dir)
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = File(dir, "$digest.png")
        if (file.isFile && file.length() in 1..MAX_BYTES) {
            file.setLastModified(System.currentTimeMillis())
            return file
        }
        if (file.isFile) file.delete()
        var currentUrl = url
        var redirects = 0
        var temp: File? = null
        while (true) {
            if (!isSafeRemoteUrl(currentUrl) || !resolvesToPublicAddresses(currentUrl)) return null
            // v3.10.5 (#15): Reject non-HTTPS connections and pin TLS socket endpoints to verified public IPs.
            val connection = (URL(currentUrl).openConnection() as? HttpsURLConnection) ?: return null
            try {
                connection.sslSocketFactory = PublicAddressSslSocketFactory()
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                // v3.9.15 (#5): Disable automatic redirects and validate every hop against SSRF & HTTPS policy.
                connection.instanceFollowRedirects = false
                val code = connection.responseCode
                if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                ) {
                    val location = connection.getHeaderField("Location") ?: return null
                    if (++redirects > MAX_REDIRECTS) return null
                    val nextUri = try { URI(currentUrl).resolve(location) } catch (_: Exception) { return null }
                    currentUrl = nextUri.toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK || connection.url.protocol != "https") return null
                if (connection.contentLengthLong > MAX_BYTES) return null
                temp = createTempDownloadFile(dir, digest)
                connection.inputStream.use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MAX_BYTES) return null
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (temp.renameTo(file)) {
                    temp = null
                    file.setLastModified(System.currentTimeMillis())
                    pruneLutCache(dir, keepFile = file)
                    return file
                }
                // 若另一并发下载刚刚完成落盘，复用已就绪文件
                return if (file.isFile && file.length() in 1..MAX_BYTES) file else null
            } finally {
                temp?.delete()
                connection.disconnect()
            }
        }
    }

    private fun decodeFile(file: File): Bitmap? {
        if (file.length() <= 0L || file.length() > MAX_BYTES) {
            file.delete()
            return null
        }
        // v3.9.15 (#5): Pre-check dimensions before allocating full Bitmap to prevent OOM image bombs.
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

    // v3.9.11 (#44): Synchronize publish() with release()/clearPending() so a racing worker never leaves
    // an unrecycled 1 MiB Bitmap stranded in `ready` after release or URL supersession.
    @Synchronized
    private fun publish(result: Result) {
        if (released || result.url != requested) {
            result.bitmap?.recycle()
            return
        }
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
        const val MAX_CACHE_FILES = 32
        const val MAX_CACHE_BYTES = 64L * 1024 * 1024
        const val TIMEOUT_MS = 10_000
        const val MAX_REDIRECTS = 3

        /** v3.10.5 (#15): Remove orphaned temporary download files left behind by interrupted runs. */
        internal fun cleanOrphanedPartFiles(dir: File) {
            dir.listFiles()?.forEach { child ->
                if (child.isFile && child.name.endsWith(".part")) {
                    child.delete()
                }
            }
        }

        /** v3.10.5 (#15): Evict oldest cached LUT files when total count or byte size exceeds bounds. */
        internal fun pruneLutCache(
            dir: File,
            keepFile: File? = null,
            maxFiles: Int = MAX_CACHE_FILES,
            maxBytes: Long = MAX_CACHE_BYTES,
        ) {
            val entries = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".png") } ?: return
            var totalBytes = entries.sumOf { it.length() }
            var count = entries.size
            if (count <= maxFiles && totalBytes <= maxBytes) return
            val keepPath = keepFile?.absolutePath
            for (candidate in entries.sortedBy { it.lastModified() }) {
                if (count <= maxFiles && totalBytes <= maxBytes) break
                if (keepPath != null && candidate.absolutePath == keepPath) continue
                val sz = candidate.length()
                if (candidate.delete()) {
                    count--
                    totalBytes = (totalBytes - sz).coerceAtLeast(0L)
                }
            }
        }

        /** 校验远程 LUT 地址：仅允许无凭据、非内网/回环域名的标准 HTTPS URL (#5/#29)。 */
        internal fun isSafeRemoteUrl(url: String): Boolean {
            if (url.length > 2048 || !url.startsWith("https://")) return false
            if (url.any { it.isWhitespace() || it.isISOControl() }) return false
            val uri = try { URI(url) } catch (_: Exception) { return false }
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.userInfo != null) return false
            val rawHost = uri.host ?: return false
            // v3.10.2 (#14): Strip trailing FQDN dots so "localhost." / "foo.local." / "metadata.google.internal." cannot bypass SSRF checks.
            val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]").trimEnd('.')
            if (host.isEmpty() || host.length > 255 || host.contains("..") || host.contains('%')) return false
            if (host == "localhost" || host.endsWith(".localhost") ||
                host.endsWith(".local") || host.endsWith(".internal") ||
                host == "metadata.google.internal"
            ) return false
            // v3.10.3 (#10) + v3.10.4 (#29): Strictly parse IPv4/IPv6 literals locally via InetAddress.getByAddress
            // with ZERO synchronous DNS fallback (rejecting malformed numeric hosts like 1.2.3.4.5 / 999.999.999.999).
            if (host.contains(':')) {
                val bytes = parseIpv6LiteralBytes(host) ?: return false
                val parsed = try { InetAddress.getByAddress(bytes) } catch (_: Exception) { return false }
                return isPublicAddress(parsed)
            }
            if (isNonCanonicalIpv4Literal(host) || isNumericDotHost(host)) {
                val bytes = parseCanonicalIpv4Bytes(host) ?: return false
                val parsed = try { InetAddress.getByAddress(bytes) } catch (_: Exception) { return false }
                return isPublicAddress(parsed)
            }
            return true
        }

        private fun isNumericDotHost(host: String): Boolean =
            host.isNotEmpty() && host.all { it in '0'..'9' || it == '.' }

        private fun parseCanonicalIpv4Bytes(host: String): ByteArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || (p.length > 1 && p[0] == '0')) return null
                if (!p.all { it in '0'..'9' }) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }

        private fun parseIpv6LiteralBytes(host: String): ByteArray? {
            if (host.isEmpty() || host.contains('%')) return null
            val doubleColonIdx = host.indexOf("::")
            if (doubleColonIdx >= 0 && host.indexOf("::", doubleColonIdx + 2) >= 0) return null
            val halves = if (doubleColonIdx >= 0) {
                listOf(host.substring(0, doubleColonIdx), host.substring(doubleColonIdx + 2))
            } else {
                listOf(host)
            }
            val leftGroups = mutableListOf<Int>()
            val rightGroups = mutableListOf<Int>()
            fun parseHalf(part: String, target: MutableList<Int>, allowIpv4Tail: Boolean): Boolean {
                if (part.isEmpty()) return true
                val tokens = part.split(':')
                for (idx in tokens.indices) {
                    val tok = tokens[idx]
                    if (tok.isEmpty()) return false
                    if (tok.contains('.')) {
                        if (!allowIpv4Tail || idx != tokens.lastIndex) return false
                        val v4 = parseCanonicalIpv4Bytes(tok) ?: return false
                        target.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                        target.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                    } else {
                        if (tok.length > 4 || !tok.all { it in '0'..'9' || it in 'a'..'f' }) return false
                        val v = tok.toIntOrNull(16) ?: return false
                        target.add(v)
                    }
                }
                return true
            }
            if (doubleColonIdx >= 0) {
                if (!parseHalf(halves[0], leftGroups, allowIpv4Tail = false)) return null
                if (!parseHalf(halves[1], rightGroups, allowIpv4Tail = true)) return null
                val missing = 8 - (leftGroups.size + rightGroups.size)
                if (missing < 1) return null
                val all = ArrayList<Int>(8)
                all.addAll(leftGroups)
                repeat(missing) { all.add(0) }
                all.addAll(rightGroups)
                val out = ByteArray(16)
                for (i in 0 until 8) {
                    out[i * 2] = ((all[i] ushr 8) and 0xFF).toByte()
                    out[i * 2 + 1] = (all[i] and 0xFF).toByte()
                }
                return out
            } else {
                if (!parseHalf(halves[0], leftGroups, allowIpv4Tail = true)) return null
                if (leftGroups.size != 8) return null
                val out = ByteArray(16)
                for (i in 0 until 8) {
                    out[i * 2] = ((leftGroups[i] ushr 8) and 0xFF).toByte()
                    out[i * 2 + 1] = (leftGroups[i] and 0xFF).toByte()
                }
                return out
            }
        }

        private fun isNonCanonicalIpv4Literal(host: String): Boolean {
            if (host.contains(':')) return false
            val parts = host.split('.')
            if (parts.isEmpty() || parts.size > 4) return false
            val allNumericLike = parts.all { part ->
                if (part.isEmpty()) return false
                if (part.startsWith("0x")) {
                    part.length > 2 && part.substring(2).all { it in '0'..'9' || it in 'a'..'f' }
                } else {
                    part.all { it in '0'..'9' }
                }
            }
            if (!allNumericLike) return false
            if (parts.size != 4) return true
            return parts.any { it.startsWith("0x") || (it.length > 1 && it[0] == '0') }
        }

        internal fun isPublicAddress(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress ||
                addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress
            ) return false
            val bytes = addr.address
            if (addr is Inet4Address && bytes.size == 4) {
                val a = bytes[0].toInt() and 0xFF
                val b = bytes[1].toInt() and 0xFF
                if (a == 0 || a == 10 || a == 127) return false
                if (a == 100 && b in 64..127) return false // CGNAT 100.64/10
                if (a == 169 && b == 254) return false     // Link-local
                if (a == 172 && b in 16..31) return false  // Private 172.16/12
                if (a == 192 && b == 168) return false     // Private 192.168/16
                if (a == 198 && (b == 18 || b == 19)) return false // Benchmark 198.18/15
                if (a >= 224) return false                 // Multicast / reserved
            } else if (addr is Inet6Address && bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                val b2 = bytes[2].toInt() and 0xFF
                val b3 = bytes[3].toInt() and 0xFF
                val b4 = bytes[4].toInt() and 0xFF
                val b5 = bytes[5].toInt() and 0xFF
                val b8 = bytes[8].toInt() and 0xFF
                val b9 = bytes[9].toInt() and 0xFF
                val b10 = bytes[10].toInt() and 0xFF
                val b11 = bytes[11].toInt() and 0xFF
                if ((b0 and 0xFE) == 0xFC) return false    // fc00::/7 ULA
                if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false // fe80::/10 link-local
                if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false // fec0::/10 site-local
                if (b0 == 0xFF) return false               // ff00::/8 multicast
                // v3.10.3 (#10): Block IPv6 embedded-IPv4 & transition prefixes (aligned with iOS v3.10.2 #19).
                val zeroPrefix12 = (0 until 12).all { bytes[it].toInt() == 0 }
                if (zeroPrefix12) return false             // ::/96 IPv4-compatible / loopback / unspecified
                val zeroPrefix10 = (0 until 10).all { bytes[it].toInt() == 0 }
                if (zeroPrefix10 && b10 == 0xFF && b11 == 0xFF) return false // ::ffff:0:0/96 IPv4-mapped
                val zeroPrefix8 = (0 until 8).all { bytes[it].toInt() == 0 }
                if (zeroPrefix8 && b8 == 0xFF && b9 == 0xFF && b10 == 0x00 && b11 == 0x00) return false // ::ffff:0:0:0/96 SIIT
                val zeroMid4To11 = (4 until 12).all { bytes[it].toInt() == 0 }
                if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && zeroMid4To11) return false // 64:ff9b::/96 NAT64 well-known
                if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) return false // 64:ff9b:1::/48 NAT64 local
                if (b0 == 0x20 && b1 == 0x02) return false // 2002::/16 6to4
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false // 2001::/32 Teredo
            }
            return true
        }

        private fun resolvesToPublicAddresses(url: String): Boolean = try {
            val host = URI(url).host?.removePrefix("[")?.removeSuffix("]") ?: return false
            val addrs = InetAddress.getAllByName(host)
            addrs.isNotEmpty() && addrs.all { isPublicAddress(it) }
        } catch (_: Exception) {
            false
        }

        /** 生成唯一临时文件名，避免多实例或重入下载竞争写同一 `.part` 文件导致截断损坏。 */
        internal fun createTempDownloadFile(dir: File, digest: String): File =
            File.createTempFile("$digest.", ".part", dir)
    }

    /** v3.10.5 (#15): Pin TLS sockets strictly to verified public IPs to defeat DNS rebinding TOCTOU. */
    internal class PublicAddressSslSocketFactory(
        private val delegate: SSLSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory(),
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        private fun verifyConnectedSocket(socket: Socket): Socket {
            val addr = socket.inetAddress
            if (addr == null || !isPublicAddress(addr)) {
                try { socket.close() } catch (_: Exception) {}
                throw IOException("Blocked non-public LUT address: ${addr?.hostAddress}")
            }
            return socket
        }

        private fun resolveAndConnectPublicSocket(
            host: String,
            port: Int,
            localHost: InetAddress? = null,
            localPort: Int = 0,
        ): Socket {
            val addrs = try { InetAddress.getAllByName(host) } catch (_: Exception) {
                throw IOException("Unable to resolve LUT host: $host")
            }
            if (addrs.isEmpty() || addrs.any { !isPublicAddress(it) }) {
                throw IOException("Blocked non-public LUT host: $host")
            }
            val raw = Socket()
            return try {
                if (localHost != null) {
                    raw.bind(InetSocketAddress(localHost, localPort))
                }
                raw.connect(InetSocketAddress(addrs[0], port), TIMEOUT_MS)
                delegate.createSocket(raw, host, port, true)
            } catch (t: Throwable) {
                try { raw.close() } catch (_: Exception) {}
                if (t is IOException) throw t else throw IOException(t)
            }
        }

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            val addr = s.inetAddress
            if (addr == null || !isPublicAddress(addr)) {
                try { s.close() } catch (_: Exception) {}
                throw IOException("Blocked non-public LUT address: ${addr?.hostAddress}")
            }
            return delegate.createSocket(s, host, port, autoClose)
        }

        override fun createSocket(host: String, port: Int): Socket =
            verifyConnectedSocket(resolveAndConnectPublicSocket(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            verifyConnectedSocket(resolveAndConnectPublicSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket {
            if (!isPublicAddress(host)) throw IOException("Blocked non-public LUT address: ${host.hostAddress}")
            return verifyConnectedSocket(delegate.createSocket(host, port))
        }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket {
            if (!isPublicAddress(address)) throw IOException("Blocked non-public LUT address: ${address.hostAddress}")
            return verifyConnectedSocket(delegate.createSocket(address, port, localAddress, localPort))
        }
    }
}
