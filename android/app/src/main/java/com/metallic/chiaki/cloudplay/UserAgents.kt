package com.metallic.chiaki.cloudplay

/** Every HTTP user agent the app sends, in one place. (The push connection's is in lib/src/remote/holepunch.c.) */
object UserAgents
{
	/** PSN REST calls */
	const val PSN_API = "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) playstation-now/0.0.0 Chrome/83.0.4103.104 Electron/9.0.4 Safari/537.36 gkApollo"

	/** PSN sign-in */
	const val PSN_AUTH = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

	/** PlayStation Store pages */
	const val STORE_SCRAPE = "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) " +
		"playstation-now/0.0.0 Chrome/83.0.4103.104 Electron/9.0.4 Safari/537.36 gkApollo"

	/** Cloud allocation (the PS5 identity). Part of the identity that gets the pad speaker lanes: don't change it
	 *  casually. From local.properties (cloudAgentPs5) at build time, never stored in the repo; without it, PSN_API */
	val CLOUD_PS5: String = com.pylux.stream.BuildConfig.CLOUD_AGENT_PS5.ifBlank { PSN_API }

	/** A physical PS4's agent (the Debug PS4-identity experiment for PS Now). From local.properties (cloudAgentPs4) */
	val CLOUD_PS4: String = com.pylux.stream.BuildConfig.CLOUD_AGENT_PS4.ifBlank { PSN_API }
}
