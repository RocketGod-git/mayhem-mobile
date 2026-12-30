@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.rocketgod.mayhem.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable

/**
 * Bottom sheets settle with Material's "spatial" spring, and a spring carries the finger's fling speed into the
 * settle: a flick on a sheet threw it past its resting place and back, so a swipe down nudged it or bounced it
 * instead of closing it. A timed ease ignores the fling speed, so a sheet goes where it is headed and stops.
 * Fades and other effects keep Material's standard motion.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private object SteadyMotion : MotionScheme {
    private val std = MotionScheme.standard()
    override fun <T> defaultSpatialSpec(): FiniteAnimationSpec<T> = tween(280, easing = FastOutSlowInEasing)
    override fun <T> fastSpatialSpec(): FiniteAnimationSpec<T> = tween(180, easing = FastOutSlowInEasing)
    override fun <T> slowSpatialSpec(): FiniteAnimationSpec<T> = tween(380, easing = FastOutSlowInEasing)
    override fun <T> defaultEffectsSpec(): FiniteAnimationSpec<T> = std.defaultEffectsSpec()
    override fun <T> fastEffectsSpec(): FiniteAnimationSpec<T> = std.fastEffectsSpec()
    override fun <T> slowEffectsSpec(): FiniteAnimationSpec<T> = std.slowEffectsSpec()
}

/** Wraps the whole app: same colors, shapes and type as before, only the sheet settle motion changes. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SteadySheetMotion(content: @Composable () -> Unit) {
    MaterialExpressiveTheme(
        colorScheme = MaterialTheme.colorScheme, motionScheme = SteadyMotion,
        shapes = MaterialTheme.shapes, typography = MaterialTheme.typography, content = content
    )
}
