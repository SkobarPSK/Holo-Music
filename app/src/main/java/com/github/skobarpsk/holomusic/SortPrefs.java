package com.github.skobarpsk.holomusic;

import android.content.Context;
import android.content.SharedPreferences;

import com.github.skobarpsk.holomusic.util.MediaScanner;

import java.util.ArrayList;
import java.util.List;

/**
 * Простое хранилище настроек — сортировка, избранное, папки.
 * Один SharedPreferences файл, без БД — этого достаточно для лёгкого плеера.
 */
public class SortPrefs {

    private static final String PREFS = "holo_music_prefs";
    private static final String KEY_SORT_MODE = "sort_mode";
    private static final String KEY_FAVORITES = "favorites"; // строка вида ";id1;id2;id3;"
    private static final String KEY_FOLDERS = "library_folders"; // строка вида "|/path/one|/path/two|"
    private static final String KEY_FIRST_RUN_DONE = "first_run_done";
    private static final String KEY_LANGUAGE = "language"; // "" = системный, иначе код языка ("ru", "en", ...)

    /**
     * Поддерживаемые языки ручного переключения — единственное место,
     * которое нужно расширить при добавлении нового языка (плюс сам
     * values-xx/strings.xml с переводом).
     */
    public static final String[] SUPPORTED_LANGUAGES = {"ru", "en", "es", "uk", "be", "pl", "fr", "pt-BR"};

    /** "" означает "системный" — используем локаль устройства как есть. */
    public static String getLanguage(Context context) {
        return prefs(context).getString(KEY_LANGUAGE, "");
    }

    public static void setLanguage(Context context, String languageCode) {
        // commit(), не apply(): сразу после этого вызова приложение
        // намеренно убивает свой процесс (restartApp() в
        // SettingsInterfaceActivity), чтобы применить смену языка. apply()
        // пишет на диск асинхронно и могла не успеть до System.exit() —
        // новый процесс тогда читал бы ещё старое значение с диска.
        // commit() блокируется, пока запись не завершится физически.
        prefs(context).edit().putString(KEY_LANGUAGE, languageCode == null ? "" : languageCode).commit();
    }

    public static boolean isFirstRun(Context context) {
        return !prefs(context).getBoolean(KEY_FIRST_RUN_DONE, false);
    }

    public static void markFirstRunDone(Context context) {
        prefs(context).edit().putBoolean(KEY_FIRST_RUN_DONE, true).apply();
    }

    private static final String KEY_NOTIF_PERMISSION_ASKED = "notif_permission_asked";

    /** Запрашиваем POST_NOTIFICATIONS один раз, чтобы не дёргать пользователя при каждом запуске. */
    public static boolean isNotificationPermissionAsked(Context context) {
        return prefs(context).getBoolean(KEY_NOTIF_PERMISSION_ASKED, false);
    }

    public static void markNotificationPermissionAsked(Context context) {
        prefs(context).edit().putBoolean(KEY_NOTIF_PERMISSION_ASKED, true).apply();
    }

    /** Список папок, к которым ограничена библиотека. Пустой список = вся медиатека. */
    public static List<String> getLibraryFolders(Context context) {
        String raw = prefs(context).getString(KEY_FOLDERS, "|");
        List<String> result = new ArrayList<>();
        for (String part : raw.split("\\|")) {
            if (!part.trim().isEmpty()) result.add(part);
        }
        return result;
    }

    public static void addLibraryFolder(Context context, String path) {
        List<String> folders = getLibraryFolders(context);
        if (!folders.contains(path)) {
            folders.add(path);
        }
        saveFolders(context, folders);
    }

    public static void removeLibraryFolder(Context context, String path) {
        List<String> folders = getLibraryFolders(context);
        folders.remove(path);
        saveFolders(context, folders);
    }

    private static void saveFolders(Context context, List<String> folders) {
        StringBuilder sb = new StringBuilder("|");
        for (String f : folders) {
            sb.append(f).append("|");
        }
        prefs(context).edit().putString(KEY_FOLDERS, sb.toString()).apply();
    }

    // Старый StringSet-ключ (миграции); новый — обычная строка.
    private static final String KEY_EXCLUDED_EXTENSIONS_LEGACY_SET = "excluded_extensions";
    private static final String KEY_EXCLUDED_EXTENSIONS_STR = "excluded_extensions_str";
    private static final String KEY_MIN_DURATION_SECONDS = "min_duration_seconds";

    /**
     * Расширения, которые сканирование должно пропускать
     * (lower-case, без точки). Храним обычной строкой "wav|flac", а не
     * StringSet: putStringSet на части прошивок молча не сохранял изменения.
     */
    public static java.util.Set<String> getExcludedExtensions(Context context) {
        SharedPreferences p = prefs(context);
        String raw = p.getString(KEY_EXCLUDED_EXTENSIONS_STR, null);
        if (raw == null) {
            // Миграция со старого StringSet (если был).
            java.util.Set<String> legacy = p.getStringSet(KEY_EXCLUDED_EXTENSIONS_LEGACY_SET, null);
            java.util.Set<String> result = new java.util.HashSet<String>();
            if (legacy != null) {
                for (String s : legacy) {
                    if (s != null && s.length() > 0) {
                        String n = s.toLowerCase(java.util.Locale.ROOT);
                        if (n.startsWith(".")) n = n.substring(1);
                        result.add(n);
                    }
                }
                saveExcludedExtensions(context, result);
            }
            return result;
        }
        java.util.Set<String> result = new java.util.HashSet<String>();
        if (raw.length() == 0) return result;
        for (String part : raw.split("\\|")) {
            if (part != null && part.length() > 0) result.add(part);
        }
        return result;
    }

    private static void saveExcludedExtensions(Context context, java.util.Set<String> set) {
        java.util.List<String> sorted = new java.util.ArrayList<String>(set);
        java.util.Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append('|');
            sb.append(sorted.get(i));
        }
        prefs(context).edit()
                .putString(KEY_EXCLUDED_EXTENSIONS_STR, sb.toString())
                .remove(KEY_EXCLUDED_EXTENSIONS_LEGACY_SET)
                .commit();
    }

    public static void setExtensionExcluded(Context context, String ext, boolean excluded) {
        if (ext == null) return;
        String normalized = ext.toLowerCase(java.util.Locale.ROOT);
        if (normalized.startsWith(".")) normalized = normalized.substring(1);
        java.util.Set<String> current = getExcludedExtensions(context);
        if (excluded) current.add(normalized); else current.remove(normalized);
        saveExcludedExtensions(context, current);
    }

    public static int getMinDurationSeconds(Context context) {
        return prefs(context).getInt(KEY_MIN_DURATION_SECONDS, 0);
    }

    public static void setMinDurationSeconds(Context context, int seconds) {
        prefs(context).edit().putInt(KEY_MIN_DURATION_SECONDS, Math.max(0, seconds)).commit();
    }

    private static final String KEY_SHOW_THUMBNAILS = "show_thumbnails_in_lists";

    /** По умолчанию выключено — декодирование обложки на каждую строку списка заметно на больших библиотеках. */
    public static boolean isShowThumbnailsInLists(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_THUMBNAILS, false);
    }

    public static void setShowThumbnailsInLists(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_SHOW_THUMBNAILS, show).apply();
    }

    private static final String KEY_SHOW_ART_LOCKSCREEN = "show_art_lockscreen";

    public static boolean isShowArtOnLockscreen(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_ART_LOCKSCREEN, true);
    }

    public static void setShowArtOnLockscreen(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_SHOW_ART_LOCKSCREEN, show).apply();
    }

    // Обложка в самом уведомлении (large icon) — отдельно от экрана блокировки.
    private static final String KEY_SHOW_ART_NOTIFICATION = "show_art_notification";

    public static boolean isShowArtInNotification(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_ART_NOTIFICATION, true);
    }

    public static void setShowArtInNotification(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_SHOW_ART_NOTIFICATION, show).apply();
    }

    // Кнопка «нравится» в мини-плеере (по умолчанию показываем).
    private static final String KEY_SHOW_LIKE_MINI = "show_like_mini";

    public static boolean isShowLikeInMini(Context context) {
        return prefs(context).getBoolean(KEY_SHOW_LIKE_MINI, true);
    }

    public static void setShowLikeInMini(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_SHOW_LIKE_MINI, show).apply();
    }

    // ---------- Плеер на экране блокировки ----------

    private static final String KEY_LOCKSCREEN_PLAYER = "lockscreen_player";
    private static final String KEY_LOCKSCREEN_INFO = "lockscreen_info_panel";

    public static boolean isLockscreenPlayer(Context context) {
        return prefs(context).getBoolean(KEY_LOCKSCREEN_PLAYER, false);
    }

    public static void setLockscreenPlayer(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LOCKSCREEN_PLAYER, enabled).apply();
    }

    private static final String KEY_LOCKSCREEN_TIMEOUT = "lockscreen_timeout_sec";
    public static final int LOCKSCREEN_TIMEOUT_MIN = 10;
    public static final int LOCKSCREEN_TIMEOUT_MAX = 60;

    /** Через сколько секунд без касаний плеер на блокировке закрывается и экран гаснет. */
    public static int getLockscreenTimeoutSec(Context context) {
        int v = prefs(context).getInt(KEY_LOCKSCREEN_TIMEOUT, 20);
        return Math.max(LOCKSCREEN_TIMEOUT_MIN, Math.min(LOCKSCREEN_TIMEOUT_MAX, v));
    }

    public static void setLockscreenTimeoutSec(Context context, int seconds) {
        int v = Math.max(LOCKSCREEN_TIMEOUT_MIN, Math.min(LOCKSCREEN_TIMEOUT_MAX, seconds));
        prefs(context).edit().putInt(KEY_LOCKSCREEN_TIMEOUT, v).apply();
    }

    private static final String KEY_LOCKSCREEN_OVERRIDE_TIMEOUT = "lockscreen_override_timeout";
    private static final String KEY_SAVED_SCREEN_TIMEOUT = "saved_screen_off_timeout";

    /** Менять ли системный тайм-аут экрана, пока показан плеер на блокировке. */
    public static boolean isLockscreenOverrideTimeout(Context context) {
        return prefs(context).getBoolean(KEY_LOCKSCREEN_OVERRIDE_TIMEOUT, false);
    }

    public static void setLockscreenOverrideTimeout(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_LOCKSCREEN_OVERRIDE_TIMEOUT, enabled).apply();
    }

    /** Исходный системный тайм-аут (мс), пока мы его подменяем; -1 — не подменяли. */
    public static int getSavedScreenTimeout(Context context) {
        return prefs(context).getInt(KEY_SAVED_SCREEN_TIMEOUT, -1);
    }

    public static void setSavedScreenTimeout(Context context, int millis) {
        // commit(): значение должно успеть записаться до того, как процесс могут убить.
        prefs(context).edit().putInt(KEY_SAVED_SCREEN_TIMEOUT, millis).commit();
    }

    public static void clearSavedScreenTimeout(Context context) {
        prefs(context).edit().remove(KEY_SAVED_SCREEN_TIMEOUT).commit();
    }

    /** Панелька «заряд / температура / ОЗУ» под часами. */
    public static boolean isLockscreenInfo(Context context) {
        return prefs(context).getBoolean(KEY_LOCKSCREEN_INFO, true);
    }

    public static void setLockscreenInfo(Context context, boolean show) {
        prefs(context).edit().putBoolean(KEY_LOCKSCREEN_INFO, show).apply();
    }

    // ---------- Жесты (по умолчанию все выключены) ----------

    public static final String GESTURE_MINI_SWIPE = "gesture_mini_swipe";
    public static final String GESTURE_PLAYER_SWIPE = "gesture_player_swipe";
    public static final String GESTURE_PLAYER_CLOSE = "gesture_player_close";
    public static final String GESTURE_PLAYER_DOUBLE_TAP = "gesture_player_double_tap";

    public static boolean isGestureEnabled(Context context, String gestureKey) {
        return prefs(context).getBoolean(gestureKey, false);
    }

    public static void setGestureEnabled(Context context, String gestureKey, boolean enabled) {
        prefs(context).edit().putBoolean(gestureKey, enabled).apply();
    }

    // ---------- Боковое меню: порядок и видимость разделов ----------

    private static final String KEY_DRAWER_ORDER = "drawer_order";
    private static final String KEY_DRAWER_HIDDEN = "drawer_hidden";
    private static final String KEY_DEFAULT_SCREEN = "default_screen";

    private static final DrawerSection[] DEFAULT_ORDER = DrawerSection.values();

    /** Порядок разделов меню (все шесть, скрытые остаются в списке — фильтруются отдельно). */
    public static List<DrawerSection> getDrawerOrder(Context context) {
        String raw = prefs(context).getString(KEY_DRAWER_ORDER, null);
        List<DrawerSection> result = new ArrayList<>();
        if (raw != null) {
            for (String key : raw.split(",")) {
                DrawerSection s = DrawerSection.byKey(key);
                if (s != null && !result.contains(s)) result.add(s);
            }
        }
        // Дозаполняем случайно пропущенные (например, после обновления приложения
        // с новым разделом) в конце, в порядке объявления enum.
        for (DrawerSection s : DEFAULT_ORDER) {
            if (!result.contains(s)) result.add(s);
        }
        return result;
    }

    public static void setDrawerOrder(Context context, List<DrawerSection> order) {
        StringBuilder sb = new StringBuilder();
        for (DrawerSection s : order) {
            sb.append(s.key).append(",");
        }
        prefs(context).edit().putString(KEY_DRAWER_ORDER, sb.toString()).apply();
    }

    public static java.util.Set<DrawerSection> getHiddenSections(Context context) {
        java.util.Set<String> raw = prefs(context).getStringSet(KEY_DRAWER_HIDDEN, new java.util.HashSet<String>());
        java.util.Set<DrawerSection> hidden = new java.util.HashSet<>();
        for (String key : raw) {
            DrawerSection s = DrawerSection.byKey(key);
            if (s != null) hidden.add(s);
        }
        return hidden;
    }

    public static void setSectionHidden(Context context, DrawerSection section, boolean hidden) {
        java.util.Set<DrawerSection> current = getHiddenSections(context);
        if (hidden) current.add(section); else current.remove(section);
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (DrawerSection s : current) keys.add(s.key);
        prefs(context).edit().putStringSet(KEY_DRAWER_HIDDEN, keys).apply();
    }

    /** Раздел, который открывается при запуске приложения. */
    public static DrawerSection getDefaultScreen(Context context) {
        String key = prefs(context).getString(KEY_DEFAULT_SCREEN, DrawerSection.ALL_TRACKS.key);
        DrawerSection s = DrawerSection.byKey(key);
        return s != null ? s : DrawerSection.ALL_TRACKS;
    }

    public static void setDefaultScreen(Context context, DrawerSection section) {
        prefs(context).edit().putString(KEY_DEFAULT_SCREEN, section.key).apply();
    }

    public static int getSortMode(Context context) {
        return prefs(context).getInt(KEY_SORT_MODE, MediaScanner.SORT_TITLE);
    }

    public static void setSortMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_SORT_MODE, mode).apply();
    }

    // ---------- Shuffle / repeat (переживают смерть процесса) ----------

    private static final String KEY_SHUFFLE = "shuffle_enabled";
    private static final String KEY_REPEAT_MODE = "repeat_mode";

    public static boolean isShuffle(Context context) {
        return prefs(context).getBoolean(KEY_SHUFFLE, false);
    }

    public static void setShuffle(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_SHUFFLE, enabled).apply();
    }

    /** 0 — выключен, 1 — повтор всех, 2 — повтор одного (см. PlayerService.REPEAT_*). */
    public static int getRepeatMode(Context context) {
        return prefs(context).getInt(KEY_REPEAT_MODE, 0);
    }

    public static void setRepeatMode(Context context, int mode) {
        prefs(context).edit().putInt(KEY_REPEAT_MODE, mode).apply();
    }

    public static boolean isFavorite(Context context, long songId) {
        String favs = prefs(context).getString(KEY_FAVORITES, ";");
        return favs.contains(";" + songId + ";");
    }

    public static void toggleFavorite(Context context, long songId) {
        SharedPreferences p = prefs(context);
        String favs = p.getString(KEY_FAVORITES, ";");
        String token = ";" + songId + ";";
        if (favs.contains(token)) {
            favs = favs.replace(token, ";");
        } else {
            favs = favs + songId + ";";
        }
        p.edit().putString(KEY_FAVORITES, favs).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
