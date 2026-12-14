package kg.pult.phone

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Remote keys go to the TV one by one, in order. While the TV is still answering,
 * at most one more press waits; extra presses from holding a key are dropped,
 * so the TV stops moving as soon as the finger is lifted.
 */
object Keys {
    private val queue = Channel<String>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_LATEST)
    private var lastError = ""
    private var lastErrorAt = 0L

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            for (k in queue) {
                val c = AppState.client
                if (c == null) {
                    show("Сначала выберите телевизор")
                    continue
                }
                try {
                    c.get("/key", mapOf("k" to k), 4000)
                } catch (e: Exception) {
                    show(AppState.friendly(e))
                }
            }
        }
    }

    fun send(k: String) {
        queue.trySend(k)
    }

    /** The same error is shown once in a few seconds, not for every repeated press. */
    private fun show(msg: String) {
        val now = System.currentTimeMillis()
        if (msg == lastError && now - lastErrorAt < 4000) return
        lastError = msg
        lastErrorAt = now
        AppState.message = msg
    }
}
