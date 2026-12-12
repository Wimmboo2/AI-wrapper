package dev.wimmboo.omni.data.model

import kotlinx.serialization.json.Json

/**
 * Shared immutable [Json] serializer instances reused across networking,
 * local storage, and backup codecs so serializer caches aren't duplicated.
 */
object OmniJson {
    val Lenient: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    val Storage: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        isLenient = true
    }

    val SettingsStorage: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    val BackupExport: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    val BackupImport: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
}
