// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL

package com.metallic.chiaki.trophy

import com.metallic.chiaki.trophy.model.TrophyType
import com.pylux.stream.R

/** The trophy grade's name (the in-stream unlock popup's badge). */
fun trophyTypeLabelRes(type: TrophyType): Int = when (type)
{
	TrophyType.BRONZE -> R.string.trophy_filter_bronze
	TrophyType.SILVER -> R.string.trophy_filter_silver
	TrophyType.GOLD -> R.string.trophy_filter_gold
	TrophyType.PLATINUM -> R.string.trophy_filter_platinum
}
