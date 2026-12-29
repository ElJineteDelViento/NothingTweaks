package com.souleven.nothingos.hooks

import android.media.audiofx.DynamicsProcessing
import android.os.Handler
import android.os.HandlerThread
import com.souleven.nothingos.MainHook.Companion.TAG
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * Software volume boost: a DynamicsProcessing effect on the global output mix
 * (session 0), with a limiter to keep the amplified peaks from clipping.
 * Lives in system_server. Voice calls go through the modem and are not affected.
 */
class VolumeBoostHooks : HookModule {

    private companion object {
        const val KEY_ENABLED = "pref_volume_boost_enabled"
        const val KEY_GAIN = "pref_volume_boost_db"
        const val DEFAULT_GAIN_DB = 3
        const val MAX_GAIN_DB = 12
        const val AUDIO_SERVICE_CLASS = "com.android.server.audio.AudioService"
        const val RESTART_DELAY_MS = 5_000L
    }

    private val handler by lazy {
        Handler(HandlerThread("NothingTweaks-VolumeBoost").apply { start() }.looper)
    }

    // only touched from the handler thread
    private var effect: DynamicsProcessing? = null
    private var appliedGain = 0

    override fun handleLoadPackage(lpparam: LoadPackageParam, prefs: Prefs) {
        if (lpparam.packageName != "android") return

        prefs.addListener { handler.post { apply(prefs) } }

        // the effect dies with audioserver, so build it again after a restart
        try {
            val audioServiceClass =
                XposedHelpers.findClassIfExists(AUDIO_SERVICE_CLASS, lpparam.classLoader) ?: return
            XposedBridge.hookAllMethods(audioServiceClass, "onAudioServerDied", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    handler.postDelayed({
                        release()
                        apply(prefs)
                    }, RESTART_DELAY_MS)
                }
            })
        } catch (t: Throwable) {
            XposedBridge.log("$TAG [VolumeBoost] failed to hook AudioService: ${t.message}")
        }
    }

    private fun apply(prefs: Prefs) {
        val gain = if (prefs.getBoolean(KEY_ENABLED, false)) {
            prefs.getInt(KEY_GAIN, DEFAULT_GAIN_DB).coerceIn(0, MAX_GAIN_DB)
        } else {
            0
        }
        if (gain == 0) {
            release()
            return
        }
        try {
            val current = effect
            if (current != null && gain == appliedGain && current.hasControl() && current.enabled) return

            release()
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                false, 0,
                false, 0,
                false, 0,
                true
            ).build()
            val created = DynamicsProcessing(0, 0, config)
            effect = created
            // attack 1 ms, release 60 ms, ratio 10:1, threshold -1 dB
            created.setLimiterAllChannelsTo(
                DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -1f, 0f)
            )
            created.setInputGainAllChannelsTo(gain.toFloat())
            created.enabled = true
            appliedGain = gain
        } catch (t: Throwable) {
            XposedBridge.log("$TAG [VolumeBoost] failed to apply +$gain dB: ${t.message}")
            release()
        }
    }

    private fun release() {
        try {
            effect?.release()
        } catch (_: Throwable) {
        }
        effect = null
        appliedGain = 0
    }
}
