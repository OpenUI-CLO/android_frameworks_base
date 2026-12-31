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

package com.android.systemui.doze;

import android.app.AlarmManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.UserHandle;
import android.util.Log;

import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.doze.dagger.BrightnessSensor;
import com.android.systemui.doze.dagger.DozeScope;
import com.android.systemui.util.AlarmTimeout;
import com.android.systemui.util.sensors.AsyncSensorManager;
import com.android.systemui.util.settings.SecureSettings;

import java.util.Optional;

import javax.inject.Inject;

/**
 * Hides the always-on display when nobody is going to look at it: after a while in the dark
 * without moving the phone, or soon after each tap if it is only shown on demand.
 */
@DozeScope
public class AodHider implements DozeMachine.Part, SensorEventListener {
    private static final String TAG = "AodHider";
    private static final String SETTING = "openui_aod_mode";
    static final int MODE_ALWAYS = 0;
    static final int MODE_AUTO = 1;
    static final int MODE_TAP = 2;

    private static final long DARK_TIMEOUT_MS = 5 * 60 * 1000;
    private static final long AFTER_LOCK_MS = 5 * 1000;
    private static final long AFTER_TAP_MS = 10 * 1000;
    /** Highest value of the brightness sensor that is a dark room. */
    private static final int DARK_BUCKET = 1;

    private final AsyncSensorManager mSensorManager;
    private final SecureSettings mSecureSettings;
    private final Handler mHandler;
    private final AlarmTimeout mTimeout;
    private final Sensor mLightSensor;
    private final Sensor mTiltSensor;

    private DozeMachine mMachine;
    private DozeMachine.State mState = DozeMachine.State.UNINITIALIZED;
    private boolean mListening;
    private boolean mDark;
    private boolean mNear;
    private boolean mHidden;

    @Inject
    public AodHider(@Main Handler handler, AlarmManager alarmManager,
            AsyncSensorManager sensorManager, @BrightnessSensor Optional<Sensor>[] lightSensors,
            SecureSettings secureSettings) {
        mHandler = handler;
        mSensorManager = sensorManager;
        mSecureSettings = secureSettings;
        mTimeout = new AlarmTimeout(alarmManager, this::hide, TAG, handler);
        mLightSensor = lightSensors.length > 0 ? lightSensors[0].orElse(null) : null;
        mTiltSensor = sensorManager.getDefaultSensor(Sensor.TYPE_TILT_DETECTOR, true);
    }

    @Override
    public void setDozeMachine(DozeMachine dozeMachine) {
        mMachine = dozeMachine;
    }

    @Override
    public void destroy() {
        stop();
    }

    @Override
    public void transitionTo(DozeMachine.State oldState, DozeMachine.State newState) {
        mState = newState;
        switch (newState) {
            case DOZE_AOD:
                mHidden = false;
                final int mode = getMode();
                if (mode == MODE_TAP) {
                    mTimeout.schedule(oldState == DozeMachine.State.DOZE_AOD_PAUSED
                            ? AFTER_TAP_MS : AFTER_LOCK_MS, AlarmTimeout.MODE_RESCHEDULE_IF_SCHEDULED);
                } else if (mode == MODE_AUTO) {
                    setListening(true);
                    updateDarkTimeout(false /* restart */);
                }
                break;
            case DOZE_AOD_PAUSED:
                mTimeout.cancel();
                // To come back, only if it was hidden here.
                if (!mHidden) setListening(false);
                break;
            case DOZE:
            case DOZE_SUSPEND_TRIGGERS:
            case FINISH:
                stop();
                break;
            default:
                mTimeout.cancel();
        }
    }

    private void stop() {
        mHidden = false;
        mTimeout.cancel();
        setListening(false);
    }

    /** Whether it has to stay hidden although the phone is out of the pocket. */
    boolean isHidden() {
        return mHidden;
    }

    void onProximity(boolean near) {
        mNear = near;
    }

    /** Shows it again after a tap. */
    void show() {
        if (mState == DozeMachine.State.DOZE_AOD_PAUSED && !mNear) {
            mMachine.requestState(DozeMachine.State.DOZE_AOD);
        }
    }

    private void hide() {
        if (mState != DozeMachine.State.DOZE_AOD) return;
        Log.i(TAG, "hiding, mode " + getMode());
        mHidden = true;
        mMachine.requestState(DozeMachine.State.DOZE_AOD_PAUSED);
    }

    private int getMode() {
        return mSecureSettings.getIntForUser(SETTING, MODE_AUTO, UserHandle.USER_CURRENT);
    }

    private void setListening(boolean listening) {
        if (mListening == listening || mLightSensor == null) return;
        mListening = listening;
        if (listening) {
            mDark = false;
            mSensorManager.registerListener(this, mLightSensor,
                    SensorManager.SENSOR_DELAY_NORMAL, mHandler);
            if (mTiltSensor != null) {
                mSensorManager.registerListener(this, mTiltSensor,
                        SensorManager.SENSOR_DELAY_NORMAL, mHandler);
            }
        } else {
            mSensorManager.unregisterListener(this);
        }
    }

    private void updateDarkTimeout(boolean restart) {
        if (mDark && mState == DozeMachine.State.DOZE_AOD) {
            mTimeout.schedule(DARK_TIMEOUT_MS, restart ? AlarmTimeout.MODE_RESCHEDULE_IF_SCHEDULED
                    : AlarmTimeout.MODE_IGNORE_IF_SCHEDULED);
        } else {
            mTimeout.cancel();
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!mListening) return;
        final boolean moved = event.sensor.getType() == Sensor.TYPE_TILT_DETECTOR;
        if (!moved) mDark = event.values[0] <= DARK_BUCKET;
        if (mHidden && (moved || !mDark)) {
            show();
        } else {
            updateDarkTimeout(moved);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
