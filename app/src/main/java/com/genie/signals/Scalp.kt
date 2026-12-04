package com.genie.signals

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Scalping sur les petits timeframes (H1 pour le sens, M15 pour la zone, M5 pour l'entrée).
 *  1. Sens : la structure H1 et M15 va dans le même sens (hausse ou baisse).
 *  2. Zone : le prix teste une zone SMC (Order Block ou FVG) de M15, ou de H1, dans ce sens.
 *  3. Déclencheur M5 : balayage de liquidité ou CHoCH dans ce sens (6 dernières bougies M5),
 *     puis bougie de confirmation (englobante, marteau / étoile filante, doji) sur les 2 dernières bougies M5.
 *  4. Niveaux : SL derrière l'extrême M5 récent, TP1 = 1,5 R, TP2 = 2,5 R.
 * Alertes : voir ScalpAlerts. Le filtre « Suivre la structure » s'applique ensuite (Alerts.notify).
 */
object Scalp {
    private const val SL_LOOKBACK = 6

    class Match(val dir: Direction, val reasons: List<String>, val confirm: String)

    fun match(h1Raw: List<Candle>, m15Raw: List<Candle>, m5Raw: List<Candle>): Match? {
        if (h1Raw.size < 100 || m15Raw.size < 100 || m5Raw.size < 100) return null
        val s1 = MarketStructure.analyze("H1", h1Raw)
        val s15 = MarketStructure.analyze("M15", m15Raw)
        val al = MarketStructure.alignment(listOf(s1, s15))
        if (al == 0) return null
        val dir = if (al > 0) Direction.BUY else Direction.SELL
        val buy = dir == Direction.BUY
        val sens = if (buy) "haussier" else "baissier"

        val h1 = h1Raw.dropLast(1)
        val m15 = m15Raw.dropLast(1)
        val m5 = m5Raw.dropLast(1)

        // Zone SMC testée sur M15 ou H1, dans le sens
        val z15 = SmcCalc(m15).detect()
        val z1 = SmcCalc(h1).detect()
        val zone = when {
            z15 != null && z15.dir == dir -> "M15 " + z15.zoneType
            z1 != null && z1.dir == dir -> "H1 " + z1.zoneType
            else -> return null
        }

        // M5 : sweep ou CHoCH dans le sens
        val n = m5.size
        val sweep = SmcCombos.swept(m5, dir, 6)
        val choch = SmcCombos.breaks(m5).any { it.kind == "CHoCH" && it.dir == dir && it.idx >= n - 6 }
        if (!sweep && !choch) return null

        // M5 : bougie de confirmation sur les 2 dernières bougies
        val atr = Ind.atr(m5)
        if (atr <= 0.0) return null
        var confirm: String? = null
        for (k in n - 1 downTo n - 2) {
            val cf = SetupConfirmAlerts.confirmation(m5[k - 1], m5[k], buy, atr)
            if (cf != null) {
                confirm = cf
                break
            }
        }
        if (confirm == null) return null

        val reasons = ArrayList<String>()
        reasons.add("H1 et M15 : structure " + sens)
        reasons.add("Zone : le prix teste un " + zone + " " + sens)
        reasons.add(
            "M5 : " + (if (sweep && choch) "balayage de liquidité + CHoCH" else if (sweep) "balayage de liquidité" else "CHoCH") + " " + sens
        )
        reasons.add("M5 : " + confirm)
        return Match(dir, reasons, confirm)
    }

    suspend fun scan(markets: List<Market>): List<Signal> = coroutineScope {
        val gate = Semaphore(4)
        markets.map { m ->
            async {
                gate.withPermit {
                    try {
                        check(m)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun check(m: Market): Signal? {
        val h1 = Deriv.candles(m.code, Tf.H1.seconds, 300)
        val m15 = Deriv.candles(m.code, Tf.M15.seconds, 300)
        val m5 = Deriv.candles(m.code, Tf.M5.seconds, 300)
        if (m5.size < 100) return null
        val closed = m5.dropLast(1)
        val last = closed.last()
        val now = System.currentTimeMillis() / 1000
        if (now - last.time > Tf.M5.seconds * 4L) return null // marché fermé
        val mt = match(h1, m15, m5) ?: return null
        val sig = build(m, closed, mt) ?: return null
        return if (Fresh.stale(sig, m5.last())) null else sig
    }

    private fun build(m: Market, c: List<Candle>, mt: Match): Signal? {
        val dir = mt.dir
        val atr = Ind.atr(c)
        if (atr <= 0.0) return null
        val entry = c.last().close
        val from = max(0, c.size - SL_LOOKBACK)
        var sl: Double
        if (dir == Direction.BUY) {
            var lo = Double.MAX_VALUE
            for (k in from until c.size) lo = min(lo, c[k].low)
            sl = lo - 0.2 * atr
        } else {
            var hi = -Double.MAX_VALUE
            for (k in from until c.size) hi = max(hi, c[k].high)
            sl = hi + 0.2 * atr
        }
        var risk = abs(entry - sl)
        if (risk > 2.5 * atr) return null
        if (risk < 0.5 * atr) {
            sl = if (dir == Direction.BUY) entry - 0.5 * atr else entry + 0.5 * atr
            risk = 0.5 * atr
        }
        val sign = if (dir == Direction.BUY) 1.0 else -1.0
        val reasons = ArrayList<String>()
        reasons.add("Scalp M5 : sens H1 + M15, zone SMC, sweep ou CHoCH, bougie de confirmation")
        reasons.addAll(mt.reasons)
        return Signal(
            m, Tf.M5, dir, "Scalp M5 (" + mt.confirm + ")",
            entry, sl, entry + sign * 1.5 * risk, entry + sign * 2.5 * risk,
            70, reasons, c.last().time
        )
    }
}
