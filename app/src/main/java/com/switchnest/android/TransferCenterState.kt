package com.switchnest.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.*
import org.json.JSONArray

class TransferCenterState(private val context:Context) {
    private val prefs=context.getSharedPreferences("ftp_transfer_history",Context.MODE_PRIVATE)
    var history by mutableStateOf(runCatching {
        val data=JSONArray(prefs.getString("history","[]"))
        (0 until minOf(data.length(),20)).map { data.getString(it) }
    }.getOrDefault(emptyList()))
        private set
    init {
        if(prefs.getBoolean("in_progress",false)) {
            history=(listOf("Previous transfer interrupted • verify destination files")+history).take(20)
            prefs.edit().putString("history",JSONArray(history).toString()).remove("in_progress").apply()
        }
    }
    var running by mutableStateOf(false)
        private set
    var label by mutableStateOf("")
        private set
    var done by mutableIntStateOf(0)
        private set
    var total by mutableIntStateOf(0)
        private set
    var openRequest by mutableIntStateOf(0)
        private set
    private var generation=0L
    fun open() { openRequest++ }
    fun begin(upload:Boolean,count:Int):Long {
        generation++;running=true;label=if(upload) "Uploading to Switch 2" else "Downloading to phone";done=0;total=count
        prefs.edit().putBoolean("in_progress",true).apply()
        return generation
    }
    fun progress(token:Long,count:Int) { if(running && token==generation) done=count.coerceIn(0,total) }
    fun finish(token:Long,success:Int,failed:Int,interrupted:Boolean=false, skipped:Int=0) {
        if(!running || token!=generation) return
        val summary=if(interrupted) "Transfer interrupted; verify destination files" else "$success completed • $failed unsuccessful" + if (skipped > 0) " • $skipped skipped" else ""
        val date=java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
        history=(listOf("$date • $label • $summary")+history).take(20)
        prefs.edit().putString("history",JSONArray(history).toString()).remove("in_progress").apply()
        running=false
        notifyResult(summary)
    }
    fun clear() { if(!running) { history=emptyList();prefs.edit().remove("history").apply() } }
    private fun notifyResult(summary:String) {
        if(Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val manager=context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("ftp_results","FTP transfer results",NotificationManager.IMPORTANCE_DEFAULT))
            val intent=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(812,Notification.Builder(context,"ftp_results").setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("SwitchNest FTP").setContentText(summary).setContentIntent(intent).setAutoCancel(true).build())
        }
    }
}
