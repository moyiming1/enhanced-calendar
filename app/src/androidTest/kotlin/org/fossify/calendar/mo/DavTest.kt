package org.fossify.calendar.mo

import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DavTest {
    @Test fun incompleteMembersArePresentButCannotAuthorizeWritesOrDeletions() {
        val url = SERVER + "work/"
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            fun entry(file: String, props: String) =
                "<d:response><d:href>$url$file</d:href><d:propstat><d:prop>$props</d:prop></d:propstat></d:response>"
            val body = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">
                ${entry("a.ics", "<d:getetag>v1</d:getetag>")}
                ${entry("b.ics", "<c:calendar-data>content</c:calendar-data>")}
                ${entry("c.ics", "<d:getetag>v2</d:getetag><c:calendar-data>healthy</c:calendar-data>")}
                </d:multistatus>"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("ok")
                .code(207).body(body.toResponseBody()).build()
        }
        val entries = Dav("demo", "unused", url, transport, server = SERVER).list()
        assertTrue(entries.getValue(url + "a.ics").incomplete)
        assertTrue(entries.getValue(url + "b.ics").incomplete)
        assertEquals(Resource("v2", "healthy"), entries.getValue(url + "c.ics"))
    }

    @Test fun distinguishInvalidCalendarDataFromPermissionErrors() {
        val url = SERVER + "work/"
        fun rejected(element: String): HttpFailure {
            val transport = OkHttpClient.Builder().addInterceptor { chain ->
                val response = """<d:error xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><$element/></d:error>"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("refused")
                    .code(403).body(response.toResponseBody()).build()
            }
            val client = Dav("demo", "unused", url, transport, server = SERVER)
            return runCatching { client.put(url + "a.ics", "sample", null) }.exceptionOrNull() as HttpFailure
        }
        assertTrue(rejected("c:valid-calendar-data").calendarDataRejected)
        assertFalse(rejected("d:need-privileges").calendarDataRejected)
        assertFalse(rejected("d:valid-calendar-data").calendarDataRejected)
    }

    @Test fun protocolRoundTrip() {
        val home = SERVER + "calendars/demo/"
        val url = home + "default/"
        val member = url + "a.ics"
        val events = mutableListOf<String>()
        val etag = "W/\"test\""
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val operation = req.method
            events.add(operation)
            val text = Buffer().also { req.body?.writeTo(it) }.readUtf8()
            val reply = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("ok")
            if (operation == "PROPFIND" || operation == "REPORT") {
                javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                    .newDocumentBuilder().parse(text.byteInputStream())
                val props = when (req.url.toString()) {
                    SERVER -> "<d:current-user-principal><d:href>/dav.php/principals/demo/</d:href></d:current-user-principal>"
                    SERVER + "principals/demo/" -> "<c:calendar-home-set><d:href>$home</d:href></c:calendar-home-set>"
                    home -> "<d:resourcetype><c:calendar/></d:resourcetype><d:displayname>工作</d:displayname><c:supported-calendar-component-set><c:comp name=\"VEVENT\"/></c:supported-calendar-component-set>"
                    url -> "<d:getetag>$etag</d:getetag><c:calendar-data>sample</c:calendar-data>"
                    else -> error("Unexpected URL")
                }
                val path = if (operation == "REPORT") member else url
                val xml = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav"><d:response>
                    <d:href>$path</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status>
                    </d:propstat></d:response></d:multistatus>"""
                reply.code(207).body(xml.toResponseBody()).build()
            } else if (operation == "GET") {
                assertEquals("identity", req.header("Accept-Encoding"))
                val snapshot = if (events.count { it == "GET" } == 1) "new" else "edited"
                reply.code(200).header("ETag", "\"strong\"").body(snapshot.toResponseBody()).build()
            } else {
                assertEquals(member, req.url.toString())
                if (operation == "PUT" && text == "new") assertEquals("*", req.header("If-None-Match"))
                else assertEquals("\"strong\"", req.header("If-Match"))
                reply.code(204).header("ETag", etag).body("".toResponseBody()).build()
            }
        }
        val dav = Dav("demo","unused",url,transport,server = SERVER)
        assertEquals(listOf(CollectionRef(url,"工作")), dav.discover())
        assertEquals(Resource(etag, "sample"), dav.list()[member])
        assertEquals(etag, dav.put(member, "new", null).etag)
        dav.put(member, "edited", etag)
        dav.delete(member, etag)
        assertTrue(runCatching { dav.delete("https://invalid.example/test.ics",etag) }.isFailure)
        assertTrue(runCatching { dav.put(member, "new", "W/*") }.isFailure)
        assertTrue(runCatching { dav.put(url + "x%2Fother.ics", "new", etag) }.isFailure)
        assertTrue(runCatching { serverUrl("http://example.org/calendar/") }.isFailure)
        assertTrue(runCatching { serverUrl("https://name:pass@example.org/calendar/") }.isFailure)
        assertEquals(SERVER, serverUrl("  $SERVER  "))
        assertTrue(runCatching { serverUrl("") }.isFailure)
        assertTrue(runCatching { serverUrl("calendar.example") }.isFailure)
        assertTrue(runCatching { dav.put(home + "other/test.ics","edited",etag) }.isFailure)
        assertEquals(listOf("PROPFIND","PROPFIND","PROPFIND","REPORT","PUT","GET","PUT","GET","DELETE"), events)
    }

    @Test fun weakOrChangedIdentityResponseCannotAuthorizeWrites() {
        val folder = SERVER + "calendars/demo/work/"
        val url = folder + "one.ics"
        val weak = "W/\"one\""
        var fresh = "first"
        var version = weak
        var original = "first"
        val transport = OkHttpClient.Builder().addInterceptor { call ->
            val req = call.request()
            val reply = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("ok")
            when (req.method) {
                "REPORT" -> {
                    val body = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>$url</d:href>
                        <d:getetag>$weak</d:getetag><d:calendar-data>$original</d:calendar-data>
                        </d:response></d:multistatus>"""
                    reply.code(207).body(body.toResponseBody()).build()
                }
                "GET" -> reply.code(200).header("ETag", version).body(fresh.toResponseBody()).build()
                else -> throw AssertionError("Unexpected unguarded write")
            }
        }
        val dav = Dav("fixture", "unused", folder, transport, server = SERVER)
        assertEquals("first", dav.list().getValue(url).ics)
        assertTrue(runCatching { dav.put(url, "local", weak) }.exceptionOrNull() is StrongVersionUnavailable)
        assertTrue(runCatching { dav.delete(url, weak) }.exceptionOrNull() is StrongVersionUnavailable)
        version = "\"one\""
        fresh = "another-device"
        assertEquals(412, (runCatching { dav.delete(url, weak) }.exceptionOrNull() as HttpFailure).code)
        original = fresh
        val known = listOf(Binding(url,1,1,weak,"hash","first"))
        assertEquals(fresh, dav.listCached(known).getValue(url).ics)
    }

    @Test fun customEndpointAndBasicChallenge() {
        val server = "https://sample.invalid/caldav/"
        val url = "https://sample.invalid/collection/"
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals(url + "a.ics", req.url.toString())
            assertNull(req.header("Authorization"))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("ok")
                .code(204).header("ETag", "\"one\"").body("".toResponseBody()).build()
        }
        val dav = Dav("fixture", "demo", url, transport, server)
        val req = Request.Builder().url(server).build()
        assertEquals("Basic Zml4dHVyZTpkZW1v", dav.auth(req, Challenge("Basic", "Calendar"), 1))
        assertEquals("\"one\"", dav.put(url + "a.ics", "new", null).etag)
        assertTrue(runCatching { dav.put(SERVER + "file.ics", "new", null) }.isFailure)
    }

    @Test fun onlyChangedResourcesRequestBodies() {
        val url = SERVER+"calendars/demo/primary/"
        val first = url+"a.ics"
        val second = url+"b.ics"
        val tag = "\"one\""
        var calls=0
        var changed=false
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val buf = Buffer()
            chain.request().body!!.writeTo(buf)
            val xml = buf.readUtf8()
            val batched = "calendar-multiget" in xml
            val response = if (batched) {
                assertFalse("a.ics" in xml)
                assertTrue("b.ics" in xml)
                "<d:response><d:href>$second</d:href><d:getetag>\"two\"</d:getetag><c:calendar-data>new</c:calendar-data></d:response>"
            } else {
                assertFalse("calendar-data" in xml)
                val next = if (changed) "\"two\"" else tag
                "<d:response><d:href>$first</d:href><d:getetag>$tag</d:getetag></d:response>" +
                    "<d:response><d:href>$second</d:href><d:getetag>$next</d:getetag></d:response>"
            }
            val body = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">$response</d:multistatus>"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("ok")
                .code(207).body(body.toResponseBody()).build()
        }
        val dav = Dav("demo","unused",url,transport,server = SERVER)
        val known = listOf(Binding(first,1,1,tag,"a","oldA"),Binding(second,2,1,tag,"b","oldB"))
        assertEquals("oldB",dav.listCached(known)[second]!!.ics)
        assertEquals(1,calls)
        changed=true
        val merged = dav.listCached(known)
        assertEquals(3,calls)
        assertEquals("oldA",merged[first]!!.ics)
        assertEquals("new",merged[second]!!.ics)
    }
}
