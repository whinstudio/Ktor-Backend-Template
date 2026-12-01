package io.cmpose.backendtemplate

import io.cmpose.backendtemplate.feature.sample.ItemDraft
import io.cmpose.backendtemplate.feature.sample.ItemResponse
import io.cmpose.backendtemplate.feature.sample.Items
import io.cmpose.backendtemplate.sharing.Role
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemRoutesTest {
    @BeforeTest
    fun clean() = TestDb.reset()

    /** The app with an item quota of [maxItems] (0, the default: off). */
    private fun withApp(maxItems: Int = 0, block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) =
        testApplication {
            // cmpose:sharing-off: val config = testConfig().copy(maxItemsPerUser = maxItems)
            val config = testConfig().copy(maxItemsPerSpace = maxItems)
            application { module(authDeps(config = config)) }
            block(jsonClient())
        }

    private fun rowCount() = transaction(TestDb.database) { Items.selectAll().count() }

    private suspend fun assertItemQuotaExceeded(response: HttpResponse) {
        assertEquals(HttpStatusCode.Conflict, response.status)
        val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject
        assertEquals("QUOTA_EXCEEDED", error["code"]!!.jsonPrimitive.content)
        assertEquals("items", error["quota"]?.jsonPrimitive?.content)
    }

    private val alice = TestKeys.token(sub = "alice")

    @Test
    fun createListGetUpdateAndDelete() = withApp { client ->
        val created = client.createItem(alice, ItemDraft("  Milk  ", note = "2 litres", dueDate = 1_700_000_000_000))
        assertEquals("Milk", created.title)
        assertEquals("2 litres", created.note)
        assertEquals(1_700_000_000_000, created.dueDate)

        assertEquals(listOf(created), client.itemPage(alice).items)
        assertEquals(created, client.getItem(alice, created.id).body<ItemResponse>())

        val patched = client.patchItem(alice, created.id, """{"title":"Bread","note":null}""")
        assertEquals(HttpStatusCode.OK, patched.status)
        val updated = patched.body<ItemResponse>()
        assertEquals("Bread", updated.title)
        assertNull(updated.note)
        assertEquals(created.dueDate, updated.dueDate)
        assertEquals(created.createdAt, updated.createdAt)
        assertTrue(updated.updatedAt >= created.updatedAt)
        assertEquals(updated, client.getItem(alice, created.id).body<ItemResponse>())

        val untouched = client.patchItem(alice, created.id, "{}").body<ItemResponse>()
        assertEquals(updated.copy(updatedAt = untouched.updatedAt), untouched)

        assertEquals(HttpStatusCode.NoContent, client.deleteItem(alice, created.id).status)
        assertEquals(HttpStatusCode.NotFound, client.getItem(alice, created.id).status)
        assertEquals(HttpStatusCode.NotFound, client.deleteItem(alice, created.id).status)
        assertTrue(client.itemPage(alice).items.isEmpty())
        assertEquals(0L, rowCount())
    }

    @Test
    fun pagesWithLimitAndCursor() = withApp { client ->
        val ids = (1..3).map { client.createItem(alice, ItemDraft("Item $it")).id }.toSet()
        val first = client.itemPage(alice, "limit=2")
        assertEquals(2, first.items.size)
        val cursor = assertNotNull(first.nextCursor)
        val second = client.itemPage(alice, "limit=2&cursor=$cursor")
        assertEquals(1, second.items.size)
        assertNull(second.nextCursor)
        assertEquals(ids, (first.items + second.items).map { it.id }.toSet())
        // Newest first: each page continues where the last one stopped.
        val all = client.itemPage(alice).items
        assertEquals(all.map { it.id }, (first.items + second.items).map { it.id })
        assertTrue(all.zipWithNext().all { (a, b) -> a.createdAt >= b.createdAt })
    }

    @Test
    fun exactlyOneFullPageHasNoNextCursor() = withApp { client ->
        repeat(2) { client.createItem(alice) }
        val page = client.itemPage(alice, "limit=2")
        assertEquals(2, page.items.size)
        assertNull(page.nextCursor)
    }

    @Test
    fun recentIsTheNewestTwentyInThePagedOrder() = withApp { client ->
        repeat(23) { client.createItem(alice, ItemDraft("Item $it")) }
        val recent = client.recentItems(alice)
        assertEquals(20, recent.size)
        assertEquals(client.itemPage(alice, "limit=20").items, recent)
    }

    @Test
    fun recentReturnsAllOfAShortList() = withApp { client ->
        repeat(3) { client.createItem(alice, ItemDraft("Item $it")) }
        // An unknown query parameter is ignored.
        assertEquals(client.itemPage(alice).items, client.recentItems(alice, "limit=1"))
    }

    @Test
    fun recentOfNothingIsAnEmptyArray() = withApp { client ->
        val response = client.listRecentItems(alice)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("[]", response.bodyAsText())
    }

    @Test
    fun recentIsNotAnItemId() = withApp { client ->
        val item = client.createItem(alice)
        assertEquals(listOf(item), client.recentItems(alice))
        assertEquals(HttpStatusCode.NotFound, client.patchItem(alice, "recent", "{}").status)
        assertEquals(HttpStatusCode.NotFound, client.deleteItem(alice, "recent").status)
        assertEquals(1L, rowCount())
    }

    @Test
    fun everyRouteNeedsAToken() = withApp { client ->
        val id = client.createItem(alice).id
        listOf(
            client.get("/api/v1/items"),
            client.get("/api/v1/items/recent"),
            client.post("/api/v1/items"),
            client.get("/api/v1/items/$id"),
            client.patch("/api/v1/items/$id"),
            client.delete("/api/v1/items/$id"),
            client.get("/api/v1/items/$id") { bearerAuth("not-a-token") },
        ).forEach { assertEquals(HttpStatusCode.Unauthorized, it.status) }
        assertEquals(1L, rowCount())
    }

    @Test
    fun deletingTheAccountDeletesTheItems() = withApp { client ->
        repeat(2) { client.createItem(alice) }
        val bob = TestKeys.token(sub = "bob")
        client.createItem(bob)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/me") { bearerAuth(alice) }.status)
        assertEquals(1L, rowCount())
        assertEquals(1, client.itemPage(bob).items.size)
        assertEquals(1, client.recentItems(bob).size)
    }

    @Test
    fun itemPastTheQuotaIs409() = withApp(maxItems = 2) { client ->
        repeat(2) { client.createItem(alice) }
        assertItemQuotaExceeded(client.postItem(alice, ItemDraft("Bread")))
        assertEquals(2L, rowCount())
        // The quota counts each owner's items on their own: another user still creates.
        client.createItem(TestKeys.token(sub = "bob"))
        assertEquals(3L, rowCount())
    }

    @Test
    fun deletingAnItemMakesRoomForANewOne() = withApp(maxItems = 2) { client ->
        val first = client.createItem(alice)
        client.createItem(alice)
        assertItemQuotaExceeded(client.postItem(alice, ItemDraft("Bread")))
        assertEquals(HttpStatusCode.NoContent, client.deleteItem(alice, first.id).status)
        client.createItem(alice, ItemDraft("Bread"))
        assertEquals(2L, rowCount())
    }

    @Test
    fun zeroItemQuotaIsOff() = withApp(maxItems = 0) { client ->
        repeat(3) { client.createItem(alice) }
        assertEquals(3L, rowCount())
    }

    @Test
    fun concurrentCreatesCannotPassTheItemQuota() = assertNoDeadlock {
        withApp(maxItems = 2) { client ->
            client.createItem(alice)
            // Either create alone fits (2); both together (3) do not. One stops at its insert with the counted row
            // locked, the other at that lock; without the lock both would count 1 and stop at the insert.
            val responses = InsertGate("items").use { gate ->
                coroutineScope {
                    val creates = List(2) { async { client.postItem(alice, ItemDraft("Bread")) } }
                    gate.awaitWaiting(2)
                    gate.close()
                    creates.awaitAll()
                }
            }
            assertEquals(
                listOf(HttpStatusCode.Created, HttpStatusCode.Conflict),
                responses.map { it.status }.sortedBy { it.value },
            )
            assertItemQuotaExceeded(responses.single { it.status == HttpStatusCode.Conflict })
        }
        assertEquals(2L, rowCount())
    }

    // cmpose:sharing
    @Test
    fun theItemQuotaCountsEachSpaceOnItsOwn() = withApp(maxItems = 2) { client ->
        val bob = TestKeys.token(sub = "bob")
        val space = client.sharedSpace(alice, "Trip", bob to Role.EDITOR)
        repeat(2) { client.createItem(alice) }
        assertItemQuotaExceeded(client.postItem(alice, ItemDraft("Bread")))
        // Another space of the same owner has room of its own, whoever writes to it.
        client.createItem(bob, ItemDraft("Tent", spaceId = space.id))
        client.createItem(alice, ItemDraft("Map", spaceId = space.id))
        assertItemQuotaExceeded(client.postItem(bob, ItemDraft("Stove", spaceId = space.id)))
        assertEquals(4L, rowCount())
    }

    @Test
    fun itemsLiveInTheChosenSpace() = withApp { client ->
        val bob = TestKeys.token(sub = "bob")
        val carol = TestKeys.token(sub = "carol")
        val space = client.sharedSpace(alice, "Trip", bob to Role.VIEWER, carol to Role.EDITOR)
        val personal = client.createItem(alice)
        assertEquals(client.personalSpace(alice).id, personal.spaceId)

        val shared = client.createItem(carol, ItemDraft("Tent", spaceId = space.id))
        assertEquals(space.id, shared.spaceId)
        assertEquals(listOf(shared), client.itemPage(bob, "spaceId=${space.id}").items)
        assertEquals(listOf(personal), client.itemPage(alice).items)
        assertEquals(listOf(shared), client.itemPage(alice, "spaceId=${space.id}").items)
        assertTrue(client.itemPage(carol).items.isEmpty())
        assertEquals(listOf(shared), client.recentItems(bob, "spaceId=${space.id}"))
        assertEquals(listOf(personal), client.recentItems(alice))
        assertTrue(client.recentItems(carol).isEmpty())

        val renamed = client.patchItem(carol, shared.id, """{"title":"Big tent"}""")
        assertEquals(HttpStatusCode.OK, renamed.status)
        assertEquals("Big tent", client.getItem(bob, shared.id).body<ItemResponse>().title)
        assertEquals(HttpStatusCode.NoContent, client.deleteItem(alice, shared.id).status)
    }

    @Test
    fun deletingASpaceDeletesItsItems() = withApp { client ->
        val space = client.createSpace(alice, "Trip")
        client.createItem(alice, ItemDraft("Tent", spaceId = space.id))
        client.createItem(alice)
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/spaces/${space.id}") { bearerAuth(alice) }.status)
        assertEquals(1L, rowCount())
    }
    // /cmpose:sharing
}
