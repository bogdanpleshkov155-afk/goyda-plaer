package com.goyda.player

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer

internal object AudioEqualizer {
    @Volatile private var instance: Equalizer? = null
    @Volatile private var bassInstance: BassBoost? = null
    @Volatile private var virtualizerInstance: Virtualizer? = null
    @Volatile private var loudnessInstance: LoudnessEnhancer? = null
    @Volatile private var attachedSessionId: Int = 0

    @Synchronized fun get(sessionId: Int): Equalizer {
        if (attachedSessionId != 0 && attachedSessionId != sessionId) release()
        instance?.let { if (attachedSessionId == sessionId) return it }
        attachedSessionId = sessionId
        return Equalizer(0, sessionId).also { instance = it }
    }

    @Synchronized fun bassBoost(sessionId: Int): BassBoost {
        if (attachedSessionId != 0 && attachedSessionId != sessionId) release()
        bassInstance?.let { if (attachedSessionId == sessionId) return it }
        attachedSessionId = sessionId
        return BassBoost(0, sessionId).also { bassInstance = it }
    }

    @Synchronized fun virtualizer(sessionId: Int): Virtualizer {
        if (attachedSessionId != 0 && attachedSessionId != sessionId) release()
        virtualizerInstance?.let { if (attachedSessionId == sessionId) return it }
        attachedSessionId = sessionId
        return Virtualizer(0, sessionId).also { virtualizerInstance = it }
    }

    @Synchronized fun loudnessEnhancer(sessionId: Int): LoudnessEnhancer {
        if (attachedSessionId != 0 && attachedSessionId != sessionId) release()
        loudnessInstance?.let { if (attachedSessionId == sessionId) return it }
        attachedSessionId = sessionId
        return LoudnessEnhancer(sessionId).also { loudnessInstance = it }
    }

    @Synchronized fun disableSystemEffects() {
        try { bassInstance?.enabled = false } catch (_: Exception) { }
        try { virtualizerInstance?.enabled = false } catch (_: Exception) { }
        try { loudnessInstance?.enabled = false } catch (_: Exception) { }
    }

    @Synchronized fun release() {
        try { instance?.release() } catch (_: Exception) { }
        try { bassInstance?.release() } catch (_: Exception) { }
        try { virtualizerInstance?.release() } catch (_: Exception) { }
        try { loudnessInstance?.release() } catch (_: Exception) { }
        instance = null
        bassInstance = null
        virtualizerInstance = null
        loudnessInstance = null
        attachedSessionId = 0
    }
}
