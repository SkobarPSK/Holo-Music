package com.github.skobarpsk.holomusic.util;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Простой редактор ID3-тегов для MP3. Никаких сторонних библиотек —
 * минимальный самописный парсер/райтер под конкретные нужды приложения:
 * название, исполнитель, альбом, номер трека, год, жанр.
 *
 * ЧТЕНИЕ поддерживает старые и новые версии тега — ID3v1/v1.1 (хвост
 * файла) и ID3v2.2/2.3/2.4 (заголовок файла), чтобы при открытии
 * редактора не терялись уже существующие значения независимо от того,
 * чем был размечен файл.
 *
 * ЗАПИСЬ переписывает только шесть текстовых полей, а все остальные
 * фреймы старого тега (обложка, текст песни, комментарии и т.д.)
 * переносит как есть. Теги v2.4 остаются v2.4, всё прочее пишется как
 * v2.3 (фреймы v2.2 при этом конвертируются), плюс обновлённый
 * ID3v1.1-хвост для старых плееров. Подробности — в комментарии к write().
 *
 * Это НЕ полная реализация спецификации ID3: текстовые значения читаются
 * и пишутся только для базовых полей, а редкие варианты (сжатые и
 * зашифрованные фреймы v2.4 переносятся без разбора, дробные даты и т.п.)
 * не интерпретируются. Файлы, которые парсер не смог уверенно прочитать,
 * просто возвращают пустые поля при чтении, а запись для них отклоняется.
 */
public class Mp3TagIO {

    private static final String US_ASCII = "US-ASCII";
    private static final String ISO_8859_1 = "ISO-8859-1";

    public static class Tags {
        public String title = "";
        public String artist = "";
        public String album = "";
        public String track = "";
        public String year = "";
        public String genre = "";

        public boolean isEmpty() {
            return title.isEmpty() && artist.isEmpty() && album.isEmpty()
                    && track.isEmpty() && year.isEmpty() && genre.isEmpty();
        }
    }

    // ==================== ЧТЕНИЕ ====================

    public static Tags read(File file) {
        Tags tags = new Tags();
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");

            byte[] header = new byte[10];
            raf.seek(0);
            int readHeader = raf.read(header);
            if (readHeader == 10 && header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
                int majorVersion = header[3] & 0xFF; // 2, 3 или 4
                int flags = header[5] & 0xFF;
                int tagSize = synchsafeToInt(header, 6); // размер заголовка ВСЕГДА synchsafe, во всех версиях
                // Тот же лимит, что и при записи: битый/враждебный заголовок
                // с огромным tagSize иначе приводил к byte[tagSize] и OOM.
                if (tagSize > 0 && tagSize <= MAX_TAG_BYTES && tagSize <= raf.length() - 10) {
                    byte[] body = new byte[tagSize];
                    raf.readFully(body);
                    int bodyOffset = 0;
                    boolean hasExtendedHeader = (flags & 0x40) != 0 && majorVersion >= 3;
                    if (hasExtendedHeader && body.length >= 4) {
                        // В ID3v2.3 поле "extended header size" НЕ включает
                        // само себя (4 байта) — нужно прибавить их отдельно.
                        // В ID3v2.4 оно synchsafe и уже включает себя.
                        long extSize = (majorVersion >= 4)
                                ? synchsafeToInt(body, 0)
                                : 4L + readUInt32(body, 0);
                        bodyOffset = (int) Math.min(extSize, body.length);
                    }
                    parseId3v2Frames(body, bodyOffset, majorVersion, tags);
                }
            }

            long len = raf.length();
            if (len >= 128) {
                raf.seek(len - 128);
                byte[] v1 = new byte[128];
                raf.readFully(v1);
                if (v1[0] == 'T' && v1[1] == 'A' && v1[2] == 'G') {
                    fillFromId3v1(v1, tags);
                }
            }
        } catch (IOException ignored) {
            // Файл повреждён/недоступен для чтения — вернём то, что успели собрать (может быть пусто).
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                }
            }
        }
        return tags;
    }

    private static void parseId3v2Frames(byte[] body, int offset, int majorVersion, Tags tags) {
        int idLen = (majorVersion == 2) ? 3 : 4;
        int headerLen = (majorVersion == 2) ? 6 : 10; // id+size, либо id+size+flags
        int pos = offset;
        while (pos + headerLen <= body.length) {
            if (body[pos] == 0) break; // дошли до паддинга — дальше нулевые байты

            String frameId;
            try {
                frameId = new String(body, pos, idLen, US_ASCII);
            } catch (UnsupportedEncodingException e) {
                return;
            }

            int frameSize;
            if (majorVersion == 2) {
                frameSize = readUInt24(body, pos + 3);
            } else if (majorVersion == 4) {
                frameSize = synchsafeToInt(body, pos + 4);
            } else {
                frameSize = readUInt32(body, pos + 4);
            }

            int dataStart = pos + headerLen;
            if (frameSize <= 0 || dataStart + frameSize > body.length) break; // подозрительный размер — дальше не читаем

            applyTextFrame(canonicalFrameId(frameId, majorVersion), body, dataStart, frameSize, tags);
            pos = dataStart + frameSize;
        }
    }

    /** Приводит 3-буквенные ID из ID3v2.2 к современным 4-буквенным эквивалентам из v2.3/2.4. */
    private static String canonicalFrameId(String id, int majorVersion) {
        if (majorVersion != 2) return id;
        switch (id) {
            case "TT2": return "TIT2";
            case "TP1": return "TPE1";
            case "TAL": return "TALB";
            case "TRK": return "TRCK";
            case "TYE": return "TYER";
            case "TCO": return "TCON";
            default: return id;
        }
    }

    private static void applyTextFrame(String id, byte[] body, int dataStart, int frameSize, Tags tags) {
        String value = decodeText(body, dataStart, frameSize);
        if (value == null) return;
        value = stripNullsAndTrim(value);
        if (value.isEmpty()) return;

        switch (id) {
            case "TIT2":
                if (tags.title.isEmpty()) tags.title = value;
                break;
            case "TPE1":
                if (tags.artist.isEmpty()) tags.artist = value;
                break;
            case "TALB":
                if (tags.album.isEmpty()) tags.album = value;
                break;
            case "TRCK":
                if (tags.track.isEmpty()) tags.track = firstNumberPart(value);
                break;
            case "TYER":
            case "TDRC":
                if (tags.year.isEmpty()) tags.year = firstYearPart(value);
                break;
            case "TCON":
                if (tags.genre.isEmpty()) tags.genre = resolveGenre(value);
                break;
            default:
                break;
        }
    }

    private static String decodeText(byte[] body, int start, int size) {
        if (size < 1) return null;
        int encoding = body[start] & 0xFF;
        int textStart = start + 1;
        int textLen = size - 1;
        if (textLen <= 0) return "";
        try {
            switch (encoding) {
                case 1:
                    return new String(body, textStart, textLen, "UTF-16"); // с BOM, Java сама определит порядок байт
                case 2:
                    return new String(body, textStart, textLen, "UTF-16BE");
                case 3:
                    return new String(body, textStart, textLen, "UTF-8");
                default:
                    return new String(body, textStart, textLen, ISO_8859_1);
            }
        } catch (UnsupportedEncodingException e) {
            return null;
        }
    }

    private static void fillFromId3v1(byte[] v1, Tags tags) {
        try {
            String title = stripNullsAndTrim(new String(v1, 3, 30, ISO_8859_1));
            String artist = stripNullsAndTrim(new String(v1, 33, 30, ISO_8859_1));
            String album = stripNullsAndTrim(new String(v1, 63, 30, ISO_8859_1));
            String year = stripNullsAndTrim(new String(v1, 93, 4, ISO_8859_1));

            // ID3v1.1: если байт 125 нулевой, а байт 126 — нет, это номер трека.
            int track = -1;
            if (v1[125] == 0 && (v1[126] & 0xFF) != 0) {
                track = v1[126] & 0xFF;
            }
            int genreIndex = v1[127] & 0xFF;

            if (tags.title.isEmpty()) tags.title = title;
            if (tags.artist.isEmpty()) tags.artist = artist;
            if (tags.album.isEmpty()) tags.album = album;
            if (tags.year.isEmpty()) tags.year = year;
            if (tags.track.isEmpty() && track > 0) tags.track = String.valueOf(track);
            if (tags.genre.isEmpty() && genreIndex < ID3V1_GENRES.length) tags.genre = ID3V1_GENRES[genreIndex];
        } catch (UnsupportedEncodingException ignored) {
        }
    }

    // ==================== ЗАПИСЬ ====================

    /** Тег больше этого размера целиком в память не грузим — отказываемся от записи. */
    private static final long MAX_TAG_BYTES = 24L * 1024 * 1024;

    /** Один сырой фрейм ID3v2 — то, что сохраняем нетронутым при правке текстовых полей. */
    private static class RawFrame {
        final String id;
        final byte[] flags;
        final byte[] data;

        RawFrame(String id, byte[] flags, byte[] data) {
            this.id = id;
            this.flags = flags;
            this.data = data;
        }
    }

    /** Возвращает файлу mtime/права, которые были до атомарной подмены. */
    private static void restoreFileMetadata(File file, long lastModified,
                                            boolean readable, boolean writable, boolean executable) {
        try {
            if (lastModified > 0) file.setLastModified(lastModified);
            file.setReadable(readable, false);
            file.setWritable(writable, false);
            file.setExecutable(executable, false);
        } catch (Exception ignored) {
        }
    }

    /**
     * Переписывает тег в файле: свежий ID3v2 в начале + обновлённый
     * ID3v1.1-хвост в конце. Редактируются только шесть текстовых полей
     * (название, исполнитель, альбом, трек, год, жанр) — все остальные
     * фреймы старого тега (обложка APIC, текст песни, комментарии,
     * ReplayGain и т.д.) переносятся в новый тег без изменений.
     *
     * Версия нового тега: v2.4 остаётся v2.4 (фреймы копируются байт в
     * байт), всё остальное (v2.3, v2.2 и отсутствие тега) пишется как
     * v2.3; фреймы v2.2 при этом переводятся в формат v2.3.
     *
     * Порядок замены файла устроен так, чтобы оригинал не пострадал при
     * сбое: новый файл собирается рядом с оригиналом (или в кэше, если
     * папка недоступна для записи) и подменяется атомарным renameTo().
     * Только если это невозможно, перезапись идёт поверх оригинала — но
     * тогда сначала снимается резервная копия, результат сверяется по
     * контрольной сумме, а при расхождении оригинал восстанавливается.
     */
    public static boolean write(Context context, File file, Tags tags) {
        RandomAccessFile probe = null;
        File tempFile = null;
        File backupFile = null;
        boolean keepBackup = false;
        // renameTo()/перезапись создают новый inode — без этого терялись
        // mtime и POSIX-права исходного файла.
        long originalLastModified = file.lastModified();
        boolean originalReadable = file.canRead();
        boolean originalWritable = file.canWrite();
        boolean originalExecutable = file.canExecute();
        try {
            long oldLen = file.length();
            long oldId3v2Size = 0;
            int oldMajor = 0;
            int oldFlags = 0;
            int oldBodySize = 0;

            probe = new RandomAccessFile(file, "r");
            byte[] header = new byte[10];
            if (probe.read(header) == 10 && header[0] == 'I' && header[1] == 'D' && header[2] == '3') {
                oldMajor = header[3] & 0xFF;
                oldFlags = header[5] & 0xFF;
                oldBodySize = synchsafeToInt(header, 6);
                oldId3v2Size = 10L + oldBodySize;
                // ID3v2.4 может иметь необязательный 10-байтовый footer в
                // конце тега (флаг 0x10) — размер в заголовке его не
                // учитывает, значение нужно скорректировать отдельно.
                boolean hasFooter = oldMajor >= 4 && (oldFlags & 0x10) != 0;
                if (hasFooter) oldId3v2Size += 10;

                // Неизвестная версия тега, заголовок с размером за пределами
                // файла или гигантский тег — это либо повреждённый файл, либо
                // то, что мы не умеем безопасно переносить. Лучше отказаться.
                if (oldMajor < 2 || oldMajor > 4) return false;
                if (oldId3v2Size > oldLen || oldBodySize > MAX_TAG_BYTES) return false;
            }

            int destMajor = (oldMajor == 4) ? 4 : 3;
            List<RawFrame> preserved = new ArrayList<>();
            if (oldMajor >= 2) {
                byte[] body = new byte[oldBodySize];
                probe.seek(10);
                probe.readFully(body);
                preserved = collectPreservedFrames(body, oldMajor, destMajor, oldFlags);
            }

            boolean hasOldId3v1 = false;
            if (oldLen >= 128) {
                probe.seek(oldLen - 128);
                byte[] tail = new byte[3];
                probe.readFully(tail);
                hasOldId3v1 = tail[0] == 'T' && tail[1] == 'A' && tail[2] == 'G';
            }

            long audioStart = Math.min(oldId3v2Size, oldLen);
            long audioEnd = hasOldId3v1 ? oldLen - 128 : oldLen;
            if (audioEnd < audioStart) audioEnd = audioStart;
            long audioBytes = audioEnd - audioStart;

            // Защита от катастрофы: то, что мы считаем "началом аудио",
            // должно реально быть началом MP3-фрейма (0xFF, а у следующего
            // байта — три старших бита установлены; стандартная сигнатура
            // синхронизации MPEG, под неё попадают и Xing/LAME VBR-заголовки
            // — это обычные фреймы со служебными данными внутри). Если
            // сигнатуры нет — где-то в разборе тега мы промахнулись мимо
            // реального начала аудио, и продолжать не стоит — лучше
            // отказаться, чем испортить файл.
            if (audioBytes >= 2 && audioStart + 2 <= oldLen) {
                byte[] syncCheck = new byte[2];
                probe.seek(audioStart);
                probe.readFully(syncCheck);
                boolean looksLikeMpegFrame = (syncCheck[0] & 0xFF) == 0xFF && (syncCheck[1] & 0xE0) == 0xE0;
                if (!looksLikeMpegFrame) {
                    return false;
                }
            }

            probe.close();
            probe = null;

            byte[] newId3v2 = buildId3v2Tag(tags, preserved, destMajor);
            byte[] newId3v1 = buildId3v1Tag(tags);
            long expectedLen = newId3v2.length + audioBytes + newId3v1.length;

            tempFile = createTempNear(context, file, expectedLen);
            InputStream in = null;
            OutputStream out = null;
            try {
                in = new FileInputStream(file);
                out = new FileOutputStream(tempFile);
                out.write(newId3v2);
                skipFully(in, audioStart);
                copyRange(in, out, audioBytes);
                out.write(newId3v1);
            } finally {
                if (in != null) in.close();
                if (out != null) out.close();
            }

            // copyRange() молча останавливается на конце файла — если файл
            // за время работы стал короче (или чтение оборвалось), готовый
            // файл получится урезанным. Сверяем размер до того, как
            // трогать оригинал.
            if (tempFile.length() != expectedLen) {
                return false;
            }

            // 1) Лучший путь — атомарная подмена. Работает, если временный
            // файл лежит на той же файловой системе (то есть создан рядом
            // с оригиналом). renameTo() на Android/Linux сам заменяет
            // существующий файл-цель, оригинал при этом не удаляется заранее.
            File tempParent = tempFile.getParentFile();
            if (tempParent != null && tempParent.equals(file.getParentFile()) && tempFile.renameTo(file)) {
                restoreFileMetadata(file, originalLastModified, originalReadable,
                        originalWritable, originalExecutable);
                return true;
            }

            // 2) Перезапись поверх оригинала — только с резервной копией.
            backupFile = makeBackup(context, file);
            if (backupFile == null) {
                return false; // нет места или не удалось прочитать — не рискуем
            }

            if (copyFileContents(tempFile, file) && sameContents(tempFile, file)) {
                restoreFileMetadata(file, originalLastModified, originalReadable,
                        originalWritable, originalExecutable);
                return true;
            }
            restoreFromBackup(context, backupFile, file);

            // 3) Файл на съёмной SD-карте (Android 5–10) — через SAF, если
            // пользователь когда-то дал доступ к карте.
            if (context != null && SafStorageHelper.writeViaSaf(context, file, tempFile)
                    && sameContents(tempFile, file)) {
                restoreFileMetadata(file, originalLastModified, originalReadable,
                        originalWritable, originalExecutable);
                return true;
            }
            restoreFromBackup(context, backupFile, file);
            keepBackup = !sameContents(backupFile, file);
            return false;
        } catch (IOException e) {
            return false;
        } catch (SecurityException e) {
            return false;
        } catch (OutOfMemoryError e) {
            return false;
        } finally {
            if (probe != null) {
                try {
                    probe.close();
                } catch (IOException ignored) {
                }
            }
            if (tempFile != null && tempFile.exists()) {
                tempFile.delete(); // остался только если подмена выше не сработала
            }
            // Резервную копию стираем, только если оригинал точно в порядке.
            // Если откат тоже не удался — копия остаётся в кэше приложения.
            if (backupFile != null && !keepBackup) {
                backupFile.delete();
            }
        }
    }

    /**
     * Собирает фреймы старого тега, которые нужно сохранить: всё, кроме
     * шести редактируемых текстовых полей. Фреймы приводятся к формату
     * целевой версии (destMajor: 3 или 4). Разбор останавливается на
     * паддинге, на неправдоподобном ID или размере — то, что успели
     * прочитать до этого места, сохраняется.
     */
    private static List<RawFrame> collectPreservedFrames(byte[] body, int srcMajor, int destMajor, int tagFlags) {
        List<RawFrame> result = new ArrayList<>();
        boolean tagUnsync = (tagFlags & 0x80) != 0;

        // В v2.2/v2.3 флаг unsynchronisation относится ко всему телу тега
        // целиком — снимаем его до разбора. В v2.4 он применяется к
        // каждому фрейму отдельно (см. ниже).
        if (tagUnsync && srcMajor < 4) {
            body = deUnsynchronise(body);
        }

        int offset = 0;
        boolean hasExtendedHeader = (tagFlags & 0x40) != 0 && srcMajor >= 3;
        if (hasExtendedHeader && body.length >= 4) {
            long extSize = (srcMajor >= 4)
                    ? synchsafeToInt(body, 0)
                    : 4L + readUInt32(body, 0);
            offset = (int) Math.max(0, Math.min(extSize, body.length));
        }

        int idLen = (srcMajor == 2) ? 3 : 4;
        int headerLen = (srcMajor == 2) ? 6 : 10;
        int pos = offset;
        while (pos + headerLen <= body.length) {
            if (body[pos] == 0) break; // паддинг

            String srcId = asciiId(body, pos, idLen);
            if (srcId == null) break; // мусор вместо ID — дальше читать нельзя

            int size;
            if (srcMajor == 2) {
                size = readUInt24(body, pos + 3);
            } else if (srcMajor == 4) {
                size = readFrameSizeV24(body, pos + 4);
            } else {
                size = readUInt32(body, pos + 4);
            }
            int dataStart = pos + headerLen;
            if (size <= 0 || (long) dataStart + size > body.length) break;

            byte[] data = Arrays.copyOfRange(body, dataStart, dataStart + size);
            byte[] flags = new byte[]{0, 0};
            if (srcMajor >= 3) {
                flags[0] = body[pos + 8];
                flags[1] = body[pos + 9];
            }
            pos = dataStart + size;

            String id = srcId;
            if (srcMajor == 2) {
                id = mapV22FrameId(srcId);
                if (id == null) continue; // нет аналога в v2.3 — пропускаем
                if (id.equals("APIC")) {
                    data = convertV22Picture(data);
                    if (data == null) continue;
                }
            }

            if (isEditedFrameId(id)) continue;

            if (srcMajor == 4) {
                // Unsynchronisation в v2.4: либо флаг на самом фрейме, либо
                // флаг на всём теге. Снимаем один раз и сбрасываем флаг фрейма,
                // чтобы новый заголовок не обещал того, чего в данных уже нет.
                if ((flags[1] & 0x02) != 0 || tagUnsync) {
                    data = deUnsynchronise(data);
                    flags[1] = (byte) (flags[1] & ~0x02);
                }
            }

            result.add(new RawFrame(id, flags, data));
        }
        return result;
    }

    /** Фреймы, которые редактор пишет сам — старые значения отбрасываются. */
    private static boolean isEditedFrameId(String id) {
        return id.equals("TIT2") || id.equals("TPE1") || id.equals("TALB")
                || id.equals("TRCK") || id.equals("TYER") || id.equals("TDRC")
                || id.equals("TCON");
    }

    /** ID фрейма: только A–Z и 0–9, иначе null (признак мусора, а не фрейма). */
    private static String asciiId(byte[] body, int pos, int len) {
        char[] chars = new char[len];
        for (int i = 0; i < len; i++) {
            int b = body[pos + i] & 0xFF;
            boolean ok = (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9');
            if (!ok) return null;
            chars[i] = (char) b;
        }
        return new String(chars);
    }

    /**
     * Размер фрейма в v2.4 по стандарту synchsafe, но часть программ
     * (в частности, старые версии iTunes) писала обычное 32-битное число.
     * Если хотя бы в одном байте старший бит установлен, это точно не synchsafe.
     */
    private static int readFrameSizeV24(byte[] body, int offset) {
        boolean synchsafe = (body[offset] & 0x80) == 0 && (body[offset + 1] & 0x80) == 0
                && (body[offset + 2] & 0x80) == 0 && (body[offset + 3] & 0x80) == 0;
        return synchsafe ? synchsafeToInt(body, offset) : readUInt32(body, offset);
    }

    /** Обратная замена unsynchronisation: пара 0xFF 0x00 превращается обратно в 0xFF. */
    private static byte[] deUnsynchronise(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        for (int i = 0; i < data.length; i++) {
            out.write(data[i]);
            if ((data[i] & 0xFF) == 0xFF && i + 1 < data.length && data[i + 1] == 0) {
                i++; // пропускаем вставленный нулевой байт
            }
        }
        return out.toByteArray();
    }

    /** Соответствие 3-буквенных ID из v2.2 четырёхбуквенным из v2.3; null — аналога нет. */
    private static String mapV22FrameId(String id) {
        switch (id) {
            case "PIC": return "APIC";
            case "COM": return "COMM";
            case "ULT": return "USLT";
            case "TXX": return "TXXX";
            case "WXX": return "WXXX";
            case "UFI": return "UFID";
            case "POP": return "POPM";
            case "CNT": return "PCNT";
            case "TP2": return "TPE2";
            case "TP3": return "TPE3";
            case "TP4": return "TPE4";
            case "TPA": return "TPOS";
            case "TCM": return "TCOM";
            case "TCR": return "TCOP";
            case "TPB": return "TPUB";
            case "TLA": return "TLAN";
            case "TLE": return "TLEN";
            case "TKE": return "TKEY";
            case "TBP": return "TBPM";
            case "TT1": return "TIT1";
            case "TT3": return "TIT3";
            case "TEN": return "TENC";
            case "TSS": return "TSSE";
            case "TOT": return "TOAL";
            case "TOA": return "TOPE";
            case "TOF": return "TOFN";
            case "TXT": return "TEXT";
            case "TOL": return "TOLY";
            case "TRC": return "TSRC";
            case "TMT": return "TMED";
            case "TFT": return "TFLT";
            case "TDA": return "TDAT";
            case "TIM": return "TIME";
            case "TRD": return "TRDA";
            case "TSI": return "TSIZ";
            case "WAF": return "WOAF";
            case "WAR": return "WOAR";
            case "WAS": return "WOAS";
            case "WCM": return "WCOM";
            case "WCP": return "WCOP";
            case "WPB": return "WPUB";
            case "GEO": return "GEOB";
            case "IPL": return "IPLS";
            default: return null;
        }
    }

    /**
     * PIC (v2.2): кодировка, 3 буквы формата, тип, описание, данные.
     * APIC (v2.3): кодировка, MIME-строка с нулём, тип, описание, данные.
     */
    private static byte[] convertV22Picture(byte[] data) {
        if (data.length < 6) return null;
        String mime;
        String fmt = new String(new char[]{(char) (data[1] & 0xFF), (char) (data[2] & 0xFF), (char) (data[3] & 0xFF)});
        if (fmt.equalsIgnoreCase("JPG")) mime = "image/jpeg";
        else if (fmt.equalsIgnoreCase("PNG")) mime = "image/png";
        else return null; // экзотический формат — не рискуем гадать MIME
        try {
            byte[] mimeBytes = mime.getBytes(US_ASCII);
            ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 16);
            out.write(data[0]);                  // кодировка описания
            out.write(mimeBytes);
            out.write(0);
            out.write(data, 4, data.length - 4); // тип, описание, данные картинки
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Временный файл для нового содержимого. Сначала пробуем ту же папку,
     * что и у оригинала (скрытое имя с точкой, чтобы медиасканер его не
     * подхватил) — тогда подмена будет атомарным переименованием. Если
     * папка недоступна для записи (типично для SD-карты на Android 5–10)
     * или в ней мало места — кэш приложения, он доступен всегда.
     */
    private static File createTempNear(Context context, File target, long neededBytes) throws IOException {
        long needed = neededBytes + 64 * 1024;
        File dir = target.getParentFile();
        if (dir != null && dir.canWrite() && dir.getUsableSpace() > needed) {
            try {
                return File.createTempFile(".holotag", ".tmp", dir);
            } catch (IOException ignored) {
            } catch (SecurityException ignored) {
            }
        }
        File cacheDir = context != null ? context.getCacheDir() : dir;
        if (cacheDir == null || cacheDir.getUsableSpace() < needed) {
            throw new IOException("Not enough free space for temporary file");
        }
        return File.createTempFile("tagedit", ".tmp", cacheDir);
    }

    /** Копия оригинала в кэше приложения; null, если места не хватает или копирование не удалось. */
    private static File makeBackup(Context context, File original) {
        File cacheDir = context != null ? context.getCacheDir() : original.getParentFile();
        if (cacheDir == null || cacheDir.getUsableSpace() < original.length() + 64 * 1024) {
            return null;
        }
        File backup = null;
        try {
            backup = File.createTempFile("tagbackup", ".bak", cacheDir);
            if (copyFileContents(original, backup) && sameContents(original, backup)) {
                return backup;
            }
        } catch (IOException ignored) {
        }
        if (backup != null) backup.delete();
        return null;
    }

    /** Возвращает оригинал из резервной копии, если он отличается от неё (обычная запись, затем SAF). */
    private static void restoreFromBackup(Context context, File backup, File file) {
        if (sameContents(backup, file)) return;
        if (copyFileContents(backup, file) && sameContents(backup, file)) return;
        if (context != null) {
            SafStorageHelper.writeViaSaf(context, file, backup);
        }
    }

    /** Одинаковы ли два файла: сравниваем размер и CRC32. При любой ошибке чтения — false. */
    private static boolean sameContents(File a, File b) {
        if (a.length() != b.length()) return false;
        try {
            return crc32(a) == crc32(b);
        } catch (IOException e) {
            return false;
        }
    }

    private static long crc32(File f) throws IOException {
        CRC32 crc = new CRC32();
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[16 * 1024];
            int read;
            while ((read = in.read(buf)) >= 0) {
                crc.update(buf, 0, read);
            }
        } finally {
            if (in != null) in.close();
        }
        return crc.getValue();
    }

    /** Копирует содержимое src поверх dst, не удаляя dst заранее — резервный путь, если renameTo() отказал. */
    private static boolean copyFileContents(File src, File dst) {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst); // усечёт и перезапишет dst, сам dst как файл не удаляется
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) >= 0) {
                out.write(buf, 0, read);
            }
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try {
                if (in != null) in.close();
            } catch (IOException ignored) {
            }
            try {
                if (out != null) out.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Собирает новый ID3v2-тег: сначала свежие текстовые поля, затем все
     * сохранённые фреймы старого тега (обложка и прочее). Флаги заголовка
     * пустые: unsynchronisation и расширенный заголовок мы не пишем.
     */
    private static byte[] buildId3v2Tag(Tags tags, List<RawFrame> preserved, int destMajor) throws IOException {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        writeTextFrame(frames, "TIT2", tags.title, destMajor);
        writeTextFrame(frames, "TPE1", tags.artist, destMajor);
        writeTextFrame(frames, "TALB", tags.album, destMajor);
        writeTextFrame(frames, "TRCK", tags.track, destMajor);
        // В v2.4 дата живёт во фрейме TDRC, а TYER там уже не существует.
        writeTextFrame(frames, destMajor == 4 ? "TDRC" : "TYER", tags.year, destMajor);
        writeTextFrame(frames, "TCON", tags.genre, destMajor);
        for (RawFrame f : preserved) {
            frames.write(f.id.getBytes(US_ASCII));
            frames.write(destMajor == 4 ? intToSynchsafe(f.data.length) : intToUInt32(f.data.length));
            frames.write(f.flags);
            frames.write(f.data);
        }
        byte[] frameBytes = frames.toByteArray();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'I', 'D', '3', (byte) destMajor, 0, 0}); // версия, ревизия 0, флагов нет
        out.write(intToSynchsafe(frameBytes.length));
        out.write(frameBytes);
        return out.toByteArray();
    }

    private static void writeTextFrame(ByteArrayOutputStream out, String id, String value, int destMajor) throws IOException {
        if (value == null) return;
        value = value.trim();
        if (value.isEmpty()) return;

        byte[] data;
        if (isLatin1Safe(value)) {
            byte[] textBytes = value.getBytes(ISO_8859_1);
            data = new byte[1 + textBytes.length];
            data[0] = 0; // encoding = ISO-8859-1
            System.arraycopy(textBytes, 0, data, 1, textBytes.length);
        } else {
            // Кириллица и любой другой текст вне Latin-1 — UTF-16 с BOM,
            // иначе он был бы либо потерян, либо превратился в "?????".
            // Кодировка 1 допустима и в v2.3, и в v2.4.
            byte[] utf16Bytes = value.getBytes("UTF-16");
            data = new byte[1 + utf16Bytes.length];
            data[0] = 1; // encoding = UTF-16
            System.arraycopy(utf16Bytes, 0, data, 1, utf16Bytes.length);
        }

        out.write(id.getBytes(US_ASCII));
        // В ID3v2.3 размер фрейма — обычное число, в ID3v2.4 — synchsafe.
        out.write(destMajor == 4 ? intToSynchsafe(data.length) : intToUInt32(data.length));
        out.write(new byte[]{0, 0}); // флаги фрейма
        out.write(data);
    }

    private static byte[] buildId3v1Tag(Tags tags) throws UnsupportedEncodingException {
        byte[] tag = new byte[128];
        Arrays.fill(tag, (byte) 0);
        tag[0] = 'T';
        tag[1] = 'A';
        tag[2] = 'G';
        putLatin1Field(tag, 3, 30, tags.title);
        putLatin1Field(tag, 33, 30, tags.artist);
        putLatin1Field(tag, 63, 30, tags.album);
        putLatin1Field(tag, 93, 4, tags.year);
        // Комментарий (байты 97..126) оставляем пустым, но для ID3v1.1
        // используем последний его байт под номер трека — байт перед ним
        // остаётся нулевым, это и есть признак версии 1.1.
        int track = parseIntSafe(tags.track);
        if (track > 0 && track <= 255) {
            tag[126] = (byte) track;
        }
        int genreIndex = findGenreIndex(tags.genre);
        tag[127] = (byte) (genreIndex >= 0 ? genreIndex : 255); // 255 — общепринятое "жанр не задан"
        return tag;
    }

    private static void putLatin1Field(byte[] tag, int offset, int maxLen, String value) throws UnsupportedEncodingException {
        if (value == null || value.isEmpty()) return;
        // ID3v1 не поддерживает Unicode в принципе — для кириллицы и т.п.
        // символы вне Latin-1 заменяются на '?'. Полноценная версия тега
        // всё равно хранится в ID3v2, который современные плееры читают
        // в приоритете; этот хвост — только для совместимости со старыми.
        StringBuilder safe = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            safe.append(c <= 0xFF ? c : '?');
        }
        byte[] bytes = safe.toString().getBytes(ISO_8859_1);
        int len = Math.min(bytes.length, maxLen);
        System.arraycopy(bytes, 0, tag, offset, len);
    }

    // ==================== Общие утилиты ====================

    private static void skipFully(InputStream in, long count) throws IOException {
        long remaining = count;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int read = in.read(buf, 0, toRead);
            if (read < 0) break;
            remaining -= read;
        }
    }

    private static void copyRange(InputStream in, OutputStream out, long count) throws IOException {
        long remaining = count;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int read = in.read(buf, 0, toRead);
            if (read < 0) break;
            out.write(buf, 0, read);
            remaining -= read;
        }
    }

    private static boolean isLatin1Safe(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 0xFF) return false;
        }
        return true;
    }

    private static String stripNullsAndTrim(String s) {
        return s.replace("\u0000", "").trim();
    }

    private static String firstNumberPart(String value) {
        // "5/12" -> "5"
        int slash = value.indexOf('/');
        String part = slash >= 0 ? value.substring(0, slash) : value;
        return part.trim();
    }

    private static String firstYearPart(String value) {
        // TDRC в v2.4 может быть полной датой ISO8601 ("2001-05-12") — берём первые 4 цифры.
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < value.length() && digits.length() < 4; i++) {
            char c = value.charAt(i);
            if (Character.isDigit(c)) digits.append(c);
            else if (digits.length() > 0) break;
        }
        return digits.toString();
    }

    private static int parseIntSafe(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /** TCON часто хранит жанр как "(17)" или "(17)Rock" — числовая ссылка на список ID3v1. */
    private static String resolveGenre(String value) {
        value = value.trim();
        if (value.startsWith("(")) {
            int close = value.indexOf(')');
            if (close > 1) {
                String numberPart = value.substring(1, close);
                try {
                    int index = Integer.parseInt(numberPart);
                    String rest = value.substring(close + 1).trim();
                    if (!rest.isEmpty()) return rest;
                    if (index >= 0 && index < ID3V1_GENRES.length) return ID3V1_GENRES[index];
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return value;
    }

    private static int findGenreIndex(String genre) {
        if (genre == null || genre.trim().isEmpty()) return -1;
        for (int i = 0; i < ID3V1_GENRES.length; i++) {
            if (ID3V1_GENRES[i].equalsIgnoreCase(genre.trim())) return i;
        }
        return -1;
    }

    static int synchsafeToInt(byte[] data, int offset) {
        return ((data[offset] & 0x7F) << 21) | ((data[offset + 1] & 0x7F) << 14)
                | ((data[offset + 2] & 0x7F) << 7) | (data[offset + 3] & 0x7F);
    }

    private static byte[] intToSynchsafe(int value) {
        return new byte[]{
                (byte) ((value >> 21) & 0x7F),
                (byte) ((value >> 14) & 0x7F),
                (byte) ((value >> 7) & 0x7F),
                (byte) (value & 0x7F)
        };
    }

    private static int readUInt24(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 16) | ((data[offset + 1] & 0xFF) << 8) | (data[offset + 2] & 0xFF);
    }

    private static int readUInt32(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }

    private static byte[] intToUInt32(int value) {
        return new byte[]{
                (byte) ((value >> 24) & 0xFF),
                (byte) ((value >> 16) & 0xFF),
                (byte) ((value >> 8) & 0xFF),
                (byte) (value & 0xFF)
        };
    }

    // Стандартные 80 жанров ID3v1 (список Мичаэля Мутшлера) — этого достаточно
    // для "простого" редактора; расширенный Winamp-список (до 191) не включаем.
    private static final String[] ID3V1_GENRES = {
            "Blues", "Classic Rock", "Country", "Dance", "Disco", "Funk", "Grunge",
            "Hip-Hop", "Jazz", "Metal", "New Age", "Oldies", "Other", "Pop", "R&B",
            "Rap", "Reggae", "Rock", "Techno", "Industrial", "Alternative", "Ska",
            "Death Metal", "Pranks", "Soundtrack", "Euro-Techno", "Ambient",
            "Trip-Hop", "Vocal", "Jazz+Funk", "Fusion", "Trance", "Classical",
            "Instrumental", "Acid", "House", "Game", "Sound Clip", "Gospel",
            "Noise", "AlternRock", "Bass", "Soul", "Punk", "Space", "Meditative",
            "Instrumental Pop", "Instrumental Rock", "Ethnic", "Gothic",
            "Darkwave", "Techno-Industrial", "Electronic", "Pop-Folk",
            "Eurodance", "Dream", "Southern Rock", "Comedy", "Cult", "Gangsta",
            "Top 40", "Christian Rap", "Pop/Funk", "Jungle", "Native US",
            "Cabaret", "New Wave", "Psychedelic", "Rave", "Showtunes", "Trailer",
            "Lo-Fi", "Tribal", "Acid Punk", "Acid Jazz", "Polka", "Retro",
            "Musical", "Rock & Roll", "Hard Rock"
    };
}
