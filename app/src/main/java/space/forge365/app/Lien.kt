package space.forge365.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Porte d'entrée des liens forge365.space (WhatsApp, e-mails…), sans écran (1.1.2, 05/12/2026).
 * Avant, ces liens arrivaient directement sur MainActivity en « singleTask » : du coup, toucher l'icône de l'appli
 * pendant une réunion fermait la visio native posée au-dessus (retour après un partage d'écran qui « tournait »).
 * Maintenant MainActivity est en « singleTop » (l'icône ramène là où on était, visio comprise) et cette porte
 * remet la page de l'appli devant sans fermer la visio en cours (REORDER_TO_FRONT, pas CLEAR_TOP).
 */
class Lien : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lien = intent?.data
        startActivity(Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            if (MainActivity.estForge(lien)) data = lien
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        })
        finish()
    }
}
