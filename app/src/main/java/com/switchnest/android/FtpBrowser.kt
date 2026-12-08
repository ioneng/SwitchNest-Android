package com.switchnest.android

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive

data class BrowserEntry(
    val name: String,
    val directory: Boolean,
    val size: Long,
    val id: String = "",
    val modifiedMillis: Long? = null,
)

data class QueueItem(val entry: BrowserEntry, val upload: Boolean)
data class QueueResult(val item: QueueItem, val success: Boolean, val message: String, val skipped: Boolean = false)

class TransferMonitor(val name: String, val total: Long, val upload: Boolean, private val parent: TransferMonitor? = null) {
    val bytes = java.util.concurrent.atomic.AtomicLong(0)
    val expectedTotal = java.util.concurrent.atomic.AtomicLong(total)
    private val state = java.util.concurrent.atomic.AtomicInteger(0)
    val started = android.os.SystemClock.elapsedRealtime()
    val cancelled: Boolean get() = state.get() == 1
    val cancellable: Boolean get() = state.get() == 0
    fun cancel() { state.compareAndSet(0, 1) }
    fun check() { parent?.check(); if (cancelled) throw java.io.InterruptedIOException("Transfer cancelled") }
    fun finalizeTransfer() { check(); if (!state.compareAndSet(0, 2)) check() }
    fun listener() = object : org.apache.commons.net.io.CopyStreamListener {
        override fun bytesTransferred(event: org.apache.commons.net.io.CopyStreamEvent) {
            bytesTransferred(event.totalBytesTransferred, event.bytesTransferred, event.streamSize)
        }
        override fun bytesTransferred(totalBytesTransferred: Long, bytesTransferred: Int, streamSize: Long) {
            val previous=bytes.getAndSet(totalBytesTransferred)
            parent?.bytes?.addAndGet(totalBytesTransferred-previous)
            check()
        }
    }
}

object BrowserPresentation {
    fun entries(items: List<BrowserEntry>, query: String, bySize: Boolean): List<BrowserEntry> {
        val filtered = items.filter { it.name.contains(query.trim(), ignoreCase = true) }
        val order = compareBy<BrowserEntry> { !it.directory }
        return filtered.sortedWith(if (bySize) order.thenByDescending { it.size }.thenBy { it.name.lowercase(java.util.Locale.ROOT) } else order.thenBy { it.name.lowercase(java.util.Locale.ROOT) })
    }
    fun size(bytes: Long): String {
        if (bytes < 0) return "Unknown size"
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        var value = bytes / 1024.0
        var index = 0
        while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
        return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
    }
    fun metadata(entry: BrowserEntry): String {
        val kind = if (entry.directory) "Folder" else size(entry.size)
        val modified = entry.modifiedMillis?.let {
            java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM)
                .format(java.util.Date(it))
        }
        return "$kind • ${modified ?: "Modified time unavailable"}"
    }

    fun label(entry: BrowserEntry, selected: Boolean): String =
        (if (selected) "✓ " else "") + (if (entry.directory) "📁 " else "📄 ") + entry.name + (if (entry.directory) "" else " • " + size(entry.size))
}

private class DirectoryUnavailable(path: String) : java.io.IOException("Directory unavailable: $path (550)")

object FtpBrowser {
    @Synchronized fun <T> exclusive(action: () -> T): T = action()
    fun validPath(path: String) = path == "/" || (path.startsWith("/") && path.substring(1).split('/').all(::validName))
    fun childPath(path: String, name: String): String {
        require(validPath(path) && validName(name)) { "Invalid folder path or name" }
        return path.trimEnd('/') + "/" + name
    }
    fun parentPath(path: String): String {
        require(validPath(path)) { "Invalid folder path" }
        return path.substringBeforeLast('/', "").ifEmpty { "/" }
    }
    fun validName(name: String) = name.isNotBlank() && name !in listOf(".", "..") && name.none { it == '/' || it == '\\' || it.isISOControl() }
    fun mutate(source: InetAddress, target: InetAddress, port: Int, path: String, operation: String, entry: BrowserEntry?, name: String) = session(source, target, port) { client ->
        require(path.startsWith("/") && path.split('/').filter { it.isNotEmpty() }.all(::validName))
        val files = client.listFiles(path)
        check(client.replyCode in 200..299) { "Cannot verify directory" }
        fun child(n: String): String { require(validName(n)); return path.trimEnd('/') + "/" + n }
        fun absent() { require(validName(name)); check(files.none { it.name.equals(name, true) }) { "Destination exists" } }
        val existing = entry?.let { e -> files.singleOrNull { it.name == e.name && it.isDirectory == e.directory && (it.isDirectory || it.isFile) } }
        val ok = when (operation) {
            "Create folder" -> { absent(); client.makeDirectory(child(name)) }
            "Rename" -> { check(existing != null) { "Entry changed or unavailable" }; absent(); client.rename(child(existing.name), child(name)) }
            "Delete" -> {
                check(existing != null) { "Entry changed or unavailable" }
                val full = child(existing.name)
                if (existing.isDirectory) {
                    val children = client.listFiles(full)
                    check(client.replyCode in 200..299 && children.none { it.name !in listOf(".", "..") }) { "Folder must be empty" }
                    client.removeDirectory(full)
                } else client.deleteFile(full)
            }
            else -> error("Unknown operation")
        }
        check(ok) { "FTP operation rejected: ${client.replyCode}" }
    }

    internal fun isLocalIpv4(address: InetAddress): Boolean =
        address is java.net.Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress)

    internal fun localAddress(value: String): InetAddress? {
        val parts = value.split('.')
        if (parts.size != 4 || parts.any { it.length !in 1..3 || it.any { ch -> ch !in '0'..'9' } || it.toInt() > 255 }) return null
        return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()).takeIf(::isLocalIpv4)
    }

    internal fun endpoints(sourceIp: String, targetIp: String): Pair<InetAddress, InetAddress> {
        val source = requireNotNull(localAddress(sourceIp)) { "Local network interface unavailable" }
        val target = requireNotNull(localAddress(targetIp)) { "Enter a private or link-local IPv4 address" }
        require(source != target) { "Enter the FTP server address, not this phone's address" }
        if (NetworkRoutes.wifi(source) == null) {
            val iface = HotspotDiscovery.interfaces().firstOrNull { it.second.address == source }?.second
                ?: error("Local network interface unavailable")
            require(HotspotDiscovery.hosts(source.address, iface.networkPrefixLength.toInt()).any { it.contentEquals(target.address) }) {
                "Target outside hotspot subnet"
            }
        }
        return source to target
    }

    @Synchronized private fun <T> session(source: InetAddress, target: InetAddress, port: Int, action: (FTPClient) -> T): T {
        require(isLocalIpv4(source) && isLocalIpv4(target) && port in 1..65535) { "FTP requires local IPv4 endpoints and a valid port" }
        val client = FTPClient()
        NetworkRoutes.wifi(source)?.let { client.setSocketFactory(it.socketFactory) }
        client.bufferSize = 65536
        client.setPassiveLocalIPAddress(source)
        client.connectTimeout = 4000
        client.defaultTimeout = 5000
        client.setDataTimeout(java.time.Duration.ofSeconds(8))
        client.setIpAddressFromPasvResponse(false)
        client.setRemoteVerificationEnabled(true)
        client.setControlEncoding("UTF-8")
        client.setReportActiveExternalIPAddress(source.hostAddress)
        try {
            client.connect(target, port, source, 0)
            check(client.login("anonymous", "switchnest")) { "FTP login rejected" }
            client.enterLocalPassiveMode()
            check(client.setFileType(org.apache.commons.net.ftp.FTP.BINARY_FILE_TYPE)) { "Binary mode rejected" }
            return action(client)
        } finally { if (client.isConnected) runCatching { client.disconnect() } }
    }
    private fun listDirectory(client: FTPClient, path: String): List<BrowserEntry> {
        require(validPath(path)) { "Invalid remote directory path" }
        val files = client.listFiles(path)
        if (client.replyCode == 550) throw DirectoryUnavailable(path)
        check(client.replyCode in 200..299) { "Directory listing failed: ${client.replyCode}" }
        return files.filter { validName(it.name) && (it.isDirectory || it.isFile) }
            .map { BrowserEntry(it.name, it.isDirectory, it.size, modifiedMillis = it.timestamp?.timeInMillis) }
            .sortedWith(compareBy<BrowserEntry> { !it.directory }.thenBy { it.name.lowercase() })
    }

    fun list(source: InetAddress, target: InetAddress, port: Int, path: String): List<BrowserEntry> =
        session(source, target, port) { listDirectory(it, path) }

    internal fun search(source: InetAddress, target: InetAddress, port: Int, pattern: String, check: () -> Unit): FtpSearchResult =
        session(source, target, port) { client ->
            FtpSearch.scan(pattern, check) { path ->
                try {
                    listDirectory(client, path)
                } catch (e: DirectoryUnavailable) {
                    if (path == "/") throw e
                    null
                }
            }
        }

    internal fun isCivappInbox(path: String, name: String, entries: Array<FTPFile>): Boolean =
        path == "/Install civapp" && name.endsWith(".civapp", ignoreCase = true) &&
            entries.any { it.isFile && it.name == "drop civapp here" }

    internal fun verifyUploadedSize(sent: Long, sizeReply: String?, directory: Array<FTPFile>, tempName: String, readBackSize: () -> Long) {
        val listedSize = directory.singleOrNull { it.name == tempName }?.takeIf { it.isFile }?.size
        val remoteSize = sizeReply?.trim()?.toLongOrNull() ?: listedSize
        check(remoteSize != null && remoteSize >= 0) { "FTP server could not report the temporary file size after upload ($sent bytes sent)" }
        if (remoteSize == 0L && sent > 0) {
            if (listedSize == sent) return
            val received = readBackSize()
            check(received == sent) { "Uploaded size mismatch: sent $sent bytes, read back $received" }
        } else {
            check(remoteSize == sent) { "Uploaded size mismatch: sent $sent bytes, server reports $remoteSize" }
        }
    }

    fun upload(source: InetAddress, target: InetAddress, port: Int, path: String, name: String, input: java.io.InputStream, monitor: TransferMonitor, conflicts: TransferConflicts = TransferConflicts()) = session(source, target, port) { client ->
        require(validName(name) && validPath(path))
        val finalPath = childPath(path, name)
        fun listDestination(): Array<FTPFile> {
            val files = client.listFiles(path)
            check(client.replyCode in 200..299) { "Cannot verify destination" }
            return files
        }
        val choice = conflicts.forItem(finalPath)
        fun matchingFile(files: Array<FTPFile>) =
            destinationMatch(name, false, files.asList(), choice, FTPFile::getName, FTPFile::isFile)
        monitor.check()
        val entries = listDestination()
        matchingFile(entries)
        if (isCivappInbox(path, name, entries)) {
            // STOR submits the installation. The inbox consumes the package on success.
            monitor.finalizeTransfer()
            client.setCopyStreamListener(monitor.listener())
            check(client.storeFile(finalPath, input)) { "Package submission failed: ${client.replyCode}" }
            return@session
        }
        // A visible temporary name also works on servers that omit dotfiles from LIST.
        val tempName = "switchnest-" + java.util.UUID.randomUUID() + ".part"
        val temp = path.trimEnd('/') + "/" + tempName
        client.setCopyStreamListener(monitor.listener())
        var completed = false
        try {
            check(client.storeFile(temp, input)) { "Upload failed" }
            client.setCopyStreamListener(null)
            val sent = monitor.bytes.get()
            check(TransferIntegrity.matches(monitor.total, sent)) { "Source size changed during upload" }
            val sizeReply = client.getSize(temp)
            val directory = listDestination()
            verifyUploadedSize(sent, sizeReply, directory, tempName) {
                var received = 0L
                val stream = client.retrieveFileStream(temp) ?: error("Cannot read back upload: FTP ${client.replyCode}")
                stream.use {
                    val buffer = ByteArray(65536)
                    while (true) {
                        monitor.check()
                        val count = it.read(buffer)
                        if (count < 0) break
                        received += count
                        check(received <= sent) { "Uploaded file exceeds $sent bytes" }
                    }
                }
                check(client.completePendingCommand()) { "Upload readback failed: FTP ${client.replyCode}" }
                received
            }
            val existing = matchingFile(listDestination())
            monitor.finalizeTransfer()
            fun publish(targetPath: String) {
                check(client.rename(temp, targetPath)) { "Cannot finalize upload: FTP ${client.replyCode}" }
                completed = true
            }
            if (existing == null) publish(finalPath)
            else {
                val original = childPath(path, existing.name)
                val backup = childPath(path, "switchnest-" + java.util.UUID.randomUUID() + ".bak")
                replaceStagedFile(backup,
                    park = { check(client.rename(original, backup)) { "Cannot move existing file aside: $original" } },
                    publish = { publish(original) },
                    restore = { listDestination().none { it.name.equals(existing.name, true) } && client.rename(backup, original) },
                    discard = { client.deleteFile(backup) }
                )
            }
        } finally { if (!completed) { runCatching { client.disconnect() }; runCatching { session(source, target, port) { cleanup -> cleanup.deleteFile(temp) } } } }
    }
    fun download(source: InetAddress, target: InetAddress, port: Int, path: String, output: java.io.OutputStream, monitor: TransferMonitor) = session(source, target, port) { client ->
        require(validPath(path) && path != "/")
        monitor.check()
        client.setCopyStreamListener(monitor.listener())
        check(client.retrieveFile(path, output)) { "Download failed" }
        monitor.check()
        check(TransferIntegrity.matches(monitor.total,monitor.bytes.get())) { "Downloaded size mismatch" }
    }
}

@Composable
fun FtpBrowserPanel(sourceIp: String, targetIp: String, port: Int, active: Boolean, selectProfile:(String,Int)->Unit, discover:()->Unit, checking:Boolean, center:TransferCenterState, reportConnection:(Boolean)->Unit, reconnect:Int, addressHistory: List<Pair<String, Int>>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var remotePath by remember(sourceIp, targetIp, port, active) { mutableStateOf("/") }
    var remote by remember(sourceIp, targetIp, port, active) { mutableStateOf(emptyList<BrowserEntry>()) }
    var status by remember(sourceIp, targetIp, port, active) { mutableStateOf(if (active) "Enter the Switch FTP address in Connections" else "Connect to Wi-Fi or start the hotspot") }
    var busy by remember(sourceIp, targetIp, port, active) { mutableStateOf(false) }
    var tree by remember { mutableStateOf<Uri?>(null) }
    var localPath by remember { mutableStateOf(emptyList<String>()) }
    val localForward=remember { mutableStateListOf<List<String>>() }
    var local by remember { mutableStateOf(emptyList<BrowserEntry>()) }
    var localQuery by remember { mutableStateOf("") }
    var remoteQuery by remember { mutableStateOf("") }
    val bySize = false
    val localVisible = remember(local, localQuery, bySize) { BrowserPresentation.entries(local, localQuery, bySize) }
    val remoteVisible = remember(remote, remoteQuery, bySize) { BrowserPresentation.entries(remote, remoteQuery, bySize) }
    var localStatus by remember { mutableStateOf("Choose a phone folder") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) { tree = uri; localForward.clear(); localPath = listOf(DocumentsContract.getTreeDocumentId(uri)) }
    }
    var localRefresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(tree, localPath, localRefresh) {
        val root = tree ?: return@LaunchedEffect
        val id = localPath.lastOrNull() ?: return@LaunchedEffect
        local = emptyList()
        val result = withContext(Dispatchers.IO) { runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(root, id)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val rows = mutableListOf<BrowserEntry>()
            context.contentResolver.query(children, cols, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    rows.add(BrowserEntry(
                        cursor.getString(1).orEmpty(),
                        cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        if (cursor.isNull(3)) -1L else cursor.getLong(3),
                        cursor.getString(0),
                        if (cursor.isNull(4)) null else cursor.getLong(4).takeIf { it > 0L },
                    ))
                }
            } ?: error("Folder unavailable")
            rows
        } }
        local = result.getOrDefault(emptyList())
        localStatus = result.fold({ "${it.size} entries" }, { it.message ?: "Cannot open folder" })
    }
    fun endpoints() = FtpBrowser.endpoints(sourceIp, targetIp)
    var pending by remember { mutableStateOf<Pair<BrowserEntry, Boolean>?>(null) }
    var loadedPath by remember { mutableStateOf<String?>(null) }
    var storage by remember { mutableIntStateOf(0) }
    var openedSwitchPane by remember { mutableStateOf(false) }
    val backPaths=remember { mutableStateListOf<String>() }
    val forwardPaths=remember { mutableStateListOf<String>() }
    LaunchedEffect(loadedPath,active) { reportConnection(active && loadedPath!=null) }
    fun load(path: String, history: Int = 0) {
        if (!active || busy) return
        busy = true
        status = "Loading..."
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val (source,target)=endpoints()
                FtpBrowser.list(source, target, port, path)
            } }
            result.onSuccess {
                if (!openedSwitchPane) {
                    storage = 1
                    openedSwitchPane = true
                }
                if (path != remotePath) {
                    when (history) {
                        -1 -> {
                            if (backPaths.isNotEmpty()) backPaths.removeAt(backPaths.lastIndex)
                            forwardPaths.add(remotePath)
                        }
                        1 -> {
                            if (forwardPaths.isNotEmpty()) forwardPaths.removeAt(forwardPaths.lastIndex)
                            backPaths.add(remotePath)
                        }
                        else -> {
                            backPaths.add(remotePath)
                            forwardPaths.clear()
                        }
                    }
                }
                remotePath = path
                remote = it
                loadedPath = path
            }.onFailure { if (it !is DirectoryUnavailable) loadedPath = null }
            status = result.fold({ "${it.size} entries" }, { it.message ?: "FTP connection failed" })
            busy = false
        }
    }
    LaunchedEffect(sourceIp,targetIp,port,active,reconnect) { if(active && targetIp.isNotBlank() && port in 1..65535) load("/") }
    var folderProgress by remember { mutableStateOf("") }
    var monitor by remember { mutableStateOf<TransferMonitor?>(null) }
    var centerToken by remember { mutableLongStateOf(0L) }
    DisposableEffect(Unit) { onDispose { monitor?.cancel(); center.finish(centerToken,0,0,true) } }
    val queue = remember { mutableStateListOf<QueueItem>() }
    val results = remember { mutableStateListOf<QueueResult>() }
    var multi by remember { mutableStateOf(false) }
    var stopQueue by remember { mutableStateOf(false) }
    var batchTotal by remember { mutableIntStateOf(0) }
    fun enqueue(entry: BrowserEntry, upload: Boolean) {
        if(busy || queue.any { it.upload != upload }) return
        val item = QueueItem(entry, upload)
        if (item in queue) queue.remove(item) else queue.add(item)
        results.clear()
    }
    var customBatch by remember { mutableStateOf(false) }
    var batchRoot by remember { mutableStateOf<Uri?>(null) }
    var batchFolder by remember { mutableStateOf<String?>(null) }
    var batchPath by remember { mutableStateOf<String?>(null) }
    var batchEndpoint by remember { mutableStateOf("") }
    var batchBytes by remember { mutableLongStateOf(0L) }
    var completedBytes by remember { mutableLongStateOf(0L) }
    var batchStarted by remember { mutableLongStateOf(0L) }
    val batchHistory=center.history
    val endpointKey="$sourceIp:$targetIp:$port"
    var conflictPrompt by remember { mutableStateOf<Pair<String, kotlinx.coroutines.CompletableDeferred<Pair<TransferChoice, Boolean>>>?>(null) }
    fun transferBatch(destination:String?=null, sourceTree:Uri?=tree, phoneFolder:String?=localPath.lastOrNull()) {
        if (!active || busy || center.running || queue.isEmpty() || queue.any { it.upload != queue.first().upload } || (destination==null && loadedPath != remotePath)) return
        val root = sourceTree ?: return
        val folder = phoneFolder ?: return
        val path = destination ?: remotePath
        customBatch = destination != null
        batchRoot=root;batchFolder=folder;batchPath=path;batchEndpoint=endpointKey
        batchBytes=TransferBatchPolicy.totalBytes(queue)
        completedBytes=0L;batchStarted=android.os.SystemClock.elapsedRealtime()
        busy = true
        results.clear()
        stopQueue = false
        batchTotal = queue.size
        val queueDirectionUpload=queue.first().upload
        centerToken=center.begin(queueDirectionUpload,batchTotal)
        val token=centerToken
        scope.launch {
          val batchJob = coroutineContext[kotlinx.coroutines.Job]
          val conflicts = TransferConflicts { path ->
              kotlinx.coroutines.runBlocking {
                  withContext(Dispatchers.Main) {
                      val decision = kotlinx.coroutines.CompletableDeferred<Pair<TransferChoice, Boolean>>(batchJob)
                      conflictPrompt = path to decision
                      try { decision.await() } finally { conflictPrompt = null }
                  }
              }
          }
          while (queue.isNotEmpty() && !stopQueue) {
            val item = queue.removeAt(0)
            val (entry, upload) = item
            val task = TransferMonitor(entry.name, if(entry.directory) -1 else entry.size, upload)
            monitor = task
            status = if (upload) "Uploading..." else "Downloading..."
            val result = withContext(Dispatchers.IO) { runCatching {
                val (source, target) = endpoints()
                val resolver = context.contentResolver
                if(entry.directory) {
                    FolderTransfer.transfer(resolver,root,folder,source,target,port,path,entry,upload,task,conflicts) { done,total,bytes,size ->
                        folderProgress = "$done / $total entries • "+BrowserPresentation.size(bytes)+" / "+BrowserPresentation.size(size)
                    }
                } else if (upload) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(root, entry.id)
                    resolver.openInputStream(uri)?.use { FtpBrowser.upload(source, target, port, path, entry.name, it, task, conflicts) } ?: error("Cannot open source")
                    0
                } else {
                    FolderTransfer.downloadFile(resolver, root, folder, source, target, port, path, entry, task, conflicts)
                    0
                }
            } }
            if(result.isSuccess && !entry.directory && entry.size>=0 && Long.MAX_VALUE-completedBytes>=entry.size) completedBytes+=entry.size
            monitor = null
            folderProgress = ""
            val cancelled = task.cancelled || result.exceptionOrNull() is TransferCancelled
            val skipped = result.exceptionOrNull() is ExistingItemSkipped
            val detail = result.fold(
                { if (it == 0) "Completed" else "Completed ($it existing items skipped)" },
                { if (cancelled) "Cancelled" else it.message ?: "Failed" }
            )
            results.add(QueueResult(item, result.isSuccess, detail, skipped))
            center.progress(token,results.size)
            if (cancelled) stopQueue = true
          }
          if(queue.isNotEmpty()) { queue.forEach { results.add(QueueResult(it,false,"Not transferred")) };queue.clear() }
          center.finish(token,results.count { it.success },results.count { !it.success && !it.skipped }, skipped = results.count { it.skipped })
          busy = false
          if(queueDirectionUpload) { if(path==remotePath) load(remotePath) } else { if(root==tree && folder==localPath.lastOrNull()) localRefresh++ }
        }
    }
    var showQueue by remember { mutableStateOf(false) }
    conflictPrompt?.let { (path, decision) ->
        var applyToRemaining by remember(decision) { mutableStateOf(false) }
        fun choose(choice: TransferChoice) { decision.complete(choice to applyToRemaining) }
        AlertDialog(
            onDismissRequest = { choose(TransferChoice.CANCEL) },
            title = { Text("Destination already exists") },
            text = {
                Column {
                    Text(path)
                    Text("Overwrite replaces the matching file or merges the matching folder.")
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = applyToRemaining, role = Role.Checkbox,
                            onValueChange = { applyToRemaining = it }
                        ),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Checkbox(checked = applyToRemaining, onCheckedChange = null)
                        Text("Apply to remaining conflicts")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choose(TransferChoice.OVERWRITE) }) { Text("Overwrite") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { choose(TransferChoice.CANCEL) }) { Text("Cancel") }
                    TextButton(onClick = { choose(TransferChoice.SKIP) }) { Text("Skip") }
                }
            }
        )
    }
    var deleteBatch by remember { mutableStateOf(false) }
    if(deleteBatch) AlertDialog(onDismissRequest={deleteBatch=false},title={Text("Delete ${queue.size} selected items?")},text={Text("Permanently delete selected items? Only empty remote folders can be deleted. Failed items remain selected.")},confirmButton={TextButton(enabled=!busy,onClick={
        deleteBatch=false
        val items=queue.toList();val path=remotePath;val root=tree
        busy=true
        scope.launch {
            var failures=0
            for(item in items) {
                val ok=withContext(Dispatchers.IO) { runCatching {
                    if(item.upload) { check(root!=null && !item.entry.directory);check(DocumentsContract.deleteDocument(context.contentResolver,DocumentsContract.buildDocumentUriUsingTree(root,item.entry.id))) }
                    else { check(active && loadedPath==path);val (source,target)=endpoints();FtpBrowser.mutate(source,target,port,path,"Delete",item.entry,"") }
                }.isSuccess }
                if(ok) queue.remove(item) else failures++
            }
            busy=false
            if(items.firstOrNull()?.upload==true) localRefresh++ else load(path)
            if(failures>0) android.widget.Toast.makeText(context,"$failures items could not be deleted",android.widget.Toast.LENGTH_LONG).show()
        }
    },colors=ButtonDefaults.textButtonColors(contentColor=MaterialTheme.colorScheme.error)) { Text("Delete") }},dismissButton={TextButton(onClick={deleteBatch=false}) { Text("Cancel") }})
    var operation by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<BrowserEntry?>(null) }
    var newName by remember { mutableStateOf("") }
    fun manage() {
        if (!active || busy || loadedPath != remotePath) return
        val op = operation
        val entry = selected
        val name = newName
        val path = remotePath
        operation = ""
        busy = true
        status = "Working..."
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val (source, target) = endpoints()
                FtpBrowser.mutate(source, target, port, path, op, entry, name)
            } }
            busy = false
            if (result.isSuccess) load(path) else status = result.exceptionOrNull()?.message ?: "Operation failed"
        }
    }
    if (operation.isNotEmpty()) {
        AlertDialog(onDismissRequest = { operation = "" }, title = { Text(operation) }, text = {
            Column {
                if (operation == "Delete") Text("Permanently delete " + selected?.name.orEmpty() + "? Only empty folders can be deleted.")
                else OutlinedTextField(value = newName, onValueChange = { newName = it }, label = { Text("Name") }, singleLine = true)
            }
        }, confirmButton = { TextButton(onClick = { manage() }, enabled = !busy && (operation == "Delete" || FtpBrowser.validName(newName))) { Text(if(operation=="Delete") "Delete" else "Confirm",color=if(operation=="Delete") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary) } }, dismissButton = { TextButton(onClick = { operation = "" }) { Text("Cancel") } })
    }
    pending?.let { (entry, upload) ->
        AlertDialog(onDismissRequest = { pending = null }, title = { Text(if (upload) "Upload file?" else "Download file?") }, text = { Text(entry.name + "\nYou’ll be asked what to do if a destination item already exists.") }, confirmButton = { TextButton(onClick = { pending = null; queue.clear(); queue.add(QueueItem(entry, upload)); transferBatch() }) { Text("Transfer") } }, dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } })
    }
    LaunchedEffect(center.openRequest) { if(center.openRequest>0 && center.running) showQueue=true }
    var downloadItems by remember { mutableStateOf(emptyList<BrowserEntry>()) }
    var downloadSource by remember { mutableStateOf("/") }
    val destinationPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val entries=downloadItems;downloadItems=emptyList()
        if(uri!=null && entries.isNotEmpty() && active && !busy && queue.isEmpty() && loadedPath==downloadSource && remotePath==downloadSource) {
            queue.addAll(entries.map { QueueItem(it,false) });transferBatch(downloadSource,uri,DocumentsContract.getTreeDocumentId(uri));showQueue=true
        }
    }
    fun beginDownload(entries:List<BrowserEntry>) {
        if(!active || busy || loadedPath!=remotePath || queue.isNotEmpty() || entries.isEmpty()) return
        downloadSource=remotePath;downloadItems=entries.toList();destinationPicker.launch(null)
    }
    var copyItems by remember { mutableStateOf(emptyList<BrowserEntry>()) }
    var copyRoot by remember { mutableStateOf<Uri?>(null) }
    var copyFolder by remember { mutableStateOf<String?>(null) }
    var copyPath by remember { mutableStateOf("/") }
    var copyListing by remember { mutableStateOf(emptyList<BrowserEntry>()) }
    var copyReady by remember { mutableStateOf(false) }
    var copyError by remember { mutableStateOf("") }
    var copyRefresh by remember { mutableIntStateOf(0) }
    var copyNewFolder by remember { mutableStateOf(false) }
    var copyName by remember { mutableStateOf("") }
    var copyCreating by remember { mutableStateOf(false) }
    fun beginCopy(entries:List<BrowserEntry>) {
        if(!active || busy || queue.isNotEmpty() || tree==null || entries.isEmpty()) return
        copyRoot=tree;copyFolder=localPath.lastOrNull();copyPath="/";copyReady=false;copyItems=entries.toList()
    }
    LaunchedEffect(copyItems,copyPath,copyRefresh) {
        if(copyItems.isEmpty()) return@LaunchedEffect
        copyReady=false;copyListing=emptyList();copyError="Loading..."
        val path=copyPath
        val result=withContext(Dispatchers.IO) { runCatching {
            val (source,target)=endpoints()
            FtpBrowser.list(source,target,port,path)
        } }
        copyListing=result.getOrDefault(emptyList()).filter { it.directory }
        copyReady=result.isSuccess
        copyError=result.exceptionOrNull()?.message ?: ""
    }
    if(copyItems.isNotEmpty()) AlertDialog(onDismissRequest={if(!copyCreating) copyItems=emptyList()},title={Text("Copy to Switch 2")},text={
        Column(Modifier.heightIn(max=420.dp)) {
            Text("${copyItems.size} selected • $copyPath")
            Row {
                TextButton(enabled=copyPath!="/" && !copyCreating,onClick={copyReady=false;copyPath=FtpBrowser.parentPath(copyPath)}) { Text("Up") }
                TextButton(enabled=copyReady && !copyCreating,onClick={copyNewFolder=true;copyName=""}) { Text("New folder") }
                TextButton(enabled=!copyCreating,onClick={copyReady=false;copyRefresh++}) { Text("Refresh") }
            }
            if(copyError.isNotBlank()) Text(copyError)
            LazyColumn(Modifier.weight(1f,fill=false)) {
                items(copyListing,key={it.name}) { entry ->
                    TextButton(enabled=copyReady && !copyCreating,onClick={copyReady=false;copyPath=FtpBrowser.childPath(copyPath,entry.name)}) { Text("📁 "+entry.name) }
                }
            }
        }
    },confirmButton={TextButton(enabled=copyReady && !copyCreating && !busy && active,onClick={
        val entries=copyItems;val root=copyRoot;val folder=copyFolder;val destination=copyPath
        copyItems=emptyList();queue.addAll(entries.map { QueueItem(it,true) });transferBatch(destination,root,folder);showQueue=true
    }) { Text("Copy here") }},dismissButton={TextButton(enabled=!copyCreating,onClick={copyItems=emptyList()}) { Text("Cancel") }})
    if(copyNewFolder) AlertDialog(onDismissRequest={copyNewFolder=false},title={Text("New destination folder")},text={OutlinedTextField(value=copyName,onValueChange={copyName=it},singleLine=true)},confirmButton={TextButton(enabled=FtpBrowser.validName(copyName),onClick={
        val path=copyPath;val name=copyName;copyNewFolder=false;copyCreating=true;copyReady=false
        scope.launch {
            val result=withContext(Dispatchers.IO) { runCatching { val (source,target)=endpoints();FtpBrowser.mutate(source,target,port,path,"Create folder",null,name) } }
            copyCreating=false
            if(result.isSuccess) copyRefresh++ else {copyError=result.exceptionOrNull()?.message ?: "Cannot create folder"}
        }
    }) { Text("Create") }},dismissButton={TextButton(onClick={copyNewFolder=false}) { Text("Cancel") }})
    val bookmarks=remember { context.getSharedPreferences("ftp_bookmarks",0) }
    var favorites by remember { mutableStateOf(bookmarks.getStringSet("paths",emptySet()).orEmpty().filter { FtpBrowser.validPath(it) }.sorted()) }
    var showProfiles by remember { mutableStateOf(false) }
    var showFavorites by remember { mutableStateOf(false) }
    val navigationAllowed = !busy && queue.isEmpty() && pending==null && operation.isEmpty()
    var addressInput by remember(showProfiles,targetIp) { mutableStateOf(targetIp) }
    var portInput by remember(showProfiles,port) { mutableStateOf(if(port in 1..65535) port.toString() else "1337") }
    val connectionLabel = if(!active || targetIp.isBlank()) "FTP Disconnected" else if(busy && loadedPath==null) "Connecting…" else if(loadedPath!=null) "FTP Connected" else "FTP Disconnected"
    val connectionColor = if(connectionLabel=="FTP Connected") MaterialTheme.colorScheme.primary else if(connectionLabel=="Connecting…") MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error
    if(showProfiles) AlertDialog(onDismissRequest={showProfiles=false},title={Text("FTP Connection")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(connectionLabel,color=connectionColor)
            fun fillAddress(host: String, number: Int) {
                addressInput = host
                portInput = number.toString()
            }
            val addressEditable = navigationAllowed && !checking && !center.running
            FtpAddressFields(addressInput, portInput, { addressInput = it }, { portInput = it },
                addressHistory, ::fillAddress, addressEditable)
            FtpServerReminder()
            TextButton(enabled=navigationAllowed && active && !checking && !center.running,onClick={showProfiles=false;discover()}) { Text("Find My Switch IP") }
            val number=portInput.toIntOrNull()
            val valid = FtpBrowser.localAddress(addressInput.trim()) != null
            Button(enabled=navigationAllowed && active && !center.running && valid && number!=null && number in 1..65535,onClick={showProfiles=false;if(addressInput.trim()==targetIp && number==port) load("/") else selectProfile(addressInput.trim(),number!!)}) { Text("Connect") }
            OutlinedButton(enabled=navigationAllowed && !center.running && targetIp.isNotBlank(),onClick={showProfiles=false;loadedPath=null;remote=emptyList();selectProfile("",port)},colors=ButtonDefaults.outlinedButtonColors(contentColor=MaterialTheme.colorScheme.error)) { Text("Disconnect") }
        }
    },confirmButton={TextButton(onClick={showProfiles=false}){Text("Close")}})
    if(showFavorites) AlertDialog(onDismissRequest={showFavorites=false},title={Text("Switch 2 favorites")},text={
        Column(Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState())) {
            TextButton(enabled=navigationAllowed && active && loadedPath==remotePath,onClick={
                favorites=(listOf(remotePath)+favorites).distinct().take(50);bookmarks.edit().putStringSet("paths",favorites.toSet()).apply()
            }) { Text("Bookmark current folder") }
            favorites.forEach { path ->
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    TextButton(modifier=Modifier.weight(1f),enabled=navigationAllowed && active && targetIp.isNotBlank(),onClick={showFavorites=false;load(path)}) { Text(path) }
                    TextButton(onClick={favorites=favorites-path;bookmarks.edit().putStringSet("paths",favorites.toSet()).apply()}) { Text("Remove") }
                }
            }
        }
    },confirmButton={TextButton(onClick={showFavorites=false}){Text("Close")}})
    var contextItem by remember { mutableStateOf<QueueItem?>(null) }
    var properties by remember { mutableStateOf<QueueItem?>(null) }
    contextItem?.let { item ->
        @OptIn(ExperimentalMaterial3Api::class)
        @Composable fun Actions() {
        ModalBottomSheet(onDismissRequest={contextItem=null}) {
            Text(item.entry.name,style=MaterialTheme.typography.titleLarge,modifier=Modifier.padding(16.dp))
            Column(Modifier.fillMaxWidth().padding(horizontal=16.dp)) {
                if(item.entry.directory) TextButton(enabled=navigationAllowed && (item.upload || active),onClick={contextItem=null;if(item.upload) { localForward.clear(); localPath=localPath+item.entry.id } else load(FtpBrowser.childPath(remotePath,item.entry.name))}) { Text("Open folder") }
                TextButton(enabled=navigationAllowed && active && (if(item.upload) tree!=null else loadedPath==remotePath),onClick={contextItem=null;if(item.upload) beginCopy(listOf(item.entry)) else beginDownload(listOf(item.entry))}) { Text("Copy to…") }
                if(!item.upload) {
                    TextButton(enabled=navigationAllowed && active && loadedPath==remotePath,onClick={contextItem=null;selected=item.entry;newName=item.entry.name;operation="Rename"}) { Text("Rename") }
                    TextButton(enabled=navigationAllowed && active && loadedPath==remotePath,onClick={contextItem=null;selected=item.entry;operation="Delete"}) { Text("Delete") }
                }
                TextButton(onClick={contextItem=null;properties=item}) { Text("Properties") }
            }
            TextButton(onClick={contextItem=null}) { Text("Cancel") }
        }
        }
        Actions()
    }
    properties?.let { item ->
        AlertDialog(onDismissRequest={properties=null},title={Text("Properties")},text={
            Column {
                Text(item.entry.name)
                Text(if(item.upload) "Location: Phone" else "Location: Switch 2 • $remotePath")
                Text(if(item.entry.directory) "Type: Folder" else "Type: File")
                Text(if(item.entry.directory) "Size: Not calculated" else "Size: "+BrowserPresentation.size(item.entry.size))
            }
        },confirmButton={TextButton(onClick={properties=null}) { Text("Close") }})
    }
    var searchOpen by remember { mutableStateOf(false) }
    if (searchOpen) FtpSearchDialog(
        search = { pattern, check ->
            val (source, target) = endpoints()
            FtpBrowser.search(source, target, port, pattern, check)
        },
        onDismiss = { searchOpen = false },
        onOpen = { hit ->
            searchOpen = false
            storage = 1
            load(if (hit.entry.directory) hit.path else FtpBrowser.parentPath(hit.path))
        }
    )
    Column(Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            NestPageTitle(if(multi) "${queue.size} selected" else "FTP Manager",Modifier.weight(1f))
            if (!multi) TextButton(
                enabled = navigationAllowed && active && loadedPath != null && !checking && !center.running,
                onClick = { searchOpen = true }
            ) { Text("Search server") }
            Button(modifier=Modifier.heightIn(min=48.dp),enabled=!busy,onClick={if(multi){queue.clear();multi=false}else{results.clear();multi=true}}) { Text(if(multi) "Done" else "Select") }

        }
        var toolsMenu by remember { mutableStateOf(false) }
        monitor?.let { task -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(8.dp)) { Text(if(task.upload) "Uploading • "+task.name else "Downloading • "+task.name,maxLines=1,overflow=TextOverflow.Ellipsis); Text("${results.size} / $batchTotal processed"); TextButton(onClick={showQueue=true}) { Text("Open Transfer Center") } } } }
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            if(multi) TextButton(enabled=!busy,onClick={val upload=queue.firstOrNull()?.upload ?: (storage==0);val entries=if(upload) localVisible else remoteVisible; if(upload || (active && loadedPath==remotePath)){if(queue.size==entries.size && entries.all { QueueItem(it,upload) in queue }) queue.clear() else {queue.clear();queue.addAll(entries.map { QueueItem(it,upload) })}}}) { Text("Select all") }
            if(queue.isNotEmpty() && !busy) TextButton(onClick={queue.clear()}) { Text("Clear") }
            Box { TextButton(onClick={toolsMenu=true}) { Text("⋮") }; DropdownMenu(expanded=toolsMenu,onDismissRequest={toolsMenu=false}) { DropdownMenuItem(text={Text("Transfer Center")},onClick={toolsMenu=false;showQueue=true}); DropdownMenuItem(text={Text("Connections")},enabled=navigationAllowed,onClick={toolsMenu=false;showProfiles=true}); DropdownMenuItem(text={Text("New folder")},enabled=navigationAllowed && active && loadedPath==remotePath,onClick={toolsMenu=false;selected=null;newName="";operation="Create folder"}); DropdownMenuItem(text={Text("Favorites")},enabled=navigationAllowed,onClick={toolsMenu=false;showFavorites=true}) } }
            Button(modifier=Modifier.heightIn(min=48.dp),colors=ButtonDefaults.buttonColors(containerColor=if(connectionLabel=="FTP Connected") androidx.compose.ui.graphics.Color(0xFFC62828) else androidx.compose.ui.graphics.Color(0xFF16834C),contentColor=androidx.compose.ui.graphics.Color.White),enabled=navigationAllowed && !center.running && !checking,onClick={if(connectionLabel=="FTP Connected"){loadedPath=null;remote=emptyList();selectProfile("",port)}else showProfiles=true}) { Text(if(connectionLabel=="FTP Connected") "Disconnect" else "Connect") }
            Text(connectionLabel,color=connectionColor,style=MaterialTheme.typography.labelMedium,modifier=Modifier.weight(1f),maxLines=2)
        }
        if(queue.isNotEmpty() && !busy) {
            val bytes=TransferBatchPolicy.totalBytes(queue)
            Text("${queue.size} selected • "+if(bytes<0) "Total size not calculated" else BrowserPresentation.size(bytes),style=MaterialTheme.typography.bodySmall)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth >= 600.dp
            val phonePanel: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedCard(modifier) { Column(Modifier.fillMaxSize().padding(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Button(onClick={picker.launch(null)},enabled=!busy && queue.isEmpty(),modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) { Text("Choose Folder") }
            if(tree!=null) Row { TextButton(enabled=navigationAllowed && localPath.size>1,onClick={localForward.add(localPath);localPath=localPath.dropLast(1)}) { Text("← Back") }; TextButton(enabled=navigationAllowed && localForward.isNotEmpty(),onClick={localPath=localForward.removeAt(localForward.lastIndex)}) { Text("Forward →") }; Spacer(Modifier.weight(1f)); TextButton(enabled=navigationAllowed,onClick={localRefresh++}) { Text("Refresh") } }
            if(tree!=null && local.isEmpty()) Text(localStatus,style=MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(localVisible,key={it.id}) { entry ->
                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    if(multi) Checkbox(modifier=Modifier.semantics { contentDescription = "Select "+(if(entry.directory) "folder " else "file ")+entry.name },checked=QueueItem(entry,true) in queue,onCheckedChange={multi=true;enqueue(entry,true)},enabled=!busy && tree!=null)
                    BrowserActionItem(highlighted=QueueItem(entry,true) in queue,modifier=Modifier.weight(1f),onClick={if(multi || queue.isNotEmpty()) enqueue(entry,true) else if(entry.directory) { localForward.clear(); localPath=localPath+entry.id } else contextItem=QueueItem(entry,true)},onLongClick={if(multi) enqueue(entry,true) else contextItem=QueueItem(entry,true)},enabled=!busy && (if(multi || queue.isNotEmpty()) tree!=null && queue.all { it.upload } else tree!=null)) {
                        Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) { BrowserFileIcon(entry.directory); Column(Modifier.weight(1f)) { Text(entry.name,maxLines=2,overflow=TextOverflow.Ellipsis); Text(remember(entry) { BrowserPresentation.metadata(entry) },style=MaterialTheme.typography.labelSmall) } }
                    }
                    if(!multi) TextButton(onClick={contextItem=QueueItem(entry,true)},enabled=navigationAllowed && tree!=null) { Text("⋮",modifier=Modifier.semantics { contentDescription="Actions for "+entry.name }) }
                }
            }
            }
            Text("${localVisible.size} items",style=MaterialTheme.typography.labelSmall)

                } }
            }
            val switchPanel: @Composable (Modifier) -> Unit = { modifier ->
                OutlinedCard(modifier) { Column(Modifier.fillMaxSize().padding(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(enabled=navigationAllowed && active && (backPaths.isNotEmpty() || remotePath!="/"),onClick={if(backPaths.isNotEmpty()) load(backPaths.last(),-1) else load(FtpBrowser.parentPath(remotePath))}) { Text("← Back") }
                TextButton(enabled=navigationAllowed && active && forwardPaths.isNotEmpty(),onClick={load(forwardPaths.last(),1)}) { Text("Forward →") }
                Spacer(Modifier.weight(1f))
                TextButton(enabled=navigationAllowed && active && targetIp.isNotBlank() && sourceIp.isNotBlank(),onClick={load(remotePath)}) { Text("Refresh") }
            }
            Text(status,style=MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(remoteVisible,key={it.name}) { entry ->
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if(multi) Checkbox(modifier=Modifier.semantics { contentDescription = "Select "+(if(entry.directory) "folder " else "file ")+entry.name },checked=QueueItem(entry,false) in queue,onCheckedChange={multi=true;enqueue(entry,false)},enabled=!busy && active && loadedPath==remotePath)
                BrowserActionItem(highlighted=QueueItem(entry,false) in queue,modifier=Modifier.weight(1f),onClick={if(multi || queue.isNotEmpty()) enqueue(entry,false) else if(entry.directory) load(FtpBrowser.childPath(remotePath,entry.name)) else contextItem=QueueItem(entry,false)},onLongClick={if(multi) enqueue(entry,false) else contextItem=QueueItem(entry,false)},enabled=!busy && active && loadedPath==remotePath && queue.all { !it.upload }) { Row(Modifier.fillMaxWidth().heightIn(min=56.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) { BrowserFileIcon(entry.directory); Column(Modifier.weight(1f)) { Text(entry.name,maxLines=2,overflow=TextOverflow.Ellipsis); Text(remember(entry) { BrowserPresentation.metadata(entry) },style=MaterialTheme.typography.labelSmall) } } }
                var menu by remember(entry) { mutableStateOf(false) }
                if(!multi) Box {
                    TextButton(onClick = { menu = true }, enabled = active && !busy && loadedPath == remotePath && queue.isEmpty()) { Text("⋮",modifier=Modifier.semantics { contentDescription="Actions for "+entry.name }) }
                    DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                        DropdownMenuItem(text={Text("More actions")},onClick={menu=false;contextItem=QueueItem(entry,false)})
                        DropdownMenuItem(text={Text("Rename")},onClick={menu=false;selected=entry;newName=entry.name;operation="Rename"})
                        DropdownMenuItem(text={Text("Delete")},onClick={menu=false;selected=entry;operation="Delete"})
                    }
                }
                }
            }
            }
            Text("${remoteVisible.size} files and folders",style=MaterialTheme.typography.bodySmall)
                } }
            }
            if(wide) Row(Modifier.fillMaxSize(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                phonePanel(Modifier.weight(1f).fillMaxHeight())
                switchPanel(Modifier.weight(1f).fillMaxHeight())
            } else Column(Modifier.fillMaxSize()) {
                TabRow(selectedTabIndex=storage) {
                    Tab(selected=storage==0,onClick={if(queue.isEmpty()) storage=0},text={Text("Phone")})
                    Tab(selected=storage==1,onClick={if(queue.isEmpty()) storage=1},text={Text("Switch 2")})
                }
                if(storage==0) phonePanel(Modifier.weight(1f).fillMaxWidth()) else switchPanel(Modifier.weight(1f).fillMaxWidth())
            }
        }
        if(multi) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
                TextButton(enabled=!busy && active && queue.isNotEmpty(),onClick={val upload=queue.first().upload;val entries=queue.map { it.entry };queue.clear();multi=false;if(upload) beginCopy(entries) else beginDownload(entries)}) { Text("Copy") }
                TextButton(enabled=false,onClick={}) { Text("Move") }
                TextButton(enabled=!busy && queue.isNotEmpty() && (if(queue.first().upload) tree!=null && queue.none { it.entry.directory } else active && loadedPath==remotePath),onClick={deleteBatch=true},colors=ButtonDefaults.textButtonColors(contentColor=MaterialTheme.colorScheme.error)) { Text("Delete") }
                TextButton(enabled=!busy && queue.size==1,onClick={contextItem=queue.first();queue.clear();multi=false}) { Text("More") }
            }
        }
    }
    if(showQueue && conflictPrompt == null) AlertDialog(onDismissRequest={showQueue=false},title={Text("Transfer Center")},text={
        Column(Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState())) {
            monitor?.let { TransferMonitorPanel(it); if(folderProgress.isNotBlank()) Text(folderProgress) }

            if (batchTotal > 0 && (center.running || results.isNotEmpty())) {
                Text("Batch: ${results.size} / $batchTotal processed")
                Text("Switch 2: "+batchPath.orEmpty())
                Text("Phone: "+batchFolder.orEmpty(),maxLines=2,overflow=TextOverflow.Ellipsis)
                BatchByteProgress(batchBytes,completedBytes,monitor,batchStarted,busy && monitor!=null)
                LinearProgressIndicator(progress = { (results.size.toFloat() / batchTotal).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text("${results.count { it.success }} completed • ${results.count { !it.success && !it.skipped }} failed/cancelled • ${results.count { it.skipped }} skipped")
            }
            if (queue.isNotEmpty()) {
                Text("Pending transfers: ${queue.size}")
                queue.toList().forEach { item ->
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text((if (item.upload) "↑ " else "↓ ") + item.entry.name, Modifier.weight(1f))
                        TextButton(enabled=!busy,onClick = { queue.remove(item) }) { Text("Remove") }
                    }
                }
                if (!busy) Button(onClick = { transferBatch() }, enabled = active && tree != null && loadedPath == remotePath) { Text("Start queue") }
            }
            if (center.running && batchTotal>0 && results.size<batchTotal) OutlinedButton(onClick = { stopQueue = true; monitor?.cancel() }) { Text("Stop batch") }
            results.filter { it.success }.forEach { done -> Text(done.message+" • "+done.item.entry.name) }
            results.filter { !it.success }.forEach { failure ->
                Text(failure.item.entry.name + ": " + failure.message + if(failure.item.entry.directory && !failure.skipped) " • Partial folder may remain; inspect destination before retrying." else "")
            }
            if (!busy && active && batchEndpoint==endpointKey && batchRoot!=null && batchFolder!=null && batchPath!=null && TransferBatchPolicy.retryable(results).isNotEmpty()) OutlinedButton(onClick = {
                val root=batchRoot;val folder=batchFolder;val path=batchPath
                val failed=TransferBatchPolicy.retryable(results)
                queue.clear();queue.addAll(failed);transferBatch(path,root,folder)
            }) { Text("Retry failed files to same destination") }
            if(batchHistory.isNotEmpty()) {
                Text("Recent batches (this session)",style=MaterialTheme.typography.titleSmall)
                batchHistory.forEach { Text(it,style=MaterialTheme.typography.bodySmall) }
            }
            if (!busy && (queue.isNotEmpty() || results.isNotEmpty() || batchHistory.isNotEmpty())) TextButton(onClick = { queue.clear(); results.clear(); batchTotal = 0; customBatch=false;center.clear();batchRoot=null;batchFolder=null;batchPath=null }) { Text("Clear queue and history") }


        }
    },confirmButton={TextButton(onClick={showQueue=false}){Text("Close")}})

}
@Composable
private fun TransferMonitorPanel(task: TransferMonitor) {
    var bytes by remember(task) { mutableLongStateOf(0L) }
    var total by remember(task) { mutableLongStateOf(task.expectedTotal.get()) }
    var speed by remember(task) { mutableDoubleStateOf(0.0) }
    var cancelling by remember(task) { mutableStateOf(false) }
    var canCancel by remember(task) { mutableStateOf(true) }
    LaunchedEffect(task) {
        while (true) {
            bytes = task.bytes.get()
            total = task.expectedTotal.get()
            speed = bytes * 1000.0 / (android.os.SystemClock.elapsedRealtime() - task.started).coerceAtLeast(1L)
            canCancel = task.cancellable
            kotlinx.coroutines.delay(250)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text((if (task.upload) "Uploading: " else "Downloading: ") + task.name)
        if (total > 0) {
            val fraction = (bytes.toDouble() / total).coerceIn(0.0, 1.0)
            LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
            Text("${(fraction * 100).toInt()}% • ${BrowserPresentation.size(bytes)} / ${BrowserPresentation.size(total)}")
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(BrowserPresentation.size(bytes)+" transferred")
        }
        Text(String.format(java.util.Locale.US, "%.2f MiB/s (average)", speed / 1048576.0))
        if (total > bytes && speed > 0) Text("ETA: ${((total - bytes) / speed).toLong()} s")
        OutlinedButton(onClick = { task.cancel(); cancelling = task.cancelled }, enabled = canCancel && !cancelling) { Text(if (cancelling) "Cancelling..." else if (!canCancel) "Finalizing..." else "Cancel transfer") }
    }
}

@Composable private fun BrowserFileIcon(directory:Boolean) {
    val color=if(directory) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(44.dp)) {
        val w=size.width;val h=size.height
        if(directory) {
            drawRoundRect(color,Offset(w*.06f,h*.16f),Size(w*.44f,h*.35f),CornerRadius(w*.07f))
            drawRoundRect(color,Offset(w*.06f,h*.29f),Size(w*.88f,h*.57f),CornerRadius(w*.07f))
        } else {
            drawRoundRect(color.copy(alpha=.25f),Offset(w*.2f,h*.06f),Size(w*.6f,h*.88f),CornerRadius(w*.06f))
            for(i in 0..2) drawLine(color,Offset(w*.32f,h*(.45f+i*.12f)),Offset(w*.68f,h*(.45f+i*.12f)),strokeWidth=w*.035f)
        }
    }
}

@Composable
internal fun FtpServerReminder() {
    Text(
        "Start the FTP server on your Switch 2 first.",
        style = MaterialTheme.typography.bodySmall,
        color = androidx.compose.ui.graphics.Color(0xFFF5C66D),
        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
    )
}

@Composable
private fun FtpSearchDialog(
    search: (String, () -> Unit) -> FtpSearchResult,
    onDismiss: () -> Unit,
    onOpen: (FtpSearchHit) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<FtpSearchResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(submitted) {
        val pattern = submitted ?: return@LaunchedEffect
        val found = withContext(Dispatchers.IO) { runCatching { search(pattern) { ensureActive() } } }
        found.onSuccess { result = it }.onFailure { error = it.message ?: "FTP search failed" }
        submitted = null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Search FTP server") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(255); result = null; error = null },
                    singleLine = true, enabled = submitted == null,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("File or folder name") },
                    supportingText = { Text("* matches any text. ? matches one character.") },
                )
                if (submitted != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Searching server…")
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                result?.let { found ->
                    Text(when (found.hits.size) {
                        0 -> "No matches found"
                        1 -> "1 match"
                        else -> "${found.hits.size} matches"
                    })
                    if (found.limited) Text("Search limit reached. Some paths were not checked.")
                    if (found.unreadable == 1) Text("One folder could not be listed.")
                    else if (found.unreadable > 1) Text("${found.unreadable} folders could not be listed.")
                    LazyColumn(Modifier.heightIn(max = 290.dp)) {
                        items(found.hits) { hit ->
                            TextButton(onClick = { onOpen(hit) }, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(hit.entry.name)
                                    Text(hit.path, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = query.isNotBlank() && submitted == null,
                onClick = { result = null; error = null; submitted = query.trim() }
            ) { Text("Search") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (submitted == null) "Close" else "Cancel") } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BrowserActionItem(modifier:Modifier=Modifier,highlighted:Boolean=false,onClick:()->Unit,onLongClick:()->Unit,enabled:Boolean,content:@Composable ()->Unit) {
    Box(modifier.clip(MaterialTheme.shapes.small).background(if(highlighted) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent).combinedClickable(enabled=enabled,onClick=onClick,onLongClick=onLongClick,onLongClickLabel="Select item").padding(8.dp)) { content() }
}

@Composable
private fun BatchByteProgress(total:Long,completed:Long,task:TransferMonitor?,started:Long,running:Boolean) {
    var current by remember(task) { mutableLongStateOf(task?.bytes?.get() ?: 0L) }
    var elapsed by remember(started) { mutableLongStateOf(1L) }
    LaunchedEffect(task,started,running) {
        while(running) {
            current=task?.bytes?.get() ?: 0L
            elapsed=(android.os.SystemClock.elapsedRealtime()-started).coerceAtLeast(1L)
            kotlinx.coroutines.delay(250)
        }
    }
    if(total>0) {
        val bytes=(completed.coerceAtMost(total)+current.coerceIn(0L,(total-completed).coerceAtLeast(0L))).coerceAtMost(total)
        LinearProgressIndicator(progress={ (bytes.toDouble()/total).toFloat() },modifier=Modifier.fillMaxWidth())
        Text("Batch bytes: "+BrowserPresentation.size(bytes)+" / "+BrowserPresentation.size(total))
        if(running && bytes>0) {
            val speed=bytes*1000.0/elapsed
            Text(String.format(java.util.Locale.US,"Batch average: %.2f MiB/s",speed/1048576.0))
            if(total>bytes) Text("Estimated remaining: "+((total-bytes)/speed).toLong()+" s")
        }
    } else Text("Overall byte total unavailable; tracking items instead")
}

object TransferBatchPolicy {
    fun totalBytes(items:List<QueueItem>):Long = items.fold(0L) { total,item ->
        if(total<0 || item.entry.directory || item.entry.size<0 || Long.MAX_VALUE-total<item.entry.size) -1L else total+item.entry.size
    }
    fun retryable(results:List<QueueResult>):List<QueueItem> = results.filter { !it.success && !it.skipped && !it.item.entry.directory }.map { it.item }
}
