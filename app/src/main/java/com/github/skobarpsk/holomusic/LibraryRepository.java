package com.github.skobarpsk.holomusic;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.provider.MediaStore;

import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.MediaScanner;

import java.util.List;

/**
 * Точка входа для чтения библиотеки треков: если кэш (LibraryCache) уже
 * заполнен — читаем из него (быстро, без полного скана), даже если он
 * чуть устарел. Пустой кэш (первый запуск) — единственный случай, когда
 * приходится ждать полного пересбора синхронно, отдавать взамен нечего.
 *
 * Актуальность кэша проверяется дёшево: число строк (cursor.getCount()) и
 * максимальная DATE_MODIFIED по MediaStore.Audio.Media — без построчного
 * чтения метаданных (см. queryFingerprint). Если оба значения совпадают
 * с сохранёнными при последнем скане, считаем, что ничего не изменилось.
 * Если устарел — отдаём то, что в кэше есть, СРАЗУ, а полный пересбор
 * запускаем отдельным потоком в фоне (см. triggerBackgroundRescan):
 * текущий экран не ждёт, следующее открытие увидит уже свежие данные.
 * Любое добавление/удаление трека меняет COUNT(*); любое изменение файла
 * (переименование, новый тег через другое приложение) меняет DATE_MODIFIED
 * у существующей записи. Полностью идентичная подмена файла с тем же
 * количеством и временем изменения — статистически ничтожный случай,
 * которым можно пренебречь ради той же кнопки "Пересканировать" на крайний случай.
 */
public class LibraryRepository {

    private static final String PREFS_NAME = "holo_library_fingerprint";
    private static final String KEY_COUNT = "count";
    private static final String KEY_MAX_DATE = "max_date_modified";
    private static final String KEY_FILTER_SIGNATURE = "filter_signature";

    // Раньше при isStale()==true полный пересбор делался СИНХРОННО прямо
    // внутри getSongs() — а он читает каждый файл (resolveMissingTags +
    // isLikelyBroken), что на библиотеке в пару тысяч треков ощутимо.
    // После долгого бездействия отпечаток (count/DATE_MODIFIED) почти
    // всегда успевает разъехаться хоть немного — фоновая синхронизация,
    // другое приложение что-то тронуло — и экран виснет на пересборе
    // при каждом открытии. Теперь при "кэш не пуст, но устарел" отдаём
    // то, что уже есть в кэше, сразу, а пересбор запускаем отдельным
    // потоком в фоне: следующее открытие экрана увидит уже свежие данные.
    // Синхронный пересбор остаётся только для по-настоящему пустого кэша —
    // там просто нечего отдать взамен.
    private static volatile boolean backgroundRescanInProgress = false;

    public static List<Song> getSongs(Context context, int sortMode) {
        LibraryCache cache = LibraryCache.getInstance(context);
        List<Song> songs;
        if (cache.isEmpty() || filtersChanged(context)) {
            // Фильтры сканирования (расширения/мин. длительность) — часть
            // содержимого кэша, а не только его "свежести": если их поменяли,
            // старый кэш нельзя отдавать даже как временный, иначе список
            // продолжит показывать исключённые треки до ручного перескана.
            songs = fullScanAndCache(context, cache);
        } else {
            songs = cache.getAll();
            if (isStale(context)) {
                triggerBackgroundRescan(context.getApplicationContext());
            }
        }
        MediaScanner.sortSongs(songs, sortMode);
        return songs;
    }

    private static void triggerBackgroundRescan(final Context appContext) {
        // Не запускаем второй пересбор поверх уже идущего — он и так
        // приведёт отпечаток в актуальное состояние один раз.
        if (backgroundRescanInProgress) return;
        backgroundRescanInProgress = true;
        new Thread("holo-library-rescan") {
            @Override
            public void run() {
                try {
                    fullScanAndCache(appContext, LibraryCache.getInstance(appContext));
                } finally {
                    backgroundRescanInProgress = false;
                }
            }
        }.start();
    }

    /** Принудительный пересбор библиотеки — вызывается кнопкой в настройках. */
    public static List<Song> rescan(Context context) {
        LibraryCache cache = LibraryCache.getInstance(context);
        return fullScanAndCache(context, cache);
    }

    private static List<Song> fullScanAndCache(Context context, LibraryCache cache) {
        // Настройки фильтров читаем ОДИН раз в начале: скан долгий, и если
        // пользователь сменил галку посреди него, подпись должна описывать
        // именно те фильтры, по которым собран кэш. Тогда следующий getSongs()
        // увидит расхождение и пересоберёт список.
        java.util.Set<String> excluded = SortPrefs.getExcludedExtensions(context);
        int minDuration = SortPrefs.getMinDurationSeconds(context);
        String signature = filterSignature(excluded, minDuration);

        List<Song> songs = MediaScanner.getAllSongs(context, MediaScanner.SORT_TITLE);
        songs = MediaScanner.filterByTypeAndDuration(songs, excluded, minDuration);
        for (Song s : songs) {
            MediaScanner.resolveMissingTags(s);
            s.isBroken = MediaScanner.isLikelyBroken(s.path);
        }
        cache.replaceAll(songs);
        saveFingerprint(context, signature);
        return songs;
    }

    /**
     * Дешёвая проверка: изменилась ли медиатека с последнего скана.
     * Два лёгких запроса к MediaStore (см. queryFingerprint) — не путать
     * с isLikelyBroken()/resolveMissingTags(), которые читают каждый файл.
     */
    private static boolean isStale(Context context) {
        SharedPreferences prefs = fingerprintPrefs(context);
        long savedCount = prefs.getLong(KEY_COUNT, -1);
        long savedMaxDate = prefs.getLong(KEY_MAX_DATE, -1);
        if (savedCount < 0) return true; // ещё ни разу не сохраняли — считаем, что нужен скан

        long[] current = queryFingerprint(context);
        if (current == null) return false; // запрос не удался — не форсируем лишний полный скан

        return current[0] != savedCount || current[1] != savedMaxDate;
    }

    private static void saveFingerprint(Context context, String signature) {
        long[] fp = queryFingerprint(context);
        if (fp == null) return;
        fingerprintPrefs(context).edit()
                .putLong(KEY_COUNT, fp[0])
                .putLong(KEY_MAX_DATE, fp[1])
                .putString(KEY_FILTER_SIGNATURE, signature)
                .apply();
    }

    /**
     * Отпечаток настроек сканирования. Раньше кэш зависел только от
     * COUNT/MAX(DATE_MODIFIED) в MediaStore, поэтому смена расширений или
     * минимальной длительности в настройках не инвалидировала его — старые
     * треки оставались в списке до ручного «Пересканировать».
     */
    /**
     * Сброс кэша и отпечатка фильтров после смены расширений / мин. длины
     * в настройках. Следующий getSongs() сделает полный перескан.
     */
    public static void invalidateScanFilters(Context context) {
        LibraryCache.getInstance(context).clear();
        fingerprintPrefs(context).edit().remove(KEY_FILTER_SIGNATURE).commit();
    }

    private static String filterSignature(Context context) {
        return filterSignature(SortPrefs.getExcludedExtensions(context),
                SortPrefs.getMinDurationSeconds(context));
    }

    private static String filterSignature(java.util.Set<String> excluded, int minDuration) {
        java.util.List<String> sorted = new java.util.ArrayList<>(excluded);
        java.util.Collections.sort(sorted);
        return sorted.toString() + "|" + minDuration;
    }

    private static boolean filtersChanged(Context context) {
        String saved = fingerprintPrefs(context).getString(KEY_FILTER_SIGNATURE, null);
        return saved == null || !saved.equals(filterSignature(context));
    }

    /**
     * Возвращает {count, maxDateModified} или null при ошибке запроса.
     *
     * Намеренно НЕ используем "COUNT(*) AS cnt" / "MAX(...)" в projection —
     * начиная с Android 11 ContentProvider для MediaStore строже валидирует
     * projection и может отклонить произвольные SQL-выражения с
     * IllegalArgumentException. Вместо этого — два обычных запроса:
     * cursor.getCount() для числа строк и сортировка ORDER BY ... DESC для
     * максимальной даты. Оба официально поддерживаются на всех уровнях API,
     * без «сырого» SQL в projection.
     */
    private static long[] queryFingerprint(Context context) {
        String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0";
        String[] countProjection = {MediaStore.Audio.Media._ID};
        long count;
        // Явный try/finally вместо try-with-resources: последний требует
        // API 19 (Throwable.addSuppressed), а minSdk у приложения — 16.
        Cursor countCursor = null;
        try {
            countCursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, countProjection, selection, null, null);
            if (countCursor == null) return null;
            count = countCursor.getCount();
        } catch (Exception ignored) {
            return null;
        } finally {
            if (countCursor != null) countCursor.close();
        }

        String[] dateProjection = {MediaStore.Audio.Media.DATE_MODIFIED};
        String sortOrder = MediaStore.Audio.Media.DATE_MODIFIED + " DESC";
        long maxDate = 0;
        Cursor dateCursor = null;
        try {
            dateCursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, dateProjection, selection, null, sortOrder);
            if (dateCursor != null && dateCursor.moveToFirst()) {
                maxDate = dateCursor.getLong(0);
            }
        } catch (Exception ignored) {
            // Если именно этот запрос не удался — всё равно возвращаем count,
            // просто maxDate останется 0 (будет считаться "изменилось" при
            // следующем сравнении, что максимум означает один лишний скан).
        } finally {
            if (dateCursor != null) dateCursor.close();
        }

        return new long[]{count, maxDate};
    }

    private static SharedPreferences fingerprintPrefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
