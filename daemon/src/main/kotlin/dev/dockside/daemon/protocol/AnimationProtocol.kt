package dev.dockside.daemon.protocol

import dev.dockside.daemon.rpc.EMPTY
import dev.dockside.daemon.rpc.Event
import dev.dockside.daemon.rpc.Method
import kotlinx.serialization.Serializable

/**
 * Reanimated's clock on the device: [speed] (1 is normal, 0.25 four times slower; kept while paused, to resume at),
 * [paused], the [frames] it drew, and [error] when the app could not take it ("This app does not use Reanimated.").
 */
@Serializable
data class AnimationClock(val speed: Double, val paused: Boolean, val frames: Long, val error: String? = null)

/**
 * What answers touches: a Gesture Handler detector ([gestureHandler]) or a React Native touchable. [frame] is the
 * view, [hit] the area grown by hitSlop, both as fractions of the app's root view; the sizes are in points.
 */
@Serializable
data class TouchAreaItem(
    val id: Int,
    val frame: Rect,
    val hit: Rect,
    val kind: String,
    val gestureHandler: Boolean,
    val enabled: Boolean,
    val name: String,
    val width: Double,
    val height: Double,
    val hitWidth: Double,
    val hitHeight: Double,
)

/** The touch areas listed and drawn while [shown]; [minimum] is the platform's smallest comfortable target (44 or 48 points). */
@Serializable
data class TouchAreas(val shown: Boolean, val areas: List<TouchAreaItem>, val minimum: Double)

/** The Animations tab's state: the clock, Android's native animations slowed with it, and the touch areas. */
@Serializable
data class AnimationState(val clock: AnimationClock, val slowNative: Boolean, val touchAreas: TouchAreas)

@Serializable
data class AnimationSpeed(val speed: Double)

@Serializable
data class AnimationPaused(val paused: Boolean)

@Serializable
data class AnimationStep(val frames: Int)

@Serializable
data class AnimationSlowNative(val on: Boolean)

@Serializable
data class TouchAreasShown(val on: Boolean)

/** A touch area of the last list; null [id] clears the outline. */
@Serializable
data class TouchAreaTarget(val id: Int? = null)

/** Whether the code was opened; [message] says why not. */
@Serializable
data class TouchAreaOpened(val opened: Boolean, val message: String? = null)

object AnimationProtocol {
    val state = Method("animation.state", EMPTY, AnimationState.serializer())
    val setSpeed = Method("animation.setSpeed", AnimationSpeed.serializer(), AnimationClock.serializer())
    val setPaused = Method("animation.setPaused", AnimationPaused.serializer(), AnimationClock.serializer())

    /** Moves the animations on by [AnimationStep.frames] frames of 1/60 s, pausing them first. */
    val step = Method("animation.step", AnimationStep.serializer(), AnimationClock.serializer())

    /** Full speed, running, and Android's animation scale back to 1. */
    val reset = Method("animation.reset", EMPTY, AnimationClock.serializer())

    /** Also slow Android's own animations (screen transitions, native-driven Animated) through the animation scale. */
    val setSlowNative = Method("animation.setSlowNative", AnimationSlowNative.serializer(), EMPTY)

    /** Lists and draws the touch areas (read from the app every 700 ms while shown). */
    val setTouchAreasShown = Method("touchAreas.setShown", TouchAreasShown.serializer(), EMPTY)

    /** Outlines a touch area's hit area on the device, as the inspector's outline. */
    val selectTouchArea = Method("touchAreas.select", TouchAreaTarget.serializer(), EMPTY)

    /** Opens the code that creates the touch area. */
    val openTouchArea = Method("touchAreas.open", TouchAreaTarget.serializer(), TouchAreaOpened.serializer())

    val all = listOf(state, setSpeed, setPaused, step, reset, setSlowNative, setTouchAreasShown, selectTouchArea, openTouchArea)

    /** The clock changed (a button, or the speed put back after a reload). */
    val clock = Event("animation/clock", AnimationClock.serializer())

    /** The touch areas were shown, hidden or read again. */
    val touchAreas = Event("touchAreas/list", TouchAreas.serializer())

    val events = listOf(clock, touchAreas)
}
