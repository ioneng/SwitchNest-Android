package com.switchnest.android

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract as D
import java.net.InetAddress

object FolderTransfer {
    data class Node(val entry:BrowserEntry,val parts:List<String>)
    fun plan(root:BrowserEntry,children:(BrowserEntry,List<String>)->List<BrowserEntry>,check:()->Unit):List<Node> {
        val nodes=mutableListOf<Node>()
        val seen=mutableSetOf<String>()
        fun visit(e:BrowserEntry,parts:List<String>) {
            check()
            require(parts.size<=32 && nodes.size<4096 && FtpBrowser.validName(e.name)) { "Folder exceeds safe limits or contains an invalid name" }
            require(seen.add(parts.joinToString("/").lowercase(java.util.Locale.ROOT))) { "Duplicate destination path" }
            nodes.add(Node(e,parts))
            if(e.directory) children(e,parts).forEach { visit(it,parts+it.name) }
        }
        visit(root,listOf(root.name))
        return nodes
    }
    fun totalBytes(nodes:List<Node>):Long {
        var total=0L
        for(node in nodes) if(!node.entry.directory) {
            val size=node.entry.size
            if(size<0 || size>Long.MAX_VALUE-total) return -1L
            total+=size
        }
        return total
    }
    private fun localList(resolver:ContentResolver,root:Uri,id:String):List<BrowserEntry> {
        val cols=arrayOf(D.Document.COLUMN_DOCUMENT_ID,D.Document.COLUMN_DISPLAY_NAME,D.Document.COLUMN_MIME_TYPE,D.Document.COLUMN_SIZE)
        return resolver.query(D.buildChildDocumentsUriUsingTree(root,id),cols,null,null,null)?.use { c ->
            val rows=mutableListOf<BrowserEntry>()
            while(c.moveToNext()) {
                require(rows.size<4096) { "Too many folder entries" }
                rows.add(BrowserEntry(c.getString(1).orEmpty(),c.getString(2)==D.Document.MIME_TYPE_DIR,if(c.isNull(3)) -1 else c.getLong(3),c.getString(0)))
            }
            rows
        } ?: error("Cannot list phone folder")
    }
    fun downloadFile(
        resolver: ContentResolver, root: Uri, folder: String, source: InetAddress, target: InetAddress,
        port: Int, path: String, entry: BrowserEntry, task: TransferMonitor, conflicts: TransferConflicts
    ) {
        val remoteFile = FtpBrowser.childPath(path, entry.name)
        val choice = conflicts.forItem(remoteFile)
        fun existing() = destinationMatch(entry.name, false, localList(resolver, root, folder), choice, BrowserEntry::name) { !it.directory }
        fun document(id: String) = D.buildDocumentUriUsingTree(root, id)
        existing()
        val temp = D.createDocument(resolver, document(folder), "application/octet-stream", "switchnest-" + java.util.UUID.randomUUID() + ".part")
            ?: error("Cannot create temporary file")
        var published = false
        try {
            resolver.openOutputStream(temp, "w")?.use { FtpBrowser.download(source, target, port, remoteFile, it, task) }
                ?: error("Cannot open destination")
            val original = existing()
            task.finalizeTransfer()
            fun rename(uri: Uri, name: String): Uri {
                val renamed = D.renameDocument(resolver, uri, name) ?: error("Cannot rename phone file to $name")
                if (uri == temp) published = true
                val id = D.getDocumentId(renamed)
                check(localList(resolver, root, folder).any { it.id == id && it.name == name }) {
                    "Storage provider changed the requested name: $name"
                }
                return renamed
            }
            if (original == null) rename(temp, entry.name)
            else {
                val backupName = "switchnest-" + java.util.UUID.randomUUID() + ".bak"
                lateinit var backup: Uri
                replaceStagedFile(backupName,
                    park = { backup = rename(document(original.id), backupName) },
                    publish = {
                        check(localList(resolver, root, folder).none { it.name.equals(original.name, true) }) { "Destination reappeared: ${original.name}" }
                        rename(temp, original.name)
                    },
                    restore = {
                        if (localList(resolver, root, folder).any { it.name.equals(original.name, true) }) false
                        else { rename(backup, original.name); true }
                    },
                    discard = { D.deleteDocument(resolver, backup) }
                )
            }
        } finally {
            if (!published) runCatching { D.deleteDocument(resolver, temp) }
        }
    }

    fun transfer(resolver:ContentResolver,root:Uri,folder:String,source:InetAddress,target:InetAddress,port:Int,path:String,entry:BrowserEntry,upload:Boolean,task:TransferMonitor,conflicts:TransferConflicts,progress:(Int,Int,Long,Long)->Unit): Int = FtpBrowser.exclusive {
        fun remote(parts:List<String>)=parts.fold(path) { p,n -> FtpBrowser.childPath(p,n) }
        val nodes=plan(entry,{ e,parts -> if(upload) localList(resolver,root,e.id) else FtpBrowser.list(source,target,port,remote(parts)) },task::check)
        val total=totalBytes(nodes)
        task.expectedTotal.set(total)
        // Map source paths to actual destination paths or document IDs, including merged folders.
        val destinations = mutableMapOf(emptyList<String>() to if (upload) path else folder)
        var bytes = 0L
        var skipped = 0
        nodes.forEachIndexed { i, node ->
            task.check()
            val e = node.entry
            val parent = destinations[node.parts.dropLast(1)]
            if (parent != null) {
                try {
                    if (e.directory) {
                        val entries = if (upload) FtpBrowser.list(source, target, port, parent) else localList(resolver, root, parent)
                        val match = destinationMatch(e.name, true, entries, conflicts.forItem(node.parts.joinToString("/")), BrowserEntry::name, BrowserEntry::directory)
                        destinations[node.parts] = if (upload) {
                            if (match == null) FtpBrowser.mutate(source, target, port, parent, "Create folder", null, e.name)
                            FtpBrowser.childPath(parent, match?.name ?: e.name)
                        } else {
                            match?.id ?: D.getDocumentId(D.createDocument(resolver, D.buildDocumentUriUsingTree(root, parent),
                                D.Document.MIME_TYPE_DIR, e.name) ?: error("Cannot create folder"))
                        }
                    } else {
                        val child = TransferMonitor(e.name, e.size, upload, task)
                        if (upload) {
                            resolver.openInputStream(D.buildDocumentUriUsingTree(root,e.id))?.use {
                                FtpBrowser.upload(source,target,port,parent,e.name,it,child,conflicts)
                            } ?: error("Cannot open phone file")
                        } else downloadFile(resolver,root,parent,source,target,port,remote(node.parts.dropLast(1)),e,child,conflicts)
                        bytes += child.bytes.get()
                    }
                } catch (e: ExistingItemSkipped) {
                    if (i == 0) throw e
                    skipped++
                }
            }
            progress(i+1,nodes.size,bytes,total)
        }
        task.finalizeTransfer()
        skipped
    }
}
