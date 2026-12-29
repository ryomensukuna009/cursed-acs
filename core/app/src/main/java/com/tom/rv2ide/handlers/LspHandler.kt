package com.tom.rv2ide.handlers

// import com.tom.rv2ide.lsp.clang.ClangLanguageServer || planned for v..03
import android.content.Context
import com.tom.rv2ide.lifecycle.ToolchainLifecycleManager
import com.tom.rv2ide.lsp.api.ILanguageClient
import com.tom.rv2ide.lsp.api.ILanguageServerRegistry
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/** @author Akash Yadav */
object LspHandler {

  private val log = LoggerFactory.getLogger(LspHandler::class.java)
  private val lspScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val connectJob = AtomicReference<Job?>(null)
  private val destroyJob = AtomicReference<Job?>(null)

  @Volatile private var lastClientRef: WeakReference<ILanguageClient>? = null

  /**
   * Preserved as a safe entry point: LSP servers are now registered lazily on demand by
   * [com.tom.rv2ide.lifecycle.ToolchainLifecycleManager] only when a matching file tab is opened.
   */
  fun registerLanguageServers(@Suppress("UNUSED_PARAMETER") context: Context) {
    // Deliberately lazy: avoid waking Java/Kotlin/Clang/XML LSPs at startup.
  }

  /**
   * Connects [client] asynchronously on [Dispatchers.IO] so callers on the Main Thread
   * never block on LSP client handshake or workspace setup.
   */
  fun connectClient(client: ILanguageClient) {
    lastClientRef = WeakReference(client)
    destroyJob.getAndSet(null)?.cancel()
    val nextJob =
        lspScope.launch {
          runCatching { ILanguageServerRegistry.getDefault().connectClient(client) }
              .onFailure { err -> log.warn("Async LSP connectClient failed: {}", err.message) }
        }
    connectJob.getAndSet(nextJob)?.cancel()
  }

  fun getLastClient(): ILanguageClient? = lastClientRef?.get()

  /**
   * Tears down registered LSP servers asynchronously on [Dispatchers.IO] without blocking Main.
   */
  fun destroyLanguageServers(isConfigurationChange: Boolean) {
    if (isConfigurationChange) {
      return
    }
    lastClientRef = null
    connectJob.getAndSet(null)?.cancel()
    ToolchainLifecycleManager.cancelPendingLspOperations()
    val nextDestroy =
        lspScope.launch {
          runCatching { ILanguageServerRegistry.getDefault().destroy() }
              .onFailure { err -> log.warn("Async LSP destroy failed: {}", err.message) }
        }
    destroyJob.getAndSet(nextDestroy)?.cancel()
  }
}
