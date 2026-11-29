package dev.localml.faceid.sdk

/**
 * On-device store of enrolled templates, encrypted at rest with AES-256-GCM under a
 * hardware-backed Android Keystore key (StrongBox when available). Data lives in the app's
 * no-backup directory, so it is never exported by Auto Backup even if the host allows backups.
 *
 * Templates are written by enrollment sessions; this interface only lets the host inspect and
 * remove them. All functions are main-safe: disk I/O and Keystore crypto run on `Dispatchers.IO`.
 * They may throw [FaceIdException] with [FaceIdError.Internal] on I/O or Keystore failures.
 */
public interface TemplateStore {

    /** Ids of all enrolled users, sorted. */
    public suspend fun userIds(): List<String>

    /** True if [userId] has an enrolled template. */
    public suspend fun contains(userId: String): Boolean

    /** Removes [userId]'s template; no-op if absent. */
    public suspend fun delete(userId: String)

    /** Removes every enrolled template. */
    public suspend fun clear()
}
