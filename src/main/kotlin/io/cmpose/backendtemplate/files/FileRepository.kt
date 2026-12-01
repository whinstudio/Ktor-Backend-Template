package io.cmpose.backendtemplate.files

import io.cmpose.backendtemplate.plugins.Quota
import io.cmpose.backendtemplate.plugins.isForeignKeyViolation
import io.cmpose.backendtemplate.plugins.notFound
import io.cmpose.backendtemplate.plugins.quotaExceeded
import io.cmpose.backendtemplate.sharing.Spaces
import io.cmpose.backendtemplate.users.UserId
import io.cmpose.backendtemplate.users.Users
import io.cmpose.backendtemplate.users.lockUser
import org.jetbrains.exposed.sql.AndOp
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.JoinType
import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.count
import org.jetbrains.exposed.sql.deleteWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.sum
import org.jetbrains.exposed.sql.transactions.transaction
import java.sql.SQLException
import java.util.UUID

// Mirrors db/migration/V1__core.sql; Flyway owns the schema.
object StoredFiles : Table("files") {
    val id = uuid("id")
    // cmpose:sharing-off: val ownerId = uuid("owner_id").references(Users.id, onDelete = ReferenceOption.CASCADE)
    val spaceId = uuid("space_id")
    // cmpose:sharing
    val uploadedBy = uuid("uploaded_by").references(Users.id, onDelete = ReferenceOption.SET_NULL).nullable()
    // /cmpose:sharing
    val path = text("path")
    val mime = text("mime")
    val size = long("size")
    val createdAt = long("created_at")
    override val primaryKey = PrimaryKey(id)
}

/** A file row: [path] is the [FileStore] path; [mime] is the type sniffed from the bytes. */
data class StoredFile(
    val id: UUID,
    // cmpose:sharing-off: val ownerId: UserId,
    val spaceId: UUID,
    // cmpose:sharing
    val uploadedBy: UserId?,
    // /cmpose:sharing
    val path: String,
    val mime: String,
    val size: Long,
)

// cmpose:sharing-off: /** File rows; every lookup takes the caller: another user's file is not found. */
/** File rows. Lookups check nothing: callers check the caller's role in the file's space first (`requireRole`). */
class FileRepository(
    private val db: Database,
    private val maxStorageBytesPerUser: Long = 0,
    private val maxFilesPerUser: Int = 0,
) {
    /**
     * Adds the row, or throws a 409 `QUOTA_EXCEEDED` when it would take its user past a quota: `files` for the count,
     * `storage` for the bytes. A 404 when the row it points at was deleted after the caller's role was checked: the
     * foreign key refuses the insert.
     */
    fun add(file: StoredFile) {
        transaction(db) {
            if (maxStorageBytesPerUser > 0 || maxFilesPerUser > 0) checkQuotas(file)
            try {
                insert(file)
            } catch (e: SQLException) {
                if (e.isForeignKeyViolation()) notFound() else throw e
            }
        }
    }

    private fun insert(file: StoredFile) {
        StoredFiles.insert {
            it[id] = file.id
            // cmpose:sharing-off: it[ownerId] = file.ownerId.value
            it[spaceId] = file.spaceId
            // cmpose:sharing
            it[uploadedBy] = file.uploadedBy?.value
            // /cmpose:sharing
            it[path] = file.path
            it[mime] = file.mime
            it[size] = file.size
            it[createdAt] = System.currentTimeMillis()
        }
    }

    /**
     * Refuses [file] when its user already has [maxFilesPerUser] files, or when their stored bytes plus its own would
     * pass [maxStorageBytesPerUser]; `0` turns either off. That user's row is locked first ([lockUser]), so two uploads
     * cannot both pass on the same count or total.
     */
    private fun checkQuotas(file: StoredFile) {
        // cmpose:sharing
        // The space's owner pays, whoever uploaded (an editor's file counts against them), over every space they own.
        // A space deleted since the caller's role was checked is a 404, not a 500.
        val space = Spaces.select(Spaces.ownerId).where { Spaces.id eq file.spaceId }.singleOrNull()
        // /cmpose:sharing
        // cmpose:sharing-off: val charged = file.ownerId.value
        val charged = space?.get(Spaces.ownerId) ?: notFound()
        lockUser(charged)
        val total = StoredFiles.size.sum()
        val count = StoredFiles.id.count()
        // cmpose:sharing-off: val used = StoredFiles.select(total, count)
        val used = StoredFiles.join(Spaces, JoinType.INNER, StoredFiles.spaceId, Spaces.id).select(total, count)
            // cmpose:sharing-off: .where { StoredFiles.ownerId eq charged }
            .where { Spaces.ownerId eq charged }
            .single()
        if (maxFilesPerUser > 0 && used[count] >= maxFilesPerUser) quotaExceeded(Quota.FILES)
        if (maxStorageBytesPerUser > 0 && (used[total] ?: 0L) + file.size > maxStorageBytesPerUser) {
            quotaExceeded(Quota.STORAGE)
        }
    }

    // cmpose:sharing-off: /** The file [id] if [owner] owns it, else null. */
    /** The file [id], or null. */
    // cmpose:sharing-off: fun get(id: UUID, owner: UserId): StoredFile? = transaction(db) {
    fun get(id: UUID): StoredFile? = transaction(db) {
        // cmpose:sharing-off: StoredFiles.selectAll().where(row(id, owner)).singleOrNull()?.toStoredFile()
        StoredFiles.selectAll().where(row(id)).singleOrNull()?.toStoredFile()
    }

    // cmpose:sharing-off: /** False when there was no such file of [owner]'s. */
    /** False when there was no such file. */
    // cmpose:sharing-off: fun delete(id: UUID, owner: UserId): Boolean =
    fun delete(id: UUID): Boolean =
        // cmpose:sharing-off: transaction(db) { StoredFiles.deleteWhere { row(id, owner) } > 0 }
        transaction(db) { StoredFiles.deleteWhere { row(id) } > 0 }

    // cmpose:sharing-off: /** The store paths of every file [owner] owns (account deletion). */
    /** The store paths of every file in [spaces] (account deletion). */
    // cmpose:sharing-off: fun pathsOf(owner: UserId): List<String> = transaction(db) {
    fun pathsIn(spaces: List<UUID>): List<String> = transaction(db) {
        StoredFiles.select(StoredFiles.path)
            // cmpose:sharing-off: .where { StoredFiles.ownerId eq owner.value }
            .where { StoredFiles.spaceId inList spaces }
            .map { it[StoredFiles.path] }
    }

    /** Which of [paths] a file row points at (the orphan sweep); `files_path` indexes the column. */
    fun referenced(paths: Collection<String>): Set<String> {
        if (paths.isEmpty()) return emptySet()
        return transaction(db) {
            StoredFiles.select(StoredFiles.path).where { StoredFiles.path inList paths }
                .mapTo(HashSet()) { it[StoredFiles.path] }
        }
    }

    /** True when the `files` table has any row (the orphan sweep's check that this is the files' own database). */
    fun hasRows(): Boolean = transaction(db) { !StoredFiles.selectAll().limit(1).empty() }

    // cmpose:sharing-off: private fun row(id: UUID, owner: UserId) =
    private fun row(id: UUID) =
        // cmpose:sharing-off: AndOp(listOf(StoredFiles.id eq id, StoredFiles.ownerId eq owner.value))
        AndOp(listOf(StoredFiles.id eq id))

    private fun ResultRow.toStoredFile() = StoredFile(
        id = this[StoredFiles.id],
        // cmpose:sharing-off: ownerId = UserId(this[StoredFiles.ownerId]),
        spaceId = this[StoredFiles.spaceId],
        // cmpose:sharing
        uploadedBy = this[StoredFiles.uploadedBy]?.let(::UserId),
        // /cmpose:sharing
        path = this[StoredFiles.path],
        mime = this[StoredFiles.mime],
        size = this[StoredFiles.size],
    )
}
