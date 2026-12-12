package app.tuyacontrol.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Тема ntfy, в которую читалка на даче публикует показания счётчика.
 * Это такой же секрет, как пароль, поэтому храним в зашифрованных настройках.
 */
class NtfyStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = openPrefs()

    var dataTopic: String
        get() = prefs.getString(KEY_DATA_TOPIC, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_DATA_TOPIC, value.trim()).apply()

    private fun openPrefs(): SharedPreferences = try {
        create()
    } catch (e: Exception) {
        // Бывает после переустановки: ключ шифрования в Keystore не совпадает с файлом.
        AppLog.e("Хранилище темы ntfy повреждено, создаю заново", e)
        appContext.deleteSharedPreferences(FILE_NAME)
        create()
    }

    private fun create(): SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appContext,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private companion object {
        const val FILE_NAME = "ntfy_secure"
        const val KEY_DATA_TOPIC = "data_topic"
    }
}
