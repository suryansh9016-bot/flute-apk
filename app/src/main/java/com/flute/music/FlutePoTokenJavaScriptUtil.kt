/*
 * PoToken/BotGuard module — adapted from an upstream Android
 * PoToken implementation distributed under GNU GPL version 3.0.
 * See THIRD_PARTY_NOTICES.md and THIRD_PARTY_GPL-3.0.txt in the
 * project root. Do not remove this notice or the license file.
 */
package com.flute.music

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

internal fun parseFluteChallengeData(raw: String): String {
    val outer = JSONArray(raw)
    val challenge = if (outer.length() > 1 && outer.opt(1) is String) {
        val decoded = descrambleFlute(outer.getString(1))
        JSONArray(decoded)
    } else outer.getJSONArray(1)

    val safe = firstStringOrNull(challenge.optJSONArray(1))
    val trusted = firstStringOrNull(challenge.optJSONArray(2))
    val js = JSONObject()
    if (safe != null) js.put("privateDoNotAccessOrElseSafeScriptWrappedValue", safe)
    else js.put("privateDoNotAccessOrElseSafeScriptWrappedValue", JSONObject.NULL)
    if (trusted != null) js.put("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", trusted)
    else js.put("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", JSONObject.NULL)

    return JSONObject().apply {
        put("messageId", challenge.getString(0))
        put("interpreterJavascript", js)
        put("interpreterHash", challenge.getString(3))
        put("program", challenge.getString(4))
        put("globalName", challenge.getString(5))
        put("clientExperimentsStateBlob", challenge.getString(7))
    }.toString()
}

internal fun parseFluteIntegrityToken(raw: String): Pair<String, Long> {
    val arr = JSONArray(raw)
    return base64FluteToU8(arr.getString(0)) to arr.getLong(1)
}

internal fun fluteStringToU8(value: String): String =
    "new Uint8Array([" + value.toByteArray(Charsets.UTF_8).joinToString(",") { (it.toInt() and 255).toString() } + "])"

internal fun fluteU8ToBase64(value: String): String {
    val bytes = if (value.isBlank()) ByteArray(0) else value.split(',').map { it.trim().toInt().toByte() }.toByteArray()
    return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}

private fun firstStringOrNull(array: JSONArray?): String? {
    if (array == null) return null
    for (i in 0 until array.length()) if (array.opt(i) is String) return array.getString(i)
    return null
}

private fun descrambleFlute(value: String): String {
    val bytes = decodeFluteBase64(value)
    return ByteArray(bytes.size) { i -> (bytes[i].toInt() + 97).toByte() }.toString(Charsets.UTF_8)
}

private fun base64FluteToU8(value: String): String {
    val bytes = decodeFluteBase64(value)
    return "new Uint8Array([" + bytes.joinToString(",") { (it.toInt() and 255).toString() } + "])"
}

private fun decodeFluteBase64(value: String): ByteArray {
    val normalized = value.replace('-', '+').replace('_', '/').replace('.', '=')
    return Base64.decode(normalized, Base64.DEFAULT)
}
