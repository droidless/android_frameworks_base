/*
 * Copyright (C) 2007-2008 The Android Open Source Project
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

import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Slog;

import com.android.internal.R;

/** Enforces the product's continuous-keyguard-lock reboot timeout. */
public final class DroidlessAutoRebootService extends SystemService {
    private static final String TAG = "DroidlessAutoReboot";
    private static final String ALARM_TAG = "droidless_auto_reboot";
    // Avoid immediately rebooting on malformed or accidentally tiny values.
    private static final long MIN_TIMEOUT_MS = 60_000L;
    private static final long MAX_TIMEOUT_MS = 7 * 24 * 60 * 60 * 1000L;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private KeyguardManager mKeyguard;
    private AlarmManager mAlarmManager;
    private AlarmManager.OnAlarmListener mAlarm;
    private long mLockedSince = -1;

    public DroidlessAutoRebootService(Context context) {
        super(context);
    }

    @Override
    public void onStart() {}

    @Override
    public void onBootPhase(int phase) {
        if (phase != PHASE_BOOT_COMPLETED) return;
        final Context context = getContext();
        mAlarmManager = context.getSystemService(AlarmManager.class);
        mKeyguard = context.getSystemService(KeyguardManager.class);
        mKeyguard.addKeyguardLockedStateListener(mHandler::post, locked -> {
            // Reset even if a new lock event overtook this unlock in WindowManager.
            if (!locked) mLockedSince = -1;
            updateAlarm();
        });
        context.getContentResolver().registerContentObserver(Settings.Global.getUriFor(
                Settings.Global.DROIDLESS_AUTO_REBOOT_TIMEOUT_MS), false,
                new ContentObserver(mHandler) {
                    @Override
                    public void onChange(boolean selfChange) {
                        updateAlarm();
                    }
                });
        updateAlarm();
    }

    private long getTimeout() {
        final long timeout = Settings.Global.getLong(getContext().getContentResolver(),
                Settings.Global.DROIDLESS_AUTO_REBOOT_TIMEOUT_MS,
                getContext().getResources().getInteger(R.integer.config_droidless_auto_reboot_timeout_ms));
        return timeout <= 0 ? 0 : Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeout));
    }

    private void updateAlarm() {
        if (mAlarm != null) {
            mAlarmManager.cancel(mAlarm);
            mAlarm = null;
            Slog.i(TAG, "Cancelled");
        }
        if (!mKeyguard.isKeyguardLocked()) {
            mLockedSince = -1;
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        if (mLockedSince < 0) mLockedSince = now;
        final long timeout = getTimeout();
        if (timeout == 0) return;
        // Elapsed realtime is non-wakeup here and immune to wall-clock jumps.
        final long deadline = mLockedSince + timeout;
        mAlarm = new AlarmManager.OnAlarmListener() {
            @Override
            public void onAlarm() {
                if (mAlarm != this) return;
                mAlarm = null;
                if (mKeyguard.isKeyguardLocked() && getTimeout() == timeout
                        && SystemClock.elapsedRealtime() >= deadline) {
                    Slog.i(TAG, "Lock timeout reached");
                    getContext().getSystemService(PowerManager.class).reboot("droidless-lock-timeout");
                } else {
                    updateAlarm();
                }
            }
        };
        mAlarmManager.setExact(AlarmManager.ELAPSED_REALTIME, Math.max(now, deadline),
                ALARM_TAG, mAlarm, mHandler);
        Slog.i(TAG, "Armed timeoutMs=" + timeout + " deadlineElapsed=" + deadline);
    }
}
