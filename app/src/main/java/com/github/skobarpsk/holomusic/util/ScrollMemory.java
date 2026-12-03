package com.github.skobarpsk.holomusic.util;

import android.view.View;
import android.widget.ListView;

import java.util.HashMap;
import java.util.Map;

/**
 * Запоминает позицию прокрутки списка на время жизни процесса. Нужна для
 * случая, когда Activity со списком пересоздаётся (поворот экрана на
 * «Сейчас играет» и возврат, система уничтожила Activity в фоне), — тогда
 * фрагмент создаётся заново и без этого список вернулся бы в начало.
 *
 * Порядок работы фрагмента: onPause() → save(); onCreateView() → take()
 * (забирает и стирает запись); после загрузки данных → apply(); onResume()
 * → discard() (если фрагмент никто не пересоздавал, запись не нужна).
 */
public final class ScrollMemory {

    private static final Map<String, int[]> POSITIONS = new HashMap<>();

    private ScrollMemory() {
    }

    public static void save(String key, ListView list) {
        if (list == null || list.getChildCount() == 0) return;
        View first = list.getChildAt(0);
        int top = first != null ? first.getTop() - list.getPaddingTop() : 0;
        POSITIONS.put(key, new int[]{list.getFirstVisiblePosition(), top});
    }

    /** Забирает сохранённую позицию (и стирает её); null, если её нет. */
    public static int[] take(String key) {
        return POSITIONS.remove(key);
    }

    public static void discard(String key) {
        POSITIONS.remove(key);
    }

    public static void clear() {
        POSITIONS.clear();
    }

    /** Применяет позицию к уже заполненному списку. */
    public static void apply(final ListView list, final int[] position) {
        if (list == null || position == null) return;
        list.post(new Runnable() {
            @Override
            public void run() {
                list.setSelectionFromTop(position[0], position[1] + list.getPaddingTop());
            }
        });
    }
}
