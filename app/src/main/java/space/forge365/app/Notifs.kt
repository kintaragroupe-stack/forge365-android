package space.forge365.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Notifications dans l'appli, sans Firebase : la WebView n'a pas le Web Push. Toutes les 15 minutes environ (et à chaque
 * ouverture de l'appli), l'appli demande au site, avec la connexion du membre, les notifications qui l'attendent
 * (rappels de la Machine à clients, directs, messages…) et les affiche comme Chrome le ferait.
 * Côté site : action AJAX « f365e_appli » (boîte de notifications du membre, Espace 3.21.0).
 */
object Notifs {
    const val CANAL = "rappels"
    private const val PREFS = "notifs"
    private const val ADRESSE = "https://forge365.space/ajax"
    private const val TRAVAIL = "f365_releve"
    private const val BASE_ID = 9000

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Android autorise les notifications de l'appli */
    fun autorisees(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        return NotificationManagerCompat.from(c).areNotificationsEnabled()
    }

    /** le membre ne les a pas coupées depuis « Mon compte » */
    fun voulues(c: Context) = !prefs(c).getBoolean("coupees", false)

    fun actives(c: Context) = autorisees(c) && voulues(c)

    fun couper(c: Context, oui: Boolean) {
        prefs(c).edit().putBoolean("coupees", oui).apply()
        if (oui) WorkManager.getInstance(c).cancelUniqueWork(TRAVAIL) else planifier(c)
    }

    fun memoriserNavigateur(c: Context, userAgent: String) {
        prefs(c).edit().putString("ua", userAgent).apply()
    }

    fun marquerDemandee(c: Context) = prefs(c).edit().putBoolean("demandee", true).apply()
    fun dejaDemandee(c: Context) = prefs(c).getBoolean("demandee", false)

    /** relève régulière (WorkManager la garde même après redémarrage du téléphone) */
    fun planifier(c: Context) {
        if (!actives(c)) return
        val contraintes = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val req = PeriodicWorkRequestBuilder<Releve>(15, TimeUnit.MINUTES).setConstraints(contraintes).build()
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(TRAVAIL, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** relève tout de suite (ouverture de l'appli, bouton « notification de test ») */
    fun verifierMaintenant(c: Context) {
        if (!actives(c)) return
        val contraintes = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        WorkManager.getInstance(c).enqueueUniqueWork("${TRAVAIL}_vite", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<Releve>().setConstraints(contraintes).build())
    }

    /** une relève : renvoie false seulement si le site n'a pas répondu (WorkManager réessaiera) */
    fun relever(c: Context): Boolean {
        if (!actives(c)) return true
        val p = prefs(c)
        val depuis = p.getLong("dernier", 0L)
        val corps = "action=f365e_appli&quoi=lire&ok=1&depuis=$depuis&version=" + URLEncoder.encode(BuildConfig.VERSION_NAME, "UTF-8")
        val con = URL(ADRESSE).openConnection() as HttpURLConnection
        val texte = try {
            con.requestMethod = "POST"
            con.connectTimeout = 15000
            con.readTimeout = 15000
            con.useCaches = false
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            p.getString("ua", null)?.let { con.setRequestProperty("User-Agent", it) }
            val cookies = CookieManager.getInstance().getCookie("https://forge365.space/")
            if (cookies.isNullOrBlank()) return true // pas connecté : rien à relever
            con.setRequestProperty("Cookie", cookies)
            con.outputStream.use { it.write(corps.toByteArray()) }
            if (con.responseCode != 200) return false
            con.inputStream.bufferedReader().readText()
        } catch (e: Exception) {
            return false
        } finally {
            con.disconnect()
        }
        val j = try { JSONObject(texte) } catch (e: Exception) { return true } // « 0 » : membre déconnecté
        val liste = j.optJSONArray("n") ?: return true
        val maintenant = System.currentTimeMillis() / 1000
        var dernier = depuis
        for (i in 0 until liste.length()) {
            val n = liste.optJSONObject(i) ?: continue
            val id = n.optLong("i")
            if (id <= dernier) continue
            dernier = id
            // première relève sur ce téléphone : pas d'avalanche de vieilles notifications
            if (depuis == 0L && maintenant - n.optLong("d") > 3 * 3600) continue
            afficher(c, n.optString("t"), n.optString("x"), n.optString("u"), n.optString("g"), id)
        }
        if (j.has("dernier")) dernier = maxOf(dernier, j.optLong("dernier"))
        p.edit().putLong("dernier", dernier).apply()
        return true
    }

    private fun afficher(c: Context, titre: String, texte: String, adresse: String, etiquette: String, id: Long) {
        if (!autorisees(c)) return
        creerCanal(c)
        val lien = Uri.parse(adresse.ifBlank { MainActivity.ACCUEIL })
        val ouvrir = Intent(c, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = if (MainActivity.estForge(lien)) lien else Uri.parse(MainActivity.ACCUEIL)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT // ne ferme pas une visio en cours
        }
        // même étiquette = la nouvelle notification remplace l'ancienne (comme dans Chrome)
        val num = if (etiquette.isNotBlank()) BASE_ID + (etiquette.hashCode() and 0xFFFF) else BASE_ID + 70000 + (id % 20000).toInt()
        val pi = PendingIntent.getActivity(c, num, ouvrir, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(c, CANAL)
            .setSmallIcon(R.drawable.ic_cloche)
            .setContentTitle(titre)
            .setContentText(texte)
            .setStyle(NotificationCompat.BigTextStyle().bigText(texte))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        try { NotificationManagerCompat.from(c).notify(num, notif) } catch (_: SecurityException) { }
    }

    fun creerCanal(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CANAL) == null) {
            nm.createNotificationChannel(NotificationChannel(CANAL, c.getString(R.string.notifs_canal), NotificationManager.IMPORTANCE_HIGH).apply {
                description = c.getString(R.string.notifs_canal_texte)
            })
        }
    }
}

/** Travail de fond lancé par WorkManager */
class Releve(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (Notifs.relever(applicationContext)) Result.success() else Result.retry()
    }
}
