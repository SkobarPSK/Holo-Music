package com.github.skobarpsk.holomusic.util;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.BatteryManager;

import java.util.Locale;

/** Данные для панельки на экране блокировки: заряд, температура батареи, ОЗУ. */
public final class DeviceStats {

    private DeviceStats() {
    }

    public static final class Battery {
        public int percent;
        public float tempC;
        public boolean hasTemp;
        public boolean charging;
    }

    /** Разбирает intent ACTION_BATTERY_CHANGED; null, если данных нет. */
    public static Battery readBattery(Intent intent) {
        if (intent == null) return null;
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level < 0 || scale <= 0) return null;
        Battery b = new Battery();
        b.percent = Math.round(level * 100f / scale);
        int temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        b.hasTemp = temp != Integer.MIN_VALUE;
        b.tempC = temp / 10f; // система отдаёт десятые доли градуса
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        b.charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL
                || intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        return b;
    }

    /** «3.1 / 5.8 GB» — занято / всего. */
    public static String ramText(Context context) {
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return "—";
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        double gb = 1024d * 1024d * 1024d;
        return String.format(context.getResources().getConfiguration().locale, "%.1f / %.1f GB",
                (mi.totalMem - mi.availMem) / gb, mi.totalMem / gb);
    }
}
