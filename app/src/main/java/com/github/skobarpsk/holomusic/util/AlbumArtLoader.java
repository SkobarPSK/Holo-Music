package com.github.skobarpsk.holomusic.util;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Build;
import android.provider.MediaStore;
import android.util.LruCache;
import android.widget.ImageView;

import com.github.skobarpsk.holomusic.R;

import java.io.File;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Загружает обложку альбома прямо из тегов аудиофайла (embedded picture).
 * MediaStore.Audio.Albums.ALBUM_ART устарел и на новых Android часто пуст,
 * поэтому читаем обложку сами через MediaMetadataRetriever — так делает
 * большинство сторонних плееров.
 *
 * Простой LRU-кэш в памяти, ключ — id трека + целевой размер. Раньше ключом
 * был только id трека: если список успевал закэшировать маленькую версию
 * под миниатюру (40dp), то экран "Сейчас играет" при заходе на тот же трек
 * получал из кэша ЭТУ маленькую версию вместо честного декодирования под
 * размер во весь экран — отсюда была заметно более мутная обложка на
 * экране плеера, когда включены миниатюры в списках. Размер в ключе
 * разделяет эти два случая на разные записи кэша.
 */
public class AlbumArtLoader {

    private static final int CACHE_SIZE_BYTES = 12 * 1024 * 1024; // 12 МБ
    private static final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(CACHE_SIZE_BYTES) {
        @Override
        protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getByteCount();
        }
    };

    // Негативный кэш: ключи треков, у которых гарантированно нет обложки
    // (ни встроенной, ни folder.jpg/cover.jpg рядом). Хранит те же ключи
    // что и cache (songId_targetSize), но без тяжёлых Bitmap.
    // Без него каждая прокрутка списка мимо трека без обложки заново
    // открывала файл через MediaMetadataRetriever, тратя время и заряд.
    // LruCache<String, Boolean> неудобен (Boolean не имеет .getByteCount()),
    // поэтому используем Set с ограничением по числу записей.
    private static final int NO_ART_CACHE_MAX = 1024;
    private static final java.util.Set<String> noArtCache =
            java.util.Collections.synchronizedSet(
                    new java.util.LinkedHashSet<String>() {
                        @Override
                        public boolean add(String key) {
                            if (size() >= NO_ART_CACHE_MAX) {
                                remove(iterator().next()); // удаляем самый старый
                            }
                            return super.add(key);
                        }
                    });

    private static String cacheKey(long songId, int targetSize) {
        return songId + "_" + targetSize;
    }

    /**
     * Отдельный небольшой пул потоков специально под декодирование обложек —
     * не общий AsyncTask.THREAD_POOL_EXECUTOR (его делят и другие задачи по
     * всему приложению). Всего 2 потока и короткая очередь с
     * DiscardOldestPolicy: при очень быстрой прокрутке огромного списка
     * getView() успевает запросить обложки для десятков строк, мимо которых
     * пользователь уже пролистал. Без ограничения очередь разрасталась бы
     * бесконтрольно, а декодирование каждой крупной встроенной обложки — это
     * лишние мегабайты; на слабых телефонах это приводило к
     * OutOfMemoryError и полному вылету приложения. При переполнении очереди
     * просто выкидываем самый старый запрос — он всё равно уже неактуален к
     * тому моменту, как до него дойдёт очередь.
     */
    private static final ThreadPoolExecutor artExecutor = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<Runnable>(24),
            new ThreadPoolExecutor.DiscardOldestPolicy());

    public interface Callback {
        void onArtLoaded(Bitmap bitmap);
    }

    /**
     * Асинхронно загружает обложку и выставляет её в ImageView, если тег
     * трека (хранится в getTag()) к моменту завершения загрузки не изменился —
     * это защищает от гонки при быстрой перемотке между треками.
     */
    public static void loadInto(final long songId, final String path, final ImageView target, final int targetSize) {
        loadInto(songId, path, target, targetSize, null);
    }

    /**
     * То же самое, но с колбэком по реальному завершению загрузки — нужен
     * там, где поверх ImageView показывается плейсхолдер-иконка "нет
     * обложки", и её нужно прятать/показывать не по угаданной задержке
     * (та могла сработать раньше, чем реально закончится декодирование
     * встроенной обложки, и тогда плейсхолдер оставался висеть поверх уже
     * загруженной картинки), а по факту — есть обложка или нет.
     */
    public static void loadInto(final long songId, final String path, final ImageView target,
                                 final int targetSize, final Callback callback) {
        target.setTag(songId);

        // Если эта же ImageView (переиспользуемая строка списка) уже ждёт
        // старта предыдущего запроса — отменяем его. При очень быстрой
        // прокрутке getView() может вызываться для одной и той же вьюхи
        // много раз подряд, пока список пролистывается мимо; без отмены
        // каждый такой вызов запускал бы своё декодирование впустую.
        Object pendingObj = target.getTag(R.id.tag_pending_art_load);
        if (pendingObj instanceof Runnable) {
            target.removeCallbacks((Runnable) pendingObj);
        }

        final String key = cacheKey(songId, targetSize);
        Bitmap cached = cache.get(key);
        if (cached != null) {
            target.setImageBitmap(cached);
            if (callback != null) callback.onArtLoaded(cached);
            return;
        }

        // Если для этого трека уже известно, что обложки нет — не открываем
        // файл повторно при каждой прокрутке мимо него.
        if (noArtCache.contains(key)) {
            target.setImageDrawable(null);
            if (callback != null) callback.onArtLoaded(null);
            return;
        }

        target.setImageDrawable(null);

        Runnable startDecode = new Runnable() {
            @Override
            public void run() {
                new AsyncTask<Void, Void, Bitmap>() {
                    @Override
                    protected Bitmap doInBackground(Void... voids) {
                        return decodeEmbeddedArt(target.getContext(), songId, path, targetSize);
                    }

                    @Override
                    protected void onPostExecute(Bitmap bitmap) {
                        if (bitmap != null) {
                            cache.put(key, bitmap);
                        } else {
                            // Обложки нет ни встроенной, ни в папке — запоминаем,
                            // чтобы не открывать файл повторно при прокрутке.
                            noArtCache.add(key);
                        }
                        // Экран мог успеть перейти к другому треку, пока грузилась картинка.
                        Object currentTag = target.getTag();
                        if (currentTag instanceof Long && (Long) currentTag == songId) {
                            if (bitmap != null) {
                                target.setImageBitmap(bitmap);
                            } else {
                                target.setImageDrawable(null);
                            }
                            if (callback != null) callback.onArtLoaded(bitmap);
                        }
                    }
                }.executeOnExecutor(artExecutor);
            }
        };
        // Небольшая задержка перед стартом — если строку успеют перепривязать
        // к другой песне раньше, чем она истечёт (типично при быстрой
        // прокрутке), декодирование для неё вообще не начнётся благодаря
        // removeCallbacks() выше.
        target.setTag(R.id.tag_pending_art_load, startDecode);
        target.postDelayed(startDecode, 80);
    }

    /**
     * Синхронная загрузка для использования в сервисе (уже в фоновом потоке).
     * На API 29+ использует Content URI чтобы не зависеть от прямого доступа к файлу.
     */
    public static Bitmap decodeEmbeddedArt(Context context, long songId, String path, int targetSize) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && context != null && songId > 0) {
                Uri uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, songId);
                retriever.setDataSource(context, uri);
            } else {
                retriever.setDataSource(path);
            }
            byte[] art = retriever.getEmbeddedPicture();
            if (art == null) {
                // Встроенной обложки нет — ищем folder.jpg / cover.jpg / album.jpg
                // рядом с треком. Многие пользователи хранят обложку именно так.
                Bitmap folderArt = decodeFolderArt(path, targetSize);
                return folderArt; // null если и папочных нет
            }

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(art, 0, art.length, bounds);

            int sampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, targetSize);

            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            return BitmapFactory.decodeByteArray(art, 0, art.length, options);
        } catch (OutOfMemoryError e) {
            // OutOfMemoryError — это Error, а не Exception, catch(Exception)
            // ниже его не ловит вообще, и раньше такое роняло всё
            // приложение целиком. На слабых телефонах декодирование
            // крупной встроенной обложки иногда просто не помещается в
            // доступную память — чистим кэш (вдруг именно он её и съел) и
            // спокойно возвращаем null, не показывая обложку для этого
            // трека, вместо падения.
            cache.evictAll();
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    /** Ищет cover.jpg/folder.jpg/album.jpg в той же папке, что и трек. */
    private static Bitmap decodeFolderArt(String trackPath, int targetSize) {
        if (trackPath == null) return null;
        File dir = new File(trackPath).getParentFile();
        if (dir == null || !dir.isDirectory()) return null;
        String[] candidates = {"cover.jpg", "folder.jpg", "album.jpg",
                               "cover.png", "folder.png", "album.png"};
        for (String name : candidates) {
            File f = new File(dir, name);
            if (!f.exists()) continue;
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
                if (bounds.outWidth <= 0) continue;

                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, targetSize);
                Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                if (bmp != null) return bmp;
            } catch (OutOfMemoryError ignored) {
                return null;
            } catch (Exception ignored) {
                // повреждённый файл — пробуем следующий
            }
        }
        return null;
    }

    private static int calculateSampleSize(int width, int height, int targetSize) {
        int sampleSize = 1;
        while (width / sampleSize > targetSize * 2 || height / sampleSize > targetSize * 2) {
            sampleSize *= 2;
        }
        return sampleSize;
    }
}
