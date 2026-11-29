package com.iceman.ice.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.iceman.ice.data.AppState
import com.iceman.ice.data.Imdb
import com.iceman.ice.data.Item
import com.iceman.ice.seerr.Seerr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

// Ratings the way Seerr shows them: Rotten Tomatoes critics (tomato) and audience (popcorn), IMDb and TMDB.
// IMDb comes from IMDb's own ratings file (Imdb). The rest come from the Plex item when the server has them,
// otherwise from Seerr, kept on the phone for a week. Settings pick which ones title pages show and which one goes
// on posters. Every badge opens that title's page (imdb.com links open the IMDb app when it's installed).

val RATING_KINDS = listOf("rt", "pop", "imdb", "tmdb")
val RATING_NAMES = mapOf("rt" to "Rotten Tomatoes (critics)", "pop" to "Rotten Tomatoes (audience)",
    "imdb" to "IMDb", "tmdb" to "TMDB")

fun ratingText(kind: String, v: Double): String = when (kind) {
    "rt" -> "🍅 ${Math.round(v)}%"
    "pop" -> "🍿 ${Math.round(v)}%"
    "imdb" -> "IMDb %.1f".format(v)
    else -> "TMDB ${Math.round(v * 10)}%"
}

private fun ratingColors(kind: String): Pair<Color, Color> = when (kind) {
    "rt" -> Color(0xFF3A1410) to Color.White
    "pop" -> Color(0xFF3A2A10) to Color.White
    "imdb" -> ImdbYellow to Color.Black
    else -> Color(0xFF0D253F) to Color(0xFF90CEA1)
}

/** Rotten Tomatoes + TMDB scores per title ("movie:603" / "tv:1399"), from Seerr, saved on the phone for a week. */
@OptIn(ExperimentalCoroutinesApi::class)
object RatingsStore {
    data class Scores(val t: Long, val rt: Double?, val pop: Double?, val tmdb: Double?, val imdb: Double?,
                      val imdbId: String?, val rtUrl: String?)

    private val _data = MutableStateFlow<Map<String, Scores>>(emptyMap())
    val data: StateFlow<Map<String, Scores>> = _data
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(3))
    @Volatile private var loaded = false
    @Volatile private var saveQueued = false
    private val file: File? get() = try { File(AppState.appContext.cacheDir, "ratings.json") } catch (_: Exception) { null }

    fun key(kind: String, id: Int) = "$kind:$id"

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val o = JSONObject(file?.takeIf { it.exists() }?.readText() ?: return)
            val m = HashMap<String, Scores>()
            for (k in o.keys()) {
                val e = o.optJSONObject(k) ?: continue
                fun d(n: String) = if (e.has(n) && !e.isNull(n)) e.optDouble(n).takeIf { !it.isNaN() } else null
                m[k] = Scores(e.optLong("t"), d("rt"), d("pop"), d("tmdb"), d("imdb"),
                    e.optString("imdbId").ifEmpty { null }, e.optString("rtUrl").ifEmpty { null })
            }
            _data.update { m + it }
        } catch (_: Exception) {}
    }

    fun get(kind: String?, id: Int?): Scores? {
        if (kind == null || id == null) return null
        load()
        val e = _data.value[key(kind, id)] ?: return null
        return if (System.currentTimeMillis() - e.t < 7 * 86400_000L) e else null
    }

    fun want(sr: Seerr?, kind: String?, id: Int?) {
        if (sr == null || kind == null || id == null || (kind != "movie" && kind != "tv") || get(kind, id) != null) return
        val k = key(kind, id)
        if (!pending.add(k)) return
        scope.launch {
            try { fetch(sr, kind, id) } catch (_: Exception) {} finally { pending.remove(k) }
        }
    }

    suspend fun fetch(sr: Seerr, kind: String, id: Int) {
        if (get(kind, id) != null) return
        val d = sr.json("/$kind/$id")
        fun num(o: JSONObject?, n: String) = o?.takeIf { it.has(n) && !it.isNull(n) }?.optDouble(n)?.takeIf { !it.isNaN() }
        val imdbId = d.optJSONObject("externalIds")?.optString("imdbId")?.ifEmpty { null } ?: d.optString("imdbId").ifEmpty { null }
        var rt: JSONObject? = null
        var imdb: Double? = null
        try {
            if (kind == "movie") {
                val c = sr.json("/movie/$id/ratingscombined")
                rt = c.optJSONObject("rt")
                imdb = num(c.optJSONObject("imdb"), "criticsScore")
            } else rt = sr.json("/tv/$id/ratings")
        } catch (_: Exception) {}
        val e = Scores(System.currentTimeMillis(), num(rt, "criticsScore"), num(rt, "audienceScore"),
            num(d, "voteAverage")?.takeIf { it > 0 }, imdb, imdbId, rt?.optString("url")?.ifEmpty { null })
        _data.update { it + (key(kind, id) to e) }
        queueSave()
    }

    private fun queueSave() {
        if (saveQueued) return
        saveQueued = true
        scope.launch {
            delay(3000)
            saveQueued = false
            val o = JSONObject()
            for ((k, e) in _data.value) o.put(k, JSONObject().put("t", e.t).put("rt", e.rt).put("pop", e.pop)
                .put("tmdb", e.tmdb).put("imdb", e.imdb).put("imdbId", e.imdbId ?: "").put("rtUrl", e.rtUrl ?: ""))
            try { file?.writeText(o.toString()) } catch (_: Exception) {}
        }
    }
}

/** Everything known about one title's scores, and where each badge goes. */
data class RatingSource(val kind: String?, val tmdbId: Int?, val imdbId: String?, val title: String = "",
                        val plex: Map<String, Double> = emptyMap()) {
    fun scores(): Map<String, Double> {
        val out = plex.toMutableMap()
        val e = RatingsStore.get(kind, tmdbId)
        if (out["imdb"] == null) (Imdb.rating(imdbId ?: e?.imdbId) ?: e?.imdb)?.let { out["imdb"] = it }
        if (out["rt"] == null) e?.rt?.let { out["rt"] = it }
        if (out["pop"] == null) e?.pop?.let { out["pop"] = it }
        if (out["tmdb"] == null) e?.tmdb?.let { out["tmdb"] = it }
        return out
    }

    fun url(k: String): String? {
        val e = RatingsStore.get(kind, tmdbId)
        val q = URLEncoder.encode(title, "UTF-8")
        return when (k) {
            "imdb" -> (imdbId ?: e?.imdbId)?.let { "https://www.imdb.com/title/$it/" } ?: "https://www.imdb.com/find/?q=$q"
            "rt", "pop" -> e?.rtUrl ?: "https://www.rottentomatoes.com/search?search=$q"
            else -> if (kind != null && tmdbId != null) "https://www.themoviedb.org/$kind/$tmdbId" else null
        }
    }

    companion object {
        /** A Plex movie or show (episodes: just their own IMDb score). */
        fun of(item: Item): RatingSource {
            val kind = when (item.type) { "movie" -> "movie"; "show" -> "tv"; else -> null }
            val p = HashMap<String, Double>()
            val arr = item.j.optJSONArray("Rating")
            if (arr != null) for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val v = r.optDouble("value").takeIf { !it.isNaN() } ?: continue
                val img = r.optString("image")
                if (img.startsWith("rottentomatoes://")) p[if (r.optString("type") == "critic") "rt" else "pop"] = Math.round(v * 10).toDouble()
                else if (img.startsWith("themoviedb://")) p["tmdb"] = v
            }
            fun f(n: String) = if (item.j.has(n) && !item.j.isNull(n)) item.j.optDouble(n).takeIf { !it.isNaN() } else null
            if (item.j.optString("ratingImage").startsWith("rottentomatoes://")) f("rating")?.let { p.putIfAbsent("rt", Math.round(it * 10).toDouble()) }
            if (item.j.optString("audienceRatingImage").startsWith("rottentomatoes://")) f("audienceRating")?.let { p.putIfAbsent("pop", Math.round(it * 10).toDouble()) }
            if (item.j.optString("audienceRatingImage").startsWith("themoviedb://")) f("audienceRating")?.let { p.putIfAbsent("tmdb", it) }
            item.imdbRating?.let { p["imdb"] = it }
            return RatingSource(kind, if (kind != null) item.tmdbId else null, item.imdbId, item.rawTitle ?: "", p)
        }
    }
}

@Composable
fun RatingBadge(kind: String, value: Double, size: Int = 11, modifier: Modifier = Modifier) {
    val (bg, fg) = ratingColors(kind)
    Text(ratingText(kind, value), color = fg, fontSize = size.sp, fontWeight = FontWeight.Black, maxLines = 1,
        modifier = modifier.background(bg, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
}

/** The badges Settings say to show, in Seerr's order; each opens its site. Fills in as Seerr answers. */
@Composable
fun RatingRow(src: RatingSource, size: Int = 12, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val sr = seerr()
    val data by RatingsStore.data.collectAsState()
    val ver by Imdb.version.collectAsState()
    val shown by AppState.ratingsShown.collectAsState()
    LaunchedEffect(src.kind, src.tmdbId) { RatingsStore.want(sr, src.kind, src.tmdbId) }
    val sc = key(data, ver) { src.scores() }
    val kinds = RATING_KINDS.filter { it in shown && sc[it] != null }
    if (kinds.isEmpty()) return
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        for (k in kinds) {
            RatingBadge(k, sc[k] ?: 0.0, size, Modifier.clickable {
                src.url(k)?.let { u -> try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Exception) {} }
            })
        }
    }
}

/** The poster badge: the one score picked in Settings. */
@Composable
fun PosterRating(src: RatingSource, size: Int = 10, modifier: Modifier = Modifier) {
    val sr = seerr()
    val data by RatingsStore.data.collectAsState()
    val ver by Imdb.version.collectAsState()
    val k by AppState.posterRating.collectAsState()
    if (k == "none") return
    val v = key(data, ver) { src.scores()[k] }
    if (v != null) RatingBadge(k, v, size, modifier)
    else if (k != "imdb") LaunchedEffect(src.kind, src.tmdbId) { RatingsStore.want(sr, src.kind, src.tmdbId) }
}

/** A person's IMDb page: their TMDB id (or name, through Seerr) → IMDb id; IMDb search if that fails. */
fun openPersonImdb(ctx: android.content.Context, sr: Seerr?, tmdbId: Int?, name: String) {
    CoroutineScope(Dispatchers.Main).launch {
        val imdbId = try {
            val pid = tmdbId ?: sr?.findPerson(name)
            if (sr != null && pid != null) sr.json("/person/$pid").optString("imdbId").ifEmpty { null } else null
        } catch (_: Exception) { null }
        val u = if (imdbId != null) "https://www.imdb.com/name/$imdbId/"
                else "https://www.imdb.com/find/?q=${URLEncoder.encode(name, "UTF-8")}&s=nm"
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } catch (_: Exception) {}
    }
}
