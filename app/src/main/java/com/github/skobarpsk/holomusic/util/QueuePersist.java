package com.github.skobarpsk.holomusic.util;

import android.content.Context;
import android.content.SharedPreferences;

import com.github.skobarpsk.holomusic.model.Song;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Сохраняет и восстанавливает состояние очереди воспроизведения через
 * SharedPreferences. Нужен потому, что очередь живёт в статических полях
 * PlayerService, а сам сервис стартует как START_NOT_STICKY — при убийстве
 * процесса системой всё это теряется.
 *
 * Что сохраняем:
 *  - пути всех треков очереди в виде одной строки через \n
 *  - индекс текущего трека
 *  - позицию внутри трека (мс) — чтобы продолжить с того же места
 *
 * Что НЕ сохраняем:
 *  - состояние shuffle/repeat — оно живёт в SortPrefs и переживает
 *    перезапуск процесса отдельно от очереди (см. SortPrefs/PlayerService)
 *  - состояние «играло/было на паузе» — при восстановлении всегда пауза
 *    (пользователь явно нажмёт Play, а автостарт при перезапуске неожиданен)
 *
 * Размер: один путь ~50–80 байт, 1000 треков ≈ 80 КБ — вполне допустимо
 * для SharedPreferences. Если очередь больше MAX_QUEUE_PATHS, сохраняем
 * только окно вокруг текущего трека, остальное не важно.
 */
public class QueuePersist {

    private static final String PREFS_NAME = "holo_queue";
    private static final String KEY_PATHS   = "paths";
    private static final String KEY_INDEX   = "current_index";
    private static final String KEY_POSITION = "position_ms";
    private static final String PATH_SEP    = "\n";
    // Максимум путей — защита от очень больших библиотек
    private static final int MAX_QUEUE_PATHS = 2000;

    /** Сохраняет текущее состояние очереди. Вызывается при смене трека и на паузе. */
    public static void save(Context context, List<Song> queue, int index, int positionMs) {
        if (queue == null || queue.isEmpty()) {
            clear(context);
            return;
        }

        int start = 0;
        int end = queue.size();
        if (end > MAX_QUEUE_PATHS) {
            // Сохраняем окно: HALF позиций до текущего и HALF после,
            // чтобы Previous/Next после восстановления работали корректно.
            int half = MAX_QUEUE_PATHS / 2;
            start = Math.max(0, index - half);
            end = Math.min(queue.size(), start + MAX_QUEUE_PATHS);
            if (end == queue.size()) start = Math.max(0, end - MAX_QUEUE_PATHS);
            // Корректируем индекс под новый start
            index = index - start;
        }

        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (i > start) sb.append(PATH_SEP);
            String path = queue.get(i).path;
            sb.append(path != null ? path : "");
        }

        SharedPreferences.Editor ed = prefs(context).edit();
        ed.putString(KEY_PATHS, sb.toString());
        ed.putInt(KEY_INDEX, index);
        ed.putInt(KEY_POSITION, positionMs);
        ed.apply();
    }

    /**
     * Восстанавливает очередь из SharedPreferences.
     * Возвращает список, заполненный через getSongByPath() по каждому
     * сохранённому пути. Треки, которые MediaStore уже не знает (удалены),
     * пропускаются; индекс корректируется под пропуски.
     * Если восстановить нечего — возвращает null.
     */
    public static Restored restore(Context context) {
        SharedPreferences prefs = prefs(context);
        String raw = prefs.getString(KEY_PATHS, null);
        if (raw == null || raw.isEmpty()) return null;

        String[] paths = raw.split(PATH_SEP, -1);
        int savedIndex = prefs.getInt(KEY_INDEX, 0);
        int savedPosition = prefs.getInt(KEY_POSITION, 0);

        // Раньше здесь был getSongByPath() на каждый путь по отдельности —
        // при восстановлении большой очереди (сотни треков) это означало
        // сотни последовательных запросов к MediaStore. getSongsByPaths()
        // делает то же самое за O(paths/400) запросов вместо O(paths).
        List<String> pathList = new ArrayList<>(paths.length);
        for (String p : paths) {
            if (!p.isEmpty()) pathList.add(p);
        }
        Map<String, Song> found = MediaScanner.getSongsByPaths(context, pathList);

        List<Song> songs = new ArrayList<>(paths.length);
        int newIndex = -1;
        for (int i = 0; i < paths.length; i++) {
            String path = paths[i];
            // Пустая строка — трек с path == null (см. save()) или дыра от
            // предыдущей версии. Такой элемент не восстанавливается и должен
            // учитываться в корректировке индекса наравне с удалённым файлом.
            if (path.isEmpty()) continue;
            Song song = found.get(path);
            if (song == null) continue;
            if (i == savedIndex) {
                newIndex = songs.size();
            }
            songs.add(song);
        }

        if (songs.isEmpty()) {
            clear(context);
            return null;
        }

        if (newIndex < 0) {
            // Сохранённый индекс указывал на удалённый/пустой элемент —
            // ставим курсор на ближайший следующий валидный трек, а если
            // такого нет, на последний.
            int validBefore = 0;
            for (int i = 0; i < paths.length && i < savedIndex; i++) {
                String path = paths[i];
                if (!path.isEmpty() && found.get(path) != null) validBefore++;
            }
            newIndex = validBefore;
        }

        newIndex = Math.max(0, Math.min(newIndex, songs.size() - 1));
        return new Restored(songs, newIndex, savedPosition);
    }

    /** Удаляет сохранённое состояние (при явном Stop или новой очереди). */
    public static void clear(Context context) {
        prefs(context).edit().clear().apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static class Restored {
        public final List<Song> queue;
        public final int index;
        public final int positionMs;

        Restored(List<Song> queue, int index, int positionMs) {
            this.queue = queue;
            this.index = index;
            this.positionMs = positionMs;
        }
    }
}
