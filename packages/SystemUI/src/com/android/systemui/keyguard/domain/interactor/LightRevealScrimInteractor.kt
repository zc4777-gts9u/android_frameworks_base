/*
 * Copyright (C) 2022 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.systemui.keyguard.domain.interactor

import androidx.annotation.MainThread
import com.android.app.tracing.coroutines.launchTraced as launch
import com.android.keyguard.logging.ScrimLogger
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.display.data.repository.DisplayRepository
import com.android.systemui.keyguard.data.repository.DEFAULT_REVEAL_DURATION
import com.android.systemui.keyguard.data.repository.MINMODE_REVEAL_DURATION
import com.android.systemui.keyguard.data.repository.KeyguardRepository
import com.android.systemui.keyguard.data.repository.LightRevealScrimRepository
import com.android.systemui.keyguard.shared.model.Edge
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.shared.model.isPulsing
import com.android.systemui.minmode.MinModeManager
import com.android.systemui.power.domain.interactor.PowerInteractor
import com.android.systemui.power.shared.model.ScreenPowerState
import com.android.systemui.power.shared.model.WakeSleepReason
import com.android.systemui.scene.shared.model.Scenes
import com.android.systemui.statusbar.LightRevealEffect
import com.android.systemui.util.kotlin.BooleanFlowOperators.anyOf
import com.android.systemui.util.kotlin.sample
import dagger.Lazy
import java.util.Optional
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@SysUISingleton
class LightRevealScrimInteractor
@Inject
constructor(
    private val transitionInteractor: KeyguardTransitionInteractor,
    private val repository: LightRevealScrimRepository,
    @Application private val scope: CoroutineScope,
    private val scrimLogger: ScrimLogger,
    private val powerInteractor: Lazy<PowerInteractor>,
    @Background backgroundDispatcher: CoroutineDispatcher,
    minModeManagerOptional: Optional<MinModeManager>,
    displayRepository: DisplayRepository,
    keyguardRepository: KeyguardRepository,
) {
    private enum class LockscreenCover {
        NONE,
        WHILE_DIMMING,
        UNTIL_REVEALED,
    }

    private val minModeManager = minModeManagerOptional.orElse(null)
    private val powerButtonLockscreenCover = MutableStateFlow(LockscreenCover.NONE)

    // Observe display state across wakes so a new sleep does not reuse the last OFF value.
    private val canLowerSleepScrim =
        combine(displayRepository.defaultDisplayOff, keyguardRepository.dozeTransitionModel) {
                displayOff, doze ->
                displayOff || doze.to.isPulsing()
            }
            .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        listenForStartedKeyguardTransitionStep()
    }

    private fun listenForStartedKeyguardTransitionStep() {
        scope.launch {
            transitionInteractor.startedKeyguardTransitionStep.collectLatest {
                scrimLogger.d(TAG, "listenForStartedKeyguardTransitionStep", it)
                val animationDuration =
                    if (it.to == KeyguardState.AOD && isLastSleepDueToFold) {
                        // Do not animate the scrim when folding as we want to cover the screen
                        // with the scrim immediately while displays are switching.
                        // This is needed to play the fold to AOD animation which starts with
                        // fully black screen (see FoldAodAnimationController)
                        0L
                    } else if (minModeManager?.isMinModeEnabled() == true) {
                        MINMODE_REVEAL_DURATION
                    } else {
                        DEFAULT_REVEAL_DURATION
                    }

                val reveal = willBeRevealedInState(it.to)
                val power = powerInteractor.get()
                val reason = WakeSleepReason.POWER_BUTTON
                val screenState = power.screenPowerState.value
                val wakefulness = power.detailedWakefulness.value
                val synchronizeLockscreen = repository.waitForScreenOnBeforePowerButtonReveal
                val isPowerButtonReveal =
                    reveal && synchronizeLockscreen && wakefulness.isAwakeFrom(reason)
                val interruptedScreenOff =
                    powerButtonLockscreenCover.value == LockscreenCover.WHILE_DIMMING
                val waitForScreenOn =
                    isPowerButtonReveal &&
                        (!screenIsShowingContent(screenState) ||
                            (interruptedScreenOff &&
                                screenState == ScreenPowerState.SCREEN_TURNING_OFF))

                // Cover the foreground as soon as the lockscreen starts dimming, so a wake
                // that reverses the animation keeps it under the same scrim.
                val cover =
                    when {
                        isPowerButtonReveal &&
                            (screenState != ScreenPowerState.SCREEN_ON ||
                                !willBeRevealedInState(it.from)) -> LockscreenCover.UNTIL_REVEALED
                        synchronizeLockscreen &&
                            wakefulness.isAsleepFrom(reason) &&
                            willBeRevealedInState(it.from) &&
                            (it.to == KeyguardState.DOZING || it.to == KeyguardState.OFF) ->
                            LockscreenCover.WHILE_DIMMING
                        else -> LockscreenCover.NONE
                    }
                powerButtonLockscreenCover.value = cover

                if (waitForScreenOn) {
                    // The display can have reached black before the SystemUI fade ends.
                    if (interruptedScreenOff) {
                        repository.finishHiding()
                    }
                    // Wait while the physical display powers on.
                    power.screenPowerState.first { it == ScreenPowerState.SCREEN_ON }
                    if (!power.detailedWakefulness.value.isAwakeFrom(reason)) {
                        powerButtonLockscreenCover.value = LockscreenCover.NONE
                        return@collectLatest
                    }
                }

                repository.startRevealAmountAnimator(reveal, duration = animationDuration)
                if (cover == LockscreenCover.WHILE_DIMMING) {
                    // Finish the fade when the display goes dark or an actual doze pulse starts.
                    combine(power.screenPowerState, canLowerSleepScrim) { state, canLower ->
                            state != ScreenPowerState.SCREEN_ON || canLower
                        }
                        .first { it }
                    repository.finishHiding()

                    // Policy can report SCREEN_OFF even when a wake interrupts the power-off.
                    // Keep the foreground covered until the display turns off or doze shows a pulse.
                    canLowerSleepScrim.first { it }
                    powerButtonLockscreenCover.value = LockscreenCover.NONE
                }
            }
        }
    }

    @MainThread
    fun prepareBlackFrameForScreenOn() {
        powerButtonLockscreenCover.value = LockscreenCover.UNTIL_REVEALED
        repository.startRevealAmountAnimator(reveal = false, duration = 0L)
        repository.finishHiding()
    }

    private val isLastSleepDueToFold: Boolean
        get() =
            powerInteractor.get().detailedWakefulness.value.lastSleepReason == WakeSleepReason.FOLD

    /**
     * Whenever a keyguard transition starts, sample the latest reveal effect from the repository
     * and use that for the starting transition.
     *
     * We can't simply use the nextRevealEffect since the effect may change midway through a
     * transition, but we don't want to change effects part way through. For example, if we're using
     * a CircleReveal to animate a biometric unlock, but the biometric unlock mode changes to NONE
     * from WAKE_AND_UNLOCK before the unlock animation ends, we don't want to end up switching to a
     * LiftReveal.
     */
    val lightRevealEffect: Flow<LightRevealEffect> =
        transitionInteractor.startedKeyguardTransitionStep.sample(repository.revealEffect)

    /** Limit the max alpha for the scrim to allow for some transparency */
    val maxAlpha: Flow<Float> =
        repository.wallpaperSupportsAmbientMode
            .flatMapLatest { wallpaperSupportsAmbientMode ->
                if (!wallpaperSupportsAmbientMode) {
                    flowOf(1f)
                } else {
                    anyOf(
                            transitionInteractor.isInTransition(
                                edge = Edge.create(Scenes.Gone, KeyguardState.AOD),
                                edgeWithoutSceneContainer =
                                    Edge.create(KeyguardState.GONE, KeyguardState.AOD),
                            ),
                            transitionInteractor.isInTransition(
                                Edge.create(KeyguardState.OCCLUDED, KeyguardState.AOD)
                            ),
                        )
                        .flatMapLatest { isInTransition ->
                            // During transitions like GONE->AOD, surfaces like the launcher may be
                            // visible until WM is told to hide them, which occurs at the end of the
                            // animation. Use an opaque scrim until this transition is complete.
                            if (isInTransition) {
                                flowOf(1f)
                            } else {
                                repository.useDarkWallpaperScrim.map { useDarkScrim ->
                                    if (useDarkScrim) 0.64f else 0.4f
                                }
                            }
                        }
                }
            }
            .flowOn(backgroundDispatcher)

    val revealAmount =
        repository.revealAmount
            .filter {
                // Keep the end states when the display is blank and intermediate frames are dropped.
                screenIsShowingContent() || it == 1f || it == 0f
            }
            .stateIn(scope, SharingStarted.Eagerly, 1f)

    /** The wallpaper and lockscreen foreground should be revealed in the same frame. */
    val coversLockscreenContent: Flow<Boolean> =
        combine(powerButtonLockscreenCover, revealAmount) { cover, amount ->
                when (cover) {
                    LockscreenCover.NONE -> false
                    LockscreenCover.WHILE_DIMMING,
                    LockscreenCover.UNTIL_REVEALED -> amount < 1f
                }
            }
            .distinctUntilChanged()

    private fun screenIsShowingContent(
        state: ScreenPowerState = powerInteractor.get().screenPowerState.value
    ) = state != ScreenPowerState.SCREEN_OFF && state != ScreenPowerState.SCREEN_TURNING_ON

    val isAnimating: Boolean
        get() = repository.isAnimating

    /** If the wallpaper supports ambient mode, allow partial transparency */
    fun setWallpaperSupportsAmbientMode(supportsAmbientMode: Boolean) {
        repository.wallpaperSupportsAmbientMode.value = supportsAmbientMode
    }

    /**
     * Whether the light reveal scrim will be fully revealed (revealAmount = 1.0f) in the given
     * state after the transition is complete. If false, scrim will be fully hidden.
     */
    private fun willBeRevealedInState(state: KeyguardState): Boolean {
        return when (state) {
            KeyguardState.OFF -> false
            KeyguardState.DOZING -> false
            KeyguardState.AOD -> false
            KeyguardState.DREAMING -> true
            KeyguardState.GLANCEABLE_HUB -> true
            KeyguardState.ALTERNATE_BOUNCER -> true
            KeyguardState.PRIMARY_BOUNCER -> true
            KeyguardState.LOCKSCREEN -> true
            KeyguardState.GONE -> true
            KeyguardState.OCCLUDED -> true
            KeyguardState.UNDEFINED -> true
        }
    }

    companion object {
        val TAG = LightRevealScrimInteractor::class.simpleName!!
    }
}
