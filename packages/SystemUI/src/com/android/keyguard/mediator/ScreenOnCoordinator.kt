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

package com.android.keyguard.mediator

import android.annotation.BinderThread
import android.os.Handler
import android.os.Trace
import android.util.Log
import android.view.ViewTreeObserver
import com.android.internal.policy.IKeyguardService.SCREEN_TURNING_ON_REASON_INTERRUPTED_SCREEN_OFF
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.domain.interactor.LightRevealScrimInteractor
import com.android.systemui.shade.display.EnsureWallpaperDrawnOnDisplaySwitch
import com.android.systemui.shade.display.PendingDisplayChangeController
import com.android.systemui.statusbar.LightRevealScrim
import com.android.systemui.unfold.SysUIUnfoldComponent
import com.android.systemui.util.concurrency.PendingTasksContainer
import com.android.systemui.util.kotlin.getOrNull
import dagger.Lazy
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * Coordinates screen on/turning on animations for the KeyguardViewMediator. Specifically for screen
 * on events, this will invoke the onDrawn Runnable after all tasks have completed. This should
 * route back to the [com.android.systemui.keyguard.KeyguardService], which informs the
 * system_server that keyguard has drawn.
 */
@SysUISingleton
class ScreenOnCoordinator
@Inject
constructor(
    unfoldComponent: Optional<SysUIUnfoldComponent>,
    @Main private val mainHandler: Handler,
    private val pendingDisplayChangeController: PendingDisplayChangeController,
    private val lightRevealScrim: Lazy<LightRevealScrim>,
    private val lightRevealScrimInteractor: Lazy<LightRevealScrimInteractor>,
) {

    private val foldAodAnimationController =
        unfoldComponent.map(SysUIUnfoldComponent::getFoldAodAnimationController).getOrNull()
    private val fullScreenLightRevealAnimations =
        unfoldComponent.map(SysUIUnfoldComponent::getFullScreenLightRevealAnimations).getOrNull()
    private val screenOnGeneration = AtomicInteger()

    /**
     * When turning on, registers tasks that may need to run before invoking [onDrawn]. This is
     * called on a binder thread from [com.android.systemui.keyguard.KeyguardService].
     */
    @BinderThread
    fun onScreenTurningOn(reason: Int, onDrawn: Runnable) {
        Trace.beginSection("ScreenOnCoordinator#onScreenTurningOn")

        val generation = screenOnGeneration.incrementAndGet()
        val pendingTasks = PendingTasksContainer()

        if (reason == SCREEN_TURNING_ON_REASON_INTERRUPTED_SCREEN_OFF) {
            val task = pendingTasks.registerTask("black-reveal-frame")
            mainHandler.post {
                if (screenOnGeneration.get() == generation) {
                    waitForBlackRevealFrame(task::run)
                } else {
                    task.run()
                }
            }
        }

        foldAodAnimationController?.onScreenTurningOn(pendingTasks.registerTask("fold-to-aod"))
        fullScreenLightRevealAnimations?.forEach {
            it.onScreenTurningOn(pendingTasks.registerTask(it::class.java.simpleName))
        }

        if (EnsureWallpaperDrawnOnDisplaySwitch.isEnabled) {
            pendingDisplayChangeController.onScreenTurningOn(reason,
                pendingTasks.registerTask("pending-display-change-controller"));
        }

        pendingTasks.onTasksComplete {
            // called by whatever thread completes the last task registered.
            if (screenOnGeneration.get() == generation) onDrawn.run()
        }
        Trace.endSection()
    }

    private fun waitForBlackRevealFrame(onReady: () -> Unit) {
        val scrim = lightRevealScrim.get()
        val observer = scrim.viewTreeObserver
        if (!scrim.isAttachedToWindow || !observer.isAlive) {
            onReady()
            return
        }

        val waiter =
            object : ViewTreeObserver.OnPreDrawListener, Runnable {
                private var finished = false

                override fun onPreDraw(): Boolean {
                    if (scrim.isShown && scrim.isScrimOpaque && scrim.translationZ > 0f) {
                        observer.removeOnPreDrawListener(this)
                        if (scrim.isHardwareAccelerated) {
                            observer.registerFrameCommitCallback(this)
                        } else {
                            mainHandler.post(this)
                        }
                    }
                    return true
                }

                override fun run() {
                    if (finished) return
                    finished = true
                    mainHandler.removeCallbacksAndMessages(this)
                    if (observer.isAlive) {
                        observer.removeOnPreDrawListener(this)
                        observer.unregisterFrameCommitCallback(this)
                    }
                    onReady()
                }
            }

        // The window can become hidden or detach before it draws.
        mainHandler.postDelayed(
            {
                Log.w(TAG, "Timed out waiting for the black reveal frame")
                waiter.run()
            },
            waiter,
            BLACK_FRAME_TIMEOUT_MILLIS,
        )
        observer.addOnPreDrawListener(waiter)
        lightRevealScrimInteractor.get().prepareBlackFrameForScreenOn()
        scrim.invalidate()
    }

    /**
     * Called when screen is fully turned on and screen on blocker is removed. This is called on a
     * binder thread from [com.android.systemui.keyguard.KeyguardService].
     */
    @BinderThread
    fun onScreenTurnedOn() {
        foldAodAnimationController?.onScreenTurnedOn()
    }

    @BinderThread
    fun onScreenTurnedOff() {
        screenOnGeneration.incrementAndGet()
    }

    private companion object {
        const val TAG = "ScreenOnCoordinator"
        const val BLACK_FRAME_TIMEOUT_MILLIS = 200L
    }
}
