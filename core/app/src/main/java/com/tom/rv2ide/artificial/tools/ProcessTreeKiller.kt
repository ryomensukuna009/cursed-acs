package com.tom.rv2ide.artificial.tools

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Safely terminates an external [Process] and its descendant process tree without EVER
 * signalling the host Android application's own PID, PGID, or ancestor processes.
 */
object ProcessTreeKiller {

    fun startIsolated(pb: ProcessBuilder): Process {
        val isPosix = File("/proc").isDirectory &&
            (File("/system/bin/sh").exists() || File("/bin/sh").exists())
        if (isPosix) {
            val setsidBin = findSetsidBinary()
            val cmd = pb.command()
            if (setsidBin != null && cmd.isNotEmpty() && !File(cmd[0]).name.equals("setsid", ignoreCase = true)) {
                val wrapped = ArrayList<String>(cmd.size + 1)
                wrapped.add(setsidBin)
                wrapped.addAll(cmd)
                pb.command(wrapped)
                return try {
                    pb.start()
                } catch (_: Throwable) {
                    // Fall back to direct launch if setsid fails on an OEM ROM
                    pb.command(cmd)
                    pb.start()
                }
            }
        }
        return pb.start()
    }

    private fun findSetsidBinary(): String? {
        val candidates = listOf(
            "/system/bin/setsid",
            "/system/xbin/setsid",
            "/usr/bin/setsid",
            "/bin/setsid",
            "/data/data/com.tom.rv2ide/files/usr/bin/setsid"
        )
        return candidates.firstOrNull { path ->
            try {
                val f = File(path)
                f.exists() && f.canExecute()
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun killProcessTree(process: Process?, forceImmediate: Boolean = false) {
        if (process == null) return
        try {
            val pid = extractPid(process)
            val isPosix = File("/proc").isDirectory &&
                (File("/system/bin/sh").exists() || File("/bin/sh").exists())

            if (isPosix && pid != null && pid > 1L) {
                val selfInfo = readSelfIdentity()
                val protectedPids = collectProtectedPids(selfInfo.first)

                if (protectedPids.contains(pid)) {
                    // Never send OS signals if pid matches app/ancestor
                    safeDestroyJavaProcess(process, forceImmediate)
                    return
                }

                val (childPgid, descendants) = collectPosixGroupAndDescendants(pid, protectedPids)
                val safeDescendantTargets = buildList {
                    descendants.asReversed().forEach { d ->
                        if (d > 1L && !protectedPids.contains(d)) add(d.toString())
                    }
                    if (pid > 1L && !protectedPids.contains(pid)) add(pid.toString())
                }.distinct()

                // HARD SAFETY GUARD: NEVER send a negative-PID/PGID signal unless
                // childPgid > 1 AND childPgid != appPid AND childPgid != appPgid AND not protected
                val canSignalGroup = childPgid != null &&
                    childPgid > 1L &&
                    childPgid != selfInfo.first &&
                    childPgid != selfInfo.second &&
                    !protectedPids.contains(childPgid)

                val targets = buildList {
                    if (canSignalGroup) add("-$childPgid")
                    addAll(safeDescendantTargets)
                }.distinct()

                if (!forceImmediate) {
                    runKill("-TERM", targets)
                    try {
                        process.destroy()
                    } catch (_: Throwable) {}
                    val waitEnd = System.currentTimeMillis() + 150L
                    while (isProcessAliveSafe(process) && System.currentTimeMillis() < waitEnd) {
                        try {
                            Thread.sleep(25L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }

                if (forceImmediate || isProcessAliveSafe(process) || anyPidAlive(descendants, protectedPids)) {
                    runKill("-KILL", targets)
                }
            } else {
                safeDestroyJavaProcess(process, forceImmediate)
                return
            }

            try {
                if (isProcessAliveSafe(process)) {
                    process.destroyForcibly()
                }
            } catch (_: Throwable) {}
        } catch (_: Throwable) {
            try {
                process.destroyForcibly()
            } catch (_: Throwable) {}
        }
    }

    private fun safeDestroyJavaProcess(process: Process, forceImmediate: Boolean) {
        if (!forceImmediate) {
            try {
                process.destroy()
            } catch (_: Throwable) {}
            val waitEnd = System.currentTimeMillis() + 150L
            while (isProcessAliveSafe(process) && System.currentTimeMillis() < waitEnd) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        try {
            if (isProcessAliveSafe(process)) {
                process.destroyForcibly()
            }
        } catch (_: Throwable) {}
    }

    private fun isProcessAliveSafe(process: Process): Boolean {
        return try {
            process.isAlive
        } catch (_: Throwable) {
            false
        }
    }

    private fun anyPidAlive(pids: List<Long>, protectedPids: Set<Long>): Boolean {
        for (p in pids) {
            if (p <= 1L || protectedPids.contains(p)) continue
            if (File("/proc/$p").exists()) return true
        }
        return false
    }

    /**
     * Reads current app PID and PGID from /proc/self/stat (with android.os.Process fallback for PID).
     */
    private fun readSelfIdentity(): Pair<Long, Long> {
        var selfPid = -1L
        var selfPgid = -1L
        try {
            val statText = File("/proc/self/stat").takeIf { it.canRead() }?.readText(Charsets.UTF_8)
            if (!statText.isNullOrBlank()) {
                val openParen = statText.indexOf('(')
                val closeParen = statText.lastIndexOf(')')
                if (openParen > 0) {
                    selfPid = statText.substring(0, openParen).trim().toLongOrNull() ?: -1L
                }
                if (closeParen >= 0 && closeParen + 2 < statText.length) {
                    val fields = statText.substring(closeParen + 2).trim().split(Regex("\\s+"))
                    // fields[0]=state (field 3), fields[1]=ppid (field 4), fields[2]=pgrp (field 5)
                    selfPgid = fields.getOrNull(2)?.toLongOrNull() ?: -1L
                }
            }
        } catch (_: Throwable) {}

        if (selfPid <= 0L) {
            selfPid = try {
                android.os.Process.myPid().toLong()
            } catch (_: Throwable) {
                -1L
            }
        }
        return selfPid to selfPgid
    }

    private fun collectProtectedPids(appPid: Long): Set<Long> {
        val protected = HashSet<Long>()
        protected.add(1L)
        if (appPid <= 1L) return protected
        protected.add(appPid)

        var cur = appPid
        var hops = 0
        while (cur > 1L && hops < 32) {
            hops++
            val ppid = readParentPid(cur) ?: break
            if (ppid <= 1L || !protected.add(ppid)) break
            cur = ppid
        }
        return protected
    }

    private fun readParentPid(pid: Long): Long? {
        return try {
            val statFile = File("/proc/$pid/stat")
            if (!statFile.canRead()) return null
            val statText = statFile.readText(Charsets.UTF_8)
            val closeParen = statText.lastIndexOf(')')
            if (closeParen < 0 || closeParen + 2 >= statText.length) return null
            val fields = statText.substring(closeParen + 2).trim().split(Regex("\\s+"))
            fields.getOrNull(1)?.toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractPid(process: Process): Long? {
        try {
            val pidMethod = Process::class.java.getMethod("pid")
            val res = pidMethod.invoke(process)
            if (res is Number) return res.toLong()
        } catch (_: Throwable) {}
        var cur: Class<*>? = process.javaClass
        while (cur != null) {
            try {
                val field = cur.getDeclaredField("pid")
                field.isAccessible = true
                val value = field.get(process)
                if (value is Number) return value.toLong()
            } catch (_: Throwable) {}
            cur = cur.superclass
        }
        return null
    }

    private fun collectPosixGroupAndDescendants(
        rootPid: Long,
        protectedPids: Set<Long>
    ): Pair<Long?, List<Long>> {
        val childrenByParent = HashMap<Long, MutableList<Long>>()
        var rootPgid: Long? = null
        try {
            val procEntries = File("/proc").listFiles() ?: return null to emptyList()
            for (entry in procEntries) {
                val p = entry.name.toLongOrNull() ?: continue
                if (p <= 1L) continue
                val statFile = File(entry, "stat")
                val statText = try {
                    if (statFile.canRead()) statFile.readText(Charsets.UTF_8) else continue
                } catch (_: Throwable) {
                    continue
                }
                val closeParen = statText.lastIndexOf(')')
                if (closeParen < 0 || closeParen + 2 >= statText.length) continue
                val fields = statText.substring(closeParen + 2).trim().split(Regex("\\s+"))
                val ppid = fields.getOrNull(1)?.toLongOrNull() ?: continue
                val pgid = fields.getOrNull(2)?.toLongOrNull()
                if (p == rootPid && pgid != null && pgid > 1L) {
                    rootPgid = pgid
                }
                if (!protectedPids.contains(p)) {
                    childrenByParent.getOrPut(ppid) { mutableListOf() }.add(p)
                }
            }
        } catch (_: Throwable) {}

        val descendants = ArrayList<Long>()
        val queue = ArrayDeque<Long>()
        queue.add(rootPid)
        val visited = HashSet<Long>()
        visited.add(rootPid)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (child in childrenByParent[cur].orEmpty()) {
                if (!protectedPids.contains(child) && visited.add(child)) {
                    descendants.add(child)
                    queue.add(child)
                }
            }
        }
        return rootPgid to descendants
    }

    private fun runKill(signal: String, targets: List<String>) {
        if (targets.isEmpty()) return
        try {
            val shell = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
            val cmd = "kill $signal ${targets.joinToString(" ")} 2>/dev/null || true"
            val p = ProcessBuilder(shell, "-c", cmd).start()
            p.waitFor(400L, TimeUnit.MILLISECONDS)
            if (p.isAlive) p.destroyForcibly()
        } catch (_: Throwable) {}
    }
}
