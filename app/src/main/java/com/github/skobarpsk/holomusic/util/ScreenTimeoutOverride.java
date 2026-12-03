package com.github.skobarpsk.holomusic.util;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;

import com.github.skobarpsk.holomusic.SortPrefs;

/**
 * Временно сокращает системный тайм-аут экрана (Settings.System.SCREEN_OFF_TIMEOUT),
 * пока показан плеер на экране блокировки, и возвращает прежнее значение.
 *
 * Нужно право «Изменение системных настроек» (WRITE_SETTINGS): до Android 6
 * оно выдаётся при установке, с Android 6 (API 23) пользователь включает его
 * вручную. Так же делает и PlayerPro («Минимальный тайм-аут»).
 *
 * Чтобы настройка не «залипла» при падении или убийстве процесса, исходное
 * значение сначала сохраняется в SharedPreferences, а при следующем старте
 * приложения restoreIfLeftover() возвращает его.
 */
public final class ScreenTimeoutOverride {

    private ScreenTimeoutOverride() {
    }

    public static boolean canWrite(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(context);
    }

    /** Ставит тайм-аут в seconds секунд, если опция включена и есть право. */
    public static void apply(Context context, int seconds) {
        if (!SortPrefs.isLockscreenOverrideTimeout(context) || !canWrite(context)) return;
        try {
            ContentResolver cr = context.getContentResolver();
            // Если после прошлого запуска что-то осталось невосстановленным,
            // настоящее исходное значение — то, что сохранено, а не текущее.
            if (SortPrefs.getSavedScreenTimeout(context) < 0) {
                int current = Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, -1);
                if (current < 0) return;
                SortPrefs.setSavedScreenTimeout(context, current);
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, seconds * 1000);
        } catch (RuntimeException ignored) {
            // SecurityException на прошивках, которые запрещают запись, — просто не меняем.
        }
    }

    /** Возвращает сохранённое исходное значение (если мы его меняли). */
    public static void restore(Context context) {
        int saved = SortPrefs.getSavedScreenTimeout(context);
        if (saved < 0) return;
        try {
            if (canWrite(context)) {
                Settings.System.putInt(context.getContentResolver(),
                        Settings.System.SCREEN_OFF_TIMEOUT, saved);
            }
        } catch (RuntimeException ignored) {
        }
        SortPrefs.clearSavedScreenTimeout(context);
    }
}
