// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.common

/**
 * Masks PSN identities and secrets before they reach logcat (and so problem reports).
 * Account ids keep their last 4 digits, which is enough to tell player 1 from player 2 in a log.
 */
object LogRedact
{
	/** JSON string or number values under these keys are identities: last 4 kept. */
	private val ID_FIELD = Regex(
		"(\"(?:accountId|accountIds|account_id|user_id|userId|onlineId|online_id|psnAccountId|npId|np_id)\"\\s*:\\s*\"?)([^\",}\\[\\]]+)",
		RegexOption.IGNORE_CASE)

	/** JSON values under these keys are secrets: only the length is kept. Not "code": in JSON that is the server's
	 *  error code, which a problem report needs. */
	private val SECRET_FIELD = Regex(
		"(\"(?:access_token|accessToken|refresh_token|refreshToken|id_token|idToken|npsso|authCode|auth_code|token|ticket|duid|sessionId|session_id|jsessionid|sessionKey|handshakeKey|launchSlot)\"\\s*:\\s*\")([^\"]*)",
		RegexOption.IGNORE_CASE)

	/** Same secrets as URL query / form parameters (a form body starts with its first parameter). */
	private val SECRET_PARAM = Regex(
		"((?:^|[?&#])(?:access_token|refresh_token|id_token|npsso|code|token|duid|jsessionid)=)([^&\\s\"]+)",
		RegexOption.IGNORE_CASE)

	/** A sign-in header or cookie quoted in a message. */
	private val SECRET_HEADER = Regex("((?:bearer\\s+|jsessionid=|npsso=))([^\\s;,\"]+)", RegexOption.IGNORE_CASE)

	/** A bare 17-20 digit number anywhere else (URL paths, arrays) is almost certainly a PSN account id. */
	private val BARE_ID = Regex("(?<![0-9A-Za-z])[0-9]{17,20}(?![0-9A-Za-z])")

	fun id(value: String?): String = when
	{
		value.isNullOrEmpty() -> "?"
		value.length <= 4 -> "…"
		else -> "…" + value.takeLast(4)
	}

	fun text(s: String?): String
	{
		if (s.isNullOrEmpty()) return s ?: ""
		var out = SECRET_FIELD.replace(s) { m -> m.groupValues[1] + "<${m.groupValues[2].length} chars>" }
		out = SECRET_PARAM.replace(out) { m -> m.groupValues[1] + "<${m.groupValues[2].length} chars>" }
		out = SECRET_HEADER.replace(out) { m -> m.groupValues[1] + "<${m.groupValues[2].length} chars>" }
		out = ID_FIELD.replace(out) { m -> m.groupValues[1] + id(m.groupValues[2].trim()) }
		out = BARE_ID.replace(out) { m -> id(m.value) }
		return out
	}
}
