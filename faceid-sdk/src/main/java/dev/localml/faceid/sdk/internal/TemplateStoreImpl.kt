package dev.localml.faceid.sdk.internal

import dev.localml.faceid.sdk.FaceIdError
import dev.localml.faceid.sdk.FaceIdException
import dev.localml.faceid.sdk.TemplateStore
import dev.localml.faceid.sdk.internal.data.FaceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [TemplateStore] over the encrypted [FaceRepository]; moves blocking I/O + Keystore crypto to [Dispatchers.IO]. */
internal class TemplateStoreImpl(private val repository: FaceRepository) : TemplateStore {

    override suspend fun userIds(): List<String> = io { repository.ids().sorted() }

    override suspend fun contains(userId: String): Boolean = io { repository.contains(userId) }

    override suspend fun delete(userId: String): Unit = io { repository.delete(userId) }

    override suspend fun clear(): Unit = io { repository.clear() }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: Exception) {
            throw FaceIdException(FaceIdError.Internal(e))
        }
    }
}
