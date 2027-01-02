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

/**
 * Decides when the phone runs from the charger without charging the battery. It knows nothing of
 * the rest of the system, see {@link ChargeHoldController}.
 */
final class ChargeHoldPolicy {
    static final int NONE = 0;
    /** The battery has reached the limit of the user. */
    static final int LIMIT = 1;
    /** A game or the car is in use, or the user has asked for it. */
    static final int BYPASS = 2;
    /** Waiting to finish the charge just before the alarm. */
    static final int ALARM = 3;

    static final int ALARM_HOLD_LEVEL = 80;
    private static final int LIMIT_HYSTERESIS = 3;
    private static final int BYPASS_MIN_LEVEL = 20;
    private static final int BYPASS_KEEP_LEVEL = 15;
    /** With a charger that cannot feed the phone, the battery drops this much before charging. */
    private static final int WEAK_CHARGER_DROP = 3;

    private boolean mLimitHeld;
    private boolean mBypassHeld;
    private int mBypassLevel;
    private boolean mWeakCharger;

    /**
     * @param limit level at which charging stops, 100 for none
     * @param bypass whether something that wants the bypass is in use
     * @param beforeAlarm whether it is too early to finish the charge of the night
     */
    int update(boolean plugged, int level, int limit, boolean bypass, boolean beforeAlarm) {
        if (!plugged) {
            mLimitHeld = false;
            mBypassHeld = false;
            mWeakCharger = false;
            return NONE;
        }
        mLimitHeld = limit < 100 && level > (mLimitHeld ? limit - LIMIT_HYSTERESIS : limit - 1);
        updateBypass(level, bypass);
        if (mBypassHeld) return BYPASS;
        if (mLimitHeld) return LIMIT;
        return beforeAlarm && level >= ALARM_HOLD_LEVEL ? ALARM : NONE;
    }

    private void updateBypass(int level, boolean bypass) {
        if (!bypass) {
            mBypassHeld = false;
            mWeakCharger = false;
            return;
        }
        if (mBypassHeld) {
            mBypassLevel = Math.max(mBypassLevel, level);
            mWeakCharger = level <= mBypassLevel - WEAK_CHARGER_DROP;
            mBypassHeld = !mWeakCharger && level >= BYPASS_KEEP_LEVEL;
        } else if (!mWeakCharger && level >= BYPASS_MIN_LEVEL) {
            mBypassHeld = true;
            mBypassLevel = level;
        }
    }
}
