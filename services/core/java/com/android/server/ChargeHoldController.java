/*
 * Copyright (C) 2026 OpenUI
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

package com.android.server;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.AlarmManager;
import android.app.TaskStackListener;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.hardware.health.BatteryChargingPolicy;
import android.net.Uri;
import android.os.Handler;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.server.health.HealthServiceWrapper;

import java.io.PrintWriter;
import java.util.Calendar;

/** Feeds {@link ChargeHoldPolicy} and passes its decision to the health HAL. */
final class ChargeHoldController {
    private static final String TAG = "ChargeHold";

    private static final String CHARGE_LIMIT = "openui_charge_limit";
    private static final String CHARGE_BEFORE_ALARM = "openui_charge_before_alarm";
    private static final String BYPASS_GAMES = "openui_bypass_games";
    private static final String BYPASS_CAR = "openui_bypass_car";
    /** Turned on by the user, until the charger is unplugged. */
    private static final String BYPASS_NOW = "openui_bypass_now";

    /** From {@link ChargeHoldPolicy#ALARM_HOLD_LEVEL} to full. */
    private static final long LAST_CHARGE_MS = 90 * 60 * 1000;
    private static final long MAX_ALARM_WAIT_MS = 11 * 60 * 60 * 1000;
    private static final int NIGHT_START_HOUR = 21;
    private static final int NIGHT_END_HOUR = 9;
    /** A game that is only left for a moment does not change anything. */
    private static final long GAME_DELAY_MS = 4000;

    private final Context mContext;
    private final HealthServiceWrapper mHealth;
    private final ContentResolver mResolver;
    private final Handler mHandler = BackgroundThread.getHandler();
    private final ChargeHoldPolicy mPolicy = new ChargeHoldPolicy();
    private final Runnable mUpdate = this::update;
    private final AlarmManager.OnAlarmListener mLastChargeListener = () -> {
        mLastChargeMs = 0;
        update();
    };

    // Only used in the handler.
    private boolean mPlugged;
    private int mLevel = -1;
    private boolean mCar;
    /** When the last part of the charge is due to start, 0 if it is not scheduled. */
    private long mLastChargeMs;
    private int mReason = ChargeHoldPolicy.NONE;

    ChargeHoldController(Context context, HealthServiceWrapper health) {
        mContext = context;
        mHealth = health;
        mResolver = context.getContentResolver();
        mHandler.post(this::start);
    }

    void onBatteryChanged(boolean plugged, int level) {
        mHandler.post(() -> {
            if (plugged == mPlugged && level == mLevel) return;
            if (mPlugged && !plugged) Settings.Global.putInt(mResolver, BYPASS_NOW, 0);
            mPlugged = plugged;
            mLevel = level;
            update();
        });
    }

    void dump(PrintWriter pw) {
        pw.println("  Charge hold reason: " + mReason);
    }

    private void start() {
        Settings.Global.putInt(mResolver, BYPASS_NOW, 0);
        ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                update();
            }
        };
        for (String key : new String[] {
                CHARGE_LIMIT, CHARGE_BEFORE_ALARM, BYPASS_GAMES, BYPASS_CAR, BYPASS_NOW}) {
            mResolver.registerContentObserver(Settings.Global.getUriFor(key), false, observer);
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED);
        filter.addAction(Intent.ACTION_TIME_CHANGED);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_SWITCHED);
        mContext.registerReceiverAsUser(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                updateDelayed();
            }
        }, UserHandle.ALL, filter, null, mHandler);

        try {
            ActivityTaskManager.getService().registerTaskStackListener(new TaskStackListener() {
                @Override
                public void onTaskStackChanged() {
                    updateDelayed();
                }
            });
        } catch (RemoteException e) {
            // Same process.
        }

        UiModeManager uiMode = mContext.getSystemService(UiModeManager.class);
        uiMode.addOnProjectionStateChangedListener(UiModeManager.PROJECTION_TYPE_AUTOMOTIVE,
                mHandler::post, (type, packages) -> {
                    mCar = !packages.isEmpty();
                    update();
                });
        update();
    }

    private void updateDelayed() {
        if (!mPlugged) return;
        mHandler.removeCallbacks(mUpdate);
        mHandler.postDelayed(mUpdate, GAME_DELAY_MS);
    }

    private boolean isOn(String key) {
        return Settings.Global.getInt(mResolver, key, 0) != 0;
    }

    private void update() {
        if (mLevel < 0) return;
        final boolean bypass = mPlugged && (isOn(BYPASS_NOW) || (mCar && isOn(BYPASS_CAR))
                || (isOn(BYPASS_GAMES) && isGameInUse()));
        final int reason = mPolicy.update(mPlugged, mLevel,
                Settings.Global.getInt(mResolver, CHARGE_LIMIT, 100), bypass, isBeforeAlarm());
        if (reason != mReason) {
            Slog.i(TAG, "level " + mLevel + ", reason " + mReason + " -> " + reason);
            mReason = reason;
        }
        try {
            // Always sent: the HAL may have been restarted, and it ignores what it already has.
            mHealth.setChargingPolicy(reason == ChargeHoldPolicy.NONE
                    ? BatteryChargingPolicy.DEFAULT : BatteryChargingPolicy.LONG_LIFE);
        } catch (RemoteException e) {
            Slog.w(TAG, "Cannot set the charging policy", e);
        }
    }

    private boolean isGameInUse() {
        if (!mContext.getSystemService(PowerManager.class).isInteractive()) return false;
        try {
            ActivityTaskManager.RootTaskInfo task =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            ComponentName top = task != null ? task.topActivity : null;
            if (top == null) return false;
            ApplicationInfo app = mContext.getPackageManager().getApplicationInfoAsUser(
                    top.getPackageName(), 0, task.userId);
            return app.category == ApplicationInfo.CATEGORY_GAME
                    || (app.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
        } catch (RemoteException | PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean isBeforeAlarm() {
        AlarmManager alarms = mContext.getSystemService(AlarmManager.class);
        final long lastCharge = getLastChargeTime(alarms);
        if (lastCharge != mLastChargeMs) {
            if (mLastChargeMs != 0) alarms.cancel(mLastChargeListener);
            if (lastCharge != 0) {
                alarms.setExact(AlarmManager.RTC_WAKEUP, lastCharge, TAG, mLastChargeListener,
                        mHandler);
            }
            mLastChargeMs = lastCharge;
        }
        return lastCharge != 0;
    }

    private long getLastChargeTime(AlarmManager alarms) {
        if (!mPlugged || !isOn(CHARGE_BEFORE_ALARM)) return 0;
        AlarmManager.AlarmClockInfo next =
                alarms.getNextAlarmClock(ActivityManager.getCurrentUser());
        if (next == null) return 0;
        final long now = System.currentTimeMillis();
        final long lastCharge = next.getTriggerTime() - LAST_CHARGE_MS;
        final int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        if (now >= lastCharge || next.getTriggerTime() - now > MAX_ALARM_WAIT_MS
                || (hour < NIGHT_START_HOUR && hour >= NIGHT_END_HOUR)) {
            return 0;
        }
        return lastCharge;
    }
}
