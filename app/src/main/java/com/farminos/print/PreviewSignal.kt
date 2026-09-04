package com.farminos.print

import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Notifies a running [PrintActivity] that a new PDF has been detected and is waiting
 * in the print queue for the user to preview and confirm printing, so the UI can jump
 * straight to the preview screen without waiting for the user to tap a notification.
 */
object PreviewSignal {
    val newJob = MutableSharedFlow<Long>(extraBufferCapacity = 4)
}
