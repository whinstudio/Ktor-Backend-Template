package io.cmpose.backendtemplate

import io.cmpose.backendtemplate.auth.VerifiedIdentity
import io.cmpose.backendtemplate.auth.identityHash
import io.cmpose.backendtemplate.files.StoredFiles
import io.cmpose.backendtemplate.users.AccountDeletedException
import io.cmpose.backendtemplate.users.DeletedIdentities
import io.cmpose.backendtemplate.users.UserIdentities
import io.cmpose.backendtemplate.users.UserRepository
import io.cmpose.backendtemplate.users.Users
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountDeletionTest {
    @Serializable
    private data class Me(val id: String, val email: String?, val displayName: String?)

    @Serializable
    private data class Uploaded(val id: String, val mime: String, val size: Long)

    private lateinit var dir: Path

    @BeforeTest
    fun clean() {
        TestDb.reset()
        dir = tempDir("account-test")
    }

    private val alice = TestKeys.token(sub = "alice")
    private val bob = TestKeys.token(sub = "bob")

    private suspend fun HttpClient.deleteMe(token: String): HttpResponse = delete("/api/v1/me") { bearerAuth(token) }

    private fun rowsOf(user: String) = transaction(TestDb.database) {
        val id = UUID.fromString(user)
        listOf(
            Users.selectAll().where { Users.id eq id }.count(),
            UserIdentities.selectAll().where { UserIdentities.userId eq id }.count(),
            // cmpose:sharing-off: StoredFiles.selectAll().where { StoredFiles.ownerId eq id }.count(),
            StoredFiles.selectAll().where { StoredFiles.uploadedBy eq id }.count(),
        )
    }

    private fun storedNames() = dir.listDirectoryEntries().map { it.name }.toSet()

    @Test
    fun deletionRemovesRowsAndFilesAndKeepsOthers() = testApplication {
        application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
        val client = jsonClient()
        val aliceId = client.me(alice).body<Me>().id
        val bobId = client.me(bob).body<Me>().id
        repeat(2) { assertEquals(HttpStatusCode.Created, client.upload(alice).status) }
        val bobFile = client.upload(bob).body<Uploaded>().id
        val bobNames = storedNames().also { assertEquals(3, it.size) } - transaction(TestDb.database) {
            // cmpose:sharing-off: StoredFiles.selectAll().where { StoredFiles.ownerId eq UUID.fromString(aliceId) }
            StoredFiles.selectAll().where { StoredFiles.uploadedBy eq UUID.fromString(aliceId) }
                .map { it[StoredFiles.path] }.toSet()
        }

        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)

        assertEquals(listOf(0L, 0L, 0L), rowsOf(aliceId))
        assertEquals(listOf(1L, 1L, 1L), rowsOf(bobId))
        assertEquals(bobNames, storedNames())
        assertEquals(bobId, client.me(bob).body<Me>().id)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/files/$bobFile") { bearerAuth(bob) }.status)
    }

    private fun userCount() = transaction(TestDb.database) { Users.selectAll().count() }

    private suspend fun assertAccountDeleted(response: HttpResponse) {
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals("ACCOUNT_DELETED", response.errorCode())
        assertEquals("Bearer", response.headers[HttpHeaders.WWWAuthenticate])
    }

    // Moves the recorded deletion [seconds] into the past, as if it had happened that long ago.
    private fun backdateDeletion(seconds: Long) =
        TestDb.execute("UPDATE deleted_identities SET deleted_at = deleted_at - ${seconds * 1_000}")

    private fun nowSeconds() = System.currentTimeMillis() / 1_000

    @Test
    fun sameSessionAfterDeletionIs401AccountDeletedAndCreatesNoUser() = testApplication {
        application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
        val client = jsonClient()
        client.me(alice)
        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)
        assertAccountDeleted(client.me(alice))
        assertAccountDeleted(client.upload(alice))
        // A refreshed token of the same sign-in: a new `iat`, the same `auth_time`.
        assertAccountDeleted(client.me(TestKeys.token(sub = "alice", authTime = nowSeconds() - 1)))
        assertEquals(0L, userCount())
        assertEquals(emptySet(), storedNames())
    }

    @Test
    fun theRecordHoldsAHashAndATimeOnly() = testApplication {
        application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
        val client = jsonClient()
        client.me(TestKeys.token(sub = "alice", email = "alice@example.com"))
        val before = System.currentTimeMillis()
        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)
        val row = transaction(TestDb.database) { DeletedIdentities.selectAll().single() }
        assertEquals(identityHash("firebase", "alice"), row[DeletedIdentities.identityHash])
        assertTrue(row[DeletedIdentities.deletedAt] in before..System.currentTimeMillis())
        val stored = row.toString()
        listOf("alice", "example.com").forEach { assertFalse(it in stored, "the record keeps [$it]: $stored") }
    }

    @Test
    fun aSignInAfterTheDeletionStartsANewAccount() = testApplication {
        application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
        val client = jsonClient()
        val before = client.me(alice).body<Me>().id
        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)
        backdateDeletion(seconds = 10 * 60)
        // Signed in before the deletion (and refreshed since): still refused.
        assertAccountDeleted(client.me(TestKeys.token(sub = "alice", authTime = nowSeconds() - 20 * 60)))

        val signedInAgain = TestKeys.token(sub = "alice", authTime = nowSeconds() - 1)
        val after = client.me(signedInAgain).body<Me>().id
        assertNotEquals(before, after)
        assertEquals(listOf(0L, 0L, 0L), rowsOf(before))
        assertEquals(listOf(1L, 1L, 0L), rowsOf(after))
        assertEquals(0L, transaction(TestDb.database) { DeletedIdentities.selectAll().count() })
    }

    @Test
    fun aSignInWithinTheClockSkewOfTheDeletionIsStillRefused() = testApplication {
        val config = testConfig().copy(filesDir = dir.toString(), jwtClockSkewSeconds = 60)
        application { module(authDeps(config = config)) }
        val client = jsonClient()
        client.me(alice)
        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)
        backdateDeletion(seconds = 30)
        assertAccountDeleted(client.me(TestKeys.token(sub = "alice", authTime = nowSeconds())))
        assertEquals(0L, userCount())
    }

    @Test
    fun anIdentityWithoutASignInTimeIsRefusedOnceDeleted() {
        val users = UserRepository(TestDb.database)
        val identity = VerifiedIdentity("firebase", "alice", email = null, emailVerified = false, name = null)
        users.delete(users.resolveOrCreate(identity))
        assertFailsWith<AccountDeletedException> { users.resolveOrCreate(identity) }
        users.resolveOrCreate(identity.copy(authTime = nowSeconds() + 1))
        assertEquals(1L, userCount())
    }

    @Test
    fun deletingTwiceIsStill204() = testApplication {
        application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
        val client = jsonClient()
        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)
        assertEquals(HttpStatusCode.NoContent, client.deleteMe(alice).status)
        assertNull(client.deleteMe(alice).headers[HttpHeaders.WWWAuthenticate])
        assertEquals(0L, userCount())
    }

    @Test
    fun withoutTokenIs401() = testApplication {
        application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().delete("/api/v1/me").status)
    }
}
