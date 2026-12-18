package fr.maxence.gpsperso

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.TelephonyManager

/**
 * Appels téléphoniques depuis le GPS : savoir si ça sonne ou si on est en ligne,
 * décrocher et raccrocher sans quitter la carte.
 *
 * On interroge TelephonyManager/TelecomManager (tous les appels, toutes les cartes SIM).
 * Décrocher/raccrocher demande la permission ANSWER_PHONE_CALLS (« Passer et gérer des appels »).
 * Les appels WhatsApp & co. ne passent pas par là : ils ne sont ni vus ni gérés.
 */
object Calls {
    enum class State { IDLE, RINGING, IN_CALL }

    val permissions = arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS)

    fun hasPermission(ctx: Context) = permissions.all {
        ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun telecom(ctx: Context) = ctx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

    @SuppressLint("MissingPermission")
    fun state(ctx: Context): State {
        if (!hasPermission(ctx)) return State.IDLE
        val tm = telecom(ctx) ?: return State.IDLE
        val phone = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        return try {
            // getCallState() (sans SIM précise) = état de tous les appels du téléphone
            @Suppress("DEPRECATION")
            val ringing = phone?.callState == TelephonyManager.CALL_STATE_RINGING
            when {
                ringing -> State.RINGING
                tm.isInCall -> State.IN_CALL
                else -> State.IDLE
            }
        } catch (e: Exception) {
            State.IDLE
        }
    }

    /** Décroche l'appel qui sonne. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun answer(ctx: Context): Boolean = try {
        telecom(ctx)?.acceptRingingCall()
        true
    } catch (e: Exception) {
        false
    }

    /** Raccroche l'appel en cours, ou refuse celui qui sonne. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun hangUp(ctx: Context): Boolean {
        val tm = telecom(ctx) ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 28) tm.endCall()
            else {
                // Android 8 : pas d'API pour raccrocher, on affiche l'écran d'appel
                tm.showInCallScreen(false)
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    /** Ouvre l'écran d'appel du téléphone (haut-parleur, clavier…). */
    @SuppressLint("MissingPermission")
    fun showCallScreen(ctx: Context) {
        try {
            telecom(ctx)?.showInCallScreen(false)
        } catch (e: Exception) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }
    }
}
