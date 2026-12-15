/*
 *  This file is part of AndroidCodeStudio (CURSED-ACS).
 *  Real-time synchronization between disk-level AI agent file edits and open editor tab buffers.
 */

package com.tom.rv2ide.editor.sync

import android.os.Handler
import android.os.Looper
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.interfaces.IEditorHandler
import com.tom.rv2ide.ui.CodeEditorView
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Manages real-time synchronization between disk-level AI agent file operations
 * and active IDE editor tab buffers.
 */
object EditorSyncManager {

    private val handlers = CopyOnWriteArrayList<WeakReference<IEditorHandler>>()

    fun registerHandler(handler: IEditorHandler) {
        handlers.removeAll { it.get() == null || it.get() === handler }
        handlers.add(WeakReference(handler))
    }

    fun unregisterHandler(handler: IEditorHandler) {
        handlers.removeAll { it.get() == null || it.get() === handler }
    }

    /**
     * Notifies all active editor handlers that a file on disk has been modified (e.g. by an AI tool),
     * and triggers a safe buffer reload on the main thread while preserving cursor position.
     */
    fun notifyFileModified(file: File) {
        notifyFilesModified(listOf(file))
    }

    private fun runOnMainThread(action: () -> Unit) {
        try {
            val looper = Looper.getMainLooper()
            if (looper != null && Thread.currentThread() != looper.thread) {
                Handler(looper).post(action)
            } else {
                action()
            }
        } catch (_: Throwable) {
            // JVM unit test environment where android.os.Looper is not mocked
            action()
        }
    }

    fun notifyFilesModified(files: Collection<File>) {
        if (handlers.isEmpty() || files.isEmpty()) return
        val targets = files.map { f ->
            val canonical = try { f.canonicalPath } catch (_: Throwable) { f.absolutePath }
            canonical to f
        }.distinctBy { it.first }

        runOnMainThread {
            for (ref in handlers) {
                val handler = ref.get() ?: continue
                val act = handler as? EditorHandlerActivity
                if (act != null && (act.isFinishing || act.isDestroyed)) continue
                for ((canonical, file) in targets) {
                    try {
                        val editorView = findMatchingEditor(handler, file, canonical)
                        editorView?.reloadContentFromDisk(preserveCursor = true)
                    } catch (t: Throwable) {
                        android.util.Log.e("EditorSyncManager", "Failed to reload ${file.name}", t)
                    }
                }
            }
        }
    }

    private fun findMatchingEditor(handler: IEditorHandler, file: File, targetCanonical: String): CodeEditorView? {
        val direct = handler.getEditorForFile(file)
        if (direct != null) return direct

        val activity = handler as? EditorHandlerActivity ?: return null
        val vm = activity.editorViewModel
        for (i in 0 until vm.getOpenedFileCount()) {
            val opened = vm.getOpenedFile(i)
            val openedCanonical = try { opened.canonicalPath } catch (_: Throwable) { opened.absolutePath }
            if (openedCanonical == targetCanonical) {
                return handler.getEditorForFile(opened)
            }
        }
        return null
    }
}
