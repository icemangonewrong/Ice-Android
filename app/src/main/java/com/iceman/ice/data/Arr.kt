package com.iceman.ice.data

import android.content.Context
import com.iceman.ice.seerr.Seerr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// Replace a bad copy: Radarr (movies) and Sonarr (episodes), straight from Ice. Same steps as the Windows app:
//  1. find the movie / episode and the exact file Plex has (matched by file name);
//  2. find the download that file came from (the import of this file, then the grab with the same download id) —
//     if it can't be found, nothing is blocklisted, and the confirmation says so;
//  3. delete the file (first: with upgrades off nothing new is grabbed or imported while it's there);
//  4. mark that download failed (blocklist) and check the blocklist really has it;
//  5. search, or grab the release picked from the list.
// Addresses and API keys come from Seerr (its container name is swapped for Seerr's own host); Settings can override.

class ArrException(msg: String) : IOException(msg)

data class ArrServer(val kind: String, val name: String, val base: String, val key: String) {
    fun call(method: String, path: String, q: Map<String, String> = emptyMap(), body: JSONObject? = null,
             timeoutMs: Int = 20000): String {
        val qs = if (q.isEmpty()) "" else "?" + q.entries.joinToString("&") { "${it.key}=" + URLEncoder.encode(it.value, "UTF-8") }
        val c = try { URL("$base/api/v3$path$qs").openConnection() as HttpURLConnection } catch (e: Exception) {
            throw ArrException("Bad $name address.")
        }
        try {
            c.requestMethod = method
            c.connectTimeout = 5000
            c.readTimeout = timeoutMs
            c.setRequestProperty("X-Api-Key", key)
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = try { c.responseCode } catch (e: Exception) { throw ArrException("Can't reach $name at $base.") }
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 401) throw ArrException("$name didn't accept the API key.")
            if (code >= 400) {
                val msg = try {
                    if (text.trimStart().startsWith("[")) JSONArray(text).optJSONObject(0)?.optString("errorMessage") ?: ""
                    else JSONObject(text).optString("message")
                } catch (_: Exception) { "" }
                throw ArrException("$name said $code${if (msg.isNotEmpty()) ": $msg" else ""}.")
            }
            return text
        } finally {
            c.disconnect()
        }
    }

    fun arr(path: String, q: Map<String, String> = emptyMap(), timeoutMs: Int = 20000): List<JSONObject> {
        val t = call("GET", path, q, timeoutMs = timeoutMs).ifEmpty { "[]" }
        val a = JSONArray(t)
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }

    fun obj(path: String, q: Map<String, String> = emptyMap()): JSONObject = JSONObject(call("GET", path, q).ifEmpty { "{}" })
}

data class ArrTarget(
    val arr: ArrServer, val title: String, val fileId: Long, val fileName: String,
    val movieId: Long = 0, val seriesId: Long = 0, val episodeId: Long = 0, val season: Int = 0,
    val grab: JSONObject? = null, val grabCount: Int = 1, val note: String = "",
) {
    val release: String get() = grab?.optString("sourceTitle") ?: ""
}

data class ArrRelease(val raw: JSONObject, val title: String, val quality: String, val size: Long, val indexer: String,
                      val age: String, val blocked: Boolean, val same: Boolean, val notes: String)

object Arr {
    private var cache: Pair<Long, List<ArrServer>>? = null
    private val SKIP = listOf("upgrade", "existing file", "cutoff", "already meets", "already exists", "not wanted in profile")

    fun name(p: String?): String = (p ?: "").replace('\\', '/').substringAfterLast('/')
    private fun JSONObject.type(vararg names: String) = optString("eventType") in names
    private fun JSONObject.lng(k: String): Long = optLong(k, 0)

    fun forget() { cache = null }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ice", Context.MODE_PRIVATE)

    /** Settings first (if filled in), then whatever Seerr knows. Remembered for 10 minutes. */
    fun servers(ctx: Context, seerr: Seerr?): List<ArrServer> {
        cache?.let { if (System.currentTimeMillis() - it.first < 600_000 && it.second.isNotEmpty()) return it.second }
        val out = mutableListOf<ArrServer>()
        val p = prefs(ctx)
        for (kind in listOf("radarr", "sonarr")) {
            var u = (p.getString("${kind}Url", "") ?: "").trim().trimEnd('/')
            val k = (p.getString("${kind}Key", "") ?: "").trim()
            if (u.isNotEmpty() && k.isNotEmpty()) {
                if (!u.contains("://")) u = "http://$u"
                out += ArrServer(kind, kind.replaceFirstChar { it.uppercase() }, u, k)
            }
        }
        val have = out.map { it.kind }.toSet()
        if (seerr != null) {
            val seerrHost = try { URL(seerr.base).host } catch (_: Exception) { null }
            for (kind in listOf("radarr", "sonarr")) {
                if (kind in have) continue
                val rows = try { seerr.arrSettings(kind) } catch (e: Exception) {
                    android.util.Log.i("Ice", "Replace: couldn't read $kind settings from Seerr ($e)"); continue
                }
                for (i in 0 until rows.length()) {
                    val r = rows.optJSONObject(i) ?: continue
                    val key = r.optString("apiKey")
                    if (key.isEmpty()) continue
                    val port = r.optInt("port", 0).let { if (it == 0) (if (kind == "radarr") 7878 else 8989) else it }
                    val scheme = if (r.optBoolean("useSsl", false)) "https" else "http"
                    val path = r.optString("baseUrl").trim('/').let { if (it.isEmpty()) "" else "/$it" }
                    val nm = r.optString("name").ifEmpty { kind.replaceFirstChar { it.uppercase() } }
                    val hosts = listOfNotNull(seerrHost, r.optString("hostname").ifEmpty { null }).distinct()
                    val found = hosts.map { ArrServer(kind, nm, "$scheme://$it:$port$path", key) }.firstOrNull {
                        try { it.call("GET", "/system/status", timeoutMs = 6000); true } catch (_: Exception) { false }
                    }
                    if (found != null) out += found
                    else android.util.Log.i("Ice", "Replace: $nm (from Seerr) didn't answer at any address")
                }
            }
        }
        cache = System.currentTimeMillis() to out
        return out
    }

    private fun findGrab(history: List<JSONObject>, fileName: String, scene: String, episodeId: Long = 0): Triple<JSONObject?, Int, String> {
        val imports = history.filter { it.type("downloadFolderImported", "3") && (episodeId == 0L || it.lng("episodeId") == episodeId) }
        val imp = imports.firstOrNull { name(it.optJSONObject("data")?.optString("importedPath")).equals(fileName, true) }
        val grabs = history.filter { it.type("grabbed", "1") }
        fun count(g: List<JSONObject>) = g.map { it.lng("episodeId") }.toSet().size.coerceAtLeast(1)
        val dl = imp?.optString("downloadId") ?: ""
        if (imp != null && dl.isNotEmpty()) {
            val g = grabs.filter { it.optString("downloadId") == dl }
            return if (g.isNotEmpty()) Triple(g.first(), count(g), "")
            else Triple(null, 1, "Radarr/Sonarr has the import of this file but not the grab it came from.")
        }
        if (scene.isNotEmpty()) {
            val g = grabs.filter { it.optString("sourceTitle").equals(scene, true) }
            if (g.isNotEmpty()) return Triple(g.first(), count(g), "")
        }
        if (imp != null) return Triple(null, 1, "This file's download has no download id, so it can't be traced to a grab.")
        return Triple(null, 1, "There's no record of the download this file came from (added by hand?).")
    }

    suspend fun find(ctx: Context, item: Item, show: Item?, seerr: Seerr?): ArrTarget = withContext(Dispatchers.IO) {
        if (item.type != "movie" && item.type != "episode") throw ArrException("Only movies and episodes can be replaced.")
        val names = (listOf(item.fileName) + item.versions.map { it.file }).filter { it.isNotEmpty() }.distinct()
        if (names.isEmpty()) throw ArrException("Plex didn't say which file this is.")
        val low = names.map { it.lowercase() }.toSet()
        val kind = if (item.type == "movie") "radarr" else "sonarr"
        val arrs = servers(ctx, seerr).filter { it.kind == kind }
        val nice = kind.replaceFirstChar { it.uppercase() }
        if (arrs.isEmpty()) throw ArrException("No $nice found. Ice gets it from Seerr (set Seerr up in Settings), or fill in $nice under Settings → Replace copies.")
        if (item.type == "movie") {
            val tmdb = item.tmdbId ?: throw ArrException("Plex has no TMDB id for this movie, so Radarr can't be matched to it.")
            val hits = arrs.flatMap { a -> try { a.arr("/movie", mapOf("tmdbId" to "$tmdb")).map { a to it } } catch (_: Exception) { emptyList() } }
            if (hits.isEmpty()) throw ArrException("Radarr doesn't have this movie.")
            for ((a, m) in hits) {
                val f = m.optJSONObject("movieFile") ?: continue
                val fname = name(f.optString("relativePath").ifEmpty { f.optString("path") })
                if (fname.lowercase() !in low) continue
                val hist = a.arr("/history/movie", mapOf("movieId" to "${m.lng("id")}"))
                val (g, n, note) = findGrab(hist, fname, f.optString("sceneName"))
                return@withContext ArrTarget(a, "${m.optString("title")} (${m.optInt("year")})", f.lng("id"), fname,
                    movieId = m.lng("id"), grab = g, grabCount = n, note = note)
            }
            val other = hits.mapNotNull { it.second.optJSONObject("movieFile")?.let { f -> name(f.optString("relativePath")) } }.firstOrNull()
            if (other != null) throw ArrException("Radarr's file for this movie ($other) isn't one Plex has (${names.joinToString()}). Plex may not have caught up yet.")
            throw ArrException("Radarr has this movie but no file for it.")
        }
        val tvdb = show?.tvdbId ?: throw ArrException("Plex has no TVDB id for this show, so Sonarr can't be matched to it.")
        val season = item.parentIndex ?: 0
        val number = item.index ?: 0
        for (a in arrs) {
            val series = try { a.arr("/series", mapOf("tvdbId" to "$tvdb")) } catch (_: Exception) { continue }
            for (s in series) {
                val sid = s.lng("id")
                val ep = a.arr("/episode", mapOf("seriesId" to "$sid", "seasonNumber" to "$season"))
                    .firstOrNull { it.optInt("episodeNumber") == number } ?: continue
                if (ep.lng("episodeFileId") == 0L) continue
                val f = a.obj("/episodefile/${ep.lng("episodeFileId")}")
                val fname = name(f.optString("relativePath").ifEmpty { f.optString("path") })
                if (fname.lowercase() !in low) throw ArrException("Sonarr's file for this episode ($fname) isn't one Plex has (${names.joinToString()}). Plex may not have caught up yet.")
                val hist = a.arr("/history/series", mapOf("seriesId" to "$sid", "seasonNumber" to "$season"))
                var (g, n, note) = findGrab(hist, fname, f.optString("sceneName"), ep.lng("id"))
                if (g != null) {
                    val dl = g.optString("downloadId")
                    n = hist.filter { it.type("grabbed", "1") && it.optString("downloadId") == dl }.map { it.lng("episodeId") }.toSet().size.coerceAtLeast(1)
                }
                return@withContext ArrTarget(a, "%s S%02dE%02d".format(s.optString("title"), season, number), f.lng("id"), fname,
                    seriesId = sid, episodeId = ep.lng("id"), season = season, grab = g, grabCount = n, note = note)
            }
        }
        throw ArrException("Sonarr doesn't have a file for this episode.")
    }

    /** Searches the indexers now (can take a couple of minutes). Best first; blocklisted / current copy last. */
    suspend fun releases(t: ArrTarget): List<ArrRelease> = withContext(Dispatchers.IO) {
        val q = if (t.arr.kind == "radarr") mapOf("movieId" to "${t.movieId}") else mapOf("episodeId" to "${t.episodeId}")
        t.arr.arr("/release", q, timeoutMs = 240_000).map { r ->
            val rj = r.optJSONArray("rejections") ?: JSONArray()
            val rej = (0 until rj.length()).map { i -> rj.optJSONObject(i)?.optString("reason") ?: rj.optString(i) }
            val blocked = rej.any { it.contains("blocklist", true) }
            val title = r.optString("title")
            val same = t.release.isNotEmpty() && title.equals(t.release, true)
            val notes = mutableListOf<String>()
            if (same) notes += "the copy you have now" else if (blocked) notes += "blocklisted"
            notes += rej.filter { x -> !x.contains("blocklist", true) && SKIP.none { x.contains(it, true) } }
            val hours = if (r.has("ageHours")) r.optDouble("ageHours") else r.optDouble("age", 0.0) * 24
            val age = when { hours < 48 -> "${hours.toInt()} h"; hours < 24 * 365 -> "${(hours / 24).toInt()} d"; else -> "%.1f y".format(hours / 24 / 365) }
            val qn = r.optJSONObject("quality")?.optJSONObject("quality")?.optString("name") ?: ""
            ArrRelease(r, title, qn, r.optLong("size"), r.optString("indexer"), age, blocked, same, notes.joinToString("; ")) to
                Triple(blocked || same, r.optInt("qualityWeight"), r.optLong("size"))
        }.sortedWith(compareBy<Pair<ArrRelease, Triple<Boolean, Int, Long>>> { it.second.first }
            .thenByDescending { it.second.second }.thenByDescending { it.second.third }).map { it.first }
    }

    /** Delete the file, (grab the pick,) blocklist its download and check the blocklist, then search. */
    suspend fun replace(t: ArrTarget, pick: ArrRelease?): List<String> = withContext(Dispatchers.IO) {
        val a = t.arr
        val done = mutableListOf<String>()
        a.call("DELETE", (if (a.kind == "radarr") "/moviefile/" else "/episodefile/") + t.fileId)
        done += "Deleted ${t.fileName}"
        if (pick != null) {
            a.call("POST", "/release", body = JSONObject().put("guid", pick.raw.opt("guid")).put("indexerId", pick.raw.opt("indexerId")),
                timeoutMs = 60_000)
            done += "Grabbed ${pick.title}"
        }
        if (t.grab != null) {
            a.call("POST", "/history/failed/${t.grab.optLong("id")}")
            var ok = false
            repeat(10) { if (!ok) { delay(1000); if (onBlocklist(t)) ok = true } }
            if (!ok) throw ArrException("${a.name} was told to mark it failed, but \"${t.release}\" isn't on its blocklist. The file is already deleted; nothing new was searched for.")
            done += "Blocklisted ${t.release}"
        } else {
            done += "Not blocklisted: " + t.note.ifEmpty { "its download wasn't found" }
        }
        if (pick == null) {
            val cmd = if (a.kind == "radarr") JSONObject().put("name", "MoviesSearch").put("movieIds", JSONArray().put(t.movieId))
                      else JSONObject().put("name", "EpisodeSearch").put("episodeIds", JSONArray().put(t.episodeId))
            a.call("POST", "/command", body = cmd)
            done += "Searching for another copy"
        }
        android.util.Log.i("Ice", "Replace: done: " + done.joinToString("; "))
        done
    }

    private fun onBlocklist(t: ArrTarget): Boolean {
        val rows = try {
            t.arr.obj("/blocklist", mapOf("page" to "1", "pageSize" to "50", "sortKey" to "date", "sortDirection" to "descending"))
                .optJSONArray("records") ?: return false
        } catch (_: Exception) { return false }
        for (i in 0 until rows.length()) {
            val r = rows.optJSONObject(i) ?: continue
            if (!r.optString("sourceTitle").equals(t.release, true)) continue
            if (t.arr.kind == "radarr" && !r.isNull("movieId") && r.has("movieId") && r.lng("movieId") != t.movieId) continue
            if (t.arr.kind == "sonarr" && !r.isNull("seriesId") && r.has("seriesId") && r.lng("seriesId") != t.seriesId) continue
            return true
        }
        return false
    }

    /** "" (nothing yet), "Grabbed: …", or "Ready: …" once imported. */
    suspend fun status(t: ArrTarget, sinceMs: Long): String = withContext(Dispatchers.IO) {
        val a = t.arr
        try {
            val hist: List<JSONObject>
            if (a.kind == "radarr") {
                val f = a.obj("/movie/${t.movieId}").optJSONObject("movieFile")
                if (f != null && f.lng("id") != 0L && f.lng("id") != t.fileId) return@withContext "Ready: " + name(f.optString("relativePath"))
                hist = a.arr("/history/movie", mapOf("movieId" to "${t.movieId}", "eventType" to "1"))
            } else {
                val fid = a.obj("/episode/${t.episodeId}").lng("episodeFileId")
                if (fid != 0L && fid != t.fileId) return@withContext "Ready: " + name(a.obj("/episodefile/$fid").optString("relativePath"))
                hist = a.arr("/history/series", mapOf("seriesId" to "${t.seriesId}", "seasonNumber" to "${t.season}"))
                    .filter { it.lng("episodeId") == t.episodeId }
            }
            for (h in hist) {
                if (!h.type("grabbed", "1")) continue
                val ms = isoMs(h.optString("date")) ?: continue
                if (ms >= sinceMs - 5000) return@withContext "Grabbed: " + h.optString("sourceTitle")
            }
            ""
        } catch (_: Exception) { "" }
    }

    private fun isoMs(s: String): Long? = try {
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.parse(s.take(19))?.time
    } catch (_: Exception) { null }

    fun sizeText(n: Long) = if (n >= 1_000_000_000) "%.1f GB".format(n / 1e9) else "%.0f MB".format(n / 1e6)

    /** Once the new copy is in: wait for Plex to list it, then remove the deleted copy's version from Plex (only that
     *  exact file name, only if its file is confirmed gone and another version is there). */
    suspend fun tidyPlex(client: PlexClient, key: String, goneName: String): String {
        client.refreshItem(key)
        repeat(18) {
            delay(10_000)
            val it2 = try { client.metadata(key, checkFiles = true) } catch (_: Exception) { null } ?: return@repeat
            val vs = it2.versions
            if (vs.none { v -> v.exists != false && v.file != goneName }) return@repeat
            for (v in vs.filter { v -> v.file == goneName && v.exists == false }) {
                try { client.deleteVersion(key, v.mediaId) } catch (e: Exception) {
                    return "Plex has the new copy, but removing the old one failed (${e.message}). It goes at 1 AM."
                }
            }
            return "Plex has the new copy. Ready to play."
        }
        return "Plex hasn't listed the new copy yet. It should show up within a few minutes."
    }
}
