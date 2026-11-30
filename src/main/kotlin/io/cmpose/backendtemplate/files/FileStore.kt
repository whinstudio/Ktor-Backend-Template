package io.cmpose.backendtemplate.files

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Where uploaded bytes live. A stored path is what [write] returned; the database keeps it, never a client's name. */
interface FileStore {
    /** Stores [bytes] under a new random name and returns its path. */
    fun write(bytes: ByteArray): String

    /**
     * The bytes at [path], or null when no file is there.
     *
     * @throws IllegalArgumentException when [path] is not a path [write] could have returned
     */
    fun read(path: String): ByteArray?

    /**
     * Removes the file at [path]; a missing file is ignored.
     *
     * @throws IllegalArgumentException when [path] is not a path [write] could have returned
     */
    fun delete(path: String)

    /** Every path [write] returned whose file was last written before [cutoffMillis] (epoch ms); the orphan sweep. */
    fun storedBefore(cutoffMillis: Long): List<String>
}

// A random UUID (SecureRandom), so a name reveals nothing and cannot be guessed.
private val STORED_NAME = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

/**
 * Files directly under [root] (`FILES_DIR`, a named volume in production), each under a random name. Only names of
 * that form are accepted back, so no path can reach outside [root] (`../x`, absolute paths, sub-folders).
 */
class LocalDiskFileStore(root: Path) : FileStore {
    private val root: Path = root.toAbsolutePath().normalize()

    override fun write(bytes: ByteArray): String {
        Files.createDirectories(root)
        val name = UUID.randomUUID().toString()
        Files.write(root.resolve(name), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        return name
    }

    override fun read(path: String): ByteArray? = try {
        Files.readAllBytes(resolve(path))
    } catch (_: NoSuchFileException) {
        null
    }

    override fun delete(path: String) {
        Files.deleteIfExists(resolve(path))
    }

    // Only regular files under a stored name: anything else in the folder was not written here and is left alone.
    override fun storedBefore(cutoffMillis: Long): List<String> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.newDirectoryStream(root).use { entries ->
            entries.map { it.fileName.toString() }
                .filter { STORED_NAME.matches(it) && isRegularFileWrittenBefore(root.resolve(it), cutoffMillis) }
        }
    }

    // False as well when the file is gone (deleted since it was listed).
    private fun isRegularFileWrittenBefore(file: Path, cutoffMillis: Long): Boolean = try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        attributes.isRegularFile && attributes.lastModifiedTime().toMillis() < cutoffMillis
    } catch (_: NoSuchFileException) {
        false
    }

    private fun resolve(path: String): Path {
        require(STORED_NAME.matches(path)) { "Not a stored file name" }
        return root.resolve(path)
    }
}
