package app.aduster.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** Upstream resolver presets. Encrypted presets carry bootstrap IPs so no plain lookup is needed. */
object Upstreams {
    /** A DNS name or IPv4 address: letters, digits, `-` and `_` in dot-separated labels (no spaces, no empty label). */
    private val DOT_HOST = Regex("""^[A-Za-z0-9_]([A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?(\.[A-Za-z0-9_]([A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?)*\.?$""")

    data class Preset(val id: String, val label: String, val detail: String, val json: JsonObject?)

    private fun doh(url: String, vararg ips: String) = buildJsonObject {
        put("type", "doh")
        put("url", url)
        putJsonArray("bootstrap") { ips.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    }

    private fun dot(host: String, vararg ips: String) = buildJsonObject {
        put("type", "dot")
        put("host", host)
        putJsonArray("bootstrap") { ips.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
    }

    val SYSTEM = Preset("system", "Network default", "Your Wi-Fi or carrier DNS server, plain DNS", buildJsonObject { put("type", "system") })

    val presets = listOf(
        SYSTEM,
        Preset("cloudflare-doh", "Cloudflare", "DNS-over-HTTPS, 1.1.1.1", doh("https://cloudflare-dns.com/dns-query", "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111")),
        Preset("quad9-doh", "Quad9", "DNS-over-HTTPS, 9.9.9.9, malware filtering", doh("https://dns.quad9.net/dns-query", "9.9.9.9", "149.112.112.112", "2620:fe::fe")),
        Preset("google-doh", "Google", "DNS-over-HTTPS, 8.8.8.8", doh("https://dns.google/dns-query", "8.8.8.8", "8.8.4.4", "2001:4860:4860::8888")),
        Preset("adguard-doh", "AdGuard (unfiltered)", "DNS-over-HTTPS, 94.140.14.140", doh("https://unfiltered.adguard-dns.com/dns-query", "94.140.14.140", "94.140.14.141", "2a10:50c0::1:ff", "2a10:50c0::2:ff")),
        Preset("cloudflare-dot", "Cloudflare", "DNS-over-TLS, 1.1.1.1", dot("one.one.one.one", "1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")),
        Preset("quad9-dot", "Quad9", "DNS-over-TLS, 9.9.9.9, malware filtering", dot("dns.quad9.net", "9.9.9.9", "149.112.112.112", "2620:fe::fe", "2620:fe::9")),
        Preset("custom", "Custom", "https://… for DoH, tls://host for DoT", null),
    )

    fun byId(id: String) = presets.firstOrNull { it.id == id } ?: SYSTEM

    /** Engine JSON for the chosen upstream; falls back to the network resolver on bad input. */
    fun json(id: String, custom: String): JsonObject {
        val preset = byId(id)
        if (preset.json != null) return preset.json
        val c = custom.trim()
        return when {
            // One the engine could not parse would fall back to the network's DNS there, unsaid.
            c.startsWith("https://") -> if (validCustom(c)) buildJsonObject { put("type", "doh"); put("url", c) } else SYSTEM.json!!
            c.startsWith("tls://") -> {
                val (host, port) = dotHostPort(c) ?: return SYSTEM.json!!
                buildJsonObject { put("type", "dot"); put("host", host); put("port", port) }
            }
            else -> SYSTEM.json!!
        }
    }

    /**
     * Host and port of `tls://host[:port]`; an IPv6 address goes in brackets
     * (`tls://[2606:4700::1111]:853`). Null when there is no host or the port is not a number.
     */
    fun dotHostPort(url: String): Pair<String, Int>? {
        val hostPort = url.trim().removePrefix("tls://").substringBefore('/')
        val bracketed = hostPort.startsWith("[")
        val (host, rest) = if (bracketed) {
            if (']' !in hostPort) return null
            hostPort.removePrefix("[").substringBefore(']') to hostPort.substringAfter(']')
        } else {
            hostPort.substringBefore(':') to hostPort.substring(hostPort.substringBefore(':').length)
        }
        // Only ":port" may follow the host (`[::1]853` and a second colon were taken as 853).
        if (rest.isNotEmpty() && !rest.startsWith(":")) return null
        val port = if (rest.isEmpty()) 853 else rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val valid = if (bracketed) app.aduster.https.HttpsConfig.isIpv6(host.lowercase()) else DOT_HOST.matches(host)
        return if (valid) host to port else null
    }


    /** Whether a custom resolver address can be used (checked before saving it). */
    fun validCustom(url: String): Boolean {
        val c = url.trim()
        return when {
            // As the engine reads it: printable ASCII, a host, a port in range, no fragment (Java's
            // own parser lets through what the engine refuses).
            c.startsWith("https://") -> c.all { it.code in 0x21..0x7e } && runCatching {
                val u = java.net.URI(c)
                !u.host.isNullOrEmpty() && u.rawFragment == null && (u.port == -1 || u.port in 1..65535)
            }.getOrDefault(false)
            c.startsWith("tls://") -> dotHostPort(c) != null
            else -> false
        }
    }

    /**
     * The DNS server's row. A custom address the app cannot use is named as what is used
     * instead (see [json]), never as if it were in use.
     */
    fun label(id: String, custom: String): String {
        val p = byId(id)
        return when (p.id) {
            "custom" -> if (json(id, custom) == SYSTEM.json) "${SYSTEM.label} (custom address not valid)" else custom.trim()
            "system" -> p.label
            else -> "${p.label}, ${p.detail.substringBefore(',')}"
        }
    }

    /** Distinct row name for the DNS server picker (presets name their protocol variant). */
    fun pickerLabel(p: Preset): String {
        val proto = when {
            p.id.endsWith("-doh") -> "DNS-over-HTTPS"
            p.id.endsWith("-dot") -> "DNS-over-TLS"
            else -> return p.label
        }
        return if (p.label.endsWith(")")) "${p.label.removeSuffix(")")}, $proto)" else "${p.label} ($proto)"
    }

    /**
     * [label] with a line break allowed after each hyphen of a protocol name: the line breaker
     * finds none there, and a name wider than the line is cut inside "HTTPS" ("HTTP" and "S)").
     */
    fun wrappable(label: String): String = label.replace("DNS-over-", "DNS-\u200Bover-\u200B")

    /** Row detail for the DNS server picker, omitting the protocol already in [pickerLabel]. */
    fun pickerDetail(p: Preset): String =
        if (p.id.endsWith("-doh") || p.id.endsWith("-dot")) p.detail.substringAfter(", ") else p.detail
}
