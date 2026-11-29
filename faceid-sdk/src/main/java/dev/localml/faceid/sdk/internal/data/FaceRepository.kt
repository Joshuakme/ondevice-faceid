package dev.localml.faceid.sdk.internal.data

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

/**
 * Stores enrolled face templates (userId -> embedding) on-device only, encrypted with
 * [TemplateCipher] in `noBackupFilesDir/faceid_templates.bin`.
 *
 * - **Host-safe location**: `noBackupFilesDir` is excluded from Auto Backup even if the host app
 *   sets `allowBackup="true"` (a library cannot control that flag), and the `faceid_` prefix
 *   avoids clashing with the host's own files.
 *
 * - **Thread-safe**: all access is `synchronized`, since enrollment (UI/IO thread) and
 *   identification (analysis thread) can touch it concurrently.
 * - **Cached**: the gallery is decrypted once and kept in memory; identification reads it on
 *   every frame, so hitting disk + keystore each time would be far too slow.
 * - **Crash-safe writes**: [AtomicFile] writes to a temp file and renames, so a crash mid-write
 *   never leaves a half-written (undecryptable) file.
 * - **Corruption-tolerant**: unreadable data (tampering, key loss after a keystore reset) is
 *   logged and treated as an empty gallery rather than crashing; users simply re-enroll.
 *
 * Disk I/O and keystore calls block: call from a background dispatcher.
 */
internal class FaceRepository(context: Context) {

    private val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
    private val cipher = TemplateCipher(KEY_ALIAS)
    private val lock = Any()
    private var cache: MutableMap<String, FloatArray>? = null

    /** Snapshot of all enrolled templates. Arrays are copies, so callers cannot mutate the cache. */
    fun all(): Map<String, FloatArray> = synchronized(lock) {
        loaded().mapValues { it.value.copyOf() }
    }

    /** Adds or replaces the template for [name] and persists immediately. */
    fun save(name: String, embedding: FloatArray) {
        require(name.isNotBlank()) { "Name must not be blank" }
        synchronized(lock) {
            loaded()[name] = embedding.copyOf()
            persist()
        }
    }

    /** Enrolled ids (unordered snapshot). Cheaper than [all]: no template copies. */
    fun ids(): Set<String> = synchronized(lock) { loaded().keys.toSet() }

    /** True if a template is stored for [name]. */
    fun contains(name: String): Boolean = synchronized(lock) { name in loaded() }

    /** Removes every template and deletes the backing file. */
    fun clear() {
        synchronized(lock) {
            cache = mutableMapOf()
            file.delete()
        }
    }

    /** Removes [name] (no-op if absent) and persists immediately. */
    fun delete(name: String) {
        synchronized(lock) {
            if (loaded().remove(name) != null) persist()
        }
    }

    private fun loaded(): MutableMap<String, FloatArray> =
        cache ?: readFromDisk().also { cache = it }

    private fun readFromDisk(): MutableMap<String, FloatArray> {
        val blob = try {
            file.readFully()
        } catch (e: FileNotFoundException) {
            return mutableMapOf()
        }
        return try {
            val json = JSONObject(String(cipher.decrypt(blob), Charsets.UTF_8))
            val result = mutableMapOf<String, FloatArray>()
            for (name in json.keys()) {
                val arr = json.getJSONArray(name)
                result[name] = FloatArray(arr.length()) { arr.getDouble(it).toFloat() }
            }
            result
        } catch (e: Exception) {
            Log.e(TAG, "Template store unreadable; starting with an empty gallery", e)
            mutableMapOf()
        }
    }

    private fun persist() {
        val json = JSONObject()
        for ((name, vec) in loaded()) {
            val arr = JSONArray()
            for (v in vec) arr.put(v.toDouble())
            json.put(name, arr)
        }
        val blob = cipher.encrypt(json.toString().toByteArray(Charsets.UTF_8))
        val out = file.startWrite()
        try {
            out.write(blob)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private companion object {
        const val TAG = "FaceRepository"
        const val FILE_NAME = "faceid_templates.bin"
        /** Namespaced so it cannot collide with Keystore aliases the host app uses. */
        const val KEY_ALIAS = "dev.localml.faceid.sdk.templates"
    }
}
