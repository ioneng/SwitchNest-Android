package com.switchnest.android

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class InstallProgress {
    val cancelled = AtomicBoolean()
    val completed = AtomicInteger()
    @Volatile var current: TransferMonitor? = null
    @Volatile var path = ""
    fun cancel() { cancelled.set(true); current?.cancel() }
    fun check() { if (cancelled.get()) throw java.io.InterruptedIOException("Installation cancelled") }
}
object HomebrewInstall {
    fun plan(root: File): List<Pair<File,String>> {
        require(root.isDirectory)
        val files = root.walkTopDown().filter { it.isFile }.map { file ->
            val relative = file.relativeTo(root).invariantSeparatorsPath
            require(HomebrewDownload.safePath(relative))
            require(file.canonicalPath.startsWith(root.canonicalPath + File.separator))
            val path = if (relative.startsWith("switch/")) "/" + relative else "/switch/" + relative
            file to path
        }.toList()
        require(files.isNotEmpty() && files.size <= 4096)
        require(files.any { it.second.endsWith(".nro", true) }) { "No NRO found in package" }
        require(files.map { it.second.lowercase(java.util.Locale.ROOT) }.distinct().size == files.size) { "Duplicate destination paths" }
        return files.sortedBy { it.second }
    }
    fun endpoints(sourceIp: String, targetIp: String) = FtpBrowser.endpoints(sourceIp, targetIp)
    fun install(root: File, sourceIp: String, targetIp: String, port: Int, progress: InstallProgress, active: () -> Boolean) = FtpBrowser.exclusive {
        val (source,target) = endpoints(sourceIp,targetIp)
        require(port in 1..65535)
        val files = plan(root)
        fun checkActive() { progress.check(); check(active()) { "FTP network changed" } }
        val directories = mutableSetOf("/")
        fun ensureDirectory(path: String) {
            var current = "/"
            for (part in path.split('/').filter { it.isNotEmpty() }) {
                checkActive()
                val next = current.trimEnd('/') + "/" + part
                if (next !in directories) {
                    val entries = FtpBrowser.list(source,target,port,current)
                    val existing = entries.filter { it.name.equals(part,true) }
                    if (existing.isEmpty()) FtpBrowser.mutate(source,target,port,current,"Create folder",null,part)
                    else check(existing.size == 1 && existing[0].directory && existing[0].name == part) { "Directory conflict: $next" }
                    directories.add(next)
                }
                current = next
            }
        }
        // Preflight every destination before uploading any file.
        for ((parent, group) in files.groupBy { it.second.substringBeforeLast('/') }) {
            checkActive()
            ensureDirectory(parent)
            val names = FtpBrowser.list(source,target,port,parent).map { it.name.lowercase(java.util.Locale.ROOT) }.toHashSet()
            for ((_,path) in group) check(path.substringAfterLast('/').lowercase(java.util.Locale.ROOT) !in names) { "Destination exists: $path" }
        }
        for ((file,path) in files) {
            checkActive()
            progress.path = path
            val monitor = TransferMonitor(file.name,file.length(),true)
            progress.current = monitor
            if (progress.cancelled.get()) monitor.cancel()
            try { file.inputStream().use { FtpBrowser.upload(source,target,port,path.substringBeforeLast('/'),path.substringAfterLast('/'),it,monitor) } }
            finally { progress.current = null }
            progress.completed.incrementAndGet()
        }
        progress.completed.get()
    }
}
