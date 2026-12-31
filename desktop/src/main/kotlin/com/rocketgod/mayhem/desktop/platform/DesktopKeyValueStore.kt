package com.rocketgod.mayhem.desktop.platform

import com.rocketgod.mayhem.core.platform.CorePlatform
import com.rocketgod.mayhem.core.platform.KeyValueStore
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * A [KeyValueStore] backed by one properties file, the desktop answer to SharedPreferences.
 *
 * Values carry their type as a one-character tag (`s:`, `b:`, `l:`, `i:`) so a key written as a boolean is never read
 * back as the string "true": SharedPreferences kept the type, and the engine's settings expect the same answer.
 * Every write is a whole-file rewrite (temp file, then an atomic move) so a crash never leaves the file half-written;
 * [edit] applies the whole block before that single rewrite so coupled values cannot land apart.
 */
class DesktopKeyValueStore(private val file: File) : KeyValueStore {
    private val lock = Any()
    private val props = Properties()
    private var writesBlocked = false

    /** The last failure, or null after a successful write; tells callers when memory and disk have diverged. */
    @Volatile
    var lastError: String? = null
        private set

    init {
        synchronized(lock) {
            if (file.isFile) {
                try {
                    val loaded = Properties()
                    file.inputStream().use { loaded.load(it) }
                    props.putAll(loaded)
                } catch (e: Exception) {
                    val cause = "${e.javaClass.simpleName}: ${e.message}"
                    log("read failed: ${file.absolutePath}: $cause")
                    val bad = File(file.parentFile, file.name + ".bad")
                    val moved = runCatching {
                        Files.move(file.toPath(), bad.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }.isSuccess
                    if (moved) {
                        log("unreadable settings kept as ${bad.absolutePath}")
                    } else {
                        // Never overwrite a file we could not read: refuse writes until it is moved aside by hand.
                        writesBlocked = true
                        lastError = "read failed: ${file.absolutePath}: $cause"
                        log("write refused: ${file.absolutePath} could not be renamed to ${bad.absolutePath}")
                    }
                }
            }
        }
    }

    override fun getString(key: String): String? {
        val v = read(key)
        return if (v != null && v.startsWith(TAG_STRING)) v.substring(TAG_STRING.length) else null
    }

    override fun putString(key: String, value: String?) {
        if (value == null) remove(key) else write(key, TAG_STRING + value)
    }

    override fun getBoolean(key: String, default: Boolean): Boolean {
        val v = read(key)
        if (v == null || !v.startsWith(TAG_BOOLEAN)) return default
        return v.substring(TAG_BOOLEAN.length).toBooleanStrictOrNull() ?: default
    }

    override fun putBoolean(key: String, value: Boolean) = write(key, TAG_BOOLEAN + value)

    override fun getLong(key: String, default: Long): Long {
        val v = read(key)
        if (v == null || !v.startsWith(TAG_LONG)) return default
        return v.substring(TAG_LONG.length).toLongOrNull() ?: default
    }

    override fun putLong(key: String, value: Long) = write(key, TAG_LONG + value)

    override fun getInt(key: String, default: Int): Int {
        val v = read(key)
        if (v == null || !v.startsWith(TAG_INT)) return default
        return v.substring(TAG_INT.length).toIntOrNull() ?: default
    }

    override fun putInt(key: String, value: Int) = write(key, TAG_INT + value)

    override fun contains(key: String): Boolean = synchronized(lock) { props.containsKey(key) }

    override fun remove(key: String) {
        synchronized(lock) {
            val prev = props.getProperty(key) ?: return
            props.remove(key)
            if (!store()) props.setProperty(key, prev)   // disk kept it: memory must match disk
        }
    }

    /** Applies the block to a copy, then commits and rewrites once: a throw from the block changes nothing, and a
     * failed rewrite rolls memory back to what the file still says. */
    override fun edit(block: (KeyValueStore.Editor) -> Unit) {
        synchronized(lock) {
            val before = Properties()
            before.putAll(props)
            val staged = Properties()
            staged.putAll(props)
            block(object : KeyValueStore.Editor {
                override fun putString(key: String, value: String?) = stage(staged, key, value?.let { TAG_STRING + it })
                override fun putBoolean(key: String, value: Boolean) = stage(staged, key, TAG_BOOLEAN + value)
                override fun putLong(key: String, value: Long) = stage(staged, key, TAG_LONG + value)
                override fun putInt(key: String, value: Int) = stage(staged, key, TAG_INT + value)
                override fun remove(key: String) { staged.remove(key) }
            })
            props.clear()
            props.putAll(staged)
            if (!store()) {
                // The file still says what it said before the block: put memory back so getters match disk.
                props.clear()
                props.putAll(before)
            }
        }
    }

    private fun read(key: String): String? = synchronized(lock) { props.getProperty(key) }

    private fun write(key: String, value: String) {
        synchronized(lock) {
            val prev = props.getProperty(key)
            props.setProperty(key, value)
            if (!store()) {
                // Disk kept the old value: roll the staged change back so getters match the file.
                if (prev == null) props.remove(key) else props.setProperty(key, prev)
            }
        }
    }

    private fun stage(staged: Properties, key: String, value: String?) {
        if (value == null) staged.remove(key) else staged.setProperty(key, value)
    }

    /** Writes the whole store next to itself and moves it over the old file, so a reader never sees a partial file. */
    private fun store(): Boolean {
        if (writesBlocked) {
            lastError = "write refused: ${file.absolutePath} could not be moved aside after a read failure"
            return false
        }
        return try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { props.store(it, "Mayhem Desktop settings") }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            lastError = null
            true
        } catch (e: Exception) {
            // The caller rolls its staged change back so memory matches the file; lastError records what failed.
            val cause = "write failed: ${file.absolutePath}: ${e.javaClass.simpleName}: ${e.message}"
            lastError = cause
            log(cause)
            false
        }
    }

    private fun log(message: String) {
        CorePlatform.installed?.log?.log("Settings", message)
    }

    private companion object {
        const val TAG_STRING = "s:"
        const val TAG_BOOLEAN = "b:"
        const val TAG_LONG = "l:"
        const val TAG_INT = "i:"
    }
}
