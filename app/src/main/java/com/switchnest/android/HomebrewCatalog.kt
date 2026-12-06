package com.switchnest.android

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll

data class HomebrewEntry(val name: String, val repository: String, val category: String, val source: String = "Curated")
object HomebrewCatalog {
    val starter = listOf(
        HomebrewEntry("RetroArch", "NerdsMcGee/retroarch-s2", "Emulation"),
        HomebrewEntry("SW2NES", "Rodpad/SW2NES", "Emulation"),
        HomebrewEntry("SW2SNES", "Rodpad/SW2SNES", "Emulation"),
        HomebrewEntry("SW2PS2", "Rodpad/SW2PS2", "Emulation"),
        HomebrewEntry("Toronja (3DS)", "Olmectron/toronja", "Emulation"),
        HomebrewEntry("OunceShell", "", "Tools"),
        HomebrewEntry("Blacklist Tool (Switch 2)", "s8n/blacklist-tool", "Tools"),
        HomebrewEntry("90DNS Tester", "souldbminerr/90DNS-Tester", "Tools"),
        HomebrewEntry("Force Internal Speaker", "souldbminerr/switch_internal_speakers_nro", "Tools"),
        HomebrewEntry("FTPD Plugin", "NerdsMcGee/kaihen-ftpd-plugin", "Tools"),
        HomebrewEntry("Checkpoint", "wowilookgood/Checkpoint", "Tools"),
        HomebrewEntry("PKSM", "wowilookgood/PKSM", "Tools"),
        HomebrewEntry("NXGallery", "wowilookgood/NXGallery", "Tools"),
        HomebrewEntry("Donkey Kong Country 2", "souldbminerr/DKC2Recomp-NX", "Games"),
        HomebrewEntry("Donkey Kong Country 3", "souldbminerr/DKC3Recomp-NX", "Games"),
        HomebrewEntry("xStarbound", "Sergaliciousnes/xStarbound-Switch2", "Games"),
        HomebrewEntry("Super Mario 64 EX", "NerdsMcGee/sm64ex-alo-s2", "Games"),
        HomebrewEntry("Sonic 3 AIR", "NerdsMcGee/sonic3air-s2", "Games"),
        HomebrewEntry("Sonic Robo Blast 2", "misshexa66/SRB2-Ounce", "Games"),
        HomebrewEntry("Dr. Robotnik Ring Racers", "misshexa66/RingRacers-Ounce", "Games"),
        HomebrewEntry("UnleashedRecomp", "Lightmaxifrvr/UnleashedRecomp-NX2", "Games"),
        HomebrewEntry("OpenRCT2", "souldbminerr/OpenRCT2-Switch", "Games"),
        HomebrewEntry("Chiaki-ng/Akira", "chiaki-ng/akira-ounce", "Streaming"),
        HomebrewEntry("Moonlight", "", "Streaming"),
        HomebrewEntry("pokeplatinum", "cybervisi0n/pokeplatinum", "Games"),
        HomebrewEntry("Dusklight", "wowilookgood/dusklight", "Games"),
        HomebrewEntry("Nic Cage Eats Stuff", "PennyLoafer5/nces-switch2", "Games"),
        HomebrewEntry("Angry Birds Reloaded", "githubuser77777/abreloaded_nx2", "Games"),
        HomebrewEntry("Bad Apple!", "souldbminerr/bad-apple-switch", "Fun"),
        HomebrewEntry("KaiTube", "Sank-kab/KaiTube", "Streaming"),
        HomebrewEntry("Super Smash Bros. Melee", "Prlxd/melee-switch2-port", "Games"),
        HomebrewEntry("KaiPlayer", "mizuiroame/kaiplayer", "Media"),
        HomebrewEntry("Donut", "Rix565/ouncedonut", "Fun"),
        HomebrewEntry("CivSwitch", "Gezine/CivSwitch", "Tools"),
        HomebrewEntry("SeedSwap", "Hinoaaaaaf212/SeedSwap", "Tools")
    )
    fun validRepository(value: String) = value.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}/[A-Za-z0-9_.-]{1,100}")) && value.substringAfter('/') !in listOf(".", "..")
    fun filter(entries: List<HomebrewEntry>, query: String, category: String) = entries.filter {
        (category == "All" || it.category == category) && listOf(it.name, it.repository, it.category).any { field -> field.contains(query.trim(), true) }
    }
}
internal data class PendingPackage(val files: StagedHomebrew, val identity: Triple<String, String, String>)

internal class HomebrewStaging {
    private val packages = mutableStateMapOf<String, PendingPackage>()

    fun forRepository(repository: String?) = repository?.let { packages[it.lowercase(java.util.Locale.ROOT)] }

    fun stage(files: StagedHomebrew, identity: Triple<String, String, String>) {
        packages[identity.first.lowercase(java.util.Locale.ROOT)] = PendingPackage(files, identity)
    }

    fun clear(repository: String) {
        packages.remove(repository.lowercase(java.util.Locale.ROOT))
    }
}

@Composable
fun HomebrewManagerPanel(sourceIp: String, targetIp: String, port: Int, active: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf(CommunityCache.Snapshot(CommunityDiscovery.Result(emptyList(),emptyList(),emptyList()),0)) }
    var releaseEntry by remember { mutableStateOf<HomebrewEntry?>(null) }
    var installationSuccess by remember { mutableStateOf<Pair<String,String>?>(null) }
    var release by remember { mutableStateOf<HomebrewRelease?>(null) }
    var releaseError by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(emptyList<HomebrewRelease>()) }
    var historyPage by remember { mutableIntStateOf(1) }
    var historyMode by remember { mutableStateOf(false) }
    var selectedAsset by remember { mutableStateOf<ReleaseAsset?>(null) }
    var confirmedAsset by remember { mutableStateOf<String?>(null) }
    var download by remember { mutableStateOf<DownloadProgress?>(null) }
    val staging = remember { HomebrewStaging() }
    val pendingPackage = staging.forRepository(releaseEntry?.repository)
    val staged = pendingPackage?.files
    val stagedIdentity = pendingPackage?.identity
    val receiptStore = remember { InstalledHomebrew(context) }
    var receipts by remember { mutableStateOf(runCatching { receiptStore.records() }.getOrDefault(emptyList())) }
    var confirmRemoval by remember { mutableStateOf<InstallReceipt?>(null) }
    var showRecovery by remember { mutableStateOf(false) }
    var backups by remember { mutableStateOf<List<RecoveryBackup>>(emptyList()) }
    var recoveryChoice by remember { mutableStateOf<RecoveryBackup?>(null) }
    var showInstalled by remember { mutableStateOf(false) }
    var receiptBusy by remember { mutableStateOf(false) }
    var receiptStatus by remember { mutableStateOf("") }
    var install by remember { mutableStateOf<InstallProgress?>(null) }
    var confirmInstall by remember { mutableStateOf(false) }
    var confirmUpdate by remember { mutableStateOf(false) }
    var installedCount by remember { mutableIntStateOf(0) }
    var installPath by remember { mutableStateOf("") }
    var installBytes by remember { mutableLongStateOf(0) }
    var installTotal by remember { mutableLongStateOf(0) }
    val currentConnection by rememberUpdatedState(listOf(sourceIp, targetIp, port.toString(), active.toString()))
    val connectionToken = listOf(sourceIp, targetIp, port.toString(), active.toString())
    LaunchedEffect(connectionToken) { install?.cancel() }
    LaunchedEffect(install) {
        val task = install ?: return@LaunchedEffect
        while (true) {
            installedCount = task.completed.get()
            installPath = task.path
            installBytes = task.current?.bytes?.get() ?: 0
            installTotal = task.current?.total ?: 0
            kotlinx.coroutines.delay(250)
        }
    }
    var downloadMessage by remember(releaseEntry?.repository) { mutableStateOf("") }
    var transferred by remember { mutableLongStateOf(0L) }
    var elapsed by remember { mutableLongStateOf(1L) }
    var stageLabel by remember { mutableStateOf("") }
    DisposableEffect(Unit) { onDispose { download?.cancelled?.set(true); install?.cancel() } }
    LaunchedEffect(download) {
        val task = download ?: return@LaunchedEffect
        while (true) {
            transferred = task.bytes.get()
            elapsed = (android.os.SystemClock.elapsedRealtime() - task.started).coerceAtLeast(1)
            stageLabel = task.stage
            kotlinx.coroutines.delay(250)
        }
    }
    fun startDownload(entry: HomebrewEntry, asset: ReleaseAsset) {
        val zipOnly = asset.name.endsWith(".zip",true)
        if (download != null || staged != null) return
        val identity = Triple(entry.repository, release?.tag ?: return, asset.name)
        val task = DownloadProgress(asset.size)
        download = task
        transferred = 0
        elapsed = 1
        stageLabel = "Downloading"
        downloadMessage = ""
        selectedAsset = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { HomebrewDownload.download(java.io.File(context.filesDir, "homebrew-staging"), entry.repository, asset, task, archiveOnly=zipOnly).also { item ->
                    if(zipOnly) {
                        try {
                            val values=android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,asset.name); put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"application/zip"); put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,"Download/SwitchNest"); put(android.provider.MediaStore.MediaColumns.IS_PENDING,1) }
                            val resolver=context.contentResolver
                            val uri=resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values) ?: error("Cannot create download")
                            try { resolver.openOutputStream(uri)?.use { out -> java.io.File(item.directory,asset.name).inputStream().use { input -> val buffer=ByteArray(65536); while(true) { task.check(); val n=input.read(buffer); if(n<0) break; out.write(buffer,0,n) } } } ?: error("Cannot open download"); task.check(); resolver.update(uri,android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING,0) },null,null) } catch(e:Exception) { resolver.delete(uri,null,null); throw e }
                        } finally { item.directory.parentFile?.deleteRecursively() }
                    }
                } }
            }
            result.onSuccess { if(zipOnly) downloadMessage="Saved to Downloads/SwitchNest" else { staging.stage(it, identity); downloadMessage = "Staged " + it.files + " files"; if(active && sourceIp.isNotBlank() && targetIp.isNotBlank() && port in 1..65535) confirmInstall=true } }.onFailure { downloadMessage = it.message ?: "Download failed" }
            download = null
        }
    }
    fun startInstall(update: Boolean = false) {
        val item = staged ?: return
        if (!active || install != null || download != null) return
        val identity = stagedIdentity ?: return
        val displayName = releaseEntry?.takeIf { it.repository.equals(identity.first,true) }?.name ?: return
        val previous = receipts.lastOrNull { it.repo.equals(identity.first,true) && it.target == "$targetIp:$port" }
        val task = InstallProgress()
        val token = connectionToken
        install = task
        installedCount = 0
        installPath = ""
        confirmInstall = false
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val files = HomebrewInstall.plan(item.directory).map { InstalledFile(it.second,it.first.length(),HomebrewBackup.hash(it.first)) }
                val next = InstallReceipt(identity.first,identity.second,identity.third,"$targetIp:$port",System.currentTimeMillis(),files)
                val summary = if (update) HomebrewUpdate.update(java.io.File(context.filesDir,"homebrew-backups"),item.directory,requireNotNull(previous).also { check(!it.removed) { "Installation was removed" } },next,sourceIp,targetIp,port,task,{ currentConnection == token }) { receiptStore.add(next) }
                else {
                    val count = HomebrewInstall.install(item.directory, sourceIp, targetIp, port, task) { currentConnection == token }
                    receiptStore.add(next)
                    "Installed $count files. Size verified; launch compatibility not verified."
                }
                val cleared = runCatching { item.directory.parentFile?.deleteRecursively() == true }.getOrDefault(false)
                if (cleared) summary else "$summary Temporary files could not be cleared from the phone."
            } }
            receipts = runCatching { receiptStore.records() }.getOrDefault(receipts)
            installedCount = task.completed.get()
            downloadMessage = result.fold({ it }, { "Installation stopped after ${task.completed.get()} files: " + (it.message ?: "FTP error") + ". Completed files remain on Switch." })
            install = null
            if(result.isSuccess) {
                staging.clear(identity.first)
                downloadMessage = ""
                installationSuccess = displayName to result.getOrThrow()
                releaseEntry = null
                selectedAsset = null
                confirmedAsset = null
            }
        }
    }
    fun browseHistory(entry: HomebrewEntry, page: Int) {
        if (loading) return
        loading = true
        historyMode = true
        releaseError = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { GithubReleases.history(entry.repository, page) } }
            result.onSuccess { history = it; historyPage = page }.onFailure { releaseError = it.message ?: "Cannot load releases" }
            loading = false
        }
    }
    fun checkRelease(entry: HomebrewEntry, force: Boolean = false) {
        if (loading) return
        releaseEntry = entry
        historyMode = false
        history = emptyList()
        selectedAsset = null
        confirmedAsset = null
        release = GithubReleases.cached(entry.repository)
        releaseError = ""
        loading = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val latest = GithubReleases.latest(entry.repository, force)
                    val updated = runCatching { CommunityCache.recordReleases(context, mapOf(entry.repository to latest)) }.getOrNull()
                    latest to updated
                }
            }
            result.onSuccess { (latest, updated) ->
                release = latest
                if (updated != null) snapshot = updated.copy(result = updated.result.copy(warnings = snapshot.result.warnings))
            }.onFailure { releaseError = it.message ?: "Connection failed" }
            loading = false
        }
    }
    val prefs = remember { context.getSharedPreferences("homebrew_catalog", android.content.Context.MODE_PRIVATE) }
    val custom = remember {
        mutableStateListOf<HomebrewEntry>().apply {
            runCatching {
                val data = JSONArray(prefs.getString("custom", "[]"))
                for (i in 0 until data.length()) {
                    val item = data.getJSONObject(i)
                    val repo = item.getString("repository")
                    if (HomebrewCatalog.validRepository(repo)) add(HomebrewEntry(item.getString("name"), repo, item.getString("category")))
                }
            }
        }
    }
    fun save() {
        val data = JSONArray()
        custom.forEach { data.put(JSONObject().put("name", it.name).put("repository", it.repository).put("category", it.category)) }
        prefs.edit().putString("custom", data.toString()).apply()
    }
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("All") }
    var adding by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var repo by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    val discovered = snapshot.result
    LaunchedEffect(Unit) { snapshot = withContext(Dispatchers.IO) { CommunityCache.read(context) }; if(System.currentTimeMillis()-snapshot.checked>86400000L) { runCatching { withContext(Dispatchers.IO) { CommunityCache.refresh(context) } }.onSuccess { snapshot=it } } }
    var discovering by remember { mutableStateOf(false) }
    var showSources by remember { mutableStateOf(false) }
    val customSnapshot=custom.toList()
    val entries=remember(customSnapshot,discovered.entries) { (HomebrewCatalog.starter+customSnapshot+discovered.entries).distinctBy { it.repository.ifBlank { it.name }.lowercase(java.util.Locale.ROOT) } }
    var sortName by rememberSaveable { mutableStateOf(CatalogSort.NAME.name) }
    val sort = CatalogSort.entries.firstOrNull { it.name == sortName } ?: CatalogSort.NAME
    val visible = remember(entries, query, category, sort, snapshot.metrics) {
        CatalogMetrics.sorted(HomebrewCatalog.filter(entries, query, category), sort, snapshot.metrics)
    }
    var toolsExpanded by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<HomebrewEntry?>(null) }
    details?.let { entry ->
        val canOpenRepository = HomebrewCatalog.validRepository(entry.repository)
        var description by remember(entry.repository) { mutableStateOf<String?>(null) }
        LaunchedEffect(entry.repository) {
            if (canOpenRepository) {
                description = withContext(Dispatchers.IO) {
                    runCatching { GithubReleases.description(entry.repository) }
                        .getOrElse { "Repository description unavailable" }
                }
            }
        }
        AlertDialog(onDismissRequest={details=null},title={Text(entry.name)},text={
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(entry.category+" • "+entry.source)
                Text(entry.repository.ifBlank { "Repository not yet identified" })
                Text("Verify upstream instructions and Switch 2 compatibility before installing.")
                if (canOpenRepository) {
                    Text(description?.ifBlank { "No repository description provided" } ?: "Loading repository description…",
                        style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(enabled=canOpenRepository,onClick={runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://github.com/"+entry.repository))) }.onFailure { message="No browser available" }}) { Text("Open repository") }
                if(entry in custom) TextButton(onClick={custom.remove(entry);save();details=null}) { Text("Remove custom listing") }
            }
        },confirmButton={TextButton(enabled=HomebrewCatalog.validRepository(entry.repository)&&!loading&&download==null&&install==null,onClick={details=null;checkRelease(entry)}) { Text("Browse releases") }},dismissButton={TextButton(onClick={details=null}) { Text("Close") }})
    }
    confirmRemoval?.let { record ->
        AlertDialog(onDismissRequest = { confirmRemoval = null }, title = { Text("Remove recorded NRO files?") }, text = { Text("Close homebrew first and confirm the correct console. Verified NRO files will be renamed, not permanently deleted. Configurations and saves are left untouched. " + HomebrewUninstall.candidates(record).joinToString("\n") { it.path }) }, confirmButton = { TextButton(enabled = active && !receiptBusy,onClick = {
            confirmRemoval = null
            receiptBusy = true
            val token = connectionToken
            scope.launch {
                receiptStatus = withContext(Dispatchers.IO) { runCatching {
                    check(receiptStore.records().lastOrNull { it.repo.equals(record.repo,true) && it.target == record.target } == record && !record.removed) { "Installation record changed" }
                    HomebrewUninstall.remove(java.io.File(context.filesDir,"homebrew-backups"),record,sourceIp,targetIp,port,{ currentConnection == token }) { receiptStore.add(record.copy(time=System.currentTimeMillis(),removed=true)) }
                }.getOrElse { it.message ?: "Uninstall failed" } }
                receipts = runCatching { receiptStore.records() }.getOrDefault(receipts)
                receiptBusy = false
            }
        }) { Text("Remove") } }, dismissButton = { TextButton(onClick = { confirmRemoval = null }) { Text("Cancel") } })
    }
    if (showRecovery && recoveryChoice == null) AlertDialog(onDismissRequest = { if (!receiptBusy) showRecovery = false }, title = { Text("Recovery manager") }, text = {
        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
            Text("Only readable backup manifests are listed. Existing files will never be intentionally overwritten.")
            if (receiptBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(receiptStatus)
            backups.forEach { backup ->
                HorizontalDivider()
                Text(backup.repo + " • " + backup.tag)
                Text(backup.status + " • " + backup.files.size + " files")
                Text(backup.directory.name + " • " + backup.target)
                TextButton(enabled = !receiptBusy && active && backup.target == "$targetIp:$port",onClick = { recoveryChoice = backup }) { Text("Restore missing files") }
            }
        }
    }, confirmButton = { TextButton(enabled = !receiptBusy,onClick = { showRecovery = false }) { Text("Close") } })
    recoveryChoice?.let { backup ->
        AlertDialog(onDismissRequest = { recoveryChoice = null },title = { Text("Restore backup?") },text = { Text("Confirm the correct console and close homebrew first. Existing different files block restoration. " + backup.repo + " " + backup.tag) },confirmButton = { TextButton(enabled = active && !receiptBusy,onClick = {
            recoveryChoice = null
            receiptBusy = true
            val token = connectionToken
            scope.launch {
                receiptStatus = withContext(Dispatchers.IO) { runCatching { HomebrewRecovery.restore(backup,sourceIp,targetIp,port) { currentConnection == token } }.getOrElse { (it.message ?: "Recovery failed") + "; some missing files may already have been restored." } }
                receiptBusy = false
            }
        }) { Text("Restore") } },dismissButton = { TextButton(onClick = { recoveryChoice = null }) { Text("Cancel") } })
    }
    if (showInstalled && confirmRemoval == null) AlertDialog(onDismissRequest = { if (!receiptBusy) showInstalled = false }, title = { Text("Installation history") }, text = {
        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
            Text("Records are local to this phone; they do not identify the console.")
            if (receiptBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (receiptStatus.isNotBlank()) Text(receiptStatus)
            if (receipts.isEmpty()) Text("No recorded installations")
            receipts.asReversed().forEach { record ->
                HorizontalDivider()
                Text(record.repo + " • " + record.tag + if (record.removed) " • Removed" else "")
                if (!record.removed && receipts.lastOrNull { it.repo.equals(record.repo,true) && it.target == record.target } == record && HomebrewUninstall.candidates(record).isNotEmpty()) TextButton(enabled = !receiptBusy && active && record.target == "$targetIp:$port",onClick = { confirmRemoval = record }) { Text("Safe uninstall") }
                Text(record.asset + " • " + record.files.size + " files")
                Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(record.time)) + " • " + record.target)
                TextButton(enabled = !receiptBusy && active && record.target == "$targetIp:$port", onClick = {
                    receiptBusy = true
                    val token = connectionToken
                    scope.launch {
                        receiptStatus = withContext(Dispatchers.IO) { runCatching { receiptStore.verify(record,sourceIp,targetIp,port) { currentConnection == token } }.getOrElse { it.message ?: "Verification failed" } }
                        receiptBusy = false
                    }
                }) { Text("Verify files") }
                TextButton(enabled = !receiptBusy && active && record.target == "$targetIp:$port" && HomebrewBackup.eligible(record.files), onClick = {
                    receiptBusy = true
                    val token = connectionToken
                    scope.launch {
                        receiptStatus = withContext(Dispatchers.IO) { runCatching {
                            val backup = HomebrewBackup.backup(java.io.File(context.filesDir,"homebrew-backups"),record,sourceIp,targetIp,port) { currentConnection == token }
                            "Verified backup saved: " + backup.name + ". No remote files changed."
                        }.getOrElse { it.message ?: "Backup failed" } }
                        receiptBusy = false
                    }
                }) { Text("Create verified backup") }
                TextButton(enabled = !receiptBusy, onClick = {
                    receiptBusy = true
                    scope.launch {
                        receiptStatus = withContext(Dispatchers.IO) { runCatching {
                            val latest = GithubReleases.latest(record.repo,true)
                            if (latest.tag == record.tag) "Matches latest stable: " + latest.tag else "Latest stable differs: " + latest.tag + " (not necessarily newer)"
                        }.getOrElse { it.message ?: "Release check failed" } }
                        receiptBusy = false
                    }
                }) { Text("Check latest stable") }
            }
        }
    }, confirmButton = { TextButton(enabled = !receiptBusy,onClick = { showInstalled = false }) { Text("Close") } })
    if (confirmUpdate) AlertDialog(onDismissRequest = { confirmUpdate = false }, title = { Text("Update recorded homebrew?") }, text = { Text("Close the homebrew on the console first. Only NRO files in a matching package layout can be replaced. Non-NRO files must be unchanged. Original files and a verified backup are retained. Confirm this is the correct console.") }, confirmButton = { TextButton(onClick = { confirmUpdate = false; startInstall(true) }, enabled = active && install == null) { Text("Update") } }, dismissButton = { TextButton(onClick = { confirmUpdate = false }) { Text("Cancel") } })
    if (confirmInstall) AlertDialog(onDismissRequest = { confirmInstall = false }, title = { Text("Install to Switch 2?") }, text = { Text("Destination: $targetIp:$port /switch/\nPackage folders will be preserved under /switch/. Existing files will not be overwritten. A failed installation may leave completed files and folders.") }, confirmButton = { TextButton(onClick = { startInstall() }, enabled = active && install == null) { Text("Install") } }, dismissButton = { TextButton(onClick = { confirmInstall = false }) { Text("Cancel") } })
    installationSuccess?.let { (name, detail) ->
        AlertDialog(onDismissRequest={installationSuccess=null},
            title={Text("Installation Successful",color=MaterialTheme.colorScheme.primary)},
            text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("$name has been successfully installed to your Switch 2.")
                Text(detail,style=MaterialTheme.typography.bodySmall)
            }},
            confirmButton={Button(onClick={installationSuccess=null}) { Text("OK") }})
    }
    releaseEntry?.let { entry ->
        if (selectedAsset != null) {
            val asset = selectedAsset!!
            AlertDialog(onDismissRequest = { selectedAsset = null }, title = { Text("Confirm asset") }, text = { Text(entry.repository + "\n" + (release?.tag ?: "") + "\n" + asset.name + " • " + BrowserPresentation.size(asset.size) + "\nOnly install trusted Switch 2 compatible files. ZIP files are saved to Downloads/SwitchNest. NRO files are staged for installation.") }, confirmButton = { TextButton(onClick = { startDownload(entry, asset) }) { Text("Download") } }, dismissButton = { TextButton(onClick = { selectedAsset = null }) { Text("Cancel") } })
        } else {
        AlertDialog(onDismissRequest = { if (!loading && download == null && install == null) releaseEntry = null }, title = { Text(entry.name + " releases") }, text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                download?.let { task ->
                    Text(stageLabel)
                    LinearProgressIndicator(progress = { (transferred.toDouble() / task.total.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    val speed = transferred * 1000 / elapsed
                    Text(BrowserPresentation.size(transferred) + " / " + BrowserPresentation.size(task.total))
                    if (stageLabel == "Downloading") Text(BrowserPresentation.size(speed) + "/s • ETA " + if (speed > 0) ((task.total - transferred).coerceAtLeast(0) / speed).toString() + " s" else "—")
                    TextButton(onClick = { task.cancelled.set(true) }) { Text("Cancel download") }
                }
                if (downloadMessage.isNotEmpty()) Text(downloadMessage)
                staged?.let { item ->
                    Text("Staged package: " + (stagedIdentity?.let { it.first + " " + it.second + " • " + it.third } ?: "Unknown") + " • " + item.files + " files")
                    if (install != null) {
                        Text("Installing: $installedCount / ${item.files} files")
                        Text(installPath)
                        LinearProgressIndicator(progress = { (installedCount.toFloat() / item.files.coerceAtLeast(1)).coerceIn(0f,1f) }, modifier = Modifier.fillMaxWidth())
                        Text(BrowserPresentation.size(installBytes) + " / " + BrowserPresentation.size(installTotal))
                        TextButton(onClick = { install?.cancel() }) { Text("Cancel installation") }
                    } else TextButton(onClick = { confirmInstall = true }, enabled = active && sourceIp.isNotBlank() && targetIp.isNotBlank() && port in 1..65535) { Text("Install to Switch 2") }
                    if (install == null && active && receipts.any { it.repo.equals(stagedIdentity?.first,true) && it.target == "$targetIp:$port" && HomebrewBackup.eligible(it.files) }) TextButton(onClick = { confirmUpdate = true }) { Text("Update recorded homebrew") }
                    Text(if (item.verified) "SHA-256 matches GitHub metadata" else "SHA-256 calculated; no published digest")
                    Text(item.sha256)
                    TextButton(onClick = {
                        val removed = item.directory.parentFile?.deleteRecursively() == true
                        if (removed) { staging.clear(entry.repository); downloadMessage = "Staging cleared" } else downloadMessage = "Unable to clear staging"
                    }, enabled = install == null) { Text("Clear staged files") }
                }
                if (releaseError.isNotEmpty()) Text(releaseError + if (release != null) " • Showing cached metadata" else "")
                Row {
                    TextButton(onClick = { checkRelease(entry) }, enabled = !loading && download == null && install == null) { Text("Latest stable") }
                    TextButton(onClick = { browseHistory(entry, 1) }, enabled = !loading && download == null && install == null) { Text("All releases") }
                }
                if (historyMode) {
                    Text("Release history • page $historyPage")
                    history.forEach { item -> TextButton(onClick = { release = item; historyMode = false; confirmedAsset = null }, enabled = !loading && download == null && install == null) { Text(item.tag + if (item.prerelease) " • Prerelease" else " • Stable") } }
                    Row {
                        TextButton(onClick = { browseHistory(entry, historyPage - 1) }, enabled = !loading && download == null && install == null && historyPage > 1) { Text("Previous") }
                        TextButton(onClick = { browseHistory(entry, historyPage + 1) }, enabled = !loading && download == null && install == null && history.size == 10 && historyPage < 100) { Text("Next") }
                    }
                } else release?.let { info ->
                    if (entry.repository.equals("s8n/blacklist-tool",true)) Text("Warning: upstream blacklist changes may persist across resets and carry console-ban risk. Read upstream instructions and back up before use.")
                    Text("Version: " + info.tag + if (info.prerelease) " • Prerelease" else " • Stable")
                    Text("Published: " + info.published)
                    Text("NRO / ZIP assets: " + info.assets.size)
                    info.assets.filter { !entry.repository.equals("s8n/blacklist-tool",true) || it.name == "blacklist-tool-switch2.nro" }.forEach { asset -> TextButton(onClick = { confirmedAsset = asset.name }, enabled = !loading && download == null && install == null && staged == null && GithubReleases.validAsset(entry.repository, asset)) { Text(asset.name + " • " + BrowserPresentation.size(asset.size)) } }
                    confirmedAsset?.let { Text("Selected: $it") }
                    Text("Release notes", style = MaterialTheme.typography.titleSmall)
                    Text(info.notes.ifBlank { "No release notes" })
                }
            }
        }, confirmButton = {
            val assets=release?.assets.orEmpty().filter { GithubReleases.validAsset(entry.repository,it) && (!entry.repository.equals("s8n/blacklist-tool",true) || it.name=="blacklist-tool-switch2.nro") }
            val asset=assets.firstOrNull { it.name==confirmedAsset } ?: assets.singleOrNull()
            val nro=asset?.name?.endsWith(".nro",true)==true
            Button(onClick={selectedAsset=asset},enabled=!historyMode && !loading && download==null && install==null && staged==null && asset!=null && (!nro || (active && sourceIp.isNotBlank() && targetIp.isNotBlank() && port in 1..65535))) { Text(if(nro) "Download + Install" else "Download") }
        }, dismissButton = { TextButton(onClick = { releaseEntry = null }, enabled = !loading && download == null && install == null) { Text("Close") } })
        }
    }
    if (showSources) AlertDialog(onDismissRequest={showSources=false},title={Text("Community discovery")},text={Column(Modifier.heightIn(max=400.dp).verticalScroll(rememberScrollState())) {
        Text("Unverified community listings come from BrewStore, i2zs, and supported GitHub links in Switch2Homebrew. Reddit links open in your browser.")
        discovered.warnings.forEach { Text(it) }
        TextButton(onClick={runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(CommunityDiscovery.directory))) }}) { Text("Switch2Homebrew directory") }
        TextButton(onClick={runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://www.reddit.com/r/switch2hacks/"))) }}) { Text("r/switch2hacks") }
        discovered.posts.forEach { post -> TextButton(onClick={runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(post.url))) }}) { Text(post.title) } }
    }},confirmButton={TextButton(onClick={showSources=false}){Text("Close")}})
    if (adding) AlertDialog(onDismissRequest = { adding = false }, title = { Text("Add GitHub repository") }, text = {
        Column {
            OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Display name") }, singleLine = true)
            OutlinedTextField(value = repo, onValueChange = { repo = it }, label = { Text("owner/repository") }, singleLine = true)
        }
    }, confirmButton = {
        TextButton(enabled = name.isNotBlank() && HomebrewCatalog.validRepository(repo.trim()) && entries.none { it.repository.equals(repo.trim(), true) }, onClick = {
            custom.add(HomebrewEntry(name.trim(), repo.trim(), "Custom")); save(); adding = false; category = "All"; query = ""
        }) { Text("Add") }
    }, dismissButton = { TextButton(onClick = { adding = false }) { Text("Cancel") } })
    val displayPrefs=remember { context.getSharedPreferences("catalog_display",android.content.Context.MODE_PRIVATE) }
    val grid = true
    val installedOnly = false
    val recorded=remember(receipts) { receipts.groupBy { it.repo.lowercase(java.util.Locale.ROOT) to it.target }.values.mapNotNull { it.lastOrNull() }.filter { !it.removed }.groupBy { it.repo.lowercase(java.util.Locale.ROOT) } }
    val shown=remember(visible,installedOnly,recorded) { visible.filter { !installedOnly || recorded.containsKey(it.repository.lowercase(java.util.Locale.ROOT)) } }
    var categoryMenu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) { NestPageTitle("Homebrew Store + Manager",Modifier.weight(1f)); TextButton(onClick={toolsExpanded=!toolsExpanded}) { Text("⋮") } }
    LazyVerticalGrid(columns=if(grid) GridCells.Adaptive(150.dp) else GridCells.Fixed(1),modifier=Modifier.weight(1f).fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        item(span={GridItemSpan(maxLineSpan)}) {
            Column(verticalArrangement=Arrangement.spacedBy(2.dp)) {
                OutlinedTextField(value=query,onValueChange={query=it},label={Text("Search homebrew")},singleLine=true,modifier=Modifier.fillMaxWidth(),trailingIcon={if(query.isNotEmpty()) TextButton(onClick={query=""}) { Text("Clear") }})
                Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) { Box { OutlinedButton(onClick={categoryMenu=true}) { Text(if(category=="All") "All categories ▾" else "$category ▾") }; DropdownMenu(expanded=categoryMenu,onDismissRequest={categoryMenu=false}) { (listOf("All")+entries.map { it.category }.distinct().sorted()).forEach { item -> DropdownMenuItem(text={Text(item)},onClick={category=item;categoryMenu=false}) } } }; Spacer(Modifier.weight(1f)); Text("${shown.size} matching projects",style=MaterialTheme.typography.labelMedium) }
                Box {
                    OutlinedButton(onClick = { sortMenu = true }) { Text("Sort · ${sort.label}") }
                    DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                        CatalogSort.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = { sortName = option.name; sortMenu = false }
                            )
                        }
                    }
                }
                if (sort != CatalogSort.NAME) {
                    val detail = if (sort == CatalogSort.TRENDING && shown.none { snapshot.metrics[CatalogMetrics.key(it.repository)]?.starGain != null })
                        "Trending needs two daily star snapshots."
                    else sort.detail
                    Text(detail, style = MaterialTheme.typography.bodySmall)
                }
                Text("Connect to Switch 2 FTP before installing apps.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(toolsExpanded) {
                    CatalogSchedulePanel()
            OutlinedButton(enabled = !receiptBusy && !loading && download == null && install == null,onClick = {
                receiptStatus = ""
                receiptBusy = true
                showRecovery = true
                scope.launch {
                    backups = withContext(Dispatchers.IO) { runCatching { HomebrewRecovery.scan(java.io.File(context.filesDir,"homebrew-backups")) }.getOrDefault(emptyList()) }
                    receiptStatus = if (backups.isEmpty()) "No readable backups found" else "${backups.size} backups found"
                    receiptBusy = false
                }
            }) { Text("Recovery manager") }
            OutlinedButton(onClick = { receiptStatus = ""; showInstalled = true }, enabled = !loading && download == null && install == null) { Text("Installation history (" + receipts.size + ")") }

            OutlinedButton(onClick = { name = ""; repo = ""; adding = true }) { Text("Add repository") }
            Row {
                OutlinedButton(enabled=!discovering,onClick={
                    discovering=true
                    scope.launch {
                        val result=withContext(Dispatchers.IO) { runCatching { CommunityCache.refresh(context) } }
                        result.onSuccess { snapshot=it }.onFailure { message="Discovery failed" }
                        discovering=false
                    }
                }) { Text(if(discovering) "Checking…" else "Refresh sources") }
                TextButton(onClick={showSources=true}) { Text("Sources") }
            }
            if(discovering) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if(snapshot.checked==0L) "No cached community refresh yet" else "Last refresh attempt: "+java.text.DateFormat.getDateTimeInstance().format(java.util.Date(snapshot.checked)),style=MaterialTheme.typography.bodySmall)

                    discovered.warnings.forEach { Text(it,style=MaterialTheme.typography.bodySmall) }
                }
                if(discovering) LinearProgressIndicator(Modifier.fillMaxWidth())
                if(message.isNotEmpty()) Text(message)

                if(shown.isEmpty()) {
                    Text("No matching projects")
                    TextButton(onClick={query="";category="All"}) { Text("Clear filters") }
                }
            }
        }
        items(shown,key={it.repository.ifBlank { it.name }.lowercase(java.util.Locale.ROOT)}) { entry ->
            val key=entry.repository.lowercase(java.util.Locale.ROOT)
            val installed=recorded[key].orEmpty()
            val seen = snapshot.metrics[key]?.tag.orEmpty()
                .ifBlank { CatalogSchedule.prefs(context).getString("latest:" + key, "").orEmpty() }
            OutlinedCard(onClick={details=entry},colors=CardDefaults.outlinedCardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerHigh),border=androidx.compose.foundation.BorderStroke(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(10.dp).heightIn(min=108.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    val tint=when(entry.category.lowercase()) { "emulation" -> androidx.compose.ui.graphics.Color(0xFFC084FC); "games" -> androidx.compose.ui.graphics.Color(0xFF54E6A6); "tools" -> androidx.compose.ui.graphics.Color(0xFF60A5FA); else -> MaterialTheme.colorScheme.tertiary }
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) { Text(when(entry.category.lowercase()) { "emulation" -> "🕹"; "games" -> "🎮"; "tools" -> "⚙"; "streaming" -> "▣"; "media" -> "♫"; else -> "◆" },color=tint); Text(entry.category.uppercase(),color=tint,style=MaterialTheme.typography.labelMedium) }
                    if (seen.isNotBlank()) Text("Release: $seen", style = MaterialTheme.typography.labelSmall)
                    Text(entry.name,style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(entry.category+" • "+entry.source,style=MaterialTheme.typography.labelSmall)
                    if(installed.isNotEmpty()) Text("Recorded installed",color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.labelMedium)
                    if(installed.any { seen.isNotBlank() && it.tag!=seen }) Text("Release differs: "+seen,color=MaterialTheme.colorScheme.tertiary,style=MaterialTheme.typography.labelSmall)

                }
            }
        }
    }
    }
}
