package app.aduster.settings

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * The settings export file: `{"format": "aduster-settings", "version": 1, "settings": {...}}`.
 * The marker is what an import checks first: without it, any JSON object would decode to
 * all-default settings, so picking a saved report by mistake would wipe every rule and list.
 */
object SettingsBackup {
    /** The largest file an import reads: a settings file is a few kilobytes, even with long rule lists. */
    const val MAX_IMPORT_BYTES = 2 * 1024 * 1024

    /** [input] as text, or null when it is longer than [MAX_IMPORT_BYTES] (read no further than that). */
    fun readCapped(input: java.io.InputStream): String? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(65_536)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray().decodeToString()
            out.write(buf, 0, n)
            if (out.size() > MAX_IMPORT_BYTES) return null
        }
    }

    const val FORMAT = "aduster-settings"
    private const val VERSION = 1
    /** The settings as they were before the last import, for "Undo import" (files dir). */
    const val BEFORE_IMPORT = "settings.before-import.json"

    private const val NEW_COPY = "$BEFORE_IMPORT.new"

    /** Removes the kept copy in [dir] (the files dir), if there is one, and one left half-written. */
    fun discardPrevious(dir: java.io.File) {
        runCatching { java.io.File(dir, BEFORE_IMPORT).delete() }
        runCatching { java.io.File(dir, NEW_COPY).delete() }
    }

    /**
     * Applies an import through [apply] and keeps [before] for "Undo import". Null: not applied
     * (the copy of an earlier import stays, and still undoes it). True: applied, and the copy is
     * kept. False: applied, but no copy could be kept (the old one is gone: it would undo the
     * wrong import). The copy is written beside the kept one and swapped in only once applied.
     */
    suspend fun applyKeepingCopy(dir: java.io.File, before: Settings, apply: suspend () -> Boolean): Boolean? {
        val kept = java.io.File(dir, BEFORE_IMPORT)
        val next = java.io.File(dir, NEW_COPY)
        val written = runCatching { next.writeText(encode(before)) }.isSuccess
        val applied = try {
            apply()
        } catch (e: Throwable) {
            next.delete()
            throw e
        }
        if (!applied) {
            next.delete()
            return null
        }
        val swapped = written && runCatching {
            java.nio.file.Files.move(next.toPath(), kept.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }.isSuccess
        if (!swapped) {
            next.delete()
            kept.delete()
        }
        return swapped
    }

    /** An import that was read but not applied: what it holds, and in words what changes. */
    data class Preview(val settings: Settings, val summary: List<String>)

    /** What a picked file turned out to be. */
    sealed interface Read {
        data class Ok(val preview: Preview) : Read
        /** An Aduster settings file of a newer format than this app reads. */
        data object Newer : Read
        data object NotSettings : Read
        /** Larger than any settings file ([MAX_IMPORT_BYTES]). */
        data object TooLarge : Read
        /** The file could not be opened or read. */
        data object Unreadable : Read
    }

    /**
     * Reads the file [open] gives (closed after) and tells what it is: settings, a newer
     * Aduster's file, other JSON, a file too large to be settings, or one that cannot be read.
     */
    fun readStream(open: () -> java.io.InputStream?, current: Settings, pages: Boolean = true, appName: (String) -> String = { it }): Read {
        val text = try {
            val input = open() ?: return Read.Unreadable
            input.use { readCapped(it) } ?: return Read.TooLarge
        } catch (_: Exception) {
            return Read.Unreadable
        }
        return read(text, current, pages, appName)
    }

    /** The settings changed since the import that left them as [imported] (what an import never changes left out). */
    fun changedSinceImport(current: Settings, imported: Settings): Boolean =
        current.copy(enabled = false, pausedUntil = 0) != imported.copy(enabled = false, pausedUntil = 0)

    /** An import (or its undo) that turns the request log off drops the rows the screen holds. */
    fun importClearsLog(before: Settings, after: Settings): Boolean = before.logEnabled && !after.logEnabled

    /**
     * What [text] is: settings to preview, a file of a newer Aduster, or not a settings file (a
     * marker or version of the wrong shape included). Files exported before the marker existed
     * (a bare settings object) are accepted only if they set something away from the defaults
     * and carry none of a report's fields. [appName]: an excluded app's name from its package.
     */
    fun read(text: String, current: Settings, pages: Boolean = true, appName: (String) -> String = { it }): Read = read(text, current, pages, appName, checked = true)

    /** [checked]: leave out what the app's dialogs would refuse (an import; not the settings an undo puts back). */
    private fun read(text: String, current: Settings, pages: Boolean, appName: (String) -> String, checked: Boolean): Read {
        val o = runCatching { SettingsJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return Read.NotSettings
        val format = o["format"]
        val inner: JsonObject = when {
            format != null -> {
                if ((format as? JsonPrimitive)?.takeIf { it.isString }?.content != FORMAT) return Read.NotSettings
                val version = o["version"]?.let { (it as? JsonPrimitive)?.intOrNull ?: return Read.NotSettings } ?: 0
                if (version > VERSION) return Read.Newer
                o["settings"] as? JsonObject ?: return Read.NotSettings
            }
            o.keys.any { it in REPORT_KEYS } -> return Read.NotSettings
            else -> o
        }
        val decoded = runCatching { SettingsJson.decodeFromJsonElement(Settings.serializer(), inner) }.getOrNull()?.sanitized() ?: return Read.NotSettings
        if (format == null && decoded.copy(enabled = false, pausedUntil = 0) == Settings()) return Read.NotSettings
        if (!checked) return Read.Ok(Preview(decoded, emptyList()))
        // What the app's own dialogs would refuse is not taken, and the preview says so.
        val notes = mutableListOf<String>()
        var s = decoded
        val lists = s.customLists.filter { it.addable() }
        if (lists.size != s.customLists.size) {
            notes += "Skipped ${app.aduster.ui.counted(s.customLists.size - lists.size, "custom list")} (needs a name and HTTPS address)"
            s = s.copy(customLists = lists)
        }
        if (s.upstream == "custom" && !app.aduster.core.Upstreams.validCustom(s.customUpstream)) {
            notes += "Kept your DNS server (backup address is invalid)"
            s = s.copy(upstream = current.upstream, customUpstream = current.customUpstream)
        }
        return Read.Ok(Preview(s, summary(current, s, pages, appName) + notes))
    }

    fun encode(s: Settings): String = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        put("settings", SettingsJson.encodeToJsonElement(Settings.serializer(), s))
    }.toString()

    /**
     * The settings saved before the last import, for "Undo import": as they were, with nothing
     * left out (a list or DNS address an import would refuse was the user's own).
     */
    fun restore(text: String): Settings? = (read(text, Settings(), pages = true, appName = { it }, checked = false) as? Read.Ok)?.preview?.settings

    /** [text] as settings, or null when it is not settings this app can import (see [read]). */
    fun decode(text: String, current: Settings, pages: Boolean = true, appName: (String) -> String = { it }): Preview? =
        (read(text, current, pages, appName) as? Read.Ok)?.preview

    /** Keys of a saved report (and of other JSON the picker may offer) that settings never have. */
    private val REPORT_KEYS = setOf("engine", "proxy", "timeline", "process_exits", "problems", "build", "time_ms")

    /**
     * A setting the protection process reads, as the import preview names it: [keys] are its
     * stored fields, [change] what an import does to it in words (null: nothing), from the old
     * and new settings and an app's name; [pages]: only in a build with the page engine.
     */
    private class Field(val name: String, vararg val keys: String, val pages: Boolean = false, val change: (Settings, Settings, (String) -> String) -> String?)

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    /** A single value: "current → imported" when it differs. */
    private fun value(read: (Settings) -> String) = { old: Settings, new: Settings, _: (String) -> String ->
        val (before, after) = read(old) to read(new)
        if (before == after) null else "$before → $after"
    }

    /**
     * A set: what comes and what goes, by the values themselves (a change that keeps the count,
     * or the first names, is named too).
     */
    private fun members(old: Set<String>, new: Set<String>, show: (String) -> String): String? {
        if (old == new) return null
        fun list(xs: Set<String>): String {
            val names = xs.map(show).sortedBy { it.lowercase() }
            return if (names.size <= 4) names.joinToString(", ") else names.take(3).joinToString(", ") + " and ${names.size - 3} more"
        }
        return listOfNotNull((new - old).takeIf { it.isNotEmpty() }?.let { "adds ${list(it)}" }, (old - new).takeIf { it.isNotEmpty() }?.let { "removes ${list(it)}" })
            .joinToString("; ")
    }

    private fun customLists(old: Settings, new: Settings): String? {
        val byUrl = (old.customLists + new.customLists).associateBy { it.url }
        fun urls(s: Settings) = s.customLists.map { it.url }.toSet()
        return members(urls(old), urls(new)) { url ->
            val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: url
            // The name comes from the file: one line and short, so the host stays in view.
            byUrl[url]?.let { l ->
                val name = l.name.replace(Regex("""\s+"""), " ").trim()
                "${if (name.length > 40) name.take(39).trimEnd() + "…" else name} ($host)"
            } ?: host
        }
    }

    private fun hosts(s: Settings) = s.httpsExclusions.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Every field :core reads but the two an import never changes ([KEPT_FIELDS]), most consequential first. */
    private val FIELDS = listOf(
        Field("DNS server", "upstream", "customUpstream", change = value { app.aduster.core.Upstreams.label(it.upstream, it.customUpstream) }),
        Field("Block DNS bypass", "blockDnsBypass", change = value { onOff(it.blockDnsBypass) }),
        Field("Excluded apps", "excludedApps") { old, new, name -> members(old.excludedApps, new.excludedApps, name) },
        Field("Page filtering", "httpsFiltering", pages = true, change = value { onOff(it.httpsFiltering) }),
        Field("Never decrypted", "httpsExclusions", pages = true) { old, new, _ -> members(hosts(old), hosts(new)) { it } },
        Field("IPv4-only answers", "ipv4Only", change = value { onOff(it.ipv4Only) }),
        Field("Reply to blocked lookups", "blockMode", change = value { it.blockMode.label }),
        Field("Blocked answer TTL", "blockedTtl", change = value { "${it.blockedTtl} s" }),
        Field("Check aliases", "cnameCheck", change = value { onOff(it.cnameCheck) }),
        Field("Optimistic cache", "optimisticCache", change = value { onOff(it.optimisticCache) }),
        Field("Request log", "logEnabled", change = value { onOff(it.logEnabled) }),
        Field("Log size", "logSize", change = value { "${it.logSize} entries" }),
        Field("Show app names", "resolveApps", change = value { onOff(it.resolveApps) }),
    )

    /** The rules a text holds, as lines (blank lines and comments left out). */
    private fun ruleLines(text: String): List<String> = text.lines().filterNot { app.aduster.filters.UserRules.isComment(it) }.map { it.trim() }

    /**
     * My rules before and after: "My rules: 8 → 12 (5 added, 1 removed)", which also names rules
     * replaced at the same count; "My rules: 8, unchanged".
     */
    private fun rulesLine(old: String, new: String): String {
        val before = app.aduster.filters.UserRules.ruleCount(old)
        val after = app.aduster.filters.UserRules.ruleCount(new)
        // Counted as lines, duplicates too, so before + added - removed is always after.
        val a = ruleLines(old).groupingBy { it }.eachCount()
        val b = ruleLines(new).groupingBy { it }.eachCount()
        if (a == b) return "My rules: ${app.aduster.ui.fmt(after)}, unchanged"
        val added = b.entries.sumOf { (r, n) -> (n - (a[r] ?: 0)).coerceAtLeast(0) }
        val removed = a.entries.sumOf { (r, n) -> (n - (b[r] ?: 0)).coerceAtLeast(0) }
        return "My rules: ${app.aduster.ui.fmt(before)} → ${app.aduster.ui.fmt(after)} (${app.aduster.ui.fmt(added)} added, ${app.aduster.ui.fmt(removed)} removed)"
    }

    /** Fields an import leaves as they are (protection on or off, a pause): see `MainViewModel.replaceSettings`. */
    val KEPT_FIELDS = setOf("enabled", "pausedUntil")

    /** The stored fields the preview names: with [KEPT_FIELDS] and [UI_ONLY_FIELDS], every field there is. */
    val PREVIEWED_FIELDS: Set<String> = FIELDS.flatMap { it.keys.toList() }.toSet() + "userRules"

    /**
     * [pages]: this build has the page engine; without it, its settings are not mentioned.
     * The rules and lists are always counted; every other protection setting is named when the
     * import changes it, apps by [appName].
     */
    private fun summary(old: Settings, new: Settings, pages: Boolean, appName: (String) -> String): List<String> = buildList {
        add(rulesLine(old.userRules, new.userRules))
        add("${app.aduster.ui.counted(new.customLists.size, "custom list")}, ${app.aduster.ui.counted(new.listOverrides.size, "list override")}")
        // The lists a shared file would subscribe this phone to, by name and host.
        customLists(old, new)?.let { add("Custom lists: $it") }
        for (f in FIELDS) {
            if (f.pages && !pages) continue
            f.change(old, new, appName)?.let { add("${f.name}: $it") }
        }
    }
}
