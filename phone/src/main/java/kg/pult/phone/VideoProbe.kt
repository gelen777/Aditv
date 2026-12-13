package kg.pult.phone

import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks found video links before offering them: removes ads and broken links,
 * finds quality, duration and size, and for HLS lists every available quality.
 */
object VideoProbe {

    /** One playable choice for the list. */
    data class Option(
        val url: String,
        val kind: String,          // "HLS" | "MP4" | "DASH" | "YouTube"
        val height: Int,           // 720 for 720p, 0 if unknown
        val durationSec: Int,      // 0 if unknown
        val sizeBytes: Long,       // 0 if unknown (estimated for HLS)
        val host: String,
        val referer: String?,
        val origin: String?
    ) {
        fun title(): String {
            val parts = ArrayList<String>()
            parts.add(if (height > 0) "${height}p" else "Видео")
            if (durationSec > 0) parts.add(humanTime(durationSec * 1000L))
            if (sizeBytes > 0) parts.add((if (kind == "HLS" || kind == "DASH") "≈ " else "") + humanSize(sizeBytes))
            return parts.joinToString(" · ")
        }

        fun subtitle(): String {
            val k = when (kind) {
                "HLS" -> "потоковое видео"
                "MP4" -> "файл MP4"
                "DASH" -> "поток DASH"
                else -> kind
            }
            return "$k · $host"
        }
    }

    /** Ad / tracking addresses that are never the film. */
    private val AD = Regex(
        "(vast|vpaid|moviead|adfox|adriver|doubleclick|googlesyndication|imasdk|/ads?/|adserver|advert|" +
            "logger\\.|metrika|analytics|tracker|pixel|/promo|preroll|/banner|yandex\\.ru/ads|betting|casino)",
        RegexOption.IGNORE_CASE
    )

    /** Is this request worth checking at all (by its path, not by its query string)? */
    fun looksLikeVideo(u: String): Boolean {
        if (u.contains("youtube.com/watch")) return true
        if (AD.containsMatchIn(u)) return false
        val path = u.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".js") || path.endsWith(".xml") || path.endsWith(".json") || path.endsWith(".ts") || path.endsWith(".m4s")) return false
        return path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".mpd") || path.endsWith(".mkv") ||
            path.endsWith(".webm") || path.endsWith(".m4v") || path.endsWith(".mov") || path.endsWith(".avi")
    }

    private fun open(url: String, headers: Map<String, String>, method: String = "GET"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.instanceFollowRedirects = true
        c.connectTimeout = 7000
        c.readTimeout = 10000
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        return c
    }

    private fun text(url: String, headers: Map<String, String>): Pair<String, String>? {
        val c = open(url, headers)
        return try {
            if (c.responseCode !in 200..299) return null
            val t = c.inputStream.bufferedReader().use { r ->
                val sb = StringBuilder()
                val buf = CharArray(8192)
                while (sb.length < 2_000_000) { val n = r.read(buf); if (n < 0) break; sb.append(buf, 0, n) }
                sb.toString()
            }
            t to c.url.toString()
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    private fun hlsDuration(playlist: String): Int =
        Regex("#EXTINF:([0-9.]+)").findAll(playlist).sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }.toInt()

    private fun heightFromUrl(u: String): Int =
        Regex("(?<![0-9])(2160|1440|1080|720|576|480|360|240)(p|\\.mp4|/|_|\\b)").find(u)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Checks one found link and turns it into 0…N options (one per quality). */
    fun probe(url: String, referer: String?, origin: String?, headers: Map<String, String>): List<Option> {
        val host = try { URL(url).host } catch (e: Exception) { "" }
        if (url.contains("youtube.com/watch")) return listOf(Option(url, "YouTube", 0, 0, 0, "YouTube", referer, origin))
        val path = url.substringBefore('?').lowercase()
        return try {
            when {
                path.endsWith(".m3u8") -> probeHls(url, referer, origin, headers, host)
                path.endsWith(".mpd") -> {
                    val (t, _) = text(url, headers) ?: return emptyList()
                    if (!t.contains("<MPD", true)) return emptyList()
                    val d = Regex("mediaPresentationDuration=\"PT(?:(\\d+)H)?(?:(\\d+)M)?(?:([0-9.]+)S)?\"").find(t)
                    val sec = if (d == null) 0 else
                        (d.groupValues[1].toIntOrNull() ?: 0) * 3600 + (d.groupValues[2].toIntOrNull() ?: 0) * 60 +
                            (d.groupValues[3].toDoubleOrNull() ?: 0.0).toInt()
                    val h = Regex("height=\"(\\d+)\"").findAll(t).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
                    listOf(Option(url, "DASH", h, sec, 0, host, referer, origin))
                }
                else -> {
                    val c = open(url, headers + ("Range" to "bytes=0-0"))
                    try {
                        if (c.responseCode !in 200..299) return emptyList()
                        val type = c.contentType.orEmpty()
                        if (type.contains("text", true) || type.contains("json", true) || type.contains("xml", true)) return emptyList()
                        val total = c.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
                            ?: c.contentLengthLong.takeIf { it > 1 } ?: 0L
                        if (total in 1L..3_000_000L) return emptyList() // tiny file = ad / preview
                        listOf(Option(url, "MP4", heightFromUrl(url), 0, total, host, referer, origin))
                    } finally {
                        c.disconnect()
                    }
                }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun probeHls(url: String, referer: String?, origin: String?, headers: Map<String, String>, host: String): List<Option> {
        val (t, finalUrl) = text(url, headers) ?: return emptyList()
        if (!t.trimStart().startsWith("#EXTM3U")) return emptyList()
        if (t.contains("#EXT-X-STREAM-INF")) {
            // Master playlist: every quality is a separate choice.
            val lines = t.lines()
            val out = ArrayList<Option>()
            var duration = -1
            for (i in lines.indices) {
                val l = lines[i]
                if (!l.startsWith("#EXT-X-STREAM-INF")) continue
                val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                val abs = URL(URL(finalUrl), uri).toString()
                val h = Regex("RESOLUTION=\\d+x(\\d+)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: heightFromUrl(abs)
                val bw = Regex("(?<!AVERAGE-)BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                if (duration < 0) duration = text(abs, headers)?.first?.let { hlsDuration(it) } ?: 0
                out.add(Option(abs, "HLS", h, duration, if (bw > 0 && duration > 0) bw / 8 * duration else 0, host, referer, origin))
            }
            return out.distinctBy { it.height to it.sizeBytes }
        }
        val dur = hlsDuration(t)
        if (dur in 1..45) return emptyList() // ad / preview
        // Estimate size from the first segment.
        var size = 0L
        val seg = t.lines().firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
        val segDur = Regex("#EXTINF:([0-9.]+)").find(t)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        if (seg != null && segDur > 0) {
            try {
                val c = open(URL(URL(finalUrl), seg).toString(), headers, "HEAD")
                val len = c.contentLengthLong
                c.disconnect()
                if (len > 0) size = (len / segDur * dur).toLong()
            } catch (_: Exception) {
            }
        }
        val single = Option(url, "HLS", heightFromUrl(url), dur, size, host, referer, origin)
        // Kodik-style links (…/360.mp4:hls:manifest.m3u8): other qualities live next to it.
        val m = Regex("/(\\d{3,4})\\.mp4:hls:manifest\\.m3u8").find(url) ?: return listOf(single)
        val out = arrayListOf(single)
        for (q in listOf(1080, 720, 480, 360)) {
            if (q.toString() == m.groupValues[1]) continue
            val alt = url.replaceRange(m.range, "/$q.mp4:hls:manifest.m3u8")
            val tt = text(alt, headers)?.first ?: continue
            if (!tt.trimStart().startsWith("#EXTM3U")) continue
            out.add(Option(alt, "HLS", q, hlsDuration(tt), if (size > 0 && single.height > 0) size * q / single.height else 0, host, referer, origin))
        }
        return out
    }

    /** Best first: real films (long) before short clips, higher quality first. */
    fun sort(list: List<Option>): List<Option> =
        list.distinctBy { it.url }.sortedWith(
            compareByDescending<Option> { it.kind == "YouTube" || it.durationSec >= 600 || it.sizeBytes >= 150_000_000 }
                .thenByDescending { it.height }
                .thenByDescending { it.durationSec }
        )
}
