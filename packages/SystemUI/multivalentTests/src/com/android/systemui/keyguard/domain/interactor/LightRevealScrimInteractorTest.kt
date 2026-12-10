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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SmallTest
import com.android.systemui.SysuiTestCase
import com.android.systemui.coroutines.collectLastValue
import com.android.systemui.coroutines.collectValues
import com.android.systemui.display.data.repository.displayRepository
import com.android.systemui.keyguard.data.fakeLightRevealScrimRepository
import com.android.systemui.keyguard.data.repository.DEFAULT_REVEAL_DURATION
import com.android.systemui.keyguard.data.repository.MINMODE_REVEAL_DURATION
import com.android.systemui.keyguard.data.repository.DEFAULT_REVEAL_EFFECT
import com.android.systemui.keyguard.data.repository.FakeLightRevealScrimRepository
import com.android.systemui.keyguard.data.repository.FakeLightRevealScrimRepository.RevealAnimatorRequest
import com.android.systemui.keyguard.data.repository.fakeKeyguardRepository
import com.android.systemui.keyguard.data.repository.fakeKeyguardTransitionRepository
import com.android.systemui.keyguard.shared.model.DozeStateModel
import com.android.systemui.keyguard.shared.model.DozeTransitionModel
import com.android.systemui.keyguard.shared.model.KeyguardState
import com.android.systemui.keyguard.shared.model.TransitionState
import com.android.systemui.keyguard.shared.model.TransitionStep
import com.android.systemui.minmode.fakeMinModeManager
import com.android.systemui.kosmos.testScope
import com.android.systemui.power.data.repository.fakePowerRepository
import com.android.systemui.power.shared.model.ScreenPowerState
import com.android.systemui.power.shared.model.WakeSleepReason
import com.android.systemui.power.shared.model.WakefulnessState
import com.android.systemui.scene.data.repository.Transition
import com.android.systemui.scene.data.repository.setSceneTransition
import com.android.systemui.scene.shared.flag.SceneContainerFlag
import com.android.systemui.scene.shared.model.Scenes
import com.android.systemui.statusbar.LightRevealEffect
import com.android.systemui.statusbar.LightRevealScrim
import com.android.systemui.testKosmos
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito

@SmallTest
@RunWith(AndroidJUnit4::class)
class LightRevealScrimInteractorTest : SysuiTestCase() {
    val kosmos =
        testKosmos().apply {
            this.fakeLightRevealScrimRepository = Mockito.spy(FakeLightRevealScrimRepository())
        }

    private val fakeLightRevealScrimRepository = kosmos.fakeLightRevealScrimRepository

    private val fakeKeyguardTransitionRepository = kosmos.fakeKeyguardTransitionRepository

    private val fakePowerRepository = kosmos.fakePowerRepository

    private val fakeMinModeManager = kosmos.fakeMinModeManager

    private val underTest = kosmos.lightRevealScrimInteractor

    private val reveal1 =
        object : LightRevealEffect {
            override fun setRevealAmountOnScrim(amount: Float, scrim: LightRevealScrim) {}
        }

    private val reveal2 =
        object : LightRevealEffect {
            override fun setRevealAmountOnScrim(amount: Float, scrim: LightRevealScrim) {}
        }

    @Before
    fun setup() {
        fakeMinModeManager.setMinModeEnabled(false)
    }

    @Test
    fun lightRevealEffect_doesNotChangeDuringKeyguardTransition() =
        kosmos.testScope.runTest {
            val values by collectValues(underTest.lightRevealEffect)
            runCurrent()
            assertEquals(listOf(DEFAULT_REVEAL_EFFECT), values)

            fakeLightRevealScrimRepository.setRevealEffect(reveal1)
            runCurrent()
            // The reveal effect shouldn't emit anything until a keyguard transition starts.
            assertEquals(listOf(DEFAULT_REVEAL_EFFECT), values)

            // Once it starts, it should emit reveal1.
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(to = KeyguardState.AOD, transitionState = TransitionState.STARTED)
            )
            runCurrent()
            assertEquals(listOf(DEFAULT_REVEAL_EFFECT, reveal1), values)

            // Until the next transition starts, reveal2 should not be emitted.
            fakeLightRevealScrimRepository.setRevealEffect(reveal2)
            runCurrent()
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(
                    to = KeyguardState.LOCKSCREEN,
                    transitionState = TransitionState.RUNNING,
                )
            )
            runCurrent()
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(to = KeyguardState.AOD, transitionState = TransitionState.FINISHED)
            )
            runCurrent()
            assertEquals(listOf(DEFAULT_REVEAL_EFFECT, reveal1), values)
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(
                    to = KeyguardState.LOCKSCREEN,
                    transitionState = TransitionState.STARTED,
                )
            )
            runCurrent()
            assertEquals(listOf(DEFAULT_REVEAL_EFFECT, reveal1, reveal2), values)
        }

    @Test
    fun transitionToAod_folding_doesNotAnimateTheScrim() =
        kosmos.testScope.runTest {
            updateWakefulness(goToSleepReason = WakeSleepReason.FOLD)
            runCurrent()

            // Transition to AOD
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(to = KeyguardState.AOD, transitionState = TransitionState.STARTED)
            )
            runCurrent()

            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests.last())
                .isEqualTo(RevealAnimatorRequest(reveal = false, duration = 0))
        }

    @Test
    fun transitionToAod_powerButton_animatesTheScrim() =
        kosmos.testScope.runTest {
            updateWakefulness(goToSleepReason = WakeSleepReason.POWER_BUTTON)
            runCurrent()

            // Transition to AOD
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(to = KeyguardState.AOD, transitionState = TransitionState.STARTED)
            )
            runCurrent()

            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests.last())
                .isEqualTo(
                    RevealAnimatorRequest(reveal = false, duration = DEFAULT_REVEAL_DURATION)
                )
        }

    @Test
    fun transitionToAod_powerButton_minModeEnabled_animatesTheScrim() =
        kosmos.testScope.runTest {
            fakeMinModeManager.setMinModeEnabled(true)
            updateWakefulness(goToSleepReason = WakeSleepReason.POWER_BUTTON)
            runCurrent()

            // Transition to AOD
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(to = KeyguardState.AOD, transitionState = TransitionState.STARTED)
            )
            runCurrent()

            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests.last())
                .isEqualTo(
                    RevealAnimatorRequest(reveal = false, duration = MINMODE_REVEAL_DURATION)
                )
        }

    @Test
    fun powerButtonReveal_waitsForScreenOnWhenDisplayIsBlank() =
        kosmos.testScope.runTest {
            val coversLockscreen by collectLastValue(underTest.coversLockscreenContent)
            fakeLightRevealScrimRepository.waitForScreenOnBeforePowerButtonReveal = true
            runCurrent()
            fakeLightRevealScrimRepository.revealAnimatorRequests.clear()

            startPowerButtonWake(ScreenPowerState.SCREEN_OFF)
            runCurrent()
            assertThat(coversLockscreen).isTrue()
            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests).isEmpty()

            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_TURNING_ON)
            runCurrent()
            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests).isEmpty()

            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            runCurrent()
            assertThat(coversLockscreen).isFalse()
            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests)
                .containsExactly(
                    RevealAnimatorRequest(reveal = true, duration = DEFAULT_REVEAL_DURATION)
                )
        }

    @Test
    fun powerButtonReveal_coversLockscreenAcrossAnInterruptedSleepAnimation() =
        kosmos.testScope.runTest {
            val coversLockscreen by collectValues(underTest.coversLockscreenContent)
            fakeLightRevealScrimRepository.waitForScreenOnBeforePowerButtonReveal = true
            Mockito.doNothing()
                .`when`(fakeLightRevealScrimRepository)
                .startRevealAmountAnimator(reveal = true, duration = DEFAULT_REVEAL_DURATION)
            Mockito.doNothing()
                .`when`(fakeLightRevealScrimRepository)
                .startRevealAmountAnimator(reveal = false, duration = DEFAULT_REVEAL_DURATION)
            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            fakeLightRevealScrimRepository.setRevealAmount(1f)
            runCurrent()

            updateWakefulness(goToSleepReason = WakeSleepReason.POWER_BUTTON)
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(
                    from = KeyguardState.LOCKSCREEN,
                    to = KeyguardState.DOZING,
                    transitionState = TransitionState.STARTED,
                )
            )
            runCurrent()
            fakeLightRevealScrimRepository.setRevealAmount(0.3f)
            runCurrent()
            assertThat(coversLockscreen).containsExactly(false, true).inOrder()

            startPowerButtonWake(ScreenPowerState.SCREEN_ON)
            runCurrent()
            Mockito.verify(fakeLightRevealScrimRepository)
                .startRevealAmountAnimator(reveal = true, duration = DEFAULT_REVEAL_DURATION)

            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            fakeLightRevealScrimRepository.setRevealAmount(0.6f)
            runCurrent()
            assertThat(coversLockscreen).containsExactly(false, true).inOrder()

            fakeLightRevealScrimRepository.setRevealAmount(1f)
            runCurrent()
            assertThat(coversLockscreen).containsExactly(false, true, false).inOrder()
        }

    @Test
    fun powerButtonReveal_keepsBlackWhileTheDisplayOffIsInterrupted() =
        kosmos.testScope.runTest {
            val coversLockscreen by collectValues(underTest.coversLockscreenContent)
            val revealAmount by collectLastValue(underTest.revealAmount)
            fakeLightRevealScrimRepository.waitForScreenOnBeforePowerButtonReveal = true
            Mockito.doNothing()
                .`when`(fakeLightRevealScrimRepository)
                .startRevealAmountAnimator(reveal = false, duration = DEFAULT_REVEAL_DURATION)
            Mockito.doNothing()
                .`when`(fakeLightRevealScrimRepository)
                .startRevealAmountAnimator(reveal = true, duration = DEFAULT_REVEAL_DURATION)
            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            fakeLightRevealScrimRepository.setRevealAmount(1f)
            runCurrent()

            updateWakefulness(goToSleepReason = WakeSleepReason.POWER_BUTTON)
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(
                    from = KeyguardState.GONE,
                    to = KeyguardState.DOZING,
                    transitionState = TransitionState.STARTED,
                )
            )
            runCurrent()
            fakeLightRevealScrimRepository.setRevealAmount(0.2f)
            runCurrent()
            assertThat(revealAmount).isEqualTo(0.2f)

            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_TURNING_OFF)
            runCurrent()
            assertThat(revealAmount).isEqualTo(0f)
            assertThat(coversLockscreen).containsExactly(false, true).inOrder()

            // Policy reports an off state even when the physical display stays on.
            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_OFF)
            runCurrent()
            assertThat(coversLockscreen).containsExactly(false, true).inOrder()

            startPowerButtonWake(ScreenPowerState.SCREEN_TURNING_ON)
            runCurrent()
            Mockito.verify(fakeLightRevealScrimRepository, Mockito.never())
                .startRevealAmountAnimator(reveal = true, duration = DEFAULT_REVEAL_DURATION)
            assertThat(revealAmount).isEqualTo(0f)
            assertThat(coversLockscreen).containsExactly(false, true).inOrder()

            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            runCurrent()
            Mockito.verify(fakeLightRevealScrimRepository)
                .startRevealAmountAnimator(reveal = true, duration = DEFAULT_REVEAL_DURATION)
            fakeLightRevealScrimRepository.setRevealAmount(1f)
            runCurrent()
            assertThat(coversLockscreen).containsExactly(false, true, false).inOrder()
        }

    @Test
    fun powerButtonSleep_lowersTheScrimForAnAuthenticationPulse() =
        kosmos.testScope.runTest {
            val coversLockscreen by collectLastValue(underTest.coversLockscreenContent)
            fakeLightRevealScrimRepository.waitForScreenOnBeforePowerButtonReveal = true
            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            runCurrent()

            updateWakefulness(goToSleepReason = WakeSleepReason.POWER_BUTTON)
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(
                    from = KeyguardState.LOCKSCREEN,
                    to = KeyguardState.DOZING,
                    transitionState = TransitionState.STARTED,
                )
            )
            runCurrent()
            assertThat(coversLockscreen).isTrue()

            kosmos.fakeKeyguardRepository.setDozeTransitionModel(
                DozeTransitionModel(to = DozeStateModel.DOZE_PULSING_AUTH_UI)
            )
            runCurrent()
            assertThat(coversLockscreen).isFalse()
        }

    @Test
    fun powerButtonReveal_sleepCancelsPendingReveal() =
        kosmos.testScope.runTest {
            val coversLockscreen by collectLastValue(underTest.coversLockscreenContent)
            fakeLightRevealScrimRepository.waitForScreenOnBeforePowerButtonReveal = true
            runCurrent()
            fakeLightRevealScrimRepository.revealAnimatorRequests.clear()

            startPowerButtonWake(ScreenPowerState.SCREEN_TURNING_ON)
            runCurrent()
            assertThat(coversLockscreen).isTrue()
            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests).isEmpty()

            updateWakefulness(goToSleepReason = WakeSleepReason.POWER_BUTTON)
            fakeKeyguardTransitionRepository.sendTransitionStep(
                TransitionStep(
                    from = KeyguardState.LOCKSCREEN,
                    to = KeyguardState.DOZING,
                    transitionState = TransitionState.STARTED,
                )
            )
            runCurrent()
            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_ON)
            runCurrent()
            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests)
                .containsExactly(
                    RevealAnimatorRequest(reveal = false, duration = DEFAULT_REVEAL_DURATION)
                )
            assertThat(coversLockscreen).isTrue()

            fakePowerRepository.setScreenPowerState(ScreenPowerState.SCREEN_OFF)
            kosmos.displayRepository.setDefaultDisplayOff(true)
            runCurrent()
            assertThat(coversLockscreen).isFalse()
        }

    @Test
    fun powerButtonReveal_withoutDeviceConfigStartsImmediately() =
        kosmos.testScope.runTest {
            runCurrent()
            fakeLightRevealScrimRepository.revealAnimatorRequests.clear()

            startPowerButtonWake(ScreenPowerState.SCREEN_TURNING_ON)
            runCurrent()
            assertThat(fakeLightRevealScrimRepository.revealAnimatorRequests)
                .containsExactly(
                    RevealAnimatorRequest(reveal = true, duration = DEFAULT_REVEAL_DURATION)
                )
        }

    @Test
    fun maxAlpha_doesNotSupportAmbientMode() =
        kosmos.testScope.runTest {
            val maxAlpha by collectLastValue(underTest.maxAlpha)
            underTest.setWallpaperSupportsAmbientMode(false)

            assertThat(maxAlpha).isEqualTo(1f)
        }

    @Test
    fun maxAlpha_supportsAmbientModeWithDarkScrim() =
        kosmos.testScope.runTest {
            val maxAlpha by collectLastValue(underTest.maxAlpha)
            assertThat(maxAlpha).isEqualTo(1f)

            underTest.setWallpaperSupportsAmbientMode(true)
            fakeLightRevealScrimRepository.useDarkWallpaperScrim.value = true

            assertThat(maxAlpha).isEqualTo(0.64f)
        }

    @Test
    fun maxAlpha_supportsAmbientModeWithLightScrim() =
        kosmos.testScope.runTest {
            val maxAlpha by collectLastValue(underTest.maxAlpha)
            assertThat(maxAlpha).isEqualTo(1f)

            underTest.setWallpaperSupportsAmbientMode(true)
            fakeLightRevealScrimRepository.useDarkWallpaperScrim.value = false

            assertThat(maxAlpha).isEqualTo(0.4f)
        }

    @Test
    fun maxAlpha_supportsAmbientModeDuringTransitionIsOpaque() =
        kosmos.testScope.runTest {
            val maxAlpha by collectLastValue(underTest.maxAlpha)

            underTest.setWallpaperSupportsAmbientMode(true)
            fakeLightRevealScrimRepository.useDarkWallpaperScrim.value = true

            if (SceneContainerFlag.isEnabled) {
                kosmos.setSceneTransition(
                   Transition(
                       from= Scenes.Gone,
                       to=Scenes.Lockscreen,
                   )
                )
            }

            val from = if (SceneContainerFlag.isEnabled) {
                KeyguardState.UNDEFINED
            } else {
                KeyguardState.GONE
            }

            fakeKeyguardTransitionRepository.sendTransitionSteps(
                listOf(
                    TransitionStep(
                        from = from,
                        to = KeyguardState.AOD,
                        value = 0f,
                        transitionState = TransitionState.STARTED,
                    ),
                    TransitionStep(
                        from = from,
                        to = KeyguardState.AOD,
                        value = 0.4f,
                        transitionState = TransitionState.RUNNING,
                    ),
                ),
                kosmos.testScope,
            )

            assertThat(maxAlpha).isEqualTo(1f)
        }

    private suspend fun startPowerButtonWake(screenPowerState: ScreenPowerState) {
        fakePowerRepository.setScreenPowerState(screenPowerState)
        fakePowerRepository.updateWakefulness(
            rawState = WakefulnessState.STARTING_TO_WAKE,
            lastWakeReason = WakeSleepReason.POWER_BUTTON,
            lastSleepReason = WakeSleepReason.POWER_BUTTON,
            powerButtonLaunchGestureTriggered = false,
        )
        fakeKeyguardTransitionRepository.sendTransitionStep(
            TransitionStep(
                from = KeyguardState.DOZING,
                to = KeyguardState.LOCKSCREEN,
                transitionState = TransitionState.STARTED,
            )
        )
    }

    private fun updateWakefulness(goToSleepReason: WakeSleepReason) {
        fakePowerRepository.updateWakefulness(
            rawState = WakefulnessState.STARTING_TO_SLEEP,
            lastWakeReason = WakeSleepReason.POWER_BUTTON,
            lastSleepReason = goToSleepReason,
            powerButtonLaunchGestureTriggered = false,
        )
    }
}
