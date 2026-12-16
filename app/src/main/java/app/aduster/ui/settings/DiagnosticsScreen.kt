package app.aduster.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.aduster.core.Upstreams
import app.aduster.https.HttpsConfig
import app.aduster.ui.BackBar
import app.aduster.ui.MainViewModel
import app.aduster.ui.Stats
import app.aduster.ui.clock
import app.aduster.ui.common.AdSheet
import app.aduster.ui.common.Chevron
import app.aduster.ui.common.Group
import app.aduster.ui.common.InfoBanner
import app.aduster.ui.common.ListRow
import app.aduster.ui.common.ScreenNote
import app.aduster.ui.common.SectionHeading
import app.aduster.ui.common.ValueRow
import app.aduster.ui.common.ValueText
import app.aduster.ui.endTime
import app.aduster.ui.filters.filterAgainText
import app.aduster.ui.fmt
import app.aduster.ui.home.httpsProblem
import app.aduster.ui.micros
import app.aduster.ui.theme.AdIcons
import app.aduster.ui.theme.LocalPalette
import app.aduster.vpn.ProcessExits
import app.aduster.vpn.Reports
import app.aduster.vpn.Timeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Display strings for Diagnostics' protection, page filtering, uptime, and counter rows. */
internal object DiagnosticsStates {
    fun protection(stats: Stats?, paused: Boolean): String = when {
        stats == null -> "…"
        !stats.running -> "Stopped"
        paused -> "Paused"
        else -> "Running"
    }

    fun today(stats: Stats?, pages: Boolean): List<Pair<String, Long>> = buildList {
        add("DNS lookups" to (stats?.dnsQueries ?: 0))
        add("DNS lookups blocked" to (stats?.dnsBlocked ?: 0))
        if (pages) add("Blocked in browsers" to (stats?.blockedInBrowsers ?: 0))
    }

    fun pages(available: Boolean, pagesRunning: Boolean, httpsOn: Boolean, stats: Stats?): String = when {
        !available -> "Not in this build"
        pagesRunning -> "Running"
        httpsOn && stats != null && stats.running -> httpsProblem(stats.httpsState)
        else -> "Off"
    }

    fun uptimeText(loaded: Boolean, running: Boolean, seconds: Long): String = when {
        !loaded -> "…"
        !running -> "–"
        else -> uptime(seconds)
    }

    fun countText(loaded: Boolean, value: Long): String = if (!loaded) "…" else fmt(value)
}

@Composable
fun DiagnosticsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val p = LocalPalette.current
    val stats by vm.stats.collectAsStateWithLifecycle()
    val s by vm.settings.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var d by remember { mutableStateOf<JsonObject?>(null) }
    var exits by remember { mutableStateOf<List<ProcessExits.Exit>>(emptyList()) }
    var timeline by remember { mutableStateOf<List<Timeline.Entry>>(emptyList()) }
    var showActivity by rememberSaveable { mutableStateOf(false) }
    var showStops by rememberSaveable { mutableStateOf(false) }
    var deleteSheet by rememberSaveable { mutableStateOf(false) }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            exits = withContext(Dispatchers.IO) { vm.processExits() }
            var n = 0
            while (true) {
                d = withContext(Dispatchers.IO) { vm.diagnostics() }
                if (n++ % 5 == 0) timeline = withContext(Dispatchers.IO) { vm.timeline() }
                delay(2000)
            }
        }
    }
    val loaded = d != null
    fun n(k: String) = d?.get(k)?.jsonPrimitive?.longOrNull ?: 0L
    fun list(k: String) = (d?.get(k) as? JsonArray)?.joinToString(", ") { it.jsonPrimitive.content }.orEmpty()
    val px = d?.get("proxy") as? JsonObject
    val pagesRunning = px?.get("running")?.jsonPrimitive?.content == "true"

    val protState = DiagnosticsStates.protection(stats, s.isPaused())
    val bannerTitle = when (protState) {
        "Running" -> "Protection running"
        "Paused" -> "Protection paused"
        "Stopped" -> "Protection off"
        else -> "Checking status…"
    }
    val net = d?.get("network")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
    val uptimeStr = DiagnosticsStates.uptimeText(loaded && stats != null, stats?.running == true, n("uptime_s"))
    val bannerDetail = diagnosticsBannerDetail(stats?.running == true, uptimeStr, net)

    LazyColumn(Modifier.fillMaxSize()) {
        item(key = "header") {
            Column {
                BackBar("Diagnostics", onBack)
                Spacer(Modifier.height(10.dp))
                InfoBanner(
                    icon = AdIcons.Pulse,
                    title = bannerTitle,
                    detail = bannerDetail,
                    iconTint = if (protState == "Running") p.accent else if (protState == "Paused") p.warn else p.muted,
                )
            }
        }

        item(key = "connection") {
            Column {
                SectionHeading("Connection")
                val strict = d?.get("private_dns_strict")?.jsonPrimitive?.content == "true"
                val lockdown = d?.get("lockdown")?.jsonPrimitive?.content == "true"
                val servers = list("system_servers")
                Group {
                    row { ValueRow("DNS server", if (!loaded) "…" else upstreamLabel(d?.get("upstream")?.jsonPrimitive?.content)) }
                    if (net != null) {
                        val domains = list("search_domains")
                        if (domains.isNotEmpty()) {
                            row { ListRow("Network", domains) { ValueText(net) } }
                        } else {
                            row { ValueRow("Network", net) }
                        }
                    }
                    if (servers.isNotEmpty()) {
                        row { ListRow("Network DNS", detail = servers) }
                    }
                    row { ValueRow("Median response", if (stats == null) "…" else micros(stats?.upstreamP50 ?: 0)) }
                    row { ValueRow("DNS errors", DiagnosticsStates.countText(loaded, n("upstream_errors"))) }
                    if (loaded && strict) {
                        row { ValueRow("Private DNS (strict)", "On", valueColor = p.warn) }
                    }
                    if (loaded && lockdown) {
                        row { ValueRow("VPN lockdown", "On", valueColor = p.warn) }
                    }
                }
            }
        }

        item(key = "today") {
            Column {
                SectionHeading("Today")
                val pageState = if (d == null) "…" else DiagnosticsStates.pages(HttpsConfig.available, pagesRunning, s.httpsFiltering, stats)
                Group {
                    for ((label, count) in DiagnosticsStates.today(stats, HttpsConfig.available)) {
                        row { ValueRow(label, fmt(count)) }
                    }
                    row {
                        ValueRow(
                            "Page filtering",
                            pageState,
                            valueColor = if (pageState in listOf("…", "Running", "Off", "Not in this build")) p.muted else p.warn,
                        )
                    }
                    px?.get("error")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() && HttpsConfig.available }?.let {
                        row { ListRow("Last error", it) }
                    }
                }
            }
        }

        val notNow = (px?.get("not_filtered_now") as? JsonArray).orEmpty()
        if (pagesRunning && notNow.isNotEmpty()) item(key = "notnow") {
            Column {
                SectionHeading("Not filtered now")
                Group {
                    notNow.forEach { e ->
                        val o = e as? JsonObject ?: return@forEach
                        val host = o["host"]?.jsonPrimitive?.content.orEmpty()
                        val left = o["remaining_s"]?.jsonPrimitive?.longOrNull ?: 0L
                        val until = endTime(System.currentTimeMillis() + left * 1000)
                        val why = when (o["reason"]?.jsonPrimitive?.content) {
                            "bot_check" -> "Bot check until $until"
                            "media" -> "Media stream until $until"
                            "opened_anyway" -> "Opened anyway until $until"
                            "paused_by_you" -> "Paused until $until"
                            else -> "Until $until"
                        }
                        val bot = o["reason"]?.jsonPrimitive?.content in setOf("bot_check", "paused_by_you")
                        row {
                            ListRow(host, why, onClick = if (bot) ({
                                scope.launch {
                                    val ok = vm.unbypass(host)
                                    Toast.makeText(ctx, filterAgainText(ok), Toast.LENGTH_SHORT).show()
                                    d = withContext(Dispatchers.IO) { vm.diagnostics() }
                                }
                            }) else null) { if (bot) ValueText("Filter again", p.accent) }
                        }
                    }
                }
            }
        }

        val retreats = (px?.get("retreats") as? JsonArray).orEmpty()
        if (retreats.isNotEmpty()) item(key = "retreats") {
            Column {
                SectionHeading(RETREATS_HEADING)
                Group {
                    retreats.forEach { e ->
                        val o = e as? JsonObject ?: return@forEach
                        val left = o["remaining_s"]?.jsonPrimitive?.longOrNull ?: 0L
                        val what = retreatName(o["mechanism"]?.jsonPrimitive?.content.orEmpty())
                        row { ListRow(o["host"]?.jsonPrimitive?.content.orEmpty(), "$what until ${endTime(System.currentTimeMillis() + left * 1000)}") }
                    }
                }
            }
        }

        item(key = "history") {
            Column {
                val lines = timelineLines(timeline).take(12)
                val exitItems = exitLines(exits)
                SectionHeading("History")
                Group {
                    row {
                        ListRow("Activity", onClick = { showActivity = !showActivity }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ValueText(if (lines.isEmpty()) "None" else fmt(lines.size))
                                Spacer(Modifier.width(4.dp))
                                Chevron(turned = showActivity)
                            }
                        }
                    }
                    if (showActivity) {
                        if (lines.isEmpty()) {
                            row { ListRow("No events yet", titleColor = p.muted) }
                        } else {
                            lines.forEach { (title, detail, warn) ->
                                row { ListRow(title, detail, titleColor = if (warn) p.warn else p.text) }
                            }
                        }
                    }
                    row {
                        ListRow("Recent stops", onClick = { showStops = !showStops }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ValueText(if (exitItems.isEmpty()) "None" else fmt(exitItems.size))
                                Spacer(Modifier.width(4.dp))
                                Chevron(turned = showStops)
                            }
                        }
                    }
                    if (showStops) {
                        if (exitItems.isEmpty()) {
                            row { ListRow("No stops recorded", titleColor = p.muted) }
                        } else {
                            exitItems.forEach { (title, detail, notable) ->
                                row { ListRow(title, detail, titleColor = if (notable) p.warn else p.text) }
                            }
                        }
                    }
                }
            }
        }

        item(key = "report") {
            Column {
                SectionHeading("Report")
                // One note for both: what a report holds and where it goes.
                ScreenNote("Reports include visited domains and are saved to Downloads", Modifier.padding(top = 0.dp))
                Group {
                    row {
                        ListRow(
                            "Export report",
                            onClick = {
                                scope.launch {
                                    val name = withContext(Dispatchers.IO) { vm.saveReport() }
                                    Toast.makeText(ctx, if (name != null) "Saved Downloads/$name" else "Could not save report", Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                    row {
                        ListRow(
                            "Share report",
                            onClick = {
                                scope.launch {
                                    val share = withContext(Dispatchers.IO) { vm.saveReport()?.let { Reports.shareIntent(ctx, it) } }
                                    if (share == null) {
                                        Toast.makeText(ctx, "Could not save report", Toast.LENGTH_SHORT).show()
                                    } else {
                                        runCatching { ctx.startActivity(share) }
                                            .onFailure { Toast.makeText(ctx, "No app to share with. The report is in Downloads.", Toast.LENGTH_LONG).show() }
                                    }
                                }
                            },
                        )
                    }
                    row { ListRow("Delete saved reports", onClick = { deleteSheet = true }, titleColor = p.blocked) }
                }
                Spacer(Modifier.height(32.dp))
            }
        }
    }

    if (deleteSheet) {
        AdSheet(
            "Delete saved reports?",
            onDismiss = { deleteSheet = false },
            text = "Removes reports saved by this install from Downloads.",
            confirm = "Delete reports",
            destructive = true,
            dismiss = "Cancel",
            onConfirm = {
                deleteSheet = false
                scope.launch {
                    val r = vm.deleteReports()
                    Toast.makeText(ctx, Reports.deletedText(r), Toast.LENGTH_LONG).show()
                }
            },
        )
    }
}

internal fun upstreamLabel(raw: String?): String = when {
    raw.isNullOrBlank() || raw == "system" -> Upstreams.SYSTEM.label
    raw.startsWith("doh ") -> "DoH, ${raw.removePrefix("doh ")}"
    raw.startsWith("dot ") -> "DoT, ${raw.removePrefix("dot ")}"
    else -> raw
}

/** Diagnostics' banner line: how long protection has run, on which network ("6 min on Wi-Fi"). */
internal fun diagnosticsBannerDetail(running: Boolean, uptime: String, net: String?): String? {
    val time = uptime.takeIf { running && it != "…" && it != "–" }
    return when {
        time != null && net != null -> "$time on $net"
        time != null -> time
        else -> net
    }
}

internal const val RETREATS_HEADING = "Temporarily disabled filters"

/** A page mechanism that stepped back on a site, in the user's words. */
internal fun retreatName(m: String): String = when (m) {
    "slots" -> "Empty ad boxes"
    "learned" -> "Learned rules"
    "press" -> "Cookie banners"
    "unlock" -> "Scroll lock"
    "inline" -> "Element hiding"
    else -> m
}

/**
 * How a resume reads after its pause: by its code when it has one ("off", "auto", "user"), else
 * by the words older versions wrote ("turned off", "the pause ran out", "by you").
 */
private fun resumeWords(e: Timeline.Entry): String = when {
    e.code == "off" || (e.code == null && e.reason == "turned off") -> "turned off"
    e.code == "auto" || (e.code == null && e.reason == "the pause ran out") -> "resumed automatically"
    e.code == "user" || (e.code == null && e.reason == "by you") -> "resumed manually"
    else -> e.reason?.takeIf(String::isNotBlank)?.let { "resumed, $it" } ?: "resumed"
}

internal fun timelineLines(entries: List<Timeline.Entry>): List<Triple<String, String, Boolean>> {
    fun detail(time: Long, vararg parts: String?): String =
        (listOf(dateTime(time)) + parts.mapNotNull { it?.takeIf(String::isNotBlank) }).joinToString(", ")

    val out = ArrayList<Triple<String, String, Boolean>>()
    var i = 0
    while (i < entries.size) {
        val e = entries[i]
        val next = entries.getOrNull(i + 1)
        when {
            e.event == Timeline.PAUSED && next?.event == Timeline.RESUMED -> {
                out += Triple("Paused ${clock(e.time)} – ${clock(next.time)}", detail(e.time, e.reason, resumeWords(next)), false)
                i++
            }
            e.event == Timeline.PAUSED && next?.event == Timeline.STOPPED -> {
                val off = next.code == "user_off" || (next.code == null && next.reason == "turned off in the app")
                out += Triple("Paused ${clock(e.time)} – ${clock(next.time)}", detail(e.time, e.reason, if (off) "turned off" else "then protection stopped"), false)
            }
            e.event == Timeline.PAUSED -> out += Triple("Paused since ${clock(e.time)}", detail(e.time, e.reason), true)
            e.event == Timeline.STOPPED -> out += Triple(
                "Stopped", detail(e.time, e.reason),
                when (e.code) {
                    "user_off", "app_updated", "process_ended" -> false
                    null -> e.reason != "turned off in the app" && e.reason?.contains("app updated") != true
                    else -> true
                },
            )
            e.event == Timeline.STARTED -> out += Triple("Started", detail(e.time, e.reason), false)
            // A resume whose pause fell out of the kept 50 entries: turning off is no resume.
            e.event == Timeline.RESUMED && resumeWords(e) == "turned off" -> out += Triple("Turned off", detail(e.time), false)
            e.event == Timeline.RESUMED -> out += Triple("Resumed", detail(e.time, resumeWords(e).removePrefix("resumed").removePrefix(", ").trim().ifEmpty { null }), false)
            else -> out += Triple(e.event.replaceFirstChar { it.uppercase() }, detail(e.time, e.reason), false)
        }
        i++
    }
    return out.asReversed()
}

internal fun exitLines(exits: List<ProcessExits.Exit>): List<Triple<String, String, Boolean>> =
    exits.sortedByDescending { it.time }.groupBy { it.process.endsWith(":core") to it.reason }.map { (key, group) ->
        val last = group.first()
        val title = "${if (key.first) "Protection" else "App"}: ${exitWords(key.second).replaceFirstChar { it.lowercase() }}"
        val detail = if (group.size == 1) dateTime(last.time) else "${group.size} times, last ${dateTime(last.time)}"
        Triple(title, detail, group.any { it.notable })
    }

private fun exitWords(reason: String) = when (reason) {
    "exited" -> "Exited"
    "signaled" -> "Ended by the system"
    "low memory" -> "Closed to free memory"
    "crash" -> "Crashed"
    "native crash" -> "Crashed in native code"
    "ANR" -> "Stopped responding"
    "initialization failure" -> "Failed to start"
    "permission change" -> "A permission changed"
    "excessive resource use" -> "Closed for high resource use"
    "user request", "user stopped" -> "Stopped manually"
    "dependency died" -> "A required process stopped"
    "freezer" -> "Closed while frozen"
    "package state change" -> "App disabled or updated"
    "app updated" -> "Updated"
    else -> "Other"
}

private val dateTimeFormat = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.US)

private fun dateTime(ms: Long): String = dateTimeFormat.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

private fun uptime(s: Long): String = when {
    s < 60 -> "$s s"
    s < 3600 -> "${s / 60} min"
    s < 86_400 -> "${s / 3600} h ${(s % 3600) / 60} min"
    else -> "${s / 86_400} d ${(s % 86_400) / 3600} h"
}
