package com.tylerhats.proxitap.audio

import android.content.Context
import android.os.PerformanceHintManager
import android.os.Process
import java.io.Closeable

/**
 * Lightweight Android Dynamic Performance Framework (ADPF) wrapper for real-time audio and UDP
 * worker threads. Communicates periodic frame deadlines to the scheduler so cores stay boosted.
 * Safely degrades to a no-op when `createHintSession` returns `null` (e.g., on emulators).
 */
class PerformanceHintHelper(
    context: Context,
    targetDurationNs: Long
) : Closeable {
    private val session: PerformanceHintManager.Session? = try {
        val manager = context.getSystemService(PerformanceHintManager::class.java)
        manager?.createHintSession(intArrayOf(Process.myTid()), targetDurationNs.coerceAtLeast(1_000_000L))
    } catch (_: Throwable) {
        null
    }

    fun reportActualWorkDuration(actualDurationNs: Long) {
        val s = session ?: return
        if (actualDurationNs <= 0L) return
        try {
            s.reportActualWorkDuration(actualDurationNs)
        } catch (_: Throwable) {}
    }

    override fun close() {
        try {
            session?.close()
        } catch (_: Throwable) {}
    }
}
