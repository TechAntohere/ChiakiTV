package com.metallic.chiaki.cloudpadui.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.LocalTextStyle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import com.pylux.stream.R

/** Noto Sans variable font (the mockup's typeface, stand-in for Sony SST). */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private fun noto(weight: Int) = Font(
    R.font.noto_sans,
    weight = FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight))
)

val NotoSans = FontFamily(noto(300), noto(400), noto(500), noto(700), noto(800))

/** A true 600 (the family above has none, so its W600 draws the 700): Debug "Widget text" Semibold. */
val NotoSansSemibold = FontFamily(noto(600))

/** Inter variable font (OFL, licence in assets/licenses/Inter-OFL.txt) — used for section headers. */
@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private fun inter(weight: Int) = Font(
    R.font.inter,
    weight = FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight))
)

val Inter = FontFamily(inter(400), inter(500), inter(600), inter(700))

/** Between Medium and Semibold: the phone's line over its games. */
val InterTitle = FontFamily(inter(530))

/** PlayStation App design tokens (Tablet ramp), from the CloudPad mockup. */
object Palette {
    val Page = Color(0xFF0A0B0C)
    val Bg = Color(0xFF121314)
    val Card = Color(0xFF1F2024)
    val CardBg = Color(0xFF121314)
    val Line = Color(0xFF2C2D33)
    val Text = Color(0xFFFFFFFF)
    val Text2 = Color(0xFFB2B2B2)
    val Muted = Color(0xFF8A8F99)
    val Link = Color(0xFF249CFF)
    /** PS Plus yellow */
    val Plus = Color(0xFFFCC71D)
    /** a controller on a cable or charging */
    val Charging = Color(0xFF4D8DFF)
    val Green = Color(0xFF0DD474)   // c15
    val Red = Color(0xFFFF143F)
    val Orange = Color(0xFFD63D00)
    val RestAmber = Color(0xFFFF8A2A)
    /** controller-focus highlight ramp */
    val SelHigh = Color(0xFF9B7F5E)
    val Glass = Color(0x8C121314)   // rgba(18,19,20,.55)
}

@OptIn(ExperimentalTvMaterial3Api::class)
private val CloudTypography = Typography(
    displayMedium = TextStyle(fontFamily = NotoSans, fontSize = 40.sp, fontWeight = FontWeight.W800, letterSpacing = 0.sp),
    headlineMedium = TextStyle(fontFamily = NotoSans, fontSize = 26.sp, fontWeight = FontWeight.W700),
    titleLarge = TextStyle(fontFamily = NotoSans, fontSize = 20.sp, fontWeight = FontWeight.W500),
    titleMedium = TextStyle(fontFamily = NotoSans, fontSize = 16.sp, fontWeight = FontWeight.W500),
    bodyMedium = TextStyle(fontFamily = NotoSans, fontSize = 14.sp, fontWeight = FontWeight.W400),
    bodySmall = TextStyle(fontFamily = NotoSans, fontSize = 12.sp, fontWeight = FontWeight.W400, color = Palette.Text2),
    labelMedium = TextStyle(fontFamily = NotoSans, fontSize = 13.sp, fontWeight = FontWeight.W500)
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun CloudPadTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Palette.Page,
            surface = Palette.CardBg,
            primary = Palette.Text,
            onPrimary = Color.Black,
            onBackground = Palette.Text,
            onSurface = Palette.Text
        ),
        typography = CloudTypography
    ) {
        // make every Text default to Noto Sans, even raw Text() with only fontSize set
        CompositionLocalProvider(
            LocalTextStyle provides LocalTextStyle.current.merge(TextStyle(fontFamily = NotoSans)),
            content = content
        )
    }
}
