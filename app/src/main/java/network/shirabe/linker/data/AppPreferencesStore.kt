package network.shirabe.linker.data

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import network.shirabe.linker.core.CompanionLocale
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.ProxyBackendPreference
import network.shirabe.linker.core.ShirabeThemeScheme

data class PersistedAppConfig(
    val hosts: List<GatewayHostProfile> = emptyList(),
    val activeHostId: String? = null,
    val themeScheme: ShirabeThemeScheme = ShirabeThemeScheme.GRAPHITE_GOLD,
    val locale: CompanionLocale = CompanionLocale.detectSystem(),
    val backendPreference: ProxyBackendPreference = ProxyBackendPreference.AUTO,
    val userWantsProxyEnabled: Boolean = false,
    val restoreProxyAfterPairing: Boolean = false,
)

class AppPreferencesStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): PersistedAppConfig {
        val hostsRaw = prefs.getString(KEY_HOSTS, null)
        val hosts = if (hostsRaw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { json.decodeFromString<List<GatewayHostProfile>>(hostsRaw) }
                .getOrDefault(emptyList())
        }
        val activeHostId = prefs.getString(KEY_ACTIVE_HOST_ID, null)
        val theme = ShirabeThemeScheme.fromWireValue(prefs.getString(KEY_THEME, null))
        val locale = CompanionLocale.fromWireValue(prefs.getString(KEY_LOCALE, null))
            ?: CompanionLocale.detectSystem()
        val backend = ProxyBackendPreference.fromWireValue(prefs.getString(KEY_BACKEND, null))
        val enabled = prefs.getBoolean(KEY_USER_WANTS_PROXY, false)

        return PersistedAppConfig(
            hosts = hosts,
            activeHostId = activeHostId,
            themeScheme = theme,
            locale = locale,
            backendPreference = backend,
            userWantsProxyEnabled = enabled,
            restoreProxyAfterPairing = prefs.getBoolean(KEY_RESTORE_PROXY_AFTER_PAIRING, false),
        )
    }

    fun save(config: PersistedAppConfig) {
        val hostsJson = json.encodeToString(config.hosts)
        prefs.edit()
            .putString(KEY_HOSTS, hostsJson)
            .putString(KEY_ACTIVE_HOST_ID, config.activeHostId)
            .putString(KEY_THEME, config.themeScheme.wireValue)
            .putString(KEY_LOCALE, config.locale.wireValue)
            .putString(KEY_BACKEND, config.backendPreference.wireValue)
            .putBoolean(KEY_USER_WANTS_PROXY, config.userWantsProxyEnabled)
            .putBoolean(KEY_RESTORE_PROXY_AFTER_PAIRING, config.restoreProxyAfterPairing)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "shirabe_linker_prefs_v1"
        private const val KEY_HOSTS = "hosts_json"
        private const val KEY_ACTIVE_HOST_ID = "active_host_id"
        private const val KEY_THEME = "theme_scheme"
        private const val KEY_LOCALE = "locale"
        private const val KEY_BACKEND = "backend_preference"
        private const val KEY_USER_WANTS_PROXY = "user_wants_proxy_enabled"
        private const val KEY_RESTORE_PROXY_AFTER_PAIRING = "restore_proxy_after_pairing"
    }
}
