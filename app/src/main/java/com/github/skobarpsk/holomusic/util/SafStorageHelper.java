package com.github.skobarpsk.holomusic.util;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Запись на съёмную SD-карту через Storage Access Framework — без
 * сторонних библиотек, напрямую через {@link DocumentsContract} (это
 * часть самого Android с API 21, не androidx.documentfile).
 *
 * Зачем это вообще нужно: на Android 5–10 обычная запись через
 * java.io.File на съёмную карту заблокирована системой независимо от
 * выданных разрешений (WRITE_EXTERNAL_STORAGE и т.п. на неё не влияют).
 * Единственный обходной путь — явное разрешение пользователя на дерево
 * файлов через ACTION_OPEN_DOCUMENT_TREE, которое Android показывает в
 * настройках приложения как "особый доступ" к SD-карте.
 *
 * На Android 11+ с выданным MANAGE_EXTERNAL_STORAGE ("Доступ ко всем
 * файлам") это всё не нужно — обычный File-доступ и так работает,
 * этот класс тогда просто не используется (см. Mp3TagIO.write()).
 */
public class SafStorageHelper {

    private static final String PREFS = "holo_music_prefs";
    private static final String KEY_SD_TREE_URI = "sd_card_tree_uri";

    public static final int REQUEST_CODE_OPEN_SD_TREE = 9001;

    public static boolean hasSdCardAccess(Context context) {
        return getSavedTreeUri(context) != null;
    }

    private static Uri getSavedTreeUri(Context context) {
        String uriString = prefs(context).getString(KEY_SD_TREE_URI, null);
        if (uriString == null) return null;
        Uri uri = Uri.parse(uriString);
        // Разрешение могли отозвать вручную (в системных настройках) —
        // проверяем, что оно правда ещё действует.
        for (UriPermission perm : context.getContentResolver().getPersistedUriPermissions()) {
            if (perm.getUri().equals(uri) && perm.isWritePermission()) {
                return uri;
            }
        }
        return null;
    }

    /** Запускает системный выбор папки — пользователю нужно указать корень SD-карты. */
    public static void requestSdCardAccess(Activity activity) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        activity.startActivityForResult(intent, REQUEST_CODE_OPEN_SD_TREE);
    }

    /** Звать из onActivityResult() того экрана, что вызвал requestSdCardAccess(). */
    public static boolean handleActivityResult(Context context, int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_CODE_OPEN_SD_TREE || resultCode != Activity.RESULT_OK || data == null) {
            return false;
        }
        Uri treeUri = data.getData();
        if (treeUri == null) return false;
        try {
            context.getContentResolver().takePersistableUriPermission(treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException ignored) {
            return false;
        }
        prefs(context).edit().putString(KEY_SD_TREE_URI, treeUri.toString()).commit();
        return true;
    }

    public static void forgetSdCardAccess(Context context) {
        Uri uri = getSavedTreeUri(context);
        if (uri != null) {
            try {
                context.getContentResolver().releasePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (SecurityException ignored) {
            }
        }
        prefs(context).edit().remove(KEY_SD_TREE_URI).commit();
    }

    /**
     * Копирует содержимое sourceData поверх targetFile через SAF — резервный
     * путь на случай, если обычная запись/переименование через java.io.File
     * не сработали (типичный случай — файл на SD-карте, Android 5–10).
     * Возвращает false, если доступ не выдан или файл не нашёлся в дереве
     * разрешённой папки (тогда вызывающий код ничего не портит — исходный
     * файл к этому моменту ещё не тронут).
     */
    public static boolean writeViaSaf(Context context, File targetFile, File sourceData) {
        Uri treeUri = getSavedTreeUri(context);
        if (treeUri == null) return false;

        Uri documentUri = findDocumentUri(context, treeUri, targetFile);
        if (documentUri == null) return false;

        ParcelFileDescriptor pfd = null;
        InputStream in = null;
        OutputStream out = null;
        try {
            // "rwt" — read-write-truncate: файл обрезается до 0 в момент
            // открытия, поэтому не нужно отдельно заботиться о хвосте
            // старых байт, если новое содержимое короче старого.
            pfd = context.getContentResolver().openFileDescriptor(documentUri, "rwt");
            if (pfd == null) return false;
            out = new FileOutputStream(pfd.getFileDescriptor());
            in = new FileInputStream(sourceData);
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) >= 0) {
                out.write(buf, 0, read);
            }
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            closeQuietly(in);
            closeQuietly(out);
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Удаляет файл через SAF — тот же резервный путь, что и writeViaSaf()
     * выше, для случая, когда обычное File.delete() не сработало (типично
     * — файл на SD-карте, Android 5–10). Возвращает false, если доступ не
     * выдан или файл не нашёлся в дереве разрешённой папки.
     */
    public static boolean deleteViaSaf(Context context, File targetFile) {
        Uri treeUri = getSavedTreeUri(context);
        if (treeUri == null) return false;

        Uri documentUri = findDocumentUri(context, treeUri, targetFile);
        if (documentUri == null) return false;

        try {
            return DocumentsContract.deleteDocument(context.getContentResolver(), documentUri);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Находит документ внутри разрешённого дерева, соответствующий пути
     * targetFile — проходим по дереву сегмент за сегментом через
     * DocumentsContract, сопоставляя реальный путь файла с volume id и
     * относительным путём разрешённого дерева.
     */
    private static Uri findDocumentUri(Context context, Uri treeUri, File targetFile) {
        String[] segments = relativeSegments(treeUri, targetFile);
        if (segments == null) return null; // файл вообще не под этим деревом

        Uri currentUri = DocumentsContract.buildDocumentUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri));

        for (String segment : segments) {
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri, DocumentsContract.getDocumentId(currentUri));
            String foundId = null;
            Cursor cursor = null;
            try {
                cursor = context.getContentResolver().query(childrenUri, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
                if (cursor != null) {
                    while (cursor.moveToNext()) {
                        if (segment.equals(cursor.getString(1))) {
                            foundId = cursor.getString(0);
                            break;
                        }
                    }
                }
            } finally {
                if (cursor != null) cursor.close();
            }
            if (foundId == null) return null;
            currentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, foundId);
        }
        return currentUri;
    }

    /**
     * Разбивает путь до targetFile на сегменты относительно корня
     * разрешённого дерева. Document id дерева обычно имеет вид
     * "1234-5678:Music" (volume id + путь внутри тома) — volume id, как
     * правило, совпадает с именем папки под /storage/ на самой файловой
     * системе, так что можно построить реальный путь-префикс и сравнить.
     */
    private static String[] relativeSegments(Uri treeUri, File targetFile) {
        String treeId = DocumentsContract.getTreeDocumentId(treeUri);
        int colon = treeId.indexOf(':');
        String volumeId = colon >= 0 ? treeId.substring(0, colon) : treeId;
        String treeRelativePath = colon >= 0 ? treeId.substring(colon + 1) : "";

        // Для основного хранилища SAF отдаёт volume id "primary", а реальные
        // пути MediaStore — /storage/emulated/0. Раньше префикс строился как
        // /storage/primary и никогда не совпадал с фактическим путём.
        String volumeRoot;
        if ("primary".equalsIgnoreCase(volumeId)) {
            volumeRoot = "/storage/emulated/0";
        } else {
            volumeRoot = "/storage/" + volumeId;
        }
        String prefix = volumeRoot + (treeRelativePath.isEmpty() ? "" : "/" + treeRelativePath);
        String fullPath = targetFile.getAbsolutePath();
        if (!fullPath.startsWith(prefix)) return null;

        String tail = fullPath.substring(prefix.length()).replaceAll("^/+", "");
        if (tail.isEmpty()) return new String[0];
        return tail.split("/");
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
