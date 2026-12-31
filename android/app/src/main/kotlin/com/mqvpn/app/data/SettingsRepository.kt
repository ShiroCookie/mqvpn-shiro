// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 mp0rta and mqvpn contributors

package com.mqvpn.app.data

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * DataStore persistence for [DemoSettings], one preference key per field. A
 * missing key reads as that field's default.
 */
@Singleton
class SettingsRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    // Adding a DemoSettings field = key here + read (settings map) + write
    // (save) + round-trip test entry in SettingsRepositoryTest.
    private object Keys {
        val SERVER_ADDRESS = stringPreferencesKey("server_address")
        val SERVER_PORT = intPreferencesKey("server_port")
        val TLS_SERVER_NAME = stringPreferencesKey("tls_server_name")
        val AUTH_KEY = stringPreferencesKey("auth_key")
        val INSECURE = booleanPreferencesKey("insecure")
        val KILL_SWITCH = booleanPreferencesKey("kill_switch")
        val REORDER_ENABLED = booleanPreferencesKey("reorder_enabled")
        val REORDER_PROFILE = stringPreferencesKey("reorder_profile")
        val REORDER_PORTS = stringPreferencesKey("reorder_ports")
        val REDUNDANT_ENABLED = booleanPreferencesKey("redundant_enabled")
        val REDUNDANT_PORTS = stringPreferencesKey("redundant_ports")
        val HYBRID_ENABLED = booleanPreferencesKey("hybrid_enabled")
        val HYBRID_TCP_MODE = stringPreferencesKey("hybrid_tcp_mode")
        val BLUETOOTH_PATH_ENABLED = booleanPreferencesKey("bluetooth_path_enabled")
        val NATIVE_TUN_PATH = booleanPreferencesKey("native_tun_path")
        val ACK_ON_FASTEST_PATH = booleanPreferencesKey("ack_on_fastest_path")
        val NATIVE_ENGINE_LOOP = booleanPreferencesKey("native_engine_loop")
        val ENGINE_HIGH_PRIORITY = booleanPreferencesKey("engine_high_priority")
        val SOCKS_BLOCK_QUIC = booleanPreferencesKey("socks_block_quic")
        val PATH_HEALTH = booleanPreferencesKey("path_health")
        val IDLE_SLEEP = booleanPreferencesKey("idle_sleep")
        val SMALL_UDP_COPIES = booleanPreferencesKey("small_udp_copies")
        val IPV6_TRANSPORT = booleanPreferencesKey("ipv6_transport")
        val WIFI_LOGIN_BYPASS = booleanPreferencesKey("wifi_login_bypass")
        val AUTO_APPLY = booleanPreferencesKey("auto_apply")
        val PATH_WIFI = booleanPreferencesKey("path_wifi")
        val PATH_CELLULAR = booleanPreferencesKey("path_cellular")
        val PATH_ETHERNET = booleanPreferencesKey("path_ethernet")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val SCHEDULER = stringPreferencesKey("scheduler")
        val BACKUP_PATHS = stringSetPreferencesKey("backup_paths")
        val SERVER_PIN = stringPreferencesKey("server_pin")
        val PATH_MTU = intPreferencesKey("path_mtu")
        val EXCLUDED_ROUTES = stringPreferencesKey("excluded_routes")
        val EXCLUDED_APPS = stringPreferencesKey("excluded_apps")
        val WG_ENABLED = booleanPreferencesKey("wg_enabled")
        val WG_PORT = intPreferencesKey("wg_port")
        val WG_KEY = stringPreferencesKey("wg_key")
        val WG_PUB = stringPreferencesKey("wg_pub")
        val WG_DEVICES = stringPreferencesKey("wg_devices")
        val SOCKS_ENABLED = booleanPreferencesKey("socks_enabled")
        val SOCKS_PORT = intPreferencesKey("socks_port")
        val SOCKS_USER = stringPreferencesKey("socks_user")
        val SOCKS_PASS = stringPreferencesKey("socks_pass")
        val PMTUD = booleanPreferencesKey("pmtud")
        val LOSS_TOLERANT = booleanPreferencesKey("loss_tolerant")
        val BBR3 = booleanPreferencesKey("bbr3")
        val DNS_SERVERS = stringPreferencesKey("dns_servers")
        val SCHEMA = intPreferencesKey("settings_schema_version")
    }

    companion object {
        private const val SCHEMA_VERSION = 1

        /**
         * v0 -> v1: builds up to 0.16.0 defaulted Insecure to ON, so old
         * stores carry insecure=true. Drop the key once to fall back to the
         * secure default; the version stamp keeps a later opt-in.
         */
        val MIGRATIONS: List<DataMigration<Preferences>> = listOf(
            object : DataMigration<Preferences> {
                override suspend fun shouldMigrate(currentData: Preferences): Boolean =
                    (currentData[Keys.SCHEMA] ?: 0) < SCHEMA_VERSION

                override suspend fun migrate(currentData: Preferences): Preferences {
                    val prefs = currentData.toMutablePreferences()
                    prefs.remove(Keys.INSECURE)
                    prefs[Keys.SCHEMA] = SCHEMA_VERSION
                    return prefs.toPreferences()
                }

                override suspend fun cleanUp() {}
            },
        )
    }

    val settings: Flow<DemoSettings> = dataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { fromPrefs(it) }

    private fun fromPrefs(prefs: Preferences): DemoSettings {
        val defaults = DemoSettings()
        return DemoSettings(
        serverAddress = prefs[Keys.SERVER_ADDRESS] ?: defaults.serverAddress,
        serverPort = prefs[Keys.SERVER_PORT] ?: defaults.serverPort,
        tlsServerName = prefs[Keys.TLS_SERVER_NAME] ?: defaults.tlsServerName,
        authKey = prefs[Keys.AUTH_KEY] ?: defaults.authKey,
        insecure = prefs[Keys.INSECURE] ?: defaults.insecure,
        killSwitch = prefs[Keys.KILL_SWITCH] ?: defaults.killSwitch,
        reorderEnabled = prefs[Keys.REORDER_ENABLED] ?: defaults.reorderEnabled,
        reorderProfile = prefs[Keys.REORDER_PROFILE] ?: defaults.reorderProfile,
        reorderPorts = prefs[Keys.REORDER_PORTS] ?: defaults.reorderPorts,
        redundantEnabled = prefs[Keys.REDUNDANT_ENABLED] ?: defaults.redundantEnabled,
        redundantPorts = prefs[Keys.REDUNDANT_PORTS] ?: defaults.redundantPorts,
        hybridEnabled = prefs[Keys.HYBRID_ENABLED] ?: defaults.hybridEnabled,
        hybridTcpMode = prefs[Keys.HYBRID_TCP_MODE] ?: defaults.hybridTcpMode,
        bluetoothPathEnabled = prefs[Keys.BLUETOOTH_PATH_ENABLED] ?: defaults.bluetoothPathEnabled,
        nativeTunPath = prefs[Keys.NATIVE_TUN_PATH] ?: defaults.nativeTunPath,
        ackOnFastestPath = prefs[Keys.ACK_ON_FASTEST_PATH] ?: defaults.ackOnFastestPath,
        nativeEngineLoop = prefs[Keys.NATIVE_ENGINE_LOOP] ?: defaults.nativeEngineLoop,
        engineHighPriority = prefs[Keys.ENGINE_HIGH_PRIORITY] ?: defaults.engineHighPriority,
        socksBlockQuic = prefs[Keys.SOCKS_BLOCK_QUIC] ?: defaults.socksBlockQuic,
        pathHealth = prefs[Keys.PATH_HEALTH] ?: defaults.pathHealth,
        idleSleep = prefs[Keys.IDLE_SLEEP] ?: defaults.idleSleep,
        smallUdpCopies = prefs[Keys.SMALL_UDP_COPIES] ?: defaults.smallUdpCopies,
        ipv6Transport = prefs[Keys.IPV6_TRANSPORT] ?: defaults.ipv6Transport,
        wifiLoginBypass = prefs[Keys.WIFI_LOGIN_BYPASS] ?: defaults.wifiLoginBypass,
        autoApply = prefs[Keys.AUTO_APPLY] ?: defaults.autoApply,
        pathWifi = prefs[Keys.PATH_WIFI] ?: defaults.pathWifi,
        pathCellular = prefs[Keys.PATH_CELLULAR] ?: defaults.pathCellular,
        pathEthernet = prefs[Keys.PATH_ETHERNET] ?: defaults.pathEthernet,
        autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: defaults.autoReconnect,
        scheduler = prefs[Keys.SCHEDULER] ?: defaults.scheduler,
        backupPaths = prefs[Keys.BACKUP_PATHS] ?: defaults.backupPaths,
        serverPin = prefs[Keys.SERVER_PIN] ?: defaults.serverPin,
        dnsServers = prefs[Keys.DNS_SERVERS] ?: defaults.dnsServers,
        pathMtu = prefs[Keys.PATH_MTU] ?: defaults.pathMtu,
        excludedRoutes = prefs[Keys.EXCLUDED_ROUTES] ?: defaults.excludedRoutes,
        excludedApps = prefs[Keys.EXCLUDED_APPS] ?: defaults.excludedApps,
        wgEnabled = prefs[Keys.WG_ENABLED] ?: defaults.wgEnabled,
        wgPort = prefs[Keys.WG_PORT] ?: defaults.wgPort,
        wgKey = prefs[Keys.WG_KEY] ?: defaults.wgKey,
        wgPub = prefs[Keys.WG_PUB] ?: defaults.wgPub,
        wgDevices = prefs[Keys.WG_DEVICES] ?: defaults.wgDevices,
        socksEnabled = prefs[Keys.SOCKS_ENABLED] ?: defaults.socksEnabled,
        socksPort = prefs[Keys.SOCKS_PORT] ?: defaults.socksPort,
        socksUser = prefs[Keys.SOCKS_USER] ?: defaults.socksUser,
        socksPass = prefs[Keys.SOCKS_PASS] ?: defaults.socksPass,
        pmtud = prefs[Keys.PMTUD] ?: defaults.pmtud,
        lossTolerant = prefs[Keys.LOSS_TOLERANT] ?: defaults.lossTolerant,
        bbr3 = prefs[Keys.BBR3] ?: defaults.bbr3,
        )
    }

    /**
     * Everything stored, by key name (Boolean, Int, String or Set of String), for the
     * backup: a setting added later is in it without further code.
     */
    suspend fun exportEntries(): Map<String, Any> = dataStore.data.first().asMap().mapKeys { it.key.name }

    /** Settings from [exportEntries] (maybe of another app version: unknown keys are ignored, missing ones default). */
    fun fromEntries(entries: Map<String, Any>): DemoSettings {
        val p = mutablePreferencesOf()
        for ((k, v) in entries) when (v) {
            is Boolean -> p[booleanPreferencesKey(k)] = v
            is Int -> p[intPreferencesKey(k)] = v
            is String -> p[stringPreferencesKey(k)] = v
            is Set<*> -> p[stringSetPreferencesKey(k)] = v.filterIsInstance<String>().toSet()
        }
        return fromPrefs(p)
    }

    suspend fun save(newSettings: DemoSettings) {
        dataStore.edit { prefs ->
            prefs[Keys.SERVER_ADDRESS] = newSettings.serverAddress
            prefs[Keys.SERVER_PORT] = newSettings.serverPort
            prefs[Keys.TLS_SERVER_NAME] = newSettings.tlsServerName
            prefs[Keys.SERVER_PIN] = newSettings.serverPin
            prefs[Keys.PATH_MTU] = newSettings.pathMtu
            prefs[Keys.EXCLUDED_ROUTES] = newSettings.excludedRoutes
            prefs[Keys.EXCLUDED_APPS] = newSettings.excludedApps
            prefs[Keys.WG_ENABLED] = newSettings.wgEnabled
            prefs[Keys.WG_PORT] = newSettings.wgPort
            prefs[Keys.WG_KEY] = newSettings.wgKey
            prefs[Keys.WG_PUB] = newSettings.wgPub
            prefs[Keys.WG_DEVICES] = newSettings.wgDevices
            prefs[Keys.SOCKS_ENABLED] = newSettings.socksEnabled
            prefs[Keys.SOCKS_PORT] = newSettings.socksPort
            prefs[Keys.SOCKS_USER] = newSettings.socksUser
            prefs[Keys.SOCKS_PASS] = newSettings.socksPass
            prefs[Keys.AUTH_KEY] = newSettings.authKey
            prefs[Keys.INSECURE] = newSettings.insecure
            prefs[Keys.KILL_SWITCH] = newSettings.killSwitch
            prefs[Keys.REORDER_ENABLED] = newSettings.reorderEnabled
            prefs[Keys.REORDER_PROFILE] = newSettings.reorderProfile
            prefs[Keys.REORDER_PORTS] = newSettings.reorderPorts
            prefs[Keys.REDUNDANT_ENABLED] = newSettings.redundantEnabled
            prefs[Keys.REDUNDANT_PORTS] = newSettings.redundantPorts
            prefs[Keys.HYBRID_ENABLED] = newSettings.hybridEnabled
            prefs[Keys.HYBRID_TCP_MODE] = newSettings.hybridTcpMode
            prefs[Keys.BLUETOOTH_PATH_ENABLED] = newSettings.bluetoothPathEnabled
            prefs[Keys.NATIVE_TUN_PATH] = newSettings.nativeTunPath
            prefs[Keys.ACK_ON_FASTEST_PATH] = newSettings.ackOnFastestPath
            prefs[Keys.NATIVE_ENGINE_LOOP] = newSettings.nativeEngineLoop
            prefs[Keys.ENGINE_HIGH_PRIORITY] = newSettings.engineHighPriority
            prefs[Keys.SOCKS_BLOCK_QUIC] = newSettings.socksBlockQuic
            prefs[Keys.PATH_HEALTH] = newSettings.pathHealth
            prefs[Keys.IDLE_SLEEP] = newSettings.idleSleep
            prefs[Keys.SMALL_UDP_COPIES] = newSettings.smallUdpCopies
            prefs[Keys.IPV6_TRANSPORT] = newSettings.ipv6Transport
            prefs[Keys.WIFI_LOGIN_BYPASS] = newSettings.wifiLoginBypass
            prefs[Keys.AUTO_APPLY] = newSettings.autoApply
            prefs[Keys.PATH_WIFI] = newSettings.pathWifi
            prefs[Keys.PATH_CELLULAR] = newSettings.pathCellular
            prefs[Keys.PATH_ETHERNET] = newSettings.pathEthernet
            prefs[Keys.AUTO_RECONNECT] = newSettings.autoReconnect
            prefs[Keys.SCHEDULER] = newSettings.scheduler
            prefs[Keys.BACKUP_PATHS] = newSettings.backupPaths
            prefs[Keys.PMTUD] = newSettings.pmtud
            prefs[Keys.LOSS_TOLERANT] = newSettings.lossTolerant
            prefs[Keys.BBR3] = newSettings.bbr3
            prefs[Keys.DNS_SERVERS] = newSettings.dnsServers
        }
    }
}
