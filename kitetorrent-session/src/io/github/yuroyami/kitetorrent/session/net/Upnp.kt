// Derived from libtorrent 2.0.12: src/upnp.cpp
// Copyright (c) 2007-2022, Arvid Norberg
// Copyright (c) 2009, Andrew Resch
// Copyright (c) 2015, Mike Tzou
// Copyright (c) 2016-2019, Alden Torres
// Copyright (c) 2016-2017, Andrei Kurushin
// Copyright (c) 2016-2017, Pavel Pimenov
// Copyright (c) 2016, Steven Siloti
// Copyright (c) 2019, Amir Abrams
// Copyright (c) 2020, Paul-Louis Ageneau
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

import io.github.yuroyami.kitetorrent.peer.PeerAddress
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * UPnP IGD port mapping: a port of the SSDP-discovery + SOAP-control half of
 * libtorrent's `upnp` (upnp.cpp). Opens an inbound port on a NAT gateway so peers can
 * reach us. SSDP runs over UDP multicast; the control step is plain SOAP-over-HTTP.
 *
 * The codec functions, such as [mSearchRequest] and [findControlUrl], do no I/O. The others
 * layer the UDP and HTTP round trips on top. The engine decides when to call them.
 *
 * XML is built/scanned as strings (no XML library, because the documents are tiny and fixed),
 * exactly as libtorrent does with its hand-rolled `xml_parse` / `find_control_url`.
 */
internal object Upnp {

    const val SSDP_HOST = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val IGD_DEVICE = "urn:schemas-upnp-org:device:InternetGatewayDevice:1"

    /** WANIPConnection v1: the default service type libtorrent emits in SOAP. */
    const val WAN_IP_SERVICE = "urn:schemas-upnp-org:service:WANIPConnection:1"

    /**
     * The IGD service types `find_control_url` accepts, in libtorrent's priority order
     * (`upnp.cpp` `find_control_url`). The first matching `<serviceType>` in the device
     * description wins.
     */
    val ACCEPTED_SERVICE_TYPES: List<String> = listOf(
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANPPPConnection:1",
    )

    /** Default UPnP lease duration in seconds (`settings_pack::upnp_lease_duration` default). */
    const val DEFAULT_LEASE_SECONDS = 3600

    /** The SSDP `M-SEARCH` datagram that asks IGDs on the LAN to announce themselves. */
    fun mSearchRequest(searchTarget: String = IGD_DEVICE, mx: Int = 2): ByteArray = buildString {
        append("M-SEARCH * HTTP/1.1\r\n")
        append("HOST: $SSDP_HOST:$SSDP_PORT\r\n")
        append("MAN: \"ssdp:discover\"\r\n")
        append("MX: $mx\r\n")
        append("ST: $searchTarget\r\n")
        append("\r\n")
    }.encodeToByteArray()

    /**
     * Broadcast an `M-SEARCH` and collect the `LOCATION` URLs of the gateways that answer within
     * [timeoutMs]. The request goes out a few times since multicast is lossy.
     *
     * Anyone on the network can answer, so a location only counts if it is on the host that sent
     * the answer, and that host passes [isGateway].
     */
    internal suspend fun discover(
        udp: DatagramTransport,
        attempts: Int = 3,
        timeoutMs: Long = DISCOVERY_TIMEOUT_MS,
        isGateway: (ByteArray) -> Boolean = ::isLanAddress,
    ): List<String> {
        val request = mSearchRequest()
        repeat(attempts) { udp.send(request, SSDP_HOST, SSDP_PORT) }
        val locations = LinkedHashSet<String>()
        val _ = withTimeoutOrNull(timeoutMs) {
            while (locations.size < MAX_GATEWAYS) {
                val packet = udp.receive()
                val location = parseLocation(packet.data.decodeToString()) ?: continue
                val url = HttpUrl.parse(location) ?: continue
                val sender = PeerAddress.parseOrNull(packet.host) ?: continue
                if (canonicalAddress(url.host) == canonicalAddress(packet.host) && isGateway(sender.bytes)) locations += location
            }
        }
        return locations.toList()
    }

    /** True for an address that a home router has: private, and not this machine. */
    private fun isLanAddress(address: ByteArray): Boolean = !Destinations.isPublic(address) && Destinations.isPeer(address)

    /** Pull the `LOCATION:` header out of an SSDP response. */
    fun parseLocation(response: String): String? {
        for (line in response.split("\r\n")) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals("location", ignoreCase = true)) {
                return line.substring(idx + 1).trim()
            }
        }
        return null
    }

    // --- device-description XML parsing ------------------------------------------

    /**
     * The control endpoint extracted from an IGD device description: the service type
     * to use in the SOAP namespace / SOAPAction, the (possibly relative) control URL,
     * and any `<URLBase>` the device advertised.
     */
    data class ControlInfo(
        val serviceType: String,
        val controlUrl: String,
        val urlBase: String? = null,
        val modelName: String? = null,
    )

    /**
     * Scan an IGD device-description XML document for the first WAN(IP|PPP)Connection
     * service and its `<controlURL>`, plus any `<URLBase>`. Ports `find_control_url`
     * (upnp.cpp): we walk `<service>` blocks, accept the first whose `<serviceType>`
     * is one of [ACCEPTED_SERVICE_TYPES], and take the `<controlURL>` inside that same
     * service block. Returns `null` when no usable service is present (libtorrent then
     * marks the device `disabled`).
     *
     * The parse is intentionally lenient about namespaces and whitespace, matching
     * libtorrent's tag-stack scanner: tag names are compared case-insensitively after
     * stripping any XML namespace prefix.
     */
    fun findControlUrl(xml: String): ControlInfo? {
        val tags = tokenize(xml)
        var serviceType: String? = null
        var controlUrl: String? = null
        var urlBase: String? = null
        var modelName: String? = null
        var inService = false
        // the local tag stack; we only need the immediate parent and current element
        val stack = ArrayDeque<String>()
        var i = 0
        while (i < tags.size) {
            val t = tags[i]
            when (t) {
                is Token.Start -> {
                    stack.addLast(t.name)
                    if (t.name == "service") inService = true
                }
                is Token.End -> {
                    if (t.name == "service") inService = false
                    if (stack.isNotEmpty()) stack.removeLast()
                }
                is Token.Text -> {
                    val parent = stack.lastOrNull()
                    val grandparent = if (stack.size >= 2) stack[stack.size - 2] else null
                    when {
                        // <service><serviceType>…</serviceType></service>
                        serviceType == null && parent == "servicetype" && grandparent == "service" -> {
                            val v = t.value.trim()
                            if (ACCEPTED_SERVICE_TYPES.any { it.equals(v, ignoreCase = true) }) {
                                serviceType = v
                            }
                        }
                        // <service>…<controlURL>…</controlURL></service>, matched only once
                        // we are inside the accepted service block, mirroring `in_service`.
                        controlUrl == null && inService && serviceType != null &&
                            parent == "controlurl" && grandparent == "service" -> {
                            val v = t.value.trim()
                            if (v.isNotEmpty()) controlUrl = v
                        }
                        modelName == null && parent == "modelname" && grandparent == "device" -> {
                            modelName = t.value.trim()
                        }
                        parent == "urlbase" -> {
                            urlBase = t.value.trim()
                        }
                    }
                }
            }
            i++
        }
        val st = serviceType ?: return null
        val cu = controlUrl ?: return null
        return ControlInfo(st, cu, urlBase?.ifEmpty { null }, modelName?.ifEmpty { null })
    }

    private sealed interface Token {
        data class Start(val name: String) : Token
        data class End(val name: String) : Token
        data class Text(val value: String) : Token
    }

    /** Strip an XML namespace prefix (`u:foo` → `foo`) and lower-case the local name. */
    private fun localName(raw: String): String {
        val noNs = raw.substringAfterLast(':')
        return noNs.trim().lowercase()
    }

    /**
     * A minimal, allocation-light XML tokenizer producing start/end-tag and text
     * tokens. Self-closing tags emit a Start immediately followed by an End. Comments,
     * processing instructions and the XML declaration are skipped. Sufficient for the
     * fixed-shape IGD descriptions (the same scope as libtorrent's `xml_parse`).
     */
    private fun tokenize(xml: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        val n = xml.length
        while (i < n) {
            val lt = xml.indexOf('<', i)
            if (lt < 0) break
            // any character data between the previous '>' and this '<'
            if (lt > i) {
                val text = xml.substring(i, lt)
                if (text.isNotBlank()) out.add(Token.Text(decodeEntities(text)))
            }
            val gt = xml.indexOf('>', lt + 1)
            if (gt < 0) break
            var inner = xml.substring(lt + 1, gt).trim()
            i = gt + 1
            when {
                inner.startsWith("!--") -> { /* comment */ }
                inner.startsWith("!") -> { /* DOCTYPE / CDATA marker */ }
                inner.startsWith("?") -> { /* XML decl / PI */ }
                inner.startsWith("/") -> {
                    out.add(Token.End(localName(inner.substring(1))))
                }
                else -> {
                    val selfClosing = inner.endsWith("/")
                    if (selfClosing) inner = inner.dropLast(1).trim()
                    // tag name is the leading token up to the first whitespace
                    val nameRaw = inner.substringBefore(' ').substringBefore('\t')
                        .substringBefore('\n').substringBefore('\r')
                    val name = localName(nameRaw)
                    out.add(Token.Start(name))
                    if (selfClosing) out.add(Token.End(name))
                }
            }
        }
        return out
    }

    private fun decodeEntities(s: String): String {
        if ('&' !in s) return s
        return s.replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    private fun encodeEntities(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    // --- control-URL resolution --------------------------------------------------

    /**
     * Resolve the (possibly relative) `<controlURL>` against the device-description
     * [locationUrl] and any advertised `<URLBase>`, exactly as `on_upnp_xml` does:
     *
     *  - If a `<URLBase>` is present and the control URL is not already absolute
     *    (`http://…`), the two are concatenated, collapsing a double slash.
     *  - If the control URL is host-absolute (`/path`), it is rebased onto the
     *    scheme+host+port of [locationUrl].
     *  - Otherwise the control URL is taken as-is (already absolute).
     */
    fun resolveControlUrl(locationUrl: String, info: ControlInfo): String {
        val control = info.controlUrl
        if (control.startsWith("http://", ignoreCase = true) ||
            control.startsWith("https://", ignoreCase = true)
        ) {
            return control
        }
        val base = info.urlBase
        if (!base.isNullOrEmpty()) {
            var b = base
            if (b.endsWith('/') && control.startsWith('/')) b = b.dropLast(1)
            // url_base may itself be relative-less; if it is absolute use it directly
            if (b.startsWith("http://", ignoreCase = true) ||
                b.startsWith("https://", ignoreCase = true)
            ) {
                return b + control
            }
        }
        // rebase a host-absolute (or bare) path onto the LOCATION's scheme/host/port
        val origin = originOf(locationUrl)
        return if (control.startsWith('/')) origin + control
        else "$origin/$control"
    }

    /** Extract `scheme://host[:port]` from an absolute URL, defaulting to http. */
    private fun originOf(url: String): String {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx < 0) return url.substringBefore('/')
        val scheme = url.substring(0, schemeIdx)
        val rest = url.substring(schemeIdx + 3)
        val authority = rest.substringBefore('/')
        return "$scheme://$authority"
    }

    // --- SOAP bodies -------------------------------------------------------------

    /** The SOAP body for `AddPortMapping` (upnp.cpp `create_port_mapping`). */
    fun addPortMappingBody(
        externalPort: Int,
        internalPort: Int,
        internalClient: String,
        tcp: Boolean,
        leaseSeconds: Int,
        description: String,
        serviceType: String = WAN_IP_SERVICE,
    ): String {
        val proto = if (tcp) "TCP" else "UDP"
        return "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:AddPortMapping xmlns:u=\"$serviceType\">" +
            "<NewRemoteHost></NewRemoteHost>" +
            "<NewExternalPort>$externalPort</NewExternalPort>" +
            "<NewProtocol>$proto</NewProtocol>" +
            "<NewInternalPort>$internalPort</NewInternalPort>" +
            "<NewInternalClient>${encodeEntities(internalClient)}</NewInternalClient>" +
            "<NewEnabled>1</NewEnabled>" +
            "<NewPortMappingDescription>${encodeEntities(description)}</NewPortMappingDescription>" +
            "<NewLeaseDuration>$leaseSeconds</NewLeaseDuration>" +
            "</u:AddPortMapping>" +
            "</s:Body>" +
            "</s:Envelope>"
    }

    /** The SOAP body for `DeletePortMapping` (upnp.cpp `delete_port_mapping`). */
    fun deletePortMappingBody(
        externalPort: Int,
        tcp: Boolean,
        serviceType: String = WAN_IP_SERVICE,
    ): String {
        val proto = if (tcp) "TCP" else "UDP"
        return "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body>" +
            "<u:DeletePortMapping xmlns:u=\"$serviceType\">" +
            "<NewRemoteHost></NewRemoteHost>" +
            "<NewExternalPort>$externalPort</NewExternalPort>" +
            "<NewProtocol>$proto</NewProtocol>" +
            "</u:DeletePortMapping>" +
            "</s:Body>" +
            "</s:Envelope>"
    }

    // --- HTTP drivers ------------------------------------------------------------

    /**
     * GET the device description from a [location] that [discover] returned, and find the
     * WAN(IP|PPP)Connection control endpoint in it. Null if the device has no usable service, or
     * names a control URL on some other host. Ports the GET + `on_upnp_xml` step of `upnp.cpp`.
     */
    internal suspend fun describe(fetcher: HttpFetcher, location: String): IgdControl? {
        val answer = ask(fetcher, location) ?: return null
        if (answer.status != 200) return null
        val info = findControlUrl(answer.body.decodeToString()) ?: return null
        val controlUrl = resolveControlUrl(location, info)
        if (HttpUrl.parse(controlUrl)?.host != HttpUrl.parse(location)?.host) return null
        return IgdControl(controlUrl, info.serviceType, info.modelName, answer.localAddress ?: return null)
    }

    /** The first gateway on the network that can map ports, or null. */
    internal suspend fun discoverIgd(
        fetcher: HttpFetcher,
        udp: DatagramTransport,
        attempts: Int = 3,
        timeoutMs: Long = DISCOVERY_TIMEOUT_MS,
        isGateway: (ByteArray) -> Boolean = ::isLanAddress,
    ): IgdControl? = discover(udp, attempts, timeoutMs, isGateway).firstNotNullOfOrNull { describe(fetcher, it) }

    /**
     * One request to a gateway, or null if it did not work out. The gateway was checked when it
     * was found, so a redirect to somewhere else is an error.
     */
    private suspend fun ask(
        fetcher: HttpFetcher,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): HttpAnswer? = try {
        fetcher.fetch(
            url, Traffic.GATEWAY, MAX_ANSWER_BYTES, ANSWER_TIMEOUT_MS, headers, body?.encodeToByteArray(), redirects = 0,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun askTo(fetcher: HttpFetcher, igd: IgdControl, action: String, body: String): HttpAnswer? = ask(
        fetcher, igd.controlUrl, body = body,
        headers = mapOf(
            "Content-Type" to "text/xml; charset=\"utf-8\"",
            "SOAPAction" to "\"${igd.serviceType}#$action\"",
        ),
    )

    /**
     * Run the SOAP [action]. The result is [DONE] if the gateway did it: status 200, no fault, and the
     * response element of this very action. Otherwise it is the error code of the gateway, or
     * [NO_ANSWER] if there is none.
     */
    private suspend fun control(fetcher: HttpFetcher, igd: IgdControl, action: String, body: String): Int {
        val answer = askTo(fetcher, igd, action, body) ?: return NO_ANSWER
        val tokens = tokenize(answer.body.decodeToString())
        val names = tokens.filterIsInstance<Token.Start>().map { it.name }
        if (answer.status == 200 && "fault" !in names && "${action}response".lowercase() in names) return DONE
        val code = tokens.getOrNull(tokens.indexOf(Token.Start("errorcode")) + 1) as? Token.Text
        return code?.value?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: NO_ANSWER
    }

    /**
     * Ask the gateway for one mapping to [port] on this machine, from its port [wanted] if it can. If that
     * one is taken, a few others are tried, and if it only knows mappings that never end, it is asked for
     * one of those. Ports `upnp::on_upnp_map_response`.
     *
     * @return the port of the gateway, or null if there is no mapping.
     */
    private suspend fun addPortMapping(
        fetcher: HttpFetcher, igd: IgdControl, port: Int, wanted: Int, tcp: Boolean, leaseSeconds: Int, name: String, onAsk: (Boolean, Int) -> Unit,
    ): Int? {
        var external = wanted
        var lease = leaseSeconds
        var others = MAX_OTHER_PORTS
        while (true) {
            onAsk(tcp, external)
            val body = addPortMappingBody(external, port, igd.localAddress, tcp, lease, name, igd.serviceType)
            when (control(fetcher, igd, "AddPortMapping", body)) {
                DONE -> return external
                ONLY_PERMANENT_LEASES -> if (lease == 0) return null else lease = 0
                CONFLICT, ACTION_FAILED -> if (others-- == 0) return null else external = Random.nextInt(OTHER_PORTS.first, OTHER_PORTS.last + 1)
                else -> return null
            }
        }
    }

    /**
     * Map [port] of this machine for TCP and UDP, or renew the mappings in [known]. Like
     * `upnp::update_map`, the engine calls this again before [leaseSeconds] run out.
     *
     * @param name what the router lists the mappings as.
     * @param onAsk is told of each port of the gateway before it is asked for, for TCP or not.
     */
    internal suspend fun mapTcpAndUdp(
        fetcher: HttpFetcher,
        igd: IgdControl,
        port: Int,
        leaseSeconds: Int,
        known: UpnpMapping? = null,
        name: String = "KiteTorrent",
        onAsk: (tcp: Boolean, externalPort: Int) -> Unit = { _, _ -> },
    ): UpnpMapping {
        val before = known?.takeIf { it.port == port }
        return UpnpMapping(
            igd = igd,
            port = port,
            leaseSeconds = leaseSeconds,
            tcpPort = addPortMapping(fetcher, igd, port, before?.tcpPort ?: port, tcp = true, leaseSeconds, name, onAsk),
            udpPort = addPortMapping(fetcher, igd, port, before?.udpPort ?: port, tcp = false, leaseSeconds, name, onAsk),
        )
    }

    /** The public address of the gateway, or null if it does not say. */
    internal suspend fun externalAddress(fetcher: HttpFetcher, igd: IgdControl): String? {
        val body = "<?xml version=\"1.0\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:GetExternalIPAddress xmlns:u=\"${igd.serviceType}\"></u:GetExternalIPAddress></s:Body></s:Envelope>"
        val answer = askTo(fetcher, igd, "GetExternalIPAddress", body)?.takeIf { it.status == 200 } ?: return null
        val tokens = tokenize(answer.body.decodeToString())
        val at = tokens.indexOf(Token.Start("newexternalipaddress"))
        return if (at < 0) null else (tokens.getOrNull(at + 1) as? Token.Text)?.value?.trim()
    }

    /** Remove what [mapping] holds. True if the gateway confirmed all of it. */
    internal suspend fun removeMapping(fetcher: HttpFetcher, mapping: UpnpMapping): Boolean {
        var ok = true
        for ((external, tcp) in listOf(mapping.tcpPort to true, mapping.udpPort to false)) {
            if (external == null) continue
            val body = deletePortMappingBody(external, tcp, mapping.igd.serviceType)
            ok = control(fetcher, mapping.igd, "DeletePortMapping", body) == DONE && ok
        }
        return ok
    }

    /** How long gateways get to answer the broadcast. `MX` lets them take 2 seconds. */
    private const val DISCOVERY_TIMEOUT_MS = 4_000L
    private const val ANSWER_TIMEOUT_MS = 10_000L

    /** Device descriptions are a few KiB. */
    private const val MAX_ANSWER_BYTES = 256 * 1024
    private const val MAX_GATEWAYS = 8

    private const val DONE = 0
    private const val NO_ANSWER = -1

    /** Error codes of a gateway: the port is taken, it knows no leases, and something else went wrong. */
    private const val CONFLICT = 718
    private const val ONLY_PERMANENT_LEASES = 725
    private const val ACTION_FAILED = 501

    /** Where to look for a port when the one we want is taken, and how often. */
    private val OTHER_PORTS = 40_000..49_999
    private const val MAX_OTHER_PORTS = 3
}

/**
 * A resolved IGD control endpoint: the absolute SOAP control URL and the service type
 * (`WANIPConnection`/`WANPPPConnection`) to use as the SOAP namespace and SOAPAction
 * prefix.
 *
 * @property localAddress our address as the gateway sees it. It is where a mapping has to lead,
 *   and is read off the connection to the gateway, so it is right on a machine with many.
 */
internal data class IgdControl(
    val controlUrl: String,
    val serviceType: String,
    val modelName: String?,
    val localAddress: String,
)

/** What [Upnp.mapTcpAndUdp] achieved: enough to renew the lease, and to remove it again. */
internal data class UpnpMapping(
    val igd: IgdControl,
    /** The port on this machine. */
    val port: Int,
    val leaseSeconds: Int,
    /** The port of the gateway that leads to [port] for TCP, or null if there is none. */
    val tcpPort: Int?,
    /** The same for UDP. */
    val udpPort: Int?,
)
