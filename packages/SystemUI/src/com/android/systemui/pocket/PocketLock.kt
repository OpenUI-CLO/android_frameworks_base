/*
 * Copyright (C) 2026 The OpenUI Project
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

package com.android.systemui.pocket

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.res.R
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.util.concurrency.DelayableExecutor
import com.android.systemui.util.sensors.ProximitySensor
import com.android.systemui.util.sensors.ThresholdSensor
import com.android.systemui.util.settings.SecureSettings
import javax.inject.Inject

/**
 * Covers the lock screen while the phone is in a pocket or a bag, so that nothing there reacts to
 * touches, and turns the screen off again. The pocket sensor and the palm detection of the touch
 * controller can each start it, and both have to be clear to end it.
 */
@SysUISingleton
class PocketLock
@Inject
constructor(
    private val context: Context,
    private val windowManager: WindowManager,
    private val sensorManager: SensorManager,
    private val powerManager: PowerManager,
    private val audioManager: AudioManager,
    private val pocketSensor: ProximitySensor,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val keyguardStateController: KeyguardStateController,
    private val secureSettings: SecureSettings,
    @Main private val executor: DelayableExecutor,
) : CoreStartable {

    private val palmSensor: Sensor? =
        sensorManager.getSensorList(Sensor.TYPE_ALL).firstOrNull { it.stringType == PALM_TYPE }

    private var listening = false
    private var covering = false
    private var wakeTime = 0L
    private var near = false
    private var palm = false
    private var bypassed = false
    private var overlay: View? = null
    private var cancelShow: Runnable? = null
    private var cancelSleep: Runnable? = null

    private val pocketListener =
        ThresholdSensor.Listener { event ->
            if (listening && near != event.below) {
                near = event.below
                if (covering) onSignalChanged("pocket")
            }
        }

    private val palmListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val covered = event.values[0] > 0f
                executor.execute {
                    if (covering && palm != covered) {
                        palm = covered
                        onSignalChanged("palm")
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
        }

    override fun start() {
        if (!pocketSensor.isLoaded) return
        pocketSensor.setTag(TAG)
        wakefulnessLifecycle.addObserver(
            object : WakefulnessLifecycle.Observer {
                override fun onStartedWakingUp() {
                    wakeTime = SystemClock.uptimeMillis()
                    bypassed = false
                    update()
                    // It was already in the pocket.
                    if (covering && near) onSignalChanged("wake up")
                }

                override fun onStartedGoingToSleep() = update()

                override fun onFinishedGoingToSleep() = update()
            }
        )
        keyguardStateController.addCallback(
            object : KeyguardStateController.Callback {
                override fun onKeyguardShowingChanged() = update()

                override fun onKeyguardGoingAwayChanged() = update()
            }
        )
    }

    private fun update() {
        val wakefulness = wakefulnessLifecycle.wakefulness
        val awake =
            wakefulness == WakefulnessLifecycle.WAKEFULNESS_WAKING ||
                wakefulness == WakefulnessLifecycle.WAKEFULNESS_AWAKE
        val locked =
            keyguardStateController.isShowing && !keyguardStateController.isKeyguardGoingAway
        // An app over the lock screen, such as a call or the camera, can be in use with a hand over
        // the sensor. If the cover is already there, it stays.
        val inUse = overlay == null && keyguardStateController.isOccluded
        // With the screen off too: a loose pocket takes a few seconds to recognize.
        val listen = locked && !inUse && !bypassed && (listening || isEnabled())
        if (listen != listening) {
            listening = listen
            if (listen) {
                pocketSensor.register(pocketListener)
            } else {
                pocketSensor.unregister(pocketListener)
                near = false
            }
        }
        val cover = listen && awake
        if (cover == covering) return
        covering = cover
        if (cover) {
            palmSensor?.let {
                sensorManager.registerListener(
                    palmListener,
                    it,
                    SensorManager.SENSOR_DELAY_NORMAL,
                )
            }
        } else {
            palmSensor?.let { sensorManager.unregisterListener(palmListener) }
            palm = false
            hide()
        }
    }

    private fun isEnabled() =
        secureSettings.getIntForUser(SETTING, 1, UserHandle.USER_CURRENT) != 0

    private fun onSignalChanged(source: String) {
        Log.i(TAG, "$source: near=$near palm=$palm")
        if (!near && !palm) {
            hide()
            return
        }
        if (overlay != null || cancelShow != null) return
        // Covered when the screen came on: it is in a pocket. Later it can be a hand passing by.
        val atWakeUp = SystemClock.uptimeMillis() - wakeTime < WAKE_WINDOW_MS
        if (atWakeUp && near) {
            show()
        } else {
            val hold = if (atWakeUp) PALM_HOLD_MS else HOLD_MS
            cancelShow = executor.executeDelayed({ show() }, hold)
        }
    }

    private fun show() {
        cancelShow = null
        if (!covering || overlay != null || audioManager.mode != AudioManager.MODE_NORMAL) return
        Log.i(TAG, "covering the lock screen")
        val view = PocketView(context)
        windowManager.addView(view, layoutParams())
        overlay = view
        scheduleSleep()
    }

    private fun hide() {
        cancelShow?.run()
        cancelShow = null
        cancelSleep?.run()
        cancelSleep = null
        overlay?.let { windowManager.removeViewImmediate(it) }
        overlay = null
    }

    private fun scheduleSleep() {
        cancelSleep?.run()
        cancelSleep =
            executor.executeDelayed(
                {
                    cancelSleep = null
                    if (audioManager.mode == AudioManager.MODE_NORMAL) {
                        powerManager.goToSleep(
                            SystemClock.uptimeMillis(),
                            PowerManager.GO_TO_SLEEP_REASON_TIMEOUT,
                            0,
                        )
                    } else {
                        hide()
                    }
                },
                SLEEP_MS,
            )
    }

    private fun layoutParams() =
        WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.OPAQUE,
            )
            .apply {
                title = TAG
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
                privateFlags =
                    privateFlags or
                        WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS or
                        WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY
            }

    private inner class PocketView(context: Context) : FrameLayout(context) {
        init {
            // Black, so that its own light does not reach the light sensor.
            setBackgroundColor(Color.BLACK)
            val density = resources.displayMetrics.density
            val pad = (32 * density).toInt()
            val column =
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(pad, pad, pad, pad)
                }
            val size = (48 * density).toInt()
            column.addView(
                ImageView(context).apply { setImageResource(R.drawable.openui_pocket) },
                LinearLayout.LayoutParams(size, size),
            )
            column.addView(text(R.string.openui_pocket_title, 20f, Color.WHITE, pad / 2))
            column.addView(text(R.string.openui_pocket_exit, 14f, Color.LTGRAY, pad / 4))
            addView(
                column,
                LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }

        private fun text(string: Int, sp: Float, color: Int, top: Int) =
            TextView(context).apply {
                setText(string)
                textSize = sp
                setTextColor(color)
                gravity = Gravity.CENTER
                setPadding(0, top, 0, 0)
            }

        override fun dispatchTouchEvent(event: MotionEvent) = true

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                if (event.action == KeyEvent.ACTION_UP) {
                    scheduleSleep()
                } else if (event.repeatCount == 0) {
                    cancelSleep?.run()
                    cancelSleep = null
                } else if (event.eventTime - event.downTime >= EXIT_HOLD_MS) {
                    Log.i(TAG, "left with the volume key")
                    bypassed = true
                    executor.execute { update() }
                }
            }
            return true
        }
    }

    private companion object {
        const val TAG = "PocketLock"
        const val SETTING = "openui_pocket_lock"
        const val PALM_TYPE = "com.xiaomi.sensor.palm"
        const val WAKE_WINDOW_MS = 1500L
        const val HOLD_MS = 1000L
        const val PALM_HOLD_MS = 300L
        const val SLEEP_MS = 3000L
        const val EXIT_HOLD_MS = 800L
    }
}
