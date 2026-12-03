package com.github.skobarpsk.holomusic.util;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * Таймер сна: через заданное время плавно приглушает звук и ставит
 * воспроизведение на паузу. Сам ничего не знает о плеере — сервис отдаёт
 * колбэк. Конец считается по elapsedRealtime (идёт и в глубоком сне), а
 * Handler лишь будит проверку: если он сработал с опозданием, таймер
 * просто завершится сразу.
 */
public class SleepTimer {

    public interface Callback {
        /** volume от 1.0 до 0.0 в последние секунды; 1.0 — после отмены, чтобы вернуть громкость. */
        void onFadeStep(float volume);

        /** Время вышло — поставить на паузу. */
        void onTimerFinished();
    }

    private static final long FADE_MS = 5000;
    private static final long FADE_STEP_MS = 250;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Callback callback; // не final: на него ссылается Runnable ниже, объявленный раньше конструктора
    private long endAtMs = 0; // 0 — таймер не запущен
    private boolean fading = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (endAtMs == 0) return;
            long remaining = endAtMs - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                endAtMs = 0;
                fading = false;
                callback.onTimerFinished();
            } else if (remaining <= FADE_MS) {
                fading = true;
                callback.onFadeStep(remaining / (float) FADE_MS);
                handler.postDelayed(this, Math.min(FADE_STEP_MS, remaining));
            } else {
                handler.postDelayed(this, remaining - FADE_MS);
            }
        }
    };

    public SleepTimer(Callback callback) {
        this.callback = callback;
    }

    public void start(int minutes) {
        cancel();
        endAtMs = SystemClock.elapsedRealtime() + minutes * 60000L;
        handler.post(tick);
    }

    public void cancel() {
        handler.removeCallbacks(tick);
        endAtMs = 0;
        if (fading) {
            fading = false;
            callback.onFadeStep(1f);
        }
    }

    /** Сколько осталось (мс); 0 — таймер не запущен. */
    public long getRemainingMs() {
        if (endAtMs == 0) return 0;
        return Math.max(0, endAtMs - SystemClock.elapsedRealtime());
    }
}
