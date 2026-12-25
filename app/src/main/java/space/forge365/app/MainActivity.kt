package space.forge365.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import org.jitsi.meet.sdk.BroadcastEvent
import org.jitsi.meet.sdk.BroadcastIntentHelper
import java.io.File

/**
 * FORGE 365 : tout le site dans l'appli (connexion par cookies : le membre se connecte lui-même sur /connexion/).
 * Les salles visio du site appellent window.F365App.ouvrirVisio(...) : la réunion s'ouvre alors dans le Jitsi natif.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val ACCUEIL = "https://forge365.space/espace/"
        const val MARQUE_UA = "FORGE365App/1.0"
        private val HOTES = setOf("forge365.space", "www.forge365.space")
        fun estForge(uri: Uri?) = uri != null && uri.scheme == "https" && uri.host in HOTES
    }

    private lateinit var web: WebView
    private lateinit var horsLigne: View
    private var fichierRappel: ValueCallback<Array<Uri>>? = null
    private var permissionWeb: PermissionRequest? = null
    private var pleinEcran: View? = null

    private val choixFichier = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val prise = photoPrise
        photoPrise = null
        val choisis = mutableListOf<Uri>()
        if (r.resultCode == RESULT_OK) {
            // plusieurs fichiers choisis d'un coup, ou un seul
            r.data?.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { choisis += it } }
            if (choisis.isEmpty()) r.data?.data?.let { choisis += it }
            // rien de choisi : c'est la photo que l'appareil vient d'enregistrer
            if (choisis.isEmpty() && prise != null && prise.length() > 0) choisis += adressePhoto(prise)
        }
        fichierRappel?.onReceiveValue(if (choisis.isEmpty()) null else choisis.toTypedArray())
        fichierRappel = null
    }

    /** photo demandée à l'appareil photo du téléphone (missions sur le terrain, pièces, preuves) */
    private var photoPrise: File? = null
    private var choixEnAttente: WebChromeClient.FileChooserParams? = null

    private val droitPhoto = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        val p = choixEnAttente
        choixEnAttente = null
        if (p != null) ouvrirChoix(p)
    }

    private fun adressePhoto(f: File): Uri = FileProvider.getUriForFile(this, "$packageName.fichiers", f)

    /** types acceptés par la page (images, .pdf…) ; vide : tous les fichiers */
    private fun typesVoulus(p: WebChromeClient.FileChooserParams): List<String> {
        val l = p.acceptTypes.orEmpty().flatMap { it.split(",") }.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            .map { if (it.startsWith(".")) MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1)) ?: "*/*" else it }
        // contacts et tableaux : chaque téléphone leur donne un type différent, on laisse tout choisir
        return if (l.any { it == "*/*" || it.startsWith("text/") }) emptyList() else l.distinct()
    }

    private fun intentPhoto(): Intent? {
        if (!aLeDroit(Manifest.permission.CAMERA)) return null
        return try {
            val dossier = File(cacheDir, "photos").apply { mkdirs() }
            // les photos déjà envoyées ne restent pas dans le téléphone
            dossier.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000L }?.forEach { it.delete() }
            val f = File.createTempFile("photo-", ".jpg", dossier)
            photoPrise = f
            Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, adressePhoto(f))
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) { null }
    }

    private fun ouvrirChoix(p: WebChromeClient.FileChooserParams) {
        val types = typesVoulus(p)
        val photo = if (types.any { it.startsWith("image/") }) intentPhoto() else null
        val fichiers = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).apply {
            type = if (types.size == 1) types[0] else "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
            if (p.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        val choix = Intent.createChooser(fichiers, getString(R.string.choisir_fichier))
        if (photo != null) choix.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(photo))
        try {
            // la page demande une photo prise sur place : l'appareil photo s'ouvre directement
            choixFichier.launch(if (photo != null && p.isCaptureEnabled) photo else choix)
        } catch (e: Exception) {
            try { choixFichier.launch(choix) } catch (e2: Exception) {
                photoPrise = null
                fichierRappel?.onReceiveValue(null)
                fichierRappel = null
            }
        }
    }

    /** micro / caméra demandés par une page du site (messages vocaux, etc.) */
    private val droitsWeb = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val p = permissionWeb ?: return@registerForActivityResult
        permissionWeb = null
        val ok = p.resources.filter {
            (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE && res[Manifest.permission.RECORD_AUDIO] != false && aLeDroit(Manifest.permission.RECORD_AUDIO)) ||
                (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE && res[Manifest.permission.CAMERA] != false && aLeDroit(Manifest.permission.CAMERA))
        }
        if (ok.isEmpty()) p.deny() else p.grant(ok.toTypedArray())
    }

    /** salle demandée par la page, ouverte seulement après la réponse aux autorisations (micro, caméra, notifications) */
    private var visioEnAttente: String? = null

    private val droitsVisio = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val json = visioEnAttente ?: return@registerForActivityResult
        visioEnAttente = null
        lancerVisio(json)
    }

    private var finSignalee = false

    /** autorisation des notifications demandée par la page (« Activer les notifications ») : réponse rendue à la page */
    private val droitNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        repondreNotif()
        Notifs.planifier(this)
        Notifs.verifierMaintenant(this)
    }

    private fun etatNotif(): String = when {
        Notifs.autorisees(this) -> if (Notifs.voulues(this)) "granted" else "default"
        Build.VERSION.SDK_INT < 33 -> "denied" // coupées dans les réglages du téléphone
        Notifs.dejaDemandee(this) && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) -> "denied"
        else -> "default"
    }

    private fun repondreNotif() {
        web.evaluateJavascript("window.f365eAppNotifRep && window.f365eAppNotifRep('${etatNotif()}')", null)
    }

    private fun lancerVisio(json: String) {
        finSignalee = false
        val ok = try { Visio.ouvrir(this, json) } catch (e: Exception) { false }
        if (!ok) { Toast.makeText(this, R.string.visio_impossible, Toast.LENGTH_LONG).show(); return }
        // salle de l'hôte : alerte par-dessus la réunion quand un invité attend à la porte
        val attente = try { org.json.JSONObject(json).optString("attente") } catch (e: Exception) { "" }
        if (attente.isNotBlank()) Attente.demarrer(this, attente, web.settings.userAgentString) else Attente.arreter(this)
    }

    /** fin de la réunion native : la page de la salle est prévenue */
    private val finVisio = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            Attente.arreter(this@MainActivity)
            // la fin arrive deux fois (fin de conférence + fermeture) : la page n'est prévenue qu'une fois
            if (finSignalee) return
            finSignalee = true
            web.evaluateJavascript("window.dispatchEvent(new Event('f365e-app-fin'))", null)
        }
    }

    /** « Faire entrer » / « Refuser » touché dans l'alerte : la page « Ma salle visio » fait l'action */
    private val actionSalle = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            val a = i?.getStringExtra("a") ?: return
            val id = i.getIntExtra("id", 0)
            if (id <= 0 || (a != "admettre" && a != "refuser")) return
            web.evaluateJavascript("window.f365eAppSalle && window.f365eAppSalle('$a', $id)", null)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val racine = FrameLayout(this)
        web = WebView(this)
        racine.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        horsLigne = construireHorsLigne()
        racine.addView(horsLigne, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(racine)

        // Android 15 étale l'appli sous la barre du haut (heure, batterie) et sous les boutons du bas :
        // on garde le site entre les deux, et au-dessus du clavier quand il s'ouvre.
        racine.setBackgroundColor(Color.parseColor("#0B0B0B"))
        WindowCompat.getInsetsController(window, racine).apply {
            isAppearanceLightStatusBars = false // icônes blanches sur fond noir
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(racine) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(false)
            userAgentString = "$userAgentString $MARQUE_UA"
        }
        Notifs.memoriserNavigateur(this, web.settings.userAgentString)
        Notifs.creerCanal(this)
        Notifs.planifier(this)
        web.setBackgroundColor(Color.parseColor("#0B0B0B"))
        web.addJavascriptInterface(Pont(), "F365App")
        web.webViewClient = ClientWeb()
        web.webChromeClient = ChromeWeb()
        web.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ -> telecharger(url, userAgent, contentDisposition, mimeType) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    pleinEcran != null -> (web.webChromeClient as ChromeWeb).onHideCustomView()
                    web.canGoBack() -> web.goBack()
                    else -> moveTaskToBack(true)
                }
            }
        })

        val filtre = IntentFilter().apply {
            addAction(BroadcastEvent.Type.CONFERENCE_TERMINATED.action)
            addAction(BroadcastEvent.Type.READY_TO_CLOSE.action)
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(finVisio, filtre)
        LocalBroadcastManager.getInstance(this).registerReceiver(actionSalle, IntentFilter(Attente.ACTION))

        if (savedInstanceState != null) {
            web.restoreState(savedInstanceState)
        } else {
            val lien = intent?.data
            web.loadUrl(if (estForge(lien)) lien.toString() else ACCUEIL)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val lien = intent.data
        if (estForge(lien)) web.loadUrl(lien.toString())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        Notifs.verifierMaintenant(this) // une notification arrivée pendant que l'appli dormait s'affiche tout de suite
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush() // la connexion reste gardée même si l'appli est fermée
    }

    override fun onDestroy() {
        LocalBroadcastManager.getInstance(this).unregisterReceiver(finVisio)
        LocalBroadcastManager.getInstance(this).unregisterReceiver(actionSalle)
        Attente.arreter(this)
        web.destroy()
        super.onDestroy()
    }

    private fun aLeDroit(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    /** Pont appelé par les pages du site (window.F365App) */
    inner class Pont {
        @JavascriptInterface
        fun ouvrirVisio(json: String) {
            runOnUiThread {
                // seulement depuis une page de forge365.space
                if (!estForge(Uri.parse(web.url ?: ""))) return@runOnUiThread
                val manque = mutableListOf<String>()
                if (!aLeDroit(Manifest.permission.RECORD_AUDIO)) manque += Manifest.permission.RECORD_AUDIO
                if (!aLeDroit(Manifest.permission.CAMERA)) manque += Manifest.permission.CAMERA
                if (Build.VERSION.SDK_INT >= 33 && !aLeDroit(Manifest.permission.POST_NOTIFICATIONS)) { manque += Manifest.permission.POST_NOTIFICATIONS; Notifs.marquerDemandee(this@MainActivity) }
                if (manque.isEmpty()) {
                    lancerVisio(json)
                } else {
                    // d'abord les autorisations, ensuite la salle : sinon la visio démarre sans micro ni caméra
                    visioEnAttente = json
                    droitsVisio.launch(manque.toTypedArray())
                }
            }
        }

        /** séance terminée sur le site (fin pour tout le monde) : la visio native se ferme aussi */
        @JavascriptInterface
        fun raccrocher() {
            runOnUiThread {
                if (!estForge(Uri.parse(web.url ?: ""))) return@runOnUiThread
                LocalBroadcastManager.getInstance(this@MainActivity).sendBroadcast(BroadcastIntentHelper.buildHangUpIntent())
            }
        }

        @JavascriptInterface
        fun version(): String = BuildConfig.VERSION_NAME

        /** imprimer la page, ou l'enregistrer en PDF */
        @JavascriptInterface
        fun imprimer() {
            runOnUiThread {
                if (!estForge(Uri.parse(web.url ?: ""))) return@runOnUiThread
                val nom = web.title?.ifBlank { null } ?: getString(R.string.app_name)
                try {
                    (getSystemService(Context.PRINT_SERVICE) as PrintManager).print(nom, web.createPrintDocumentAdapter(nom), PrintAttributes.Builder().build())
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, R.string.impression_impossible, Toast.LENGTH_SHORT).show()
                }
            }
        }

        /* ---- Notifications de l'appli (le Web Push n'existe pas dans la WebView) ---- */

        /** « granted », « default » ou « denied », comme Notification.permission dans Chrome */
        @JavascriptInterface
        fun notifEtat(): String = etatNotif()

        /** demande l'autorisation ; la réponse arrive dans window.f365eAppNotifRep(etat) */
        @JavascriptInterface
        fun activerNotifs() {
            runOnUiThread {
                if (!estForge(Uri.parse(web.url ?: ""))) return@runOnUiThread
                Notifs.couper(this@MainActivity, false)
                when {
                    Notifs.autorisees(this@MainActivity) -> { Notifs.planifier(this@MainActivity); repondreNotif() }
                    Build.VERSION.SDK_INT >= 33 && etatNotif() != "denied" -> { Notifs.marquerDemandee(this@MainActivity); droitNotif.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    else -> {
                        // refusées pour de bon : on ouvre les réglages des notifications de l'appli
                        try {
                            startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
                        } catch (_: Exception) { }
                        repondreNotif()
                    }
                }
            }
        }

        /** « Désactiver sur cet appareil » */
        @JavascriptInterface
        fun couperNotifs() {
            runOnUiThread {
                if (!estForge(Uri.parse(web.url ?: ""))) return@runOnUiThread
                Notifs.couper(this@MainActivity, true)
            }
        }

        /** relève tout de suite (après « Envoyer une notification de test ») */
        @JavascriptInterface
        fun verifierNotifs() {
            Notifs.verifierMaintenant(this@MainActivity)
        }
    }

    private inner class ClientWeb : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
            val uri = req.url
            if (estForge(uri)) return false
            if (!req.isForMainFrame) return false
            ouvrirDehors(uri)
            return true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            horsLigne.visibility = View.GONE
            // une WebView ne sait pas imprimer : le bouton « Imprimer ou enregistrer en PDF » passe par l'appli
            if (url != null && estForge(Uri.parse(url))) view.evaluateJavascript("window.print=function(){window.F365App.imprimer()}", null)
        }

        override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
            if (req.isForMainFrame) horsLigne.visibility = View.VISIBLE
        }
    }

    /** WhatsApp, téléphone, e-mail, autres sites : ouverts dans l'application qui convient */
    private fun ouvrirDehors(uri: Uri) {
        try {
            val i = if (uri.scheme == "intent") Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                addCategory(Intent.CATEGORY_BROWSABLE); component = null; selector = null
            } else Intent(Intent.ACTION_VIEW, uri)
            startActivity(i)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.aucune_appli, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.aucune_appli, Toast.LENGTH_SHORT).show()
        }
    }

    private inner class ChromeWeb : WebChromeClient() {
        override fun onShowFileChooser(v: WebView, rappel: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            fichierRappel?.onReceiveValue(null)
            fichierRappel = rappel
            if (typesVoulus(params).any { it.startsWith("image/") } && !aLeDroit(Manifest.permission.CAMERA)) {
                choixEnAttente = params // refus : la galerie reste proposée
                droitPhoto.launch(Manifest.permission.CAMERA)
            } else ouvrirChoix(params)
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            if (!estForge(request.origin)) { request.deny(); return }
            val voulus = mutableListOf<String>()
            request.resources.forEach {
                if (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE) voulus += Manifest.permission.RECORD_AUDIO
                if (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE) voulus += Manifest.permission.CAMERA
            }
            if (voulus.isEmpty()) { request.deny(); return }
            permissionWeb = request
            droitsWeb.launch(voulus.toTypedArray())
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            pleinEcran = view
            (window.decorView as FrameLayout).addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            rappelPleinEcran = callback
        }

        private var rappelPleinEcran: CustomViewCallback? = null

        override fun onHideCustomView() {
            pleinEcran?.let { (window.decorView as FrameLayout).removeView(it) }
            pleinEcran = null
            rappelPleinEcran?.onCustomViewHidden()
            rappelPleinEcran = null
        }
    }

    private fun telecharger(url: String, userAgent: String, contentDisposition: String?, mimeType: String?) {
        val uri = Uri.parse(url)
        if (uri.scheme != "https") return
        try {
            val nom = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val req = DownloadManager.Request(uri)
                .setMimeType(mimeType)
                .addRequestHeader("User-Agent", userAgent)
                .setTitle(nom)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, nom)
            if (estForge(uri)) CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            Toast.makeText(this, R.string.telechargement, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            ouvrirDehors(uri)
        }
    }

    private fun construireHorsLigne(): View {
        val boite = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B0B0B"))
            setPadding(64, 64, 64, 64)
            visibility = View.GONE
            isClickable = true
        }
        boite.addView(TextView(this).apply {
            setText(R.string.hors_ligne_titre); setTextColor(Color.WHITE); textSize = 22f; gravity = Gravity.CENTER
        })
        boite.addView(TextView(this).apply {
            setText(R.string.hors_ligne_texte); setTextColor(Color.parseColor("#C9C9C9")); textSize = 16f; gravity = Gravity.CENTER
            setPadding(0, 24, 0, 32)
        })
        boite.addView(Button(this).apply {
            setText(R.string.reessayer)
            setOnClickListener { horsLigne.visibility = View.GONE; if (web.url.isNullOrBlank()) web.loadUrl(ACCUEIL) else web.reload() }
        })
        return boite
    }
}
