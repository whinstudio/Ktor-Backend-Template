package io.cmpose.backendtemplate

import io.cmpose.backendtemplate.plugins.badRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class JsonConcurrencyTest {
    @BeforeTest
    fun reset() = TestDb.reset()

    /** Holds `POST /test/held` calls after their body is parsed: each reports on [parsed], then waits for [open]. */
    private class Gate {
        val parsed = Channel<Unit>(Channel.UNLIMITED)
        val open = CompletableDeferred<Unit>()
    }

    private fun withApp(maxConcurrentJsonBodies: Int, block: suspend ApplicationTestBuilder.(Gate) -> Unit) =
        testApplication {
            val gate = Gate()
            application {
                module(authDeps(config = testConfig().copy(maxConcurrentJsonBodies = maxConcurrentJsonBodies)))
                testRoutes()
                routing {
                    post("/test/held") {
                        val body = call.receive<Echo>()
                        gate.parsed.send(Unit)
                        gate.open.await()
                        call.respond(body)
                    }
                    post("/test/rejected") {
                        call.receive<Echo>()
                        badRequest("Invalid input")
                    }
                }
            }
            block(gate)
        }

    private suspend fun HttpClient.postJson(path: String, json: String = """{"name":"a"}"""): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            setBody(json)
        }

    private suspend fun Gate.awaitParsed(count: Int) = withTimeout(10.seconds) { repeat(count) { parsed.receive() } }

    @Test
    fun overTheCapIs503RequestsBusyAtOnceWhileOtherRequestsPass() = withApp(maxConcurrentJsonBodies = 2) { gate ->
        val token = TestKeys.token(sub = "alice")
        coroutineScope {
            val first = async { client.postJson("/test/held") }
            val second = async { client.postJson("/test/held") }
            gate.awaitParsed(2)

            val busy = withTimeout(10.seconds) { client.postJson("/test/echo") }
            assertEquals(HttpStatusCode.ServiceUnavailable, busy.status)
            assertEquals("REQUESTS_BUSY", busy.errorCode())
            assertEquals("5", busy.headers[HttpHeaders.RetryAfter])

            withTimeout(10.seconds) {
                assertEquals(HttpStatusCode.OK, client.get("/health").status)
                assertEquals(HttpStatusCode.OK, client.get("/ready").status)
                val whoami = client.get("/test/whoami") { bearerAuth(token) }
                assertEquals(HttpStatusCode.OK, whoami.status)
            }

            gate.open.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
            assertEquals(HttpStatusCode.OK, second.await().status)
        }
        assertEquals(HttpStatusCode.OK, client.postJson("/test/echo").status)
    }

    @Test
    fun aFailedCallGivesItsPermitBack() = withApp(maxConcurrentJsonBodies = 1) { _ ->
        repeat(3) {
            assertEquals(HttpStatusCode.BadRequest, client.postJson("/test/echo", "{").status)
            assertEquals(HttpStatusCode.BadRequest, client.postJson("/test/rejected").status)
        }
        val response = client.postJson("/test/echo")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"name":"a"}""", response.bodyAsText())
    }

    @Test
    fun multipartAndBodilessRequestsAreNotCounted() = withApp(maxConcurrentJsonBodies = 1) { gate ->
        coroutineScope {
            val held = async { client.postJson("/test/held") }
            gate.awaitParsed(1)

            withTimeout(10.seconds) {
                val upload = client.post("/test/upload") {
                    contentType(ContentType.MultiPart.FormData.withParameter("boundary", "b"))
                    setBody(ByteArray(100))
                }
                assertEquals(HttpStatusCode.OK, upload.status)
                assertEquals(HttpStatusCode.OK, client.get("/test/ping").status)
                assertEquals(HttpStatusCode.ServiceUnavailable, client.postJson("/test/echo").status)
            }

            gate.open.complete(Unit)
            assertEquals(HttpStatusCode.OK, held.await().status)
        }
    }
}
