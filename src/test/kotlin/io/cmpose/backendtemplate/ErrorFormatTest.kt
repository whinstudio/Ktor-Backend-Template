package io.cmpose.backendtemplate

import ch.qos.logback.classic.Level
import io.cmpose.backendtemplate.plugins.ErrorReporter
import io.cmpose.backendtemplate.plugins.FailedRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Every failure answers with `{"error":{"code","message","requestId"}}`; a 500 never carries detail. */
class ErrorFormatTest {
    private suspend fun HttpResponse.error(): JsonObject =
        Json.parseToJsonElement(bodyAsText()).jsonObject["error"]!!.jsonObject

    private suspend fun HttpResponse.errorCode() = error()["code"]!!.jsonPrimitive.content

    @Test
    fun unknownRouteIs404WithSharedBody() = testApplication {
        application { module(testDeps()) }
        val response = client.get("/nope") { header("X-Request-Id", "req-404") }
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("req-404", response.headers["X-Request-Id"])
        assertEquals(
            """{"error":{"code":"NOT_FOUND","message":"Not found","requestId":"req-404"}}""",
            response.bodyAsText(),
        )
    }

    @Test
    fun generatedRequestIdIsTheOneInTheBody() = testApplication {
        application { module(testDeps()) }
        val response = client.get("/nope")
        assertEquals(response.headers["X-Request-Id"], response.error()["requestId"]!!.jsonPrimitive.content)
    }

    @Test
    fun unexpectedErrorIs500WithoutDetail() {
        lateinit var body: String
        lateinit var status: HttpStatusCode
        val logs = capturedLogs {
            testApplication {
                application {
                    module(testDeps())
                    testRoutes()
                }
                val response = client.get("/test/boom") { header("X-Request-Id", "req-500") }
                status = response.status
                body = response.bodyAsText()
            }
        }
        assertEquals(HttpStatusCode.InternalServerError, status)
        assertEquals(
            """{"error":{"code":"INTERNAL","message":"Internal error","requestId":"req-500"}}""",
            body,
        )
        assertFalse(body.contains("password"))
        val error = logs.single { it.level == Level.ERROR }.formattedMessage
        assertTrue(error.startsWith("Unhandled error: java.lang.IllegalStateException"), error)
        assertEquals("java.lang.IllegalStateException", error.lines()[1], error)
        // The frames say where it failed: the route in TestRoutes.kt.
        assertTrue(Regex("\n\tat [^\n]+\\(TestRoutes\\.kt:\\d+\\)").containsMatchIn(error), error)
        logs.forEach { assertFalse(it.fullText().contains("password"), "log leaks the message: ${it.fullText()}") }
    }

    @Test
    fun anErrorReporterGetsTheErrorAndTheRequest() {
        val reported = mutableListOf<Pair<Throwable, FailedRequest>>()
        lateinit var status: HttpStatusCode
        testApplication {
            application {
                val reporter = ErrorReporter { e, request -> reported += e to request }
                module(AppDeps(testConfig(), testDeps().jwkProvider, db = null, errorReporter = reporter))
                testRoutes()
            }
            status = client.get("/test/boom") { header("X-Request-Id", "req-500") }.status
            // Handled errors are not reported.
            client.get("/test/missing")
            client.get("/test/invalid")
        }
        assertEquals(HttpStatusCode.InternalServerError, status)
        val (error, request) = reported.single()
        assertTrue(error is IllegalStateException)
        assertEquals(FailedRequest("req-500", "GET", "/test/boom"), request)
    }

    @Test
    fun aFailingErrorReporterDoesNotChangeTheAnswer() {
        lateinit var body: String
        val logs = capturedLogs {
            testApplication {
                application {
                    val failing = ErrorReporter { _, _ -> throw IllegalArgumentException("reporter secret") }
                    module(AppDeps(testConfig(), testDeps().jwkProvider, db = null, errorReporter = failing))
                    testRoutes()
                }
                body = client.get("/test/boom") { header("X-Request-Id", "req-500") }.bodyAsText()
            }
        }
        assertEquals("""{"error":{"code":"INTERNAL","message":"Internal error","requestId":"req-500"}}""", body)
        val warning = logs.single { it.level == Level.WARN && it.formattedMessage.startsWith("Error reporter failed") }
        assertEquals("Error reporter failed: java.lang.IllegalArgumentException", warning.formattedMessage)
        logs.forEach { assertFalse(it.fullText().contains("reporter secret"), it.fullText()) }
    }

    @Test
    fun unknownJsonFieldIs400() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.post("/test/echo") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"a","admin":true}""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("BAD_REQUEST", response.errorCode())
        assertEquals("Malformed request body", response.error()["message"]!!.jsonPrimitive.content)
    }

    @Test
    fun malformedJsonIs400() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.post("/test/echo") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":""")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("BAD_REQUEST", response.errorCode())
    }

    @Test
    fun validJsonPasses() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.post("/test/echo") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"a"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"name":"a"}""", response.bodyAsText())
    }

    @Test
    fun wrongContentTypeIs415() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.post("/test/echo") {
            contentType(ContentType.Text.Plain)
            setBody("name=a")
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, response.status)
        assertEquals("UNSUPPORTED_MEDIA_TYPE", response.errorCode())
    }

    @Test
    fun notFoundHelper() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.get("/test/missing")
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("NOT_FOUND", response.errorCode())
    }

    @Test
    fun badRequestHelperCarriesFields() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.get("/test/invalid") { header("X-Request-Id", "req-400") }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(
            """{"error":{"code":"BAD_REQUEST","message":"Invalid input","requestId":"req-400",""" +
                """"fields":[{"field":"name","message":"must not be blank"}]}}""",
            response.bodyAsText(),
        )
    }

    @Test
    fun quotaExceededIs409WithTheQuota() {
        lateinit var error: JsonObject
        lateinit var status: HttpStatusCode
        val logs = capturedLogs {
            testApplication {
                application {
                    module(testDeps())
                    testRoutes()
                }
                val response = client.get("/test/quota")
                status = response.status
                error = response.error()
            }
        }
        assertEquals(HttpStatusCode.Conflict, status)
        assertEquals("QUOTA_EXCEEDED", error["code"]!!.jsonPrimitive.content)
        assertEquals("Storage quota reached", error["message"]!!.jsonPrimitive.content)
        assertEquals("storage", error["quota"]!!.jsonPrimitive.content)
        assertTrue(error["requestId"]!!.jsonPrimitive.content.isNotEmpty())
        assertTrue(logs.any { it.level == Level.INFO && it.formattedMessage == "Quota exceeded (storage)" })
    }

    @Test
    fun otherErrorsCarryNoQuota() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        // Like `fields`, an unset quota is left out of the body, not written as null.
        assertFalse("quota" in client.get("/test/invalid").error())
        assertFalse("quota" in client.get("/test/missing").error())
    }

    @Test
    fun wrongMethodIs405() = testApplication {
        application {
            module(testDeps())
            testRoutes()
        }
        val response = client.post("/test/ping")
        assertEquals(HttpStatusCode.MethodNotAllowed, response.status)
        assertEquals("METHOD_NOT_ALLOWED", response.errorCode())
    }
}
