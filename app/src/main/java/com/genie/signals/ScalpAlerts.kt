package com.genie.signals

import android.content.Context
import kotlinx.coroutines.CancellationException

/** Alertes du mode Scalping : une alerte par signal, sans doublon pour la même bougie M5. */
object ScalpAlerts {
    fun isOn(ctx: Context): Boolean =
        ctx.getSharedPreferences("genie", Context.MODE_PRIVATE).getBoolean("scalp_on", true)

    fun setOn(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("genie", Context.MODE_PRIVATE).edit().putBoolean("scalp_on", on).apply()
    }

    /** Scalping sur les indices synthétiques (Boom, Crash, Volatility…) : activé par défaut. */
    fun synthOn(ctx: Context): Boolean =
        ctx.getSharedPreferences("genie", Context.MODE_PRIVATE).getBoolean("scalp_synth", true)

    fun setSynth(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("genie", Context.MODE_PRIVATE).edit().putBoolean("scalp_synth", on).apply()
    }

    suspend fun run(ctx: Context) {
        if (!isOn(ctx)) return
        val markets = if (synthOn(ctx)) ALL_MARKETS else ALL_MARKETS.filter { !it.synthetic }
        try {
            val hits = Scalp.scan(markets)
            if (hits.isEmpty()) return
            val prefs = ctx.getSharedPreferences("genie", Context.MODE_PRIVATE)
            val seen = (prefs.getStringSet("scalp_seen", emptySet()) ?: emptySet()).toMutableSet()
            val fresh = ArrayList<Signal>()
            for (s in hits) {
                val key = s.market.code + "|" + s.dir + "|" + s.time
                if (seen.add(key)) fresh.add(s)
            }
            if (fresh.isEmpty()) return
            Journal.add(ctx, fresh) // historique et graphique avec niveaux
            for (s in fresh) Alerts.notify(ctx, s)
            prefs.edit().putStringSet("scalp_seen", seen.toList().takeLast(100).toSet()).apply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // nouvel essai au prochain passage
        }
    }
}
