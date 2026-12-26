package io.github.yuroyami.kitetorrent.session.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import java.util.concurrent.CopyOnWriteArrayList

/** An HTTP client that asks [answer] instead of the network, so that a unit test can say what servers do. */
internal class ServersInMemory(private val answer: (Ask) -> Reply) : HttpClientEngineFactory<HttpClientEngineConfig>, AutoCloseable {
    class Ask(val method: String, val url: String, val headers: Map<String, String>, val body: String) {
        fun value(name: String) = body.substringAfter("<$name>").substringBefore("</$name>")
    }

    class Reply(val status: Int = 200, val body: ByteArray = ByteArray(0), vararg val headers: Pair<String, String>)

    val asked = CopyOnWriteArrayList<Ask>()
    private val client = HttpClient(this)

    /** Any address may be opened, unless [rules] say otherwise. */
    fun fetcher(rules: UrlRules = UrlRules(publicOnly = false), agent: String = "Test/1") = HttpFetcher(client, network = null, userAgent = { agent }) { rules }

    override fun create(block: HttpClientEngineConfig.() -> Unit) = object : HttpClientEngineBase("in memory") {
        override val config = HttpClientEngineConfig()

        @InternalAPI
        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val body = (data.body as? OutgoingContent.ByteArrayContent)?.bytes() ?: ByteArray(0)
            val ask = Ask(data.method.value, data.url.toString(), data.headers.entries().associate { it.key.lowercase() to it.value.last() }, body.decodeToString())
            asked += ask
            val reply = answer(ask)
            val headers = headersOf(*reply.headers.map { it.first to listOf(it.second) }.toTypedArray())
            return HttpResponseData(HttpStatusCode.fromValue(reply.status), GMTDate(), headers, HttpProtocolVersion.HTTP_1_1, ByteReadChannel(reply.body), callContext())
        }
    }

    override fun close() = client.close()
}
