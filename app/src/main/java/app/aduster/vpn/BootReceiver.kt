package app.aduster.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import app.aduster.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class BootAction { START, ASK_CONSENT, NONE }

/**
 * What a boot or an app update does with protection that was [enabled]: starts it again, or,
 * without the VPN consent ([consented]: another VPN app took it meanwhile), asks for it with the
 * notice a revoke shows; without it protection stayed off and nothing said so.
 */
internal fun bootAction(enabled: Boolean, consented: Boolean): BootAction = when {
    !enabled -> BootAction.NONE
    consented -> BootAction.START
    else -> BootAction.ASK_CONSENT
}

/**
 * What a boot or an app update does, as [BootReceiver] runs it: [enabled] and [consented] decide
 * (see [bootAction]), and whatever goes wrong ([failed]: a settings read that fails, a start
 * Android refuses to make from the background) is reported, never thrown: the coroutine has no
 * one to catch it. `refused` is true only for a refused start: protection was on and is now off,
 * which the user is told. [finish] always runs.
 */
internal suspend fun restoreAfterBoot(
    enabled: suspend () -> Boolean,
    consented: () -> Boolean,
    start: () -> Unit,
    askConsent: () -> Unit,
    failed: (e: Exception, refused: Boolean) -> Unit,
    finish: () -> Unit,
) {
    var starting = false
    try {
        when (bootAction(enabled(), consented())) {
            BootAction.START -> {
                starting = true
                start()
            }
            BootAction.ASK_CONSENT -> askConsent()
            BootAction.NONE -> {}
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(e, starting)
    } finally {
        finish()
    }
}

/**
 * Restores protection after a reboot or an app update when it was on. With Always-on VPN the
 * system starts the service as well; both paths end in the same start, which does nothing the
 * second time.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            val from = if (intent.action == Intent.ACTION_BOOT_COMPLETED) "at boot" else "after an app update"
            restoreAfterBoot(
                enabled = { SettingsStore.get(context).data.first().enabled },
                consented = { VpnService.prepare(context) == null },
                start = { AdusterVpnService.start(context, from) },
                askConsent = {
                    Notifications.ensureChannels(context)
                    Notifications.showRevoked(context)
                },
                failed = { e, refused ->
                    Log.w("Aduster", "protection was not restored $from: $e")
                    if (refused) {
                        Notifications.ensureChannels(context)
                        Notifications.showStopped(context, "Android did not let it start $from")
                    }
                },
                finish = { pending.finish() },
            )
        }
    }
}
