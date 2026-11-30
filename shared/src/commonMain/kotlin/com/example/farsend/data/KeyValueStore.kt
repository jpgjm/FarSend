package com.example.farsend.data

/**
 * Settings storage. Backed by SharedPreferences (Android),
 * <FarSend folder>\data\settings.json (desktop), NSUserDefaults (iOS).
 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

/**
 * Decodes the value saved under [key] with [decode]. If it can't be decoded, the raw text is kept under
 * `<key>.corrupt`, an ERROR is logged and null is returned, so the caller starts empty.
 * Without the backup the caller's next save would overwrite the only copy of the user's data
 * (secret key = device ID, paired devices, history) and nothing would tell why it was gone.
 */
internal inline fun <T> KeyValueStore.decodeOrBackup(key: String, tag: String, decode: (String) -> T): T? {
    val raw = getString(key) ?: return null
    return try {
        decode(raw)
    } catch (e: Exception) {
        com.example.farsend.log.FsLog.e(tag, "\"$key\" is unreadable; kept as \"$key$CORRUPT_SUFFIX\", starting empty: ${e.message ?: e}")
        putString(key + CORRUPT_SUFFIX, raw)
        null
    }
}

/** Suffix of the key that keeps an unreadable value ([decodeOrBackup]). */
const val CORRUPT_SUFFIX = ".corrupt"
