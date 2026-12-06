package com.switchnest.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.*
import java.util.concurrent.TimeUnit

object CatalogSchedule {
    fun prefs(context:Context)=context.getSharedPreferences("catalog_schedule",Context.MODE_PRIVATE)
    fun configure(context:Context) {
        val p=prefs(context)
        val wm=WorkManager.getInstance(context)
        if(!p.getBoolean("enabled",false)) { wm.cancelUniqueWork("catalog-daily");return }
        val constraints=Constraints.Builder().setRequiredNetworkType(if(p.getBoolean("wifi",true)) NetworkType.UNMETERED else NetworkType.CONNECTED).build()
        val request=PeriodicWorkRequestBuilder<CatalogWorker>(24,TimeUnit.HOURS).setConstraints(constraints).build()
        wm.enqueueUniquePeriodicWork("catalog-daily",ExistingPeriodicWorkPolicy.UPDATE,request)
    }
}
class CatalogWorker(context:Context,params:WorkerParameters):Worker(context,params) {
    override fun doWork():Result {
        val context=applicationContext
        val prefs=CatalogSchedule.prefs(context)
        if(!prefs.getBoolean("enabled",false)) return Result.success()
        val network=context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps=network.getNetworkCapabilities(network.activeNetwork)
        if(caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)!=true) return Result.retry()
        if(prefs.getBoolean("wifi",true) && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return Result.retry()
        val old=CommunityCache.read(context)
        val fresh=runCatching { CommunityCache.refresh(context) }.getOrElse { return Result.retry() }
        val known=(old.result.entries+HomebrewCatalog.starter).map { it.repository.lowercase(java.util.Locale.ROOT) }.toSet()
        val newCount=if(old.checked==0L) 0 else fresh.result.entries.count { it.repository.lowercase(java.util.Locale.ROOT) !in known }
        val records=runCatching { InstalledHomebrew(context).records() }.getOrDefault(emptyList())
            .groupBy { it.repo.lowercase(java.util.Locale.ROOT) to it.target }.values.mapNotNull { it.lastOrNull() }.filter { !it.removed && HomebrewCatalog.validRepository(it.repo) }
            .groupBy { it.repo.lowercase(java.util.Locale.ROOT) }.toSortedMap().values.toList()
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("catalog_updates","Homebrew updates",NotificationManager.IMPORTANCE_DEFAULT))
        val notificationsAllowed=manager.areNotificationsEnabled() && manager.getNotificationChannel("catalog_updates").importance!=NotificationManager.IMPORTANCE_NONE && (Build.VERSION.SDK_INT<33 || context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED)
        var changed=0
        val edit=prefs.edit()
        val checkedReleases = mutableMapOf<String, HomebrewRelease>()
        if(records.isNotEmpty()) {
            val start=prefs.getInt("cursor",0).coerceAtLeast(0)%records.size
            val count=minOf(20,records.size)
            for(i in 0 until count) {
                if(isStopped || !prefs.getBoolean("enabled",false)) return Result.success()
                val group=records[(start+i)%records.size]
                val repo=group.first().repo
                val latest=runCatching { if(prefs.getBoolean("prerelease",false)) GithubReleases.history(repo,1).firstOrNull { release -> release.assets.any { GithubReleases.validAsset(repo,it) } } else GithubReleases.latest(repo,true) }.getOrNull() ?: continue
                if(latest.assets.none { GithubReleases.validAsset(repo,it) }) continue
                if (!latest.prerelease) checkedReleases[repo] = latest
                val key="seen:"+repo.lowercase(java.util.Locale.ROOT)
                edit.putString("latest:"+repo.lowercase(java.util.Locale.ROOT),latest.tag)
                if(group.any { it.tag!=latest.tag } && prefs.getString(key,"")!=latest.tag) { changed++; if(notificationsAllowed) edit.putString(key,latest.tag) }
            }
            edit.putInt("cursor",(start+count)%records.size)
        }
        if(isStopped || !prefs.getBoolean("enabled",false)) return Result.success()
        if (checkedReleases.isNotEmpty()) runCatching { CommunityCache.recordReleases(context, checkedReleases) }
        edit.putLong("last_check",System.currentTimeMillis()).apply()
        if(newCount>0 || changed>0) {
            val manager=context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("catalog_updates","Homebrew updates",NotificationManager.IMPORTANCE_DEFAULT))
            if(notificationsAllowed) {
                val intent=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                manager.notify(503,Notification.Builder(context,"catalog_updates").setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle("SwitchNest Homebrew").setContentText("$newCount new listings • $changed release differences").setContentIntent(intent).setAutoCancel(true).build())
            }
        }
        return Result.success()
    }
}
