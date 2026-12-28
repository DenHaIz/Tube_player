package com.tube.player.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.fromHtml
import com.tube.ui.theme.TubeTheme

/** Нажатие на ссылку в описании и комментариях: таймкод — перемотка, YouTube — внутри плеера, остальное — браузер. */
val LocalOpenLink = staticCompositionLocalOf<(String) -> Unit> { {} }

/**
 * Текст YouTube со ссылками цвета акцента. Нажатие обрабатывает [LocalOpenLink]: по умолчанию Compose отдавал ссылку
 * системе — таймкод открывал браузер вместо перемотки, а без браузера приложение падало.
 */
@Composable
fun richText(text: String, html: Boolean): AnnotatedString {
    val accent = TubeTheme.colors.accent
    val open by rememberUpdatedState(LocalOpenLink.current)
    return remember(text, html, accent) {
        // Без разметки разбирать нечего — список прокручивается без лишней работы.
        if (!html || ('<' !in text && '&' !in text)) AnnotatedString(text)
        else AnnotatedString.fromHtml(text, TextLinkStyles(SpanStyle(color = accent))) { link -> (link as? LinkAnnotation.Url)?.let { open(it.url) } }
    }
}
