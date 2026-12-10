package com.tube.player.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Слабое устройство (мало памяти, до ~3 ГБ): без полупрозрачных слоёв во весь экран (они рисуются во внеэкранный буфер
 * каждый кадр), без проявления каждой карточки и перетекания картинок — движение остаётся, но дешёвое.
 */
val LocalLowEnd = staticCompositionLocalOf { false }

/** Проявление карточки списка; на слабом устройстве — без него (остаётся перестановка): 20 полупрозрачных слоёв разом. */
@androidx.compose.runtime.Composable
fun itemFadeIn(): FiniteAnimationSpec<Float>? = if (LocalLowEnd.current) null else Anim.fade()

@androidx.compose.runtime.Composable
fun itemFadeOut(): FiniteAnimationSpec<Float>? = if (LocalLowEnd.current) null else Anim.out()

/** Слабое устройство для [LocalLowEnd]: система считает его слабым, мало памяти приложению или всего до 3 ГБ. */
fun lowEnd(context: android.content.Context): Boolean {
    if (com.tube.player.player.lowMemory(context)) return true
    val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return false
    val info = android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
    return info.totalMem in 1 until (3L shl 30) + (256L shl 20)
}

/**
 * Анимации плеера в духе iOS: пружины без перелёта (как стандартная пружина UIKit/SwiftUI, отклик ~0,35 с)
 * и затухание по кривой ease (0.25, 0.1, 0.25, 1) — мягкий старт и долгое плавное торможение.
 */
object Anim {
    /** Кривая iOS по умолчанию (CSS «ease»). */
    val Ease = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)

    /** Перемещения: выезд страницы видео, мини-плеер, чипы. */
    fun <T> move(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 420f)

    /** Переход на экран поверх (поиск, канал) и обратно — чуть медленнее и мягче, как push в iOS. */
    fun <T> push(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 300f)

    /** Цвет, прозрачность, мелкие изменения. */
    fun <T> fade(): FiniteAnimationSpec<T> = tween(durationMillis = 220, easing = Ease)

    /** Исчезновение — чуть быстрее появления. */
    fun <T> out(): FiniteAnimationSpec<T> = tween(durationMillis = 160, easing = Ease)
}
