package network.shirabe.linker.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import network.shirabe.linker.ShirabeLinkerApp
import network.shirabe.linker.core.GatewayLifecycleState
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.SelfHealStateMachine

/**
 * Android Quick Settings Tile allowing 1-tap toggle of Zero-VPN-Slot System Proxy
 * without opening the app.
 */
class GatewayQuickTileService : TileService() {
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val coordinator: GatewayCoordinator
        get() = (application as ShirabeLinkerApp).coordinator

    override fun onStartListening() {
        super.onStartListening()
        tileScope.launch {
            coordinator.refreshPrivilegeStatus()
            updateTileAppearance()
        }
    }

    override fun onClick() {
        super.onClick()
        tileScope.launch {
            val current = coordinator.state.value
            if (current.activeHost == null) {
                updateTileAppearance()
                return@launch
            }
            coordinator.setProxyEnabled(!current.userWantsProxyEnabled)
            updateTileAppearance()
        }
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    private fun updateTileAppearance() {
        val tile = qsTile ?: return
        val s = coordinator.state.value
        val host = s.activeHost

        tile.label = s.t(L10nKey.TILE_LABEL)
        val (tileState, subtitle) = when {
            host == null -> Tile.STATE_UNAVAILABLE to s.t(L10nKey.STATUS_NOT_CONFIGURED)
            s.userWantsProxyEnabled && s.gatewayLifecycleState == GatewayLifecycleState.LEFT_REGISTERED_LAN ->
                Tile.STATE_INACTIVE to s.t(L10nKey.STATUS_LEFT_REGISTERED_LAN)
            s.userWantsProxyEnabled && s.gatewayLifecycleState.paused ->
                Tile.STATE_INACTIVE to s.t(L10nKey.STATUS_GATEWAY_PAUSED)
            s.userWantsProxyEnabled && s.selfHealPhase == SelfHealStateMachine.Phase.AUTO_PAUSED ->
                Tile.STATE_INACTIVE to s.t(L10nKey.STATUS_AUTO_PAUSED)
            s.userWantsProxyEnabled && s.privilegeStatus.isGlobalProxyActive ->
                Tile.STATE_ACTIVE to "${host.sanitizedHost}:${host.httpProxyPort}"
            s.userWantsProxyEnabled ->
                Tile.STATE_ACTIVE to s.t(L10nKey.STATUS_STANDBY)
            else ->
                Tile.STATE_INACTIVE to s.t(L10nKey.STATUS_DISABLED)
        }

        tile.state = tileState
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.updateTile()
    }
}
