package com.trydent.scope

import android.content.Intent

/** Debug builds can show a made-up camera, see src/debug. */
internal object DebugHooks {
    const val demo = false
    fun configure(intent: Intent) = Unit
    fun source(): FrameSource? = null
}
