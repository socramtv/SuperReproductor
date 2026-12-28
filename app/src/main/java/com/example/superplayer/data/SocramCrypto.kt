package com.example.superplayer.data

import com.example.superplayer.BuildConfig
import org.json.JSONObject
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Enlaces cifrados "socramtv://v1/…" (AES-256-GCM: IV de 12 bytes + texto cifrado + etiqueta).
 * La clave llega al compilar desde el secreto SOCRAM_KEY de GitHub: NO se escribe en el repositorio.
 */
object SocramCrypto {

    private val TOKEN = Regex("socramtv://v1/([A-Za-z0-9_-]+)")

    /**
     * Sustituye en el texto de una lista cada enlace cifrado por el original. Los que no se puedan
     * descifrar (sin clave, clave distinta o dañados) se quedan como están.
     * [json]: escapa el resultado para que siga siendo válido dentro de una cadena JSON.
     */
    fun reveal(text: String, json: Boolean): String {
        if (BuildConfig.SOCRAM_KEY.isEmpty() || !text.contains("socramtv://v1/")) return text
        return TOKEN.replace(text) { m ->
            val plain = decrypt(m.groupValues[1])
            when {
                plain == null -> m.value
                json -> JSONObject.quote(plain).removeSurrounding("\"")
                else -> plain
            }
        }
    }

    /** Descifra un único «socramtv://v1/…» (o el token a secas). null si no hay clave o no se puede descifrar. */
    fun open(text: String): String? {
        if (BuildConfig.SOCRAM_KEY.isEmpty()) return null
        val t = text.trim()
        if (t.isEmpty()) return null
        val token = TOKEN.find(t)?.groupValues?.get(1) ?: t
        return decrypt(token)
    }

    private fun decrypt(token: String): String? = try {
        val decoder = Base64.getUrlDecoder()
        val data = decoder.decode(token)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(decoder.decode(BuildConfig.SOCRAM_KEY), "AES"),
            GCMParameterSpec(128, data, 0, 12)
        )
        String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}
