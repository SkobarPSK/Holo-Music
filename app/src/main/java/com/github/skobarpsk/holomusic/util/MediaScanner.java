package com.github.skobarpsk.holomusic.util;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.os.Build;
import android.provider.MediaStore;

import com.github.skobarpsk.holomusic.model.Album;
import com.github.skobarpsk.holomusic.model.Artist;
import com.github.skobarpsk.holomusic.model.Song;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Простой сканер медиатеки через MediaStore. Без внешних библиотек,
 * без кэширования — читаем напрямую при каждом обращении к экрану.
 * Для больших библиотек можно добавить кэш в SharedPreferences/SQLite позже.
 */
public class MediaScanner {

    public static final int SORT_TITLE = 0;
    public static final int SORT_ARTIST = 1;
    public static final int SORT_ALBUM = 2;

    /**
     * Проверка разрешения на чтение аудио. Раньше запрос к MediaStore
     * выполнялся сразу в onCreate, не дожидаясь ответа на системный диалог
     * разрешения — на большинстве прошивок запрос без разрешения просто
     * возвращал пустой курсор, но как минимум на Android 9 у части устройств
     * это оборачивается SecurityException и приложение падает мгновенно при
     * первом запуске. Теперь каждый метод, дергающий MediaStore, сначала
     * проверяет разрешение сам и возвращает пустой список вместо падения —
     * это работает как страховка независимо от того, в каком порядке экраны
     * вызывают загрузку данных.
     */
    public static boolean hasPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true; // до Android 6 runtime-разрешения не нужны
        }
        String permission = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Сортировка уже готового списка (для данных из LibraryCache — SQL ORDER BY там не применялся). */
    public static void sortSongs(List<Song> songs, int sortMode) {
        java.util.Comparator<Song> comparator;
        switch (sortMode) {
            case SORT_ARTIST:
                comparator = new java.util.Comparator<Song>() {
                    @Override
                    public int compare(Song a, Song b) {
                        int c = nullSafeCompare(a.artist, b.artist);
                        return c != 0 ? c : nullSafeCompare(a.title, b.title);
                    }
                };
                break;
            case SORT_ALBUM:
                comparator = new java.util.Comparator<Song>() {
                    @Override
                    public int compare(Song a, Song b) {
                        int c = nullSafeCompare(a.album, b.album);
                        return c != 0 ? c : nullSafeCompare(a.title, b.title);
                    }
                };
                break;
            default:
                comparator = new java.util.Comparator<Song>() {
                    @Override
                    public int compare(Song a, Song b) {
                        return nullSafeCompare(a.title, b.title);
                    }
                };
        }
        java.util.Collections.sort(songs, comparator);
    }

    private static int nullSafeCompare(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        return a.compareToIgnoreCase(b);
    }

    public static List<Song> getAllSongs(Context context, int sortMode) {
        if (!hasPermission(context)) return new ArrayList<>();
        List<Song> songs = new ArrayList<>();

        String sortOrder;
        switch (sortMode) {
            case SORT_ARTIST:
                sortOrder = MediaStore.Audio.Media.ARTIST + " ASC, " + MediaStore.Audio.Media.TITLE + " ASC";
                break;
            case SORT_ALBUM:
                sortOrder = MediaStore.Audio.Media.ALBUM + " ASC, " + MediaStore.Audio.Media.TITLE + " ASC";
                break;
            default:
                sortOrder = MediaStore.Audio.Media.TITLE + " ASC";
        }

        String[] projection = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ARTIST_ID,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.MIME_TYPE,
                MediaStore.Audio.Media.DURATION
        };

        String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0";

        Cursor cursor;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, null, sortOrder);
        } catch (SecurityException e) {
            // На части прошивок запрос к MediaStore без фактически выданного
            // разрешения бросает SecurityException, хотя hasPermission() выше
            // уже вернул true (например, разрешение отозвали между проверкой
            // и запросом). Возвращаем пустой список вместо падения фоновой
            // задачи.
            return songs;
        }

        if (cursor != null) {
            try {
                int idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
                int titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE);
                int artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST);
                int artistIdCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST_ID);
                int albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM);
                int albumIdCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID);
                int dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA);
                int displayNameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                int mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE);
                int durationCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION);

                while (cursor.moveToNext()) {
                    String path = dataCol >= 0 ? cursor.getString(dataCol) : null;
                    String displayName = displayNameCol >= 0 ? cursor.getString(displayNameCol) : null;
                    String mime = mimeCol >= 0 ? cursor.getString(mimeCol) : null;
                    long duration = durationCol >= 0 ? cursor.getLong(durationCol) : 0L;
                    // Для фильтра расширений: если у DATA нет суффикса — достраиваем его
                    // из DISPLAY_NAME / MIME (play идёт по id).
                    path = withExtension(path, displayName, mime);
                    songs.add(new Song(
                            cursor.getLong(idCol),
                            cursor.getString(titleCol),
                            cursor.getString(artistCol),
                            cursor.getLong(artistIdCol),
                            cursor.getString(albumCol),
                            cursor.getLong(albumIdCol),
                            path,
                            duration
                    ));
                }
            } finally {
                cursor.close();
            }
        }

        return songs;
    }

    /**
     * Список альбомов строится группировкой уже отфильтрованных треков
     * (getAllSongs() учитывает только IS_MUSIC != 0), а не отдельным запросом
     * к MediaStore.Audio.Albums. Та таблица — общая агрегация по всей
     * медиатеке устройства и может содержать "альбомы", в которых нет ни
     * одного реального музыкального трека (голосовые заметки, WhatsApp-аудио
     * и т.п. группируются в свои psuedo-альбомы). Группировка по уже
     * отфильтрованным трекам гарантирует, что в списке будут только альбомы
     * с реальной музыкой.
     */
    public static List<Album> getAlbumsFromSongs(List<Song> songs) {
        java.util.LinkedHashMap<Long, Album> byId = new java.util.LinkedHashMap<>();
        for (Song s : songs) {
            Album album = byId.get(s.albumId);
            if (album == null) {
                album = new Album(s.albumId, s.album, s.artist, 0);
                byId.put(s.albumId, album);
            }
            album.songCount++;
        }
        List<Album> result = new ArrayList<>(byId.values());
        java.util.Collections.sort(result, new java.util.Comparator<Album>() {
            @Override
            public int compare(Album a, Album b) {
                String an = a.name == null ? "" : a.name;
                String bn = b.name == null ? "" : b.name;
                return an.compareToIgnoreCase(bn);
            }
        });
        return result;
    }

    /**
     * Список артистов строится группировкой уже отфильтрованных треков —
     * той же логикой, что и getAlbumsFromSongs(). Раньше здесь был отдельный
     * запрос к MediaStore.Audio.Artists, который (а) не учитывал выбранные
     * в настройках папки библиотеки — раздел "Исполнители" показывал артистов
     * из треков вне ограниченных папок, хотя "Все треки" их уже не показывал;
     * и (б) как и с альбомами, мог включать артистов из не-музыкальных
     * файлов, не проходящих IS_MUSIC. Группировка по уже отфильтрованному
     * списку решает обе проблемы разом.
     */
    // Разделители для "составных" тегов исполнителя: запятая, точка с
    // запятой, "feat."/"ft."/"featuring" (без учёта регистра). Амперсанд
    // намеренно НЕ разделитель — он часто часть настоящего имени дуэта/
    // группы ("Simon & Garfunkel", "Hall & Oates"), а не признака "тут
    // несколько исполнителей через тег", в отличие от запятой и feat./ft.
    // \b вокруг feat/ft не даёт зацепить середину обычных слов вроде "Feathers".
    private static final java.util.regex.Pattern ARTIST_SPLIT_PATTERN = java.util.regex.Pattern.compile(
            "\\s*(?:,|;|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b)\\s*",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Первый исполнитель из тега вида "Artist A, Artist B" или
     * "Artist A feat. Artist B" — по договорённости для раздела Artists
     * не пытаемся разобраться, кто тут "главный", просто берём первого
     * по порядку, чтобы не плодить отдельную строку на каждую комбинацию.
     */
    public static String primaryArtistName(String rawArtist) {
        if (rawArtist == null) return "";
        String[] parts = ARTIST_SPLIT_PATTERN.split(rawArtist, 2);
        return parts[0].trim();
    }

    public static List<Artist> getArtistsFromSongs(List<Song> songs) {
        java.util.LinkedHashMap<String, Artist> byName = new java.util.LinkedHashMap<>();
        java.util.Map<String, java.util.Set<Long>> albumsByArtist = new java.util.HashMap<>();

        for (Song s : songs) {
            String primaryName = primaryArtistName(s.artist);
            String key = primaryName.toLowerCase(java.util.Locale.ROOT);
            Artist artist = byName.get(key);
            if (artist == null) {
                artist = new Artist(s.artistId, primaryName, 0, 0);
                byName.put(key, artist);
                albumsByArtist.put(key, new java.util.HashSet<Long>());
            }
            artist.songCount++;
            albumsByArtist.get(key).add(s.albumId);
        }

        List<Artist> result = new ArrayList<>();
        for (java.util.Map.Entry<String, Artist> entry : byName.entrySet()) {
            Artist a = entry.getValue();
            a.albumCount = albumsByArtist.get(entry.getKey()).size();
            result.add(a);
        }

        java.util.Collections.sort(result, new java.util.Comparator<Artist>() {
            @Override
            public int compare(Artist a, Artist b) {
                String an = a.name == null ? "" : a.name;
                String bn = b.name == null ? "" : b.name;
                return an.compareToIgnoreCase(bn);
            }
        });
        return result;
    }

    /**
     * Треки "объединённого" исполнителя из раздела Artists — совпадение
     * идёт по primaryArtistName(), а не по artistId, потому что несколько
     * разных MediaStore artist_id ("Artist A" и "Artist A, Artist B")
     * теперь схлопнуты в одну строку и должны открываться вместе.
     */
    public static List<Song> getSongsForArtistName(Context context, String primaryName) {
        List<Song> all = getAllSongs(context, SORT_ALBUM);
        List<Song> result = new ArrayList<>();
        for (Song s : all) {
            if (primaryArtistName(s.artist).equalsIgnoreCase(primaryName)) {
                result.add(s);
            }
        }
        return result;
    }

    /** Один трек по его MediaStore id — нужен для разрешения id в плейлистах. */
    public static Song getSongById(Context context, long songId) {
        List<Song> result = querySongsBy(context, MediaStore.Audio.Media._ID + "=?",
                new String[]{String.valueOf(songId)}, null);
        return result.isEmpty() ? null : result.get(0);
    }

    /**
     * Трек по пути к файлу — нужен, чтобы после правки тегов и
     * MediaScannerConnection.scanFile() забрать у MediaStore уже
     * актуальные значения (включая, возможно, новый artist_id/album_id —
     * они назначаются MediaStore по строке тега, а не нами).
     */
    public static Song getSongByPath(Context context, String path) {
        if (path == null) return null;
        List<Song> result = querySongsBy(context, MediaStore.Audio.Media.DATA + "=?",
                new String[]{path}, null);
        return result.isEmpty() ? null : result.get(0);
    }

    // SQLite исторически ограничивает число "?"-параметров в одном запросе
    // (старое значение по умолчанию — 999, на некоторых сборках Android
    // встречалось и меньше). Берём запас поменьше, чтобы один батч точно
    // укладывался в лимит на любом устройстве вплоть до API 16.
    private static final int PATH_BATCH_SIZE = 400;

    /**
     * Находит треки по списку путей за минимальное число запросов к MediaStore
     * (один запрос на каждые PATH_BATCH_SIZE путей вместо одного запроса на
     * каждый путь по отдельности). Используется при восстановлении сохранённой
     * очереди (см. QueuePersist) — там путей может быть до пары тысяч, и
     * делать для каждого отдельный getSongByPath() означало бы сотни
     * последовательных обращений к ContentResolver на старте сервиса.
     *
     * Возвращает Map path → Song; путей, которых MediaStore уже не знает
     * (файл удалён), в карте не будет — вызывающий код сам решает, что
     * с этим делать.
     */
    public static Map<String, Song> getSongsByPaths(Context context, List<String> paths) {
        Map<String, Song> result = new HashMap<>();
        if (paths == null || paths.isEmpty()) return result;

        for (int start = 0; start < paths.size(); start += PATH_BATCH_SIZE) {
            int end = Math.min(start + PATH_BATCH_SIZE, paths.size());
            List<String> batch = paths.subList(start, end);

            StringBuilder placeholders = new StringBuilder();
            String[] args = new String[batch.size()];
            for (int i = 0; i < batch.size(); i++) {
                if (i > 0) placeholders.append(',');
                placeholders.append('?');
                args[i] = batch.get(i);
            }

            String selection = MediaStore.Audio.Media.DATA + " IN (" + placeholders + ")";
            List<Song> found = querySongsBy(context, selection, args, null);
            for (Song s : found) {
                if (s.path != null) result.put(s.path, s);
            }
        }
        return result;
    }

    /** Треки конкретного альбома — запрос напрямую по album_id, без промежуточной фильтрации. */
    public static List<Song> getSongsForAlbum(Context context, long albumId) {
        return querySongsBy(context, MediaStore.Audio.Media.ALBUM_ID + "=?",
                new String[]{String.valueOf(albumId)},
                MediaStore.Audio.Media.TITLE + " ASC");
    }

    /**
     * Находит треки по списку MediaStore id за минимальное число запросов
     * (один запрос на каждые PATH_BATCH_SIZE id). Используется плейлистами:
     * раньше там был getSongById() в цикле, то есть N+1 запросов к MediaStore
     * на каждый показ плейлиста.
     */
    public static Map<Long, Song> getSongsByIds(Context context, List<Long> ids) {
        Map<Long, Song> result = new HashMap<>();
        if (ids == null || ids.isEmpty()) return result;

        for (int start = 0; start < ids.size(); start += PATH_BATCH_SIZE) {
            int end = Math.min(start + PATH_BATCH_SIZE, ids.size());
            List<Long> batch = ids.subList(start, end);

            StringBuilder placeholders = new StringBuilder();
            String[] args = new String[batch.size()];
            for (int i = 0; i < batch.size(); i++) {
                if (i > 0) placeholders.append(',');
                placeholders.append('?');
                args[i] = String.valueOf(batch.get(i));
            }

            String selection = MediaStore.Audio.Media._ID + " IN (" + placeholders + ")";
            List<Song> found = querySongsBy(context, selection, args, null);
            for (Song s : found) {
                result.put(s.id, s);
            }
        }
        return result;
    }

    private static List<Song> querySongsBy(Context context, String extraSelection, String[] selectionArgs, String sortOrder) {
        List<Song> songs = new ArrayList<>();
        if (!hasPermission(context)) return songs;

        String[] projection = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ARTIST_ID,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.MIME_TYPE,
                MediaStore.Audio.Media.DURATION
        };

        String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0 AND " + extraSelection;

        Cursor cursor;
        try {
            cursor = context.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    projection, selection, selectionArgs, sortOrder);
        } catch (SecurityException e) {
            return songs;
        }

        if (cursor != null) {
            try {
                int idCol = cursor.getColumnIndex(MediaStore.Audio.Media._ID);
                int titleCol = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE);
                int artistCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST);
                int artistIdCol = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST_ID);
                int albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM);
                int albumIdCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID);
                int dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA);
                int displayNameCol = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME);
                int mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE);
                int durationCol = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION);

                while (cursor.moveToNext()) {
                    String path = dataCol >= 0 ? cursor.getString(dataCol) : null;
                    String displayName = displayNameCol >= 0 ? cursor.getString(displayNameCol) : null;
                    String mime = mimeCol >= 0 ? cursor.getString(mimeCol) : null;
                    long duration = durationCol >= 0 ? cursor.getLong(durationCol) : 0L;
                    // Для фильтра расширений: если у DATA нет суффикса — достраиваем его
                    // из DISPLAY_NAME / MIME (play идёт по id).
                    path = withExtension(path, displayName, mime);
                    songs.add(new Song(
                            cursor.getLong(idCol),
                            cursor.getString(titleCol),
                            cursor.getString(artistCol),
                            cursor.getLong(artistIdCol),
                            cursor.getString(albumCol),
                            cursor.getLong(albumIdCol),
                            path,
                            duration
                    ));
                }
            } finally {
                cursor.close();
            }
        }

        return songs;
    }

    /**
     * Оставляет только треки, чей путь лежит внутри одной из выбранных папок.
     * Если список папок пуст — ограничения нет, возвращается исходный список.
     */
    public static List<Song> filterByFolders(List<Song> songs, List<String> folders) {
        if (folders == null || folders.isEmpty()) return songs;
        List<Song> result = new ArrayList<>();
        for (Song s : songs) {
            if (s.path == null) continue;
            for (String folder : folders) {
                // Раньше сравнение было простым startsWith(folder) — папка
                // "/sdcard/Music" ловила заодно и "/sdcard/Music2",
                // "/sdcard/MusicOld" и т.п. Хранимый путь папки не
                // заканчивается на "/" (см. FolderBrowserActivity), поэтому
                // трек должен либо совпадать с ней точно, либо начинаться
                // с "folder/" — это и есть "лежит внутри".
                if (s.path.equals(folder) || s.path.startsWith(folder + "/")) {
                    result.add(s);
                    break;
                }
            }
        }
        return result;
    }

    /**
     * Фильтр по типу файла и минимальной длине — применяется на этапе
     * скана, до попадания в кэш, поэтому исключённые файлы не сканируются
     * никак, а не просто прячутся в интерфейсе.
     */
    public static List<Song> filterByTypeAndDuration(List<Song> songs, java.util.Set<String> excludedExtensions, int minDurationSeconds) {
        if ((excludedExtensions == null || excludedExtensions.isEmpty()) && minDurationSeconds <= 0) {
            return songs;
        }
        List<Song> result = new ArrayList<>();
        long minDurationMs = minDurationSeconds * 1000L;
        for (Song s : songs) {
            if (minDurationMs > 0 && s.duration < minDurationMs) continue;
            if (excludedExtensions != null && !excludedExtensions.isEmpty()) {
                if (matchesExcludedExtension(s.path, s.title, excludedExtensions)) continue;
            }
            result.add(s);
        }
        return result;
    }

    /**
     * Совпадение с исключённым расширением: path, имя файла, title
     * (иногда MediaStore кладёт "track.wav" в TITLE при пустом DATA).
     */
    private static boolean matchesExcludedExtension(String path, String title,
                                                    java.util.Set<String> excluded) {
        String ext = extensionOf(path);
        if (ext != null && excluded.contains(ext)) return true;
        if (title != null) {
            String tExt = extensionOf(title);
            if (tExt != null && excluded.contains(tExt)) return true;
            // title может быть "song.wav" без пути
            String lower = title.toLowerCase(java.util.Locale.ROOT);
            for (String e : excluded) {
                if (e != null && e.length() > 0 && lower.endsWith("." + e)) return true;
            }
        }
        if (path != null) {
            String lower = path.toLowerCase(java.util.Locale.ROOT);
            for (String e : excluded) {
                if (e != null && e.length() > 0 && lower.endsWith("." + e)) return true;
            }
        }
        return false;
    }

    /**
     * Гарантирует, что у пути есть расширение, если его можно определить из
     * DISPLAY_NAME или MIME. Раньше суффикс не добавлялся, когда в пути
     * (например, в имени папки) встречалась точка — такой .wav проходил мимо
     * фильтра по типам.
     */
    private static String withExtension(String path, String displayName, String mime) {
        if (extensionOf(path) != null) return path;
        String ext = extensionOf(displayName);
        if (ext == null) ext = extensionFromMime(mime);
        boolean empty = path == null || path.length() == 0;
        if (ext == null) return path;
        if (empty) {
            return extensionOf(displayName) != null ? displayName : "unknown." + ext;
        }
        return path + "." + ext;
    }

    /** Расширение без точки, lower-case; null если не удалось определить. */
    private static String extensionOf(String path) {
        if (path == null) return null;
        // strip query/fragment if somehow present
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return null;
        return name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    /** MIME → расширение для фильтра, когда у трека нет DATA/DISPLAY_NAME с суффиксом. */
    private static String extensionFromMime(String mime) {
        if (mime == null) return null;
        String m = mime.toLowerCase(java.util.Locale.ROOT).trim();
        if (m.equals("audio/mpeg") || m.equals("audio/mp3") || m.equals("audio/x-mpeg")) return "mp3";
        if (m.equals("audio/mp4") || m.equals("audio/mpeg4") || m.equals("audio/x-m4a") || m.equals("audio/aac")) return "m4a";
        if (m.equals("audio/aac") || m.equals("audio/x-aac")) return "aac";
        if (m.equals("audio/wav") || m.equals("audio/x-wav") || m.equals("audio/wave")
                || m.equals("audio/vnd.wave") || m.equals("audio/x-pn-wav")) return "wav";
        if (m.equals("audio/flac") || m.equals("audio/x-flac")) return "flac";
        if (m.equals("audio/ogg") || m.equals("application/ogg") || m.equals("audio/x-ogg")) return "ogg";
        if (m.equals("audio/opus") || m.equals("audio/x-opus")) return "opus";
        if (m.equals("audio/x-ms-wma") || m.equals("audio/wma")) return "wma";
        // generic: audio/xyz
        if (m.startsWith("audio/") && m.length() > 6) {
            String sub = m.substring(6);
            if (sub.startsWith("x-")) sub = sub.substring(2);
            if (sub.length() >= 2 && sub.length() <= 5 && sub.matches("[a-z0-9]+")) return sub;
        }
        return null;
    }

    /**
     * MediaStore иногда не может разобрать теги (нестандартная кодировка,
     * ID3v2.4 и т.п.) и подставляет "<unknown>". В этом случае пробуем
     * дочитать артиста/альбом/название напрямую из файла через
     * MediaMetadataRetriever — тот же путь, которым пользуются сторонние
     * плееры, парсящие теги сами. Вызывать только вне UI-потока: открытие
     * файла и разбор тегов занимает заметное время на больших библиотеках.
     */
    public static void resolveMissingTags(Song song) {
        if (!isUnknown(song.artist) && !isUnknown(song.album) && !isEmpty(song.title)) {
            return;
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(song.path);
            if (isUnknown(song.artist)) {
                String artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                if (!isEmpty(artist)) song.artist = artist;
            }
            if (isUnknown(song.album)) {
                String album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
                if (!isEmpty(album)) song.album = album;
            }
            if (isEmpty(song.title)) {
                String title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                if (!isEmpty(title)) song.title = title;
            }
        } catch (Exception ignored) {
            // Повреждённый файл или неподдерживаемый формат — оставляем как есть.
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isUnknown(String value) {
        return isEmpty(value) || value.equalsIgnoreCase("<unknown>") || value.equalsIgnoreCase("unknown");
    }

    private static boolean isEmpty(String value) {
        return value == null || value.trim().isEmpty();
    }

    // Меньше этого размера реальный трек физически не уместится — типичный
    // случай: файл от оборванной закачки (например, ВК-загрузчиком),
    // который MediaStore всё равно проиндексировал по расширению.
    private static final long MIN_PLAUSIBLE_FILE_SIZE = 8 * 1024;

    /**
     * Грубая, но дешёвая эвристика "этот файл, похоже, не проиграется" —
     * не запускает воспроизведение, просто проверяет физический размер и
     * (для mp3) — что сразу после тега действительно начинается настоящий
     * MP3-фрейм (сигнатура синхронизации MPEG: 0xFF + три старших бита
     * следующего байта). Ловит самый частый жизненный случай — оборванные
     * закачки, у которых теги на месте, а аудио-данных нет или почти нет,
     * хотя MediaStore всё равно показывает файл как обычный трек.
     * Вызывать только вне UI-потока — открывает файл на чтение.
     */
    public static boolean isLikelyBroken(String path) {
        if (path == null) return false;
        java.io.File file = new java.io.File(path);
        long len = file.length();
        if (len < MIN_PLAUSIBLE_FILE_SIZE) return true;
        if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".mp3")) {
            return false; // проверка сигнатуры имеет смысл только для mp3
        }

        java.io.RandomAccessFile raf = null;
        try {
            raf = new java.io.RandomAccessFile(file, "r");
            byte[] header = new byte[10];
            long audioStart = 0;
            if (raf.read(header) == 10 && header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
                audioStart = 10L + Mp3TagIO.synchsafeToInt(header, 6);
            }
            if (audioStart + 2 > len) return true; // тег "съедает" весь файл целиком
            raf.seek(audioStart);
            byte[] sync = new byte[2];
            raf.readFully(sync);
            return !((sync[0] & 0xFF) == 0xFF && (sync[1] & 0xE0) == 0xE0);
        } catch (java.io.IOException e) {
            return true; // не смогли прочитать файл — тоже подозрительно
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (java.io.IOException ignored) {
                }
            }
        }
    }
}
