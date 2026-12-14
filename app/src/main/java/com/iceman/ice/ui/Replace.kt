package com.iceman.ice.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.iceman.ice.data.AppState
import com.iceman.ice.data.Arr
import com.iceman.ice.data.ArrRelease
import com.iceman.ice.data.ArrTarget
import com.iceman.ice.data.Item
import com.iceman.ice.player.Playback
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** "Replace this copy…": deletes a bad copy, blocklists it in Radarr/Sonarr and gets another (search, or one you pick).
 *  Nothing happens until you confirm; it first shows exactly which file goes and which download gets blocklisted (or that
 *  it can't be traced, so nothing will be). */
@Composable
fun ReplaceDialog(item: Item, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val sr = seerr()
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf("loading") }      // loading, failed, plan, searching, picking, working, done
    var message by remember { mutableStateOf("Looking it up in Radarr / Sonarr…") }
    var target by remember { mutableStateOf<ArrTarget?>(null) }
    var releases by remember { mutableStateOf<List<ArrRelease>>(emptyList()) }
    var confirm by remember { mutableStateOf(false) }
    var pick by remember { mutableStateOf<ArrRelease?>(null) }
    var steps by remember { mutableStateOf<List<String>>(emptyList()) }
    var state by remember { mutableStateOf("") }
    var stopped by remember { mutableStateOf<String?>(null) }
    var ready by remember { mutableStateOf(false) }

    LaunchedEffect(item.key) {
        try {
            val show = if (item.isEpisode) item.showKey?.let { try { AppState.client.metadata(it) } catch (_: Exception) { null } } else null
            target = Arr.find(ctx, item, show, sr)
            stage = "plan"
        } catch (e: Exception) {
            message = e.message ?: "Couldn't look it up."
            stage = "failed"
        }
    }

    fun run() {
        val t = target ?: return
        stage = "working"
        val started = System.currentTimeMillis()
        scope.launch {
            try {
                steps = Arr.replace(t, pick)
                state = "Waiting for a copy to be grabbed…"
                stage = "done"
                while (System.currentTimeMillis() - started < 20 * 60_000) {
                    delay(10_000)
                    val st = Arr.status(t, started)
                    if (st.startsWith("Ready")) {
                        state = "$st\nTidying up Plex…"
                        state = st + "\n" + Arr.tidyPlex(AppState.client, item.key, t.fileName)
                        ready = true
                        return@launch
                    }
                    if (st.startsWith("Grabbed")) state = "$st\nWaiting for it to be imported…"
                }
                state = "No new copy after 20 minutes. Check Radarr/Sonarr (it may have found nothing)."
            } catch (e: Exception) {
                stopped = e.message
                stage = "done"
            }
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.widthIn(max = 640.dp).padding(16.dp).clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF1D1D23)).padding(20.dp)) {
            Text("Replace this copy" + (target?.let { " · ${it.title}" } ?: ""), fontWeight = FontWeight.Bold,
                fontSize = 18.sp, color = Color.White)
            Spacer(Modifier.padding(top = 10.dp))
            val accent = LocalAccent.current
            when (stage) {
                "loading", "searching", "working" -> Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Spinner(28.dp); Spacer(Modifier.width(12.dp))
                    Text(if (stage == "working") "Working…" else message, color = Muted)
                }
                "failed" -> Text(message, color = Color.White)
                "plan" -> target?.let { t ->
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${t.arr.name} has this file:", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
                        Text(t.fileName, color = Color.White, fontSize = 14.sp)
                        if (t.grab != null) {
                            Text("It came from this download, which will be blocklisted so it's never grabbed again:",
                                fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
                            Text(t.release, color = Color.White, fontSize = 14.sp)
                            if (t.grabCount > 1) Text("That download was a pack of ${t.grabCount} episodes. Only this episode's file is deleted; the others stay. The pack won't be used again.",
                                color = Muted, fontSize = 13.sp)
                        } else {
                            Text("Can't blocklist it: ${t.note} Ice can still delete it and get another copy, but the same one could come back.",
                                color = accent, fontSize = 13.sp)
                        }
                        Text("Then Ice gets another copy: search automatically (best copy that isn't blocklisted), or pick one from what the indexers have.",
                            color = Muted, fontSize = 13.sp)
                    }
                }
                "picking" -> {
                    Text("Tap a copy to use it. Greyed out: blocklisted, or the copy you have now.", color = Muted, fontSize = 13.sp)
                    LazyColumn(Modifier.heightIn(max = 420.dp).padding(top = 6.dp)) {
                        items(releases) { r ->
                            val bad = r.blocked || r.same
                            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).alpha(if (bad) 0.4f else 1f)
                                .clickable(enabled = !bad) { pick = r; confirm = true }.padding(vertical = 8.dp, horizontal = 6.dp)) {
                                Text(r.title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(listOf(r.quality, Arr.sizeText(r.size), r.indexer, r.age).filter { it.isNotEmpty() }.joinToString(" · "),
                                    color = Muted, fontSize = 12.sp)
                                if (r.notes.isNotEmpty()) Text(r.notes, color = accent, fontSize = 12.sp)
                            }
                        }
                    }
                }
                "done" -> Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    stopped?.let { Text("Stopped: $it", color = accent) }
                    if (steps.isNotEmpty()) {
                        Text("Done:", fontWeight = FontWeight.Bold, color = Color.White)
                        steps.forEach { Text("• $it", color = Color.White, fontSize = 14.sp) }
                    }
                    if (state.isNotEmpty()) Row(verticalAlignment = androidx.compose.ui.Alignment.Top) {
                        if (!ready && stopped == null) { Spinner(16.dp); Spacer(Modifier.width(8.dp)) }
                        Text(state, color = Color.White, fontSize = 14.sp)
                    }
                    if (stopped == null && !ready) Text("You can close this; Radarr/Sonarr carry on without it.", color = Muted, fontSize = 12.sp)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
                val orange = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black)
                when (stage) {
                    "plan" -> {
                        OutlinedButton(onClick = {
                            val t = target ?: return@OutlinedButton
                            stage = "searching"; message = "Searching the indexers… (this can take a couple of minutes)"
                            scope.launch {
                                try {
                                    releases = Arr.releases(t)
                                    if (releases.isEmpty()) { message = "The indexers had no copies of this."; stage = "failed" } else stage = "picking"
                                } catch (e: Exception) { message = "Search failed: ${e.message}"; stage = "failed" }
                            }
                        }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Pick a copy…", color = Color.White) }
                        Button(onClick = { pick = null; confirm = true }, colors = orange) { Text("Replace") }
                    }
                    "picking" -> OutlinedButton(onClick = { stage = "plan" }) { Text("Back", color = Color.White) }
                    "done" -> if (ready) Button(onClick = { onDismiss(); Playback.play(item) }, colors = orange) { Text("Play") }
                }
                OutlinedButton(onClick = onDismiss) { Text(if (stage == "done" || stage == "failed") "Close" else "Cancel", color = Color.White) }
            }
        }
    }

    if (confirm) {
        val t = target
        AlertDialog(
            onDismissRequest = { confirm = false; pick = null },
            title = { Text("Are you sure?") },
            text = {
                Text(listOf("Delete: ${t?.fileName}",
                    if (t?.grab != null) "Blocklist: ${t.release}" else "Blocklist: nothing (its download can't be traced)",
                    pick?.let { "Then grab: ${it.title}" } ?: "Then: search for another copy").joinToString("\n") +
                    "\n\nThe file is deleted right away. This can't be undone.")
            },
            confirmButton = { TextButton(onClick = { confirm = false; run() }) { Text("Replace") } },
            dismissButton = { TextButton(onClick = { confirm = false; pick = null }) { Text("Cancel") } },
        )
    }
}

/** "Replace copy…" button for the movie/episode page. */
@Composable
fun ReplaceButton(item: Item) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text("Replace copy…", maxLines = 1, color = Color.White)
    }
    if (open) ReplaceDialog(item) { open = false }
}
