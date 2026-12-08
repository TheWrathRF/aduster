package app.aduster.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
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
 * Restores protection after a reboot or an app update when it was on. With Always-on VPN the
 * system starts the service as well; both paths end in the same start, which does nothing the
 * second time.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val s = SettingsStore.get(context).data.first()
                val from = if (intent.action == Intent.ACTION_BOOT_COMPLETED) "at boot" else "after an app update"
                when (bootAction(s.enabled, consented = VpnService.prepare(context) == null)) {
                    BootAction.START -> AdusterVpnService.start(context, from)
                    BootAction.ASK_CONSENT -> {
                        Notifications.ensureChannels(context)
                        Notifications.showRevoked(context)
                    }
                    BootAction.NONE -> {}
                }
            } finally {
                pending.finish()
            }
        }
    }
}

