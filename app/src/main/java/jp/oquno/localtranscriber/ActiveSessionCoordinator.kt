package jp.oquno.localtranscriber

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Coordinates in-process ownership of the single on-device [android.speech.SpeechRecognizer]
 * session between [MainActivity] (UI) and [TranscriptionService] (background AIDL queue)
 * to avoid `ERROR_RECOGNIZER_BUSY` collisions.
 */
internal object ActiveSessionCoordinator {
    enum class Owner { UI, SERVICE }

    private val lock = Any()
    @Volatile
    private var currentOwner: Owner? = null
    private val releaseListeners = CopyOnWriteArrayList<() -> Unit>()

    fun owner(): Owner? = currentOwner

    fun isOwnedBy(owner: Owner): Boolean = currentOwner == owner

    fun tryAcquire(owner: Owner): Boolean = synchronized(lock) {
        if (currentOwner != null && currentOwner != owner) {
            return false
        }
        currentOwner = owner
        true
    }

    fun release(owner: Owner) {
        val released = synchronized(lock) {
            if (currentOwner == owner) {
                currentOwner = null
                true
            } else {
                false
            }
        }
        if (released) {
            for (listener in releaseListeners) {
                runCatching { listener() }
            }
        }
    }

    fun addOnReleaseListener(listener: () -> Unit) {
        releaseListeners.add(listener)
    }

    fun removeOnReleaseListener(listener: () -> Unit) {
        releaseListeners.remove(listener)
    }

    /** Test helper to reset coordinator state cleanly. */
    fun resetForTest() {
        synchronized(lock) {
            currentOwner = null
        }
        releaseListeners.clear()
    }
}
