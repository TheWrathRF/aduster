package app.aduster.vpn

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File

/**
 * When protection started, stopped, paused and resumed, and why (the latest 50), so a gap in
 * protection can always be explained; Diagnostics and every report show it. Written by the :core
 * process only (whole file replaced at once), read by both.
 */
object Timeline {
    /**
     * [code]: a machine-readable cause, so Diagnostics never depends on the wording
     * of [reason]: stops "user_off", "revoked", "app_updated", "process_ended", "failure"; a resume
     * "off" when turning off ended a pause, "auto" when the pause ran out, "user" when resumed by hand.
     */
    data class Entry(val time: Long, val event: String, val reason: String?, val code: String? = null)

    const val STARTED = "started"
    const val STOPPED = "stopped"
    const val PAUSED = "paused"
    const val RESUMED = "resumed"

    private const val MAX = 50
    private const val FILE = "timeline.json"

    /** [time]: when it happened (default now; earlier for a stop learned afterwards). */
    @Synchronized
    fun add(ctx: Context, event: String, reason: String? = null, time: Long = System.currentTimeMillis(), code: String? = null) {
        val list = (read(ctx) + Entry(time, event, reason, code)).sortedBy { it.time }.takeLast(MAX)
        // Synced and moved over the old file whole: a power cut right after a stop kept an
        // empty or half file (written without a sync, and a failed rename went unseen).
        runCatching { app.aduster.https.CaManager.writeWhole(File(ctx.filesDir, FILE), json(list).toString().encodeToByteArray()) }
            .onFailure { runCatching { android.util.Log.w("Aduster", "timeline not written: $it") } }
    }

    /**
     * Protection was on when the timeline was last written, but no stop was recorded: the
     * `:core` process ended while protecting (an app update, a crash, the system). Android keeps
     * how and when; that goes into the timeline, so a gap in protection is never unexplained.
     */
    @Synchronized
    fun noteUnrecordedStop(ctx: Context) {
        // Exits of both processes come in one list, newest first: enough of them that a `:core`
        // exit is found behind several of the UI process's.
        val last = read(ctx).lastOrNull() ?: return
        if (last.event == STOPPED) return
        val exit = ProcessExits.recent(ctx, 32).firstOrNull { it.process.endsWith(":core") && it.time > last.time } ?: return
        val code = if (exit.reason == "app updated") "app_updated" else if (exit.notable) "failure" else "process_ended"
        add(ctx, STOPPED, "the filtering process ended (${exit.reason})", exit.time, code)
    }

    /** Oldest first. */
    fun read(ctx: Context): List<Entry> =
        runCatching {
            Json.parseToJsonElement(File(ctx.filesDir, FILE).readText()).jsonArray.map { e ->
                val o = e.jsonObject
                Entry(o["t"]!!.jsonPrimitive.long, o["e"]!!.jsonPrimitive.content, o["r"]?.jsonPrimitive?.content, o["c"]?.jsonPrimitive?.content)
            }
        }.getOrDefault(emptyList())

    fun json(list: List<Entry>): JsonArray = buildJsonArray {
        list.forEach { e ->
            add(buildJsonObject {
                put("t", e.time)
                put("e", e.event)
                e.reason?.let { put("r", it) }
                e.code?.let { put("c", it) }
            })
        }
    }
}
