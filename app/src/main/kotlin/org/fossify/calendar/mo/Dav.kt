package org.fossify.calendar.mo

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.IOException
import java.io.StringReader
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

internal fun serverUrl(raw: String): String {
    val url = raw.trim().toHttpUrl()
    require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
    return url.toString()
}

data class CollectionRef(val url: String, val name: String, val writable: Boolean = true)
data class Resource(val etag: String, val ics: String) {
    internal val incomplete get() = etag.isBlank() || ics.isBlank()
}
class HttpFailure(val code: Int, val calendarDataRejected: Boolean = false) : IOException("HTTP $code")
internal class StrongVersionUnavailable : IOException("No strong CalDAV validator")
internal fun String.sameCalendarBody(other: String) = replace("\r\n", "\n") == other.replace("\r\n", "\n")

internal fun digestHeader(request: Request, challenge: Challenge, user: String, password: String, count: Int = 1): String {
    val p = challenge.authParams
    val realm = requireNotNull(p["realm"])
    val nonce = requireNotNull(p["nonce"])
    val algorithm = p["algorithm"]?.uppercase() ?: "MD5"
    require(algorithm in listOf("MD5", "SHA-256") && p["qop"]?.split(',')?.any { it.trim() == "auth" } == true)
    val cnonce = UUID.randomUUID().toString().replace("-", "")
    val uri = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
    fun hash(s: String) = MessageDigest.getInstance(algorithm).digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    fun quote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    val a1 = hash("$user:$realm:$password")
    val a2 = hash(request.method + ":" + uri)
    val nc = count.toString(16).padStart(8, '0')
    val answer = hash("$a1:$nonce:$nc:$cnonce:auth:$a2")
    return "Digest username=" + quote(user) + ", realm=" + quote(realm) + ", nonce=" + quote(nonce) +
        ", uri=" + quote(uri) + ", algorithm=$algorithm, qop=auth, nc=$nc, cnonce=" + quote(cnonce) +
        ", response=" + quote(answer) + (p["opaque"]?.let { ", opaque=" + quote(it) } ?: "")
}

internal fun Element.tags(name: String): List<Element> {
    val nodes = getElementsByTagNameNS("*", name)
    return List(nodes.length) { nodes.item(it) as Element }
}

private fun davDocument(xml: String, name: String): Element {
    require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true))
    val factory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
    }
    val root = factory.newDocumentBuilder().apply {
        setEntityResolver { _, _ -> throw IOException("External entity") }
    }.parse(InputSource(StringReader(xml))).documentElement
    require(root.localName == name && root.namespaceURI == "DAV:")
    return root
}

internal fun davRoot(xml: String) = davDocument(xml, "multistatus")

// Some servers return a CalDAV precondition in a 403 response. An ordinary
// access denial must not be reclassified as a repairable event.
private fun Response.rejectsCalendarData(): Boolean {
    if (request.method != "PUT" || code != 403) return false
    return runCatching {
        val root = davDocument(peekBody(16_384).string(), "error")
        listOf("valid-calendar-data", "valid-calendar-object-resource", "supported-calendar-data").any {
            root.getElementsByTagNameNS("urn:ietf:params:xml:ns:caldav", it).length > 0
        }
    }.getOrDefault(false)
}

internal fun multistatus(xml: String) = davRoot(xml).tags("response")

interface Remote {
    fun list(): Map<String, Resource>
    fun gone(url: String): Boolean
    fun put(url: String, ics: String, etag: String?): Resource
    fun delete(url: String, etag: String)
}

private val sharedHttp by lazy { OkHttpClient() }

internal class Dav(
    private val user: String, private val password: String, internal val collection: String = "",
    transport: OkHttpClient.Builder = sharedHttp.newBuilder(),
    server: String
) : Remote {
    private val endpoint = serverUrl(server).toHttpUrl()
    internal fun auth(request: Request, challenge: Challenge, count: Int): String =
        if (challenge.scheme.equals("Basic", true)) Credentials.basic(user, password, Charsets.UTF_8)
        else digestHeader(request, challenge, user, password, count)
    @Volatile private var cached: Challenge? = null
    private val counter = java.util.concurrent.atomic.AtomicInteger()
    private val client = transport.retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .callTimeout(60, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val req = chain.request()
            val challenge = cached
            val ready = if (challenge == null) req else req.newBuilder()
                .header("Authorization", auth(req, challenge, counter.incrementAndGet())).build()
            chain.proceed(ready)
        }
        .authenticator { _, response ->
            if (response.priorResponse != null) return@authenticator null
            val challenge = response.challenges().firstOrNull { it.scheme.equals("Digest", true) }
                ?: response.challenges().firstOrNull { it.scheme.equals("Basic", true) }
                ?: return@authenticator null
            if (response.request.header("Authorization") != null &&
                challenge.authParams["nonce"] == cached?.authParams?.get("nonce") &&
                challenge.authParams["stale"] != "true") return@authenticator null
            cached = challenge
            counter.set(1)
            response.request.newBuilder().header("Authorization", auth(response.request, challenge, 1)).build()
        }.build()

    private fun resolve(base: String, href: String): String {
        val target = requireNotNull(base.toHttpUrl().resolve(href))
        require(target.isHttps && target.host == endpoint.host && target.port == endpoint.port &&
            target.username.isEmpty() && target.password.isEmpty() && target.fragment == null && target.query == null)
        return target.toString()
    }

    private val weakSnapshots = mutableMapOf<String, Resource>()

    private fun remember(url: String, resource: Resource): Resource {
        if (resource.etag.startsWith("W/")) weakSnapshots[url] = resource else weakSnapshots.remove(url)
        return resource
    }

    // If-Match needs a strong validator. A compressing proxy may supply one
    // for an identity GET. Only use it for the body that we actually compared.
    private fun writeTag(url: String, etag: String): String {
        val quoted = etag.removePrefix("W/")
        require(quoted.length >= 2 && quoted.first() == '"' && quoted.last() == '"' &&
            quoted.substring(1, quoted.lastIndex).none { it == '"' || it.code <= 32 || it.code == 127 })
        if (quoted == etag) return etag
        val observed = weakSnapshots[url]?.takeIf { it.etag == etag } ?: throw StrongVersionUnavailable()
        val fresh = call(url, "GET")
        if (!fresh.ics.sameCalendarBody(observed.ics)) throw HttpFailure(412)
        if (fresh.etag.isBlank() || fresh.etag.startsWith("W/")) throw StrongVersionUnavailable()
        return writeTag(url, fresh.etag)
    }

    internal fun call(url: String, method: String, data: String? = null, depth: Int? = null, etag: String? = null): Resource {
        require(resolve(endpoint.toString(), url) == url)
        val type = if (method == "PUT") "text/calendar" else "application/xml"
        val request = Request.Builder().url(url).method(method, data?.toRequestBody("$type; charset=utf-8".toMediaType())).apply {
            depth?.let { header("Depth", it.toString()) }
            if (method == "GET") {
                header("Accept-Encoding", "identity")
                header("Cache-Control", "no-cache")
            }
            if (etag != null) {
                header("If-Match", writeTag(url, etag))
            } else if (method == "PUT") header("If-None-Match", "*")
        }.build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful || (depth != null && response.code != 207)) throw HttpFailure(response.code, response.rejectsCalendarData())
            val body = response.body
            if (body != null && body.source().request(24L * 1024 * 1024)) throw IOException("Calendar too large")
            Resource(response.header("ETag").orEmpty(), body?.string().orEmpty())
        }
    }

    private val ns = """xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"""".trim()
    private fun find(url: String, props: String, depth: Int = 0) =
        multistatus(call(url, "PROPFIND", "<d:propfind $ns><d:prop>$props</d:prop></d:propfind>", depth).ics)

    fun discover(): List<CollectionRef> {
        fun property(url: String, name: String): String {
            val prop = find(url, "<$name/>").first().tags(name.substringAfter(':')).first { it.tags("href").isNotEmpty() }
            return resolve(url, prop.tags("href").first().textContent.trim())
        }
        val principal = property(endpoint.toString(), "d:current-user-principal")
        val home = property(principal, "c:calendar-home-set")
        return find(home, "<d:resourcetype/><d:displayname/><d:current-user-privilege-set/><c:supported-calendar-component-set/>", 1).mapNotNull {
            if (it.tags("calendar").isEmpty()) return@mapNotNull null
            val types = it.tags("comp")
            if (types.isNotEmpty() && types.none { c -> c.getAttribute("name") == "VEVENT" }) return@mapNotNull null
            val url = resolve(home, it.tags("href").first().textContent.trim()).trimEnd('/') + "/"
            val privileges = it.tags("current-user-privilege-set").firstOrNull { field ->
                val status = ((field.parentNode?.parentNode as? Element)?.tags("status")?.firstOrNull()?.textContent)
                status == null || " 200 " in status
            }
            val writable = privileges == null || privileges.tags("all").isNotEmpty() ||
                privileges.tags("write").isNotEmpty() || listOf("write-content", "bind", "unbind").all { tag ->
                    privileges.tags(tag).isNotEmpty()
                }
            CollectionRef(url, it.tags("displayname").firstOrNull()?.textContent?.takeIf(String::isNotBlank)
                ?: url.trimEnd('/').substringAfterLast('/'), writable)
        }.distinctBy { it.url }
    }

    internal fun member(url: String): String {
        val path = resolve(collection, url)
        require(collection != endpoint.toString() && collection.endsWith('/') && collection.toHttpUrl().encodedPath != "/")
        require(path.startsWith(collection) && path.removePrefix(collection).let {
            it.isNotEmpty() && '/' !in it && !it.contains("%2f", true) && !it.contains("%5c", true)
        })
        return path
    }

    // Compare the full ETag index before downloading bodies. A missing href
    // still needs a separate GET before Sync treats it as a server deletion.
    fun listCached(known: List<Binding>): Map<String, Resource> {
        if (known.isEmpty()) return list()
        val query = """<c:calendar-query $ns><d:prop><d:getetag/></d:prop>
            <c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"/></c:comp-filter></c:filter></c:calendar-query>"""
        val index = multistatus(call(collection, "REPORT", query, 1).ics)
        val stored = known.associateBy { it.href }
        val result = linkedMapOf<String, Resource>()
        val need = mutableListOf<String>()
        for (entry in index) {
            val href = member(entry.tags("href").first().textContent.trim())
            val tag = entry.tags("getetag").singleOrNull()?.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: return list()
            if (tag.startsWith("W/")) return list() // Weak equivalence cannot validate a cached body.
            val cached = stored[href]
            if (cached != null && cached.etag == tag) result[href] = Resource(tag, cached.original)
            else need.add(href)
        }
        return fetchBodies(result, need)
    }

    internal fun fetchBodies(result: MutableMap<String, Resource>, need: List<String>): Map<String, Resource> {
        for (batch in need.chunked(64)) {
            val refs = batch.joinToString("") {
                "<d:href>" + it.toHttpUrl().encodedPath.replace("&", "&amp;").replace("<", "&lt;") + "</d:href>"
            }
            val request = """<c:calendar-multiget $ns><d:prop><d:getetag/><c:calendar-data/></d:prop>$refs</c:calendar-multiget>"""
            val response = try { call(collection, "REPORT", request, 1) }
                catch (e: HttpFailure) { if (e.code in listOf(400, 403, 405, 501)) return list() else throw e }
            for (entry in multistatus(response.ics)) {
                val href = member(entry.tags("href").first().textContent.trim())
                if (href !in batch) continue
                val tag = entry.tags("getetag").singleOrNull()?.textContent?.trim()
                val body = entry.tags("calendar-data").singleOrNull()?.textContent
                if (tag.isNullOrBlank() || body.isNullOrBlank()) return list()
                result[href] = remember(href, Resource(tag, body))
            }
            if (!batch.all { it in result }) return list()
        }
        return result
    }

    override fun list(): Map<String, Resource> {
        val query = """<c:calendar-query $ns><d:prop><d:getetag/><c:calendar-data/></d:prop>
            <c:filter><c:comp-filter name="VCALENDAR"><c:comp-filter name="VEVENT"/></c:comp-filter></c:filter></c:calendar-query>"""
        return multistatus(call(collection, "REPORT", query, 1).ics).associate {
            val href = member(it.tags("href").first().textContent.trim())
            // Keep an incomplete member present. Omitting its href would look like a deletion.
            val etag = it.tags("getetag").singleOrNull()?.textContent?.trim().orEmpty()
            val ics = it.tags("calendar-data").singleOrNull()?.textContent.orEmpty()
            val resource = Resource(etag, ics)
            href to if (resource.incomplete) resource else remember(href, resource)
        }
    }

    override fun put(url: String, ics: String, etag: String?): Resource {
        val result = call(member(url), "PUT", ics, etag = etag)
        val saved = if (result.etag.isNotEmpty()) Resource(result.etag, ics)
        else call(member(url), "GET").also { require(it.etag.isNotBlank()) }
        return remember(url, saved)
    }

    // A partial REPORT or a permission change must not erase local copies.
    override fun gone(url: String): Boolean {
        return try {
            call(member(url), "GET")
            false
        } catch (e: HttpFailure) {
            if (e.code == 404 || e.code == 410) true else throw e
        }
    }

    override fun delete(url: String, etag: String) {
        call(member(url), "DELETE", etag = etag)
    }
}
