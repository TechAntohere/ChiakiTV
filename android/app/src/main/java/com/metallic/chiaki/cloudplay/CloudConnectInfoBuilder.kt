// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.cloudplay

import com.metallic.chiaki.cloudplay.api.PsCloudOwnership
import com.metallic.chiaki.cloudplay.model.CloudGame
import com.metallic.chiaki.cloudplay.model.CloudStreamSession
import com.metallic.chiaki.common.Preferences
import com.metallic.chiaki.lib.Codec
import com.metallic.chiaki.lib.ConnectInfo
import com.metallic.chiaki.lib.ConnectVideoProfile

/**
 * Builds the [ConnectInfo] for a cloud (PSNow Catalog / PSCloud Library) stream from an
 * allocated [CloudStreamSession].
 */
object CloudConnectInfoBuilder
{
	/** Session id of a [pending] info: marks it a cloud stream (ConnectInfo.sessionType) before the server is known. */
	const val PENDING_SESSION_ID = "pending"

	/** The video a cloud stream asks for: the user's settings and the service type only, so [pending] and [build]
	 *  always agree (the stream screen sets its video surface up from the pending one). */
	fun videoProfile(serviceType: String, preferences: Preferences): ConnectVideoProfile
	{
		// PS5 cloud allocations advertise codec id 3 on Takion packets, while the
		// actual codec is selected by the Gaikai profile.  With the Prospero identity
		// the returned resolution ladder carries Annex-B HEVC VPS/SPS/PPS headers
		// (NAL types 32/33/34; first bytes 0x40/0x42/0x44).  Keep PS Now on AVC, but
		// configure the PS Cloud receiver and Android MediaCodec for that HEVC stream.
		val requestedResolution = if(serviceType == "pscloud")
			preferences.getCloudResolutionPscloud()
		else
			preferences.getCloudResolutionPsnow()
		val resolutionValue = preferences.cloudResolutionCap(requestedResolution)

		// HDR only at 1440p / 4K, as in the Gaikai request (PSGaikaiStreaming): 1080p comes back H.264 SDR
		val codec = when {
			serviceType != "pscloud" -> Codec.CODEC_H264
			preferences.cloudHdr && resolutionValue >= 1440 -> Codec.CODEC_H265_HDR
			else -> Codec.CODEC_H265
		}

		val requestedBitrate = if(serviceType == "pscloud")
			preferences.getCloudBitratePscloud()
		else
			preferences.getCloudBitratePsnow()
		val cloudBitrate = if(preferences.isTvDevice()) requestedBitrate.coerceAtMost(50_000) else requestedBitrate

		val (width, height) = when(resolutionValue)
		{
			1080 -> 1920 to 1080
			1440 -> 2560 to 1440
			2160 -> 3840 to 2160
			else -> 1280 to 720
		}

		return ConnectVideoProfile(
			width = width,
			height = height,
			maxFPS = 60,
			bitrate = cloudBitrate,
			codec = codec
		)
	}

	/** Cloud launch as one screen: the stream screen opens on this straight away and allocates the server itself.
	 *  Everything it reads before the session starts (video, service, platform, game) is final here; the server
	 *  fields come with [build], which replaces this before the session is first started. */
	fun pending(game: CloudGame, preferences: Preferences): ConnectInfo
	{
		val serviceType = PsCloudOwnership.streamServiceType(game)
		val platform = PsCloudOwnership.streamPlatform(game)
		return ConnectInfo(
			// as in build()
			ps5 = platform == "ps5" || (serviceType == "psnow" && platform == "ps4"),
			host = "",
			registKey = ByteArray(0x10),
			morning = ByteArray(0x10),
			videoProfile = videoProfile(serviceType, preferences),
			adaptiveFramePacingEnabled = !preferences.isTvDevice() && preferences.adaptiveFramePacingEnabled,
			serviceType = serviceType,
			cloudGamePlatform = platform,
			cloudSessionId = PENDING_SESSION_ID,
			cloudGameIdentifier = PsCloudOwnership.streamIdentifier(game),
			cloudGameName = game.name,
			cloudOwnedEntitlementId = game.entitlementId,
			cloudGameProductId = game.productId
		)
	}

	fun build(session: CloudStreamSession, preferences: Preferences, gameIdentifier: String, gameProductId: String? = null): ConnectInfo
	{
		val videoProfile = videoProfile(session.serviceType, preferences)

		return ConnectInfo(
			// A PS4 cloud title still runs on Kratos, but the physical client profile
			// is PS5/Prospero with DualSense; Kratos v14 uses secp256k1.
			ps5 = session.platform == "ps5" ||
				(session.serviceType == "psnow" && session.platform == "ps4"),
			host = session.serverIp, // Cloud mode: just the IP address (port is in cloudPort)
			registKey = ByteArray(0x10), // Empty for cloud (not used)
			morning = ByteArray(0x10), // Empty for cloud (not used)
			videoProfile = videoProfile,
			// Direct TV surfaces already use the display compositor's pacing. The
			// adaptive native grid adds 80-100 ms of queued headroom on Amlogic.
			adaptiveFramePacingEnabled = !preferences.isTvDevice() && preferences.adaptiveFramePacingEnabled,
			serviceType = session.serviceType,
			cloudGamePlatform = session.platform,
			cloudLaunchSpec = session.launchSpec,
			cloudHandshakeKey = session.handshakeKey,
			cloudSessionId = session.sessionId,
			cloudPort = session.serverPort,
			cloudPsnWrapperType = session.psnWrapperType,
			cloudMtuIn = session.mtuIn,
			cloudMtuOut = session.mtuOut,
			cloudRttUs = session.rttMs.toLong() * 1000L, // Convert ms to microseconds
			cloudGameIdentifier = gameIdentifier,
			cloudGameName = session.gameName,
			cloudOwnedEntitlementId = session.entitlementId,
			cloudGameProductId = gameProductId
		)
	}
}
