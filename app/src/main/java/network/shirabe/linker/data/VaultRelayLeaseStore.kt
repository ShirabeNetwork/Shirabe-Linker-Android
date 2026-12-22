package network.shirabe.linker.data

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import network.shirabe.linker.core.RelayLease
import network.shirabe.linker.core.RelayLeaseStore

/** Relay leases in the Keystore-backed vault. */
class VaultRelayLeaseStore(private val vault: SecureVault) : RelayLeaseStore {
    private val json = Json { ignoreUnknownKeys = true }

    /** Earlier versions and scanned bootstrap links left a bare token here. Its expiry is unknown, so it does not count. */
    override fun read(hostId: String): RelayLease? =
        vault.readString(key(hostId))?.let { raw ->
            runCatching { json.decodeFromString<RelayLease>(raw) }.getOrNull()
        }

    override fun write(hostId: String, lease: RelayLease) = vault.writeString(key(hostId), json.encodeToString(lease))

    override fun delete(hostId: String) = vault.delete(key(hostId))

    private fun key(hostId: String) = "relay-token-$hostId"
}
