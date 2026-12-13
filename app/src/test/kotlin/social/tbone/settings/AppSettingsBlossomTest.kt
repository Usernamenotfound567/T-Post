package social.tbone.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Blossom server pool rules: every server is removable — the built-in defaults
 * included — an emptied pool stays empty, and Beaver Mode is a persisted flag.
 */
class AppSettingsBlossomTest {
    private lateinit var scope: CoroutineScope
    private lateinit var file: File
    private lateinit var dataStore: DataStore<Preferences>

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        file = File.createTempFile("blossom", ".preferences_pb").also { it.delete() }
        dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
    }

    @After
    fun tearDown() {
        scope.cancel()
        file.delete()
    }

    /** Opens settings on a store whose default-server seed has already run. */
    private suspend fun settingsWith(vararg servers: String): AppSettings {
        dataStore.edit { prefs ->
            prefs[stringSetPreferencesKey("blossom_servers")] = servers.toSet()
            prefs[intPreferencesKey("blossom_pool_seeded")] = AppSettings.BLOSSOM_POOL_VERSION
        }
        return newSettings()
    }

    private suspend fun newSettings(): AppSettings =
        AppSettings(dataStore, scope).also { it.initialized.first { ready -> ready } }

    @Test
    fun `built-in default servers can be removed and the pool stays empty after a reload`() = runBlocking {
        val settings = settingsWith(AppSettings.BLOSSOM_DEFAULTS.first(), "https://custom.example")

        // Every server has a working "remove", defaults included.
        for (server in settings.blossomServers.value.toList()) {
            settings.removeBlossomServer(server)
        }
        // The in-memory pool is republished from storage a moment after each
        // edit, so wait for it to settle instead of reading it mid-update.
        withTimeout(5_000L) { settings.blossomServers.first { it.isEmpty() } }

        // The empty pool is a deliberate choice: it is not refilled on restart.
        assertTrue(newSettings().blossomServers.value.isEmpty())
    }

    @Test
    fun `restore defaults re-adds the built-in servers and keeps custom ones`() = runBlocking {
        val settings = settingsWith(AppSettings.BLOSSOM_DEFAULTS.first())
        for (server in settings.blossomServers.value.toList()) {
            settings.removeBlossomServer(server)
        }
        settings.addBlossomServer("mine.example")

        settings.restoreDefaultBlossomServers()

        val pool = withTimeout(5_000L) {
            settings.blossomServers.first { pool ->
                pool.containsAll(AppSettings.BLOSSOM_DEFAULTS) && pool.contains("https://mine.example")
            }
        }
        assertEquals(pool, newSettings().blossomServers.value)
    }

    @Test
    fun `removing the default server also clears the default`() = runBlocking {
        val settings = settingsWith("https://one.example", "https://two.example")
        settings.setBlossomDefaultServer("https://one.example")

        settings.removeBlossomServer("https://one.example")

        // Like the pool, the in-memory default is republished from storage a
        // moment after each edit, so wait for it to settle before reading it.
        withTimeout(5_000L) { settings.blossomDefaultServer.first { it == null } }
        assertNull(newSettings().blossomDefaultServer.value)
        assertEquals(
            setOf("https://two.example"),
            withTimeout(5_000L) { settings.blossomServers.first { it.size == 1 } },
        )
    }

    @Test
    fun `removing servers in quick succession never re-adds an earlier one`() = runBlocking {
        // Regression: the pool used to be edited from a stale in-memory copy,
        // so on a multi-core machine a second removal could start from a value
        // one edit behind and put the first server back.
        val storedServers = stringSetPreferencesKey("blossom_servers")
        repeat(20) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val file = File.createTempFile("blossom-race", ".preferences_pb").also { it.delete() }
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            try {
                store.edit { prefs ->
                    prefs[storedServers] = AppSettings.BLOSSOM_DEFAULTS
                    prefs[intPreferencesKey("blossom_pool_seeded")] = AppSettings.BLOSSOM_POOL_VERSION
                }
                val settings = AppSettings(store, scope)
                settings.initialized.first { ready -> ready }

                for (server in settings.blossomServers.value.toList()) {
                    settings.removeBlossomServer(server)
                }

                assertTrue("round ${it + 1}", store.data.first()[storedServers].orEmpty().isEmpty())
            } finally {
                scope.cancel()
                file.delete()
            }
        }
    }

    @Test
    fun `beaver mode is off by default and persists once enabled`() = runBlocking {
        val settings = settingsWith("https://one.example")
        assertFalse(settings.blossomBeaverMode.value)

        settings.setBlossomBeaverMode(true)

        assertTrue(withTimeout(5_000L) { settings.blossomBeaverMode.first { it } })
        assertTrue(newSettings().blossomBeaverMode.value)
    }
}
