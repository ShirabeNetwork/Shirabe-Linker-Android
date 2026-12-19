package network.shirabe.linker

import android.app.Application
import network.shirabe.linker.service.GatewayCoordinator

class ShirabeLinkerApp : Application() {
    val coordinator: GatewayCoordinator by lazy {
        GatewayCoordinator(this)
    }
}
