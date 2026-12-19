package com.limeduke.sleepstream

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

const val TAG = "SleepStream"

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Diary.init(this)
        Store.init(this)
        appVolume.value = Store.volume
    }
}

enum class WhenOffline { NEXT, WAIT, STOP }

/** On-device settings. The login session is encrypted with a key in the Android Keystore. */
object Store {
    private const val KEY_ALIAS = "session"
    private lateinit var prefs: SharedPreferences

    @Volatile
    var token: String? = null
        private set

    fun init(context: Context) {
        prefs = context.getSharedPreferences("store", Context.MODE_PRIVATE)
        favoritesState.value = prefs.getString("favorites", null).orEmpty().split(",").filter { it.isNotEmpty() }
        excludedState.value = prefs.getStringSet("excluded", null).orEmpty().toSet()
        token = prefs.getString("token", null)?.let { runCatching { decrypt(it) }.getOrNull() }
    }

    /** Random id for this install. Without it the API responds with an empty followed list. */
    val deviceId: String by lazy {
        prefs.getString("device", null) ?: UUID.randomUUID().toString().replace("-", "")
            .also { id -> prefs.edit { putString("device", id) } }
    }

    fun saveToken(value: String?) {
        token = value
        // If encryption fails, the login lasts until the app restarts.
        val stored = value?.let { runCatching { encrypt(it) }.onFailure { e -> note("Encryption: $e") }.getOrNull() }
        prefs.edit { if (stored == null) remove("token") else putString("token", stored) }
    }

    /** What happens when the stream has been offline for [offlineMinutes] minutes. */
    var whenOffline: WhenOffline
        get() = WhenOffline.entries.getOrElse(prefs.getInt("offline", 0)) { WhenOffline.NEXT }
        set(v) = prefs.edit { putInt("offline", v.ordinal) }

    var offlineMinutes: Int
        get() = prefs.getInt("offline_min", 5)
        set(v) = prefs.edit { putInt("offline_min", v) }

    private val excludedState = MutableStateFlow(emptySet<String>())

    /** Channels (login) the app never switches to on its own, e.g. because they're loud. Can still be picked by hand. */
    val excluded: StateFlow<Set<String>> = excludedState

    fun toggleExcluded(login: String) {
        val now = excludedState.value
        if (login !in now) saveFavorites(favoritesState.value - login)
        excludedState.value = if (login in now) now - login else now + login
        prefs.edit { putStringSet("excluded", excludedState.value) }
    }

    private val favoritesState = MutableStateFlow(emptyList<String>())

    /** Channels (login) the app prefers to switch to, regardless of game. The first one goes first. */
    val favorites: StateFlow<List<String>> = favoritesState

    fun toggleFavorite(login: String) {
        val now = favoritesState.value
        if (login !in now && login in excludedState.value) toggleExcluded(login)
        saveFavorites(if (login in now) now - login else now + login)
    }

    /** Moves the channel one step up the priority list. */
    fun raiseFavorite(login: String) {
        val list = favoritesState.value.toMutableList()
        val i = list.indexOf(login)
        if (i < 1) return
        list.add(i - 1, list.removeAt(i))
        saveFavorites(list)
    }

    private fun saveFavorites(list: List<String>) {
        favoritesState.value = list
        prefs.edit { putString("favorites", list.joinToString(",")) }
    }

    /** Only play through headphones; otherwise wait for them instead of using the speaker. */
    var requireHeadphones: Boolean
        get() = prefs.getBoolean("require_headphones", true)
        set(v) = prefs.edit { putBoolean("require_headphones", v) }

    /** Fine-tuning in the app, 0..1, on top of the phone's volume. */
    var volume: Float
        get() = prefs.getFloat("volume", 1f)
        set(v) = prefs.edit { putFloat("volume", v) }

    /** Ongoing listening, so the service can resume if the system restarts the process. */
    data class Active(val channel: Channel, val timerEndsAt: Long?, val savedAt: Long)

    fun saveActive(channel: Channel?, timerEndsAt: Long?) = prefs.edit {
        if (channel == null) {
            remove("a_login")
        } else {
            putString("a_login", channel.login)
            putString("a_name", channel.name)
            putString("a_avatar", channel.avatar)
            putLong("a_timer", timerEndsAt ?: 0)
            putLong("a_saved", System.currentTimeMillis())
        }
    }

    fun loadActive(): Active? {
        val login = prefs.getString("a_login", null) ?: return null
        return Active(
            Channel(login, prefs.getString("a_name", null) ?: login, prefs.getString("a_avatar", null).orEmpty()),
            prefs.getLong("a_timer", 0).takeIf { it > 0 },
            prefs.getLong("a_saved", 0),
        )
    }

    /** The listening session to resume after a crash, if it's still relevant. */
    fun loadResumable(): Active? {
        val now = System.currentTimeMillis()
        return loadActive()?.takeIf { now - it.savedAt < 14 * 3_600_000L && (it.timerEndsAt ?: Long.MAX_VALUE) > now }
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(data: String): String {
        val raw = Base64.decode(data, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        return String(c.doFinal(raw, 12, raw.size - 12))
    }
}
