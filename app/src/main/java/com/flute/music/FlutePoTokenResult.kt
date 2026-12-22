/*
 * PoToken/BotGuard module — adapted from an upstream Android
 * PoToken implementation distributed under GNU GPL version 3.0.
 * See THIRD_PARTY_NOTICES.md and THIRD_PARTY_GPL-3.0.txt in the
 * project root. Do not remove this notice or the license file.
 */
package com.flute.music

/** Player-request and streaming-data PoTokens for one visitor session. */
data class FlutePoTokenResult(
    val playerRequestPoToken: String,
    val streamingDataPoToken: String
)
