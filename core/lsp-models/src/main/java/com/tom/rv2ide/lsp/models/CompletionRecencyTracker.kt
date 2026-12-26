/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.lsp.models

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks recently accepted completion labels so frequently and recently used
 * symbols rank higher within matching completion tiers.
 */
object CompletionRecencyTracker {

  private const val MAX_ENTRIES = 256
  private val counter = AtomicLong(1L)
  private val recencyMap = ConcurrentHashMap<String, Long>()

  @JvmStatic
  fun recordAccepted(label: String?) {
    val clean = label?.trim().orEmpty()
    if (clean.isEmpty()) return
    val seq = counter.getAndIncrement()
    recencyMap[clean] = seq

    if (recencyMap.size > MAX_ENTRIES) {
      val threshold = seq - (MAX_ENTRIES / 2)
      val it = recencyMap.entries.iterator()
      while (it.hasNext()) {
        if (it.next().value < threshold) {
          it.remove()
        }
      }
    }
  }

  @JvmStatic
  fun getRecencyRank(label: String?): Long {
    if (label.isNullOrEmpty()) return 0L
    return recencyMap[label] ?: 0L
  }

  @JvmStatic
  fun clear() {
    recencyMap.clear()
  }
}
