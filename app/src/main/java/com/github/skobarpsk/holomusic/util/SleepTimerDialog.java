package com.github.skobarpsk.holomusic.util;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.widget.Toast;

import com.github.skobarpsk.holomusic.PlayerService;
import com.github.skobarpsk.holomusic.R;

/** Диалог выбора времени для таймера сна — общий для главного экрана и «Сейчас играет». */
public final class SleepTimerDialog {

    private static final int[] MINUTES = {5, 15, 30, 45, 60, 90};

    private SleepTimerDialog() {
    }

    public static void show(final Activity activity, final PlayerService service) {
        long remainingMs = service.getSleepTimerRemainingMs();
        final boolean active = remainingMs > 0;

        int count = MINUTES.length + (active ? 1 : 0);
        String[] items = new String[count];
        for (int i = 0; i < MINUTES.length; i++) {
            items[i] = activity.getString(R.string.sleep_timer_minutes, MINUTES[i]);
        }
        if (active) items[count - 1] = activity.getString(R.string.sleep_timer_cancel);

        // Остаток округляем вверх: «0 мин» при ещё идущем таймере выглядело бы как ошибка.
        int leftMin = (int) ((remainingMs + 59999) / 60000);
        String title = active
                ? activity.getString(R.string.sleep_timer_remaining, leftMin)
                : activity.getString(R.string.sleep_timer);

        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which < MINUTES.length) {
                            service.startSleepTimer(MINUTES[which]);
                            Toast.makeText(activity,
                                    activity.getString(R.string.sleep_timer_started, MINUTES[which]),
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            service.cancelSleepTimer();
                            Toast.makeText(activity, R.string.sleep_timer_cancelled,
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }
}
