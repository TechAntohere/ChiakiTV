// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay

import java.util.Locale

object CloudLocale {
	/** The PlayStation Store regions offered in Settings > Cloud > Region: locale tag to label. */
	val STORE_LOCALES = listOf(
		"en-US" to "English",
		"en-GB" to "English (UK)",
		"de-DE" to "Deutsch",
		"fr-FR" to "Français",
		"fi-FI" to "Suomi",
		"it-IT" to "Italiano",
		"es-ES" to "Español",
		"nl-NL" to "Nederlands",
		"pt-BR" to "Português (BR)",
		"ja-JP" to "日本語",
		"ko-KR" to "한국어"
	)

	private val AMERICAS = setOf(
		"US", "CA", "MX", "BR", "AR", "CL", "CO", "PE", "EC", "BO",
		"PY", "UY", "CR", "GT", "HN", "NI", "PA", "SV", "DO"
	)

	/** Stores that only answer in their own language: DE/en is a 404 (or an empty list), DE/de works. Everywhere else
	 *  English does. Checked against Sony's public catalog, Dec 2026. */
	private val STORE_LANGUAGES = mapOf(
		"DE" to "de", "AT" to "de", "CH" to "de", "FR" to "fr", "LU" to "fr", "ES" to "es", "IT" to "it",
		"NL" to "nl", "BE" to "nl", "PT" to "pt", "UA" to "uk", "RU" to "ru", "JP" to "ja", "KR" to "ko",
		"EC" to "es", "BO" to "es", "PY" to "es", "UY" to "es", "CR" to "es", "GT" to "es", "HN" to "es",
		"NI" to "es", "PA" to "es", "SV" to "es"
	)

	/** Country and language of the account's own store, as the PS5 asks for it (its account's country, never the device's). */
	fun homeStore(country: String): Pair<String, String> =
		country.uppercase().let { it to (STORE_LANGUAGES[it] ?: "en") }

	/** The PS Now (PS4 / PS3) store of an account in [country]: the Americas use the US store, everyone else GB. */
	fun psNowStoreCountry(country: String?): String = if(country?.uppercase() in AMERICAS) "US" else "GB"

	/** The store locale for an account / device in [country]: en-US in the Americas, en-GB everywhere else. Most
	 *  countries have no store of their own (ro-RO etc. answer 404, so no PS5 cloud games were listed). Japan and Korea
	 *  have PS5 cloud lists of their own (three quarters of Japan's games aren't in the GB one). */
	fun storeLocaleFor(country: String?): String = when(country?.uppercase())
	{
		"JP" -> "ja-JP"
		"KR" -> "ko-KR"
		else -> if(psNowStoreCountry(country) == "US") "en-US" else "en-GB"
	}

	fun parseStorePath(stored: String): Pair<String, String> {
		val trimmed = stored.trim()

		if (trimmed.isEmpty()) {
			return "US" to "en"
		}

		val locale = Locale.forLanguageTag(trimmed)

		val language = locale.language
			.lowercase()
			.takeIf { it.isNotEmpty() }
			?: trimmed.substringBefore("-").lowercase().takeIf { it.isNotEmpty() }
			?: "en"

		val country = locale.country
			.uppercase()
			.takeIf { it.isNotEmpty() }
			?: trimmed.substringAfter("-", "US").uppercase().takeIf { it.length == 2 }
			?: "US"

		return country to language
	}

	fun fromSession(language: String?, country: String?): String? {
		val lang = language?.trim()?.lowercase().orEmpty()
		val cty = country?.trim()?.uppercase().orEmpty()

		if (lang.isEmpty() || cty.isEmpty()) return null

		return "$lang-$cty"
	}

	fun gaikaiLanguageForLocale(locale: String): String {
		val parsed = Locale.forLanguageTag(locale.trim())

		val language = parsed.language
			.lowercase()
			.takeIf { it.isNotEmpty() }
			?: locale.substringBefore("-").lowercase().takeIf { it.isNotEmpty() }
			?: "en"

		return language
	}
}
