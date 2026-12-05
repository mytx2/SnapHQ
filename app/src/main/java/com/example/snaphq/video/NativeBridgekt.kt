package com.example.snaphq.video

import android.view.Surface

object NativeBridge {
    init {
        System.loadLibrary("snaphd")
    }

    external fun initNativeWindow(surface: Surface, width: Int, height: Int, fps: Int)
    external fun getNextCfrPts(): Long
    external fun swapBuffersWithPts(eglDisplay: Long, eglSurface: Long, ptsNs: Long)
}
