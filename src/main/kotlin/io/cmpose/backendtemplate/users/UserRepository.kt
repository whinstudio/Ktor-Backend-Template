package io.cmpose.backendtemplate.users

import io.cmpose.backendtemplate.auth.VerifiedIdentity
import io.cmpose.backendtemplate.auth.identityHash
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.insertIgnore
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.jetbrains.exposed.sql.upsert
import org.jetbrains.exposed.sql.vendors.ForUpdateOption
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Our own id for a user; a provider's subject (the Firebase uid) is only mapped to it, never used in its place. */
@JvmInline
value class UserId(val value: UUID) {
    override fun toString() = value.toString()
}

/** Longest display name after trimming. */
const val MAX_DISPLAY_NAME = 80

// Mirror db/migration/V1__core.sql; Flyway owns the schema, these objects only describe it to Exposed.

/**
 * Locks [id]'s user row until the transaction ends; needs a transaction. Whatever counts against that user's quota is
 * counted after this, so two writes cannot both pass on the same count, and account deletion (which locks the row
 * `FOR UPDATE`) waits. The lock is `FOR NO KEY UPDATE`: it leaves free the key-share lock that a foreign key takes on
 * the row, so a write whose insert points at a user another write has locked cannot deadlock with it.
 */
internal fun lockUser(id: UUID) {
    Users.select(Users.id).where { Users.id eq id }
        .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate)
        .toList()
}

object Users : Table("users") {
    val id = uuid("id")
    val createdAt = long("created_at")
    /** Added by V4__profile.sql. */
    val displayName = text("display_name").nullable()
    override val primaryKey = PrimaryKey(id)
}

object UserIdentities : Table("user_identities") {
    val provider = text("provider")
    val subject = text("subject")
    val userId = uuid("user_id").references(Users.id, onDelete = ReferenceOption.CASCADE)
    val email = text("email").nullable()
    override val primaryKey = PrimaryKey(provider, subject)
}

/** Added by V6__deleted_accounts.sql: the [identityHash] of each identity of a deleted account, and when it went. */
object DeletedIdentities : Table("deleted_identities") {
    val identityHash = text("identity_hash")
    val deletedAt = long("deleted_at")
    override val primaryKey = PrimaryKey(identityHash)
}

/** The token's identity belongs to an account deleted after the token's sign-in: no new account is created for it. */
class AccountDeletedException : RuntimeException("Account deleted")

/**
 * Users and their sign-in identities. [clockSkewSeconds] (`JWT_CLOCK_SKEW_SECONDS`) is how far the sign-in time of a
 * token may be off from this server's clock; see [resolveOrCreate].
 */
class UserRepository(
    private val db: Database,
    private val clockSkewSeconds: Long = 0,
    // cmpose:sharing
    /** Runs in the transaction that creates a user, so a new user never exists without it (the personal space). */
    private val onCreated: (UserId) -> Unit = {},
    // /cmpose:sharing
) {
    /**
     * The user [identity] maps to, created with a new id on first sight. Only a verified email is stored: the stored
     * email follows a token whose email is verified, a token with an unverified email clears it (nobody can claim an
     * address they do not control), and a token without one keeps the stored value.
     *
     * An identity whose account was deleted ([delete]) gets no new account from a token of a sign-in before the
     * deletion: the token's `auth_time` ([VerifiedIdentity.authTime]) at or before the deletion time plus
     * [clockSkewSeconds], or unknown, throws [AccountDeletedException]. Refreshing a token keeps its `auth_time`, so a
     * session that outlived the deletion stays refused however long the app keeps refreshing it. A sign-in after the
     * deletion (a later `auth_time`) is the user coming back: the record of the deletion goes and a new, empty account
     * starts. (Deleting the Firebase user, as the app does after the deletion, makes a new sign-up a new uid anyway.)
     *
     * Safe under concurrent first requests: the identity insert is `ON CONFLICT DO NOTHING`, and the loser of the race
     * drops the user row it created and reads the winner's mapping.
     */
    fun resolveOrCreate(identity: VerifiedIdentity): UserId = transaction(db) {
        val verifiedEmail = identity.email?.takeIf { identity.emailVerified }
        existing(identity)?.let { (user, email) ->
            if (identity.email != null && verifiedEmail != email) updateEmail(identity, verifiedEmail)
            return@transaction user
        }
        refuseIfDeleted(identity)
        val user = UUID.randomUUID()
        Users.insert {
            it[id] = user
            it[createdAt] = System.currentTimeMillis()
        }
        val mapped = UserIdentities.insertIgnore {
            it[provider] = identity.provider
            it[subject] = identity.subject
            it[userId] = user
            it[email] = verifiedEmail
        }.insertedCount > 0
        if (mapped) {
            // cmpose:sharing
            onCreated(UserId(user))
            // /cmpose:sharing
            UserId(user)
        } else {
            Users.deleteWhere { id eq user }
            checkNotNull(existing(identity)) { "identity mapping vanished during a concurrent insert" }.first
        }
    }

    /** The email of [user]'s identities (the first by provider), or null when none carries one. */
    fun email(user: UserId): String? = transaction(db) {
        UserIdentities.selectAll()
            .where { (UserIdentities.userId eq user.value) and UserIdentities.email.isNotNull() }
            .orderBy(UserIdentities.provider to SortOrder.ASC)
            .firstOrNull()
            ?.get(UserIdentities.email)
    }

    /** The name [user] chose to show, or null when they have not set one. */
    fun displayName(user: UserId): String? = transaction(db) {
        Users.select(Users.displayName).where { Users.id eq user.value }.firstOrNull()?.get(Users.displayName)
    }

    /**
     * Sets (or, with null, clears) [user]'s display name; the caller has trimmed and checked it. [alongside] runs after
     * it in the same transaction, so when [alongside] throws, the name stays as it was. Repository calls inside it join
     * this transaction because nested transactions are off (Exposed's default); turning on `useNestedTransactions`
     * would give them savepoints of their own. Keep it to database work: it runs again if the transaction is retried.
     */
    fun setDisplayName(user: UserId, name: String?, alongside: () -> Unit = {}) {
        transaction(db) {
            Users.update({ Users.id eq user.value }) { it[displayName] = name }
            alongside()
        }
    }

    /**
     * Removes the user row; ON DELETE CASCADE removes its identity mappings and whatever else points at it. Each of its
     * identities is recorded as deleted (its [identityHash] and the time, nothing else), so a token from a sign-in
     * before now creates no new user (see [resolveOrCreate]). A user that does not exist is a no-op.
     */
    fun delete(user: UserId) {
        delete(user) { }
    }

    /**
     * Like [delete], but first runs [collect] (e.g. reading the paths of the user's files) in the same transaction,
     * with the user row locked: a row that points at the user and is added concurrently is either seen by [collect] or
     * fails its foreign key afterwards. Returns what [collect] returned.
     */
    fun <T> delete(user: UserId, collect: () -> T): T = transaction(db) {
        Users.selectAll().where { Users.id eq user.value }.forUpdate().firstOrNull()
        val collected = collect()
        recordDeletion(user, System.currentTimeMillis())
        Users.deleteWhere { id eq user.value }
        collected
    }

    // Needs a transaction; a deletion recorded earlier for the same identity takes the new time.
    private fun recordDeletion(user: UserId, at: Long) {
        UserIdentities.select(UserIdentities.provider, UserIdentities.subject)
            .where { UserIdentities.userId eq user.value }
            .map { identityHash(it[UserIdentities.provider], it[UserIdentities.subject]) }
            .forEach { hash ->
                DeletedIdentities.upsert {
                    it[DeletedIdentities.identityHash] = hash
                    it[deletedAt] = at
                }
            }
    }

    // Needs a transaction; see [resolveOrCreate] for the rule.
    private fun refuseIfDeleted(identity: VerifiedIdentity) {
        val hash = identityHash(identity.provider, identity.subject)
        val deletedAt = DeletedIdentities.select(DeletedIdentities.deletedAt)
            .where { DeletedIdentities.identityHash eq hash }
            .singleOrNull()
            ?.get(DeletedIdentities.deletedAt)
            ?: return
        val signedInAt = identity.authTime?.let { TimeUnit.SECONDS.toMillis(it) }
        if (signedInAt == null || signedInAt <= deletedAt + TimeUnit.SECONDS.toMillis(clockSkewSeconds)) {
            throw AccountDeletedException()
        }
        DeletedIdentities.deleteWhere { DeletedIdentities.identityHash eq hash }
    }

    private fun existing(identity: VerifiedIdentity): Pair<UserId, String?>? = UserIdentities.selectAll()
        .where { (UserIdentities.provider eq identity.provider) and (UserIdentities.subject eq identity.subject) }
        .firstOrNull()
        ?.let { UserId(it[UserIdentities.userId]) to it[UserIdentities.email] }

    private fun updateEmail(identity: VerifiedIdentity, verifiedEmail: String?) {
        UserIdentities.update({
            (UserIdentities.provider eq identity.provider) and (UserIdentities.subject eq identity.subject)
        }) { it[email] = verifiedEmail }
    }
}
