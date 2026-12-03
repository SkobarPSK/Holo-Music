package com.github.skobarpsk.holomusic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.AsyncTask;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.os.IBinder;
import android.os.PowerManager;
import android.widget.Toast;

import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.AlbumArtLoader;
import com.github.skobarpsk.holomusic.util.QueuePersist;
import com.github.skobarpsk.holomusic.util.SleepTimer;

import java.util.ArrayList;
import java.util.List;

/**
 * Сервис фонового воспроизведения. Один MediaPlayer, простая очередь треков
 * в статических полях — без ContentProvider/БД, чтобы не усложнять.
 *
 * На API 21+ подключаем android.media.session.MediaSession и уведомление
 * в стиле Notification.MediaStyle — система сама рисует обложку, компактные
 * кнопки и (на новых Android) прогресс-бар. На более старых версиях остаётся
 * простое уведомление с тремя кнопками, как раньше — оба класса входят
 * в стандартный SDK, сторонних библиотек не требуется.
 *
 * Экран NowPlaying управляет плеером через bindService() и интерфейс PlayerBinder.
 */
public class PlayerService extends Service {

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }


    public static final String ACTION_TOGGLE_PLAY = "com.github.skobarpsk.holomusic.TOGGLE_PLAY";
    public static final String ACTION_PLAY = "com.github.skobarpsk.holomusic.PLAY";
    public static final String ACTION_PAUSE = "com.github.skobarpsk.holomusic.PAUSE";
    public static final String ACTION_NEXT = "com.github.skobarpsk.holomusic.NEXT";
    public static final String ACTION_PREVIOUS = "com.github.skobarpsk.holomusic.PREVIOUS";
    public static final String ACTION_STOP = "com.github.skobarpsk.holomusic.STOP";
    public static final String ACTION_START_QUEUE = "com.github.skobarpsk.holomusic.START_QUEUE";

    public static final int REPEAT_OFF = 0;
    public static final int REPEAT_ALL = 1;
    public static final int REPEAT_ONE = 2;

    private static final int NOTIFICATION_ID = 1;
    private static final String CHANNEL_ID = "holo_music_playback";
    private static final int ART_TARGET_SIZE = 400;

    // Очередь общая для всего приложения — простой статический стейт.
    private static final List<Song> queue = new ArrayList<>();
    private static int currentIndex = -1;
    private static boolean shuffle = false;
    private static int repeatMode = REPEAT_OFF;

    // Честный shuffle без повторов: "мешок" ещё не сыгранных индексов
    // (перемешивается заново только когда опустеет) + история фактически
    // сыгранных треков для корректной работы "предыдущий" внутри shuffle.
    // Раньше next() под shuffle делал Random().nextInt(queue.size()) на
    // каждый шаг — то есть каждый трек мог выпасть повторно в любой момент;
    // на небольшой библиотеке повторы вылезали почти сразу (см. парадокс
    // дней рождения). Мешок гарантирует, что все треки сыграют по разу,
    // прежде чем какой-либо начнёт повторяться.
    private static final List<Integer> shuffleBag = new ArrayList<>();
    private static final List<Integer> shuffleHistory = new ArrayList<>();
    private static int shuffleHistoryPos = -1;
    private static final java.util.Random RANDOM = new java.util.Random();

    private MediaPlayer mediaPlayer;
    private volatile boolean playerPrepared = false;
    // true между prepareAsync() и onPrepared()/onError() — нужно, чтобы
    // отличить "плеер ещё грузится" от "плеер в ошибке/не создан": в первом
    // случае нажатие Play нужно игнорировать, во втором — перезапустить трек.
    private boolean preparing = false;
    // Сколько треков подряд не удалось открыть. Защита от бесконечного
    // перебора очереди, где все файлы битые/удалены (особенно под REPEAT_ALL).
    private int consecutiveErrors = 0;
    // Находится ли сервис сейчас в foreground-режиме — на паузе мы его
    // снимаем, чтобы уведомление можно было смахнуть.
    private boolean foregroundActive = false;
    // Позиция (мс), сохранённая QueuePersist при последнем завершении —
    // используется только один раз: seekTo() в onPrepared() после
    // восстановления очереди, затем сбрасывается в 0.
    private int lastRestoredPositionMs = 0;
    // Пока идёт асинхронное восстановление очереди, нажатие Play/паузы с
    // гарнитуры может прийти раньше, чем очередь появится. Раньше такое
    // нажатие просто терялось (togglePlayPause на пустой очереди — no-op).
    private boolean restoreInProgress = false;
    private boolean pendingPlayAfterRestore = false;
    // Увеличивается в stop(): уже запущенное фоновое восстановление очереди
    // (onCreate) по возвращении увидит другое число и ничего не вернёт —
    // иначе после явного Stop очередь могла «воскреснуть» из старого снимка.
    private int restoreGeneration = 0;

    // ---------- Таймер сна ----------
    private final SleepTimer sleepTimer = new SleepTimer(new SleepTimer.Callback() {
        @Override
        public void onFadeStep(float volume) {
            setPlayerVolume(volume);
        }

        @Override
        public void onTimerFinished() {
            if (isPlaying()) togglePlayPause();
            setPlayerVolume(1f); // следующий Play должен быть на полной громкости
        }
    });

    // ---------- Эквалайзер / бас / громкость ----------
    // Привязаны к общему audioSessionId, а не к конкретному MediaPlayer —
    // мы пересоздаём MediaPlayer на каждый трек (releasePlayer() + new
    // MediaPlayer()), но если все они используют один и тот же
    // audioSessionId, один раз созданные эффекты продолжают действовать на
    // любой новый MediaPlayer с этим ID без пересоздания самих эффектов.
    private int audioSessionId = 0;
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private LoudnessEnhancer loudnessEnhancer;
    private final IBinder binder = new PlayerBinder();
    private PlaybackListener listener;
    private final Handler progressHandler = new Handler();

    private MediaSession mediaSession;
    private Bitmap currentArt;

    // ---------- Аудиофокус и наушники ----------
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest; // только API 26+
    private boolean resumeOnFocusGain = false;
    private boolean duckedVolume = false;
    private BroadcastReceiver noisyReceiver;
    private boolean noisyReceiverRegistered = false;

    private final AudioManager.OnAudioFocusChangeListener focusChangeListener =
            new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    switch (focusChange) {
                        case AudioManager.AUDIOFOCUS_LOSS:
                            // Фокус отобрали насовсем (другое приложение начало
                            // играть музыку) — ставим на паузу и не пытаемся
                            // возобновиться сами.
                            resumeOnFocusGain = false;
                            if (isPlaying()) togglePlayPause();
                            break;
                        case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                            // Временная потеря (например, звонок) — пауза,
                            // но запоминаем, что надо возобновить после AUDIOFOCUS_GAIN.
                            resumeOnFocusGain = isPlaying();
                            if (isPlaying()) togglePlayPause();
                            break;
                        case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                            // Короткий звук (уведомление другого приложения) —
                            // не пауза, а приглушение громкости.
                            if (mediaPlayer != null && playerPrepared) {
                                mediaPlayer.setVolume(0.2f, 0.2f);
                                duckedVolume = true;
                            }
                            break;
                        case AudioManager.AUDIOFOCUS_GAIN:
                            if (duckedVolume && mediaPlayer != null && playerPrepared) {
                                mediaPlayer.setVolume(1f, 1f);
                                duckedVolume = false;
                            }
                            if (resumeOnFocusGain) {
                                resumeOnFocusGain = false;
                                if (!isPlaying()) togglePlayPause();
                            }
                            break;
                    }
                }
            };

    /** Запрашивает аудиофокус перед стартом воспроизведения. Без него по правилам Android играть не стоит. */
    private boolean requestAudioFocus() {
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        }
        if (audioManager == null) return true; // сервис недоступен — не блокируем воспроизведение

        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest == null) {
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusChangeListener)
                        .build();
            }
            result = audioManager.requestAudioFocus(audioFocusRequest);
        } else {
            //noinspection deprecation
            result = audioManager.requestAudioFocus(focusChangeListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonAudioFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        } else {
            //noinspection deprecation
            audioManager.abandonAudioFocus(focusChangeListener);
        }
    }

    private void registerNoisyReceiverIfNeeded() {
        if (noisyReceiverRegistered) return;
        if (noisyReceiver == null) {
            noisyReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    // Наушники выдернули (или Bluetooth-гарнитура отключилась) —
                    // без этого музыка продолжила бы играть вслух на динамик.
                    if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction()) && isPlaying()) {
                        togglePlayPause();
                    }
                }
            };
        }
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        noisyReceiverRegistered = true;
    }

    private void unregisterNoisyReceiver() {
        if (noisyReceiverRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (Exception ignored) {
            }
            noisyReceiverRegistered = false;
        }
    }

    public class PlayerBinder extends Binder {
        PlayerService getService() {
            return PlayerService.this;
        }
    }

    /** Запуск новой очереди воспроизведения из любого экрана списка треков. */
    public static void playQueue(Context context, List<Song> songs, int startIndex) {
        // Новую очередь строим уже с учётом сохранённых shuffle/repeat:
        // onCreate() сервиса отработает только после startService(), а
        // resetShuffleState() ниже должен знать, включён ли shuffle, чтобы
        // сразу собрать корректный мешок.
        shuffle = SortPrefs.isShuffle(context);
        repeatMode = SortPrefs.getRepeatMode(context);
        // Новая очередь — старое сохранённое состояние уже не актуально.
        // Новое состояние запишет QueuePersist.save() из onPrepared.
        QueuePersist.clear(context);
        queue.clear();
        queue.addAll(songs);
        currentIndex = startIndex;
        resetShuffleState();

        Intent intent = new Intent(context, PlayerService.class);
        intent.setAction(ACTION_START_QUEUE);
        context.startService(intent);
    }

    /** Сбрасывает мешок и историю shuffle — вызывается на новую очередь и при включении shuffle. */
    private static void resetShuffleState() {
        shuffleBag.clear();
        shuffleHistory.clear();
        if (currentIndex >= 0) {
            shuffleHistory.add(currentIndex);
        }
        shuffleHistoryPos = shuffleHistory.size() - 1;
        if (shuffle) {
            // Мешок строим сразу, а не лениво на первом "дальше": иначе
            // экран очереди до первого переключения показывал бы только
            // текущий трек, а первый refill потом включал бы в мешок и
            // уже играющий трек (он сыграл бы второй раз в том же раунде).
            for (int i = 0; i < queue.size(); i++) {
                if (i != currentIndex) shuffleBag.add(i);
            }
            java.util.Collections.shuffle(shuffleBag);
        }
    }

    /** Подрезает историю shuffle, чтобы она не росла бесконечно на REPEAT_ALL. */
    private static void trimShuffleHistory() {
        int max = Math.max(queue.size(), 1) * 2;
        while (shuffleHistory.size() > max) {
            shuffleHistory.remove(0);
            shuffleHistoryPos--;
        }
        if (shuffleHistoryPos < 0) shuffleHistoryPos = shuffleHistory.size() - 1;
    }

    /** После вставки трека в позицию insertAt все индексы >= insertAt в мешке и истории сдвигаются на +1. */
    private static void shiftShuffleIndices(int insertAt) {
        for (int i = 0; i < shuffleBag.size(); i++) {
            if (shuffleBag.get(i) >= insertAt) shuffleBag.set(i, shuffleBag.get(i) + 1);
        }
        for (int i = 0; i < shuffleHistory.size(); i++) {
            if (shuffleHistory.get(i) >= insertAt) shuffleHistory.set(i, shuffleHistory.get(i) + 1);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Shuffle/repeat раньше были только статическими полями и сбрасывались
        // при смерти процесса. Теперь они сохраняются в SortPrefs и читаются
        // при каждом создании сервиса.
        shuffle = SortPrefs.isShuffle(this);
        repeatMode = SortPrefs.getRepeatMode(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            setupMediaSession();
            reserveAudioSession();
        } else {
            // (ветка для API 16-20 — ниже)
            // API 16–20: MediaSession недоступна, но кнопки гарнитуры всё
            // равно нужно ловить. registerMediaButtonEventReceiver() сообщает
            // системе, что именно наш ресивер должен получать события первым
            // (система выстраивает стек: последний зарегистрированный —
            // первый в очереди). Без этого вызова на большинстве устройств
            // кнопка паузы просто не работает.
            ComponentName receiver = new ComponentName(this, MediaButtonReceiver.class);
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                //noinspection deprecation
                am.registerMediaButtonEventReceiver(receiver);
            }
        }

        // Восстанавливаем очередь и позицию после убийства процесса системой.
        // Делаем это здесь (в onCreate), а не в onStartCommand, чтобы при
        // первом же bind() с любого экрана интерфейс увидел «был такой-то трек»
        // ещё до того, как пользователь нажмёт Play. Сами треки восстанавливаем
        // в тихом режиме — без autostart, чтобы не включать музыку неожиданно.
        //
        // КРИТИЧНО: делаем это асинхронно. onCreate() сервиса выполняется на
        // главном потоке и вызывается синхронно из первого bindService() —
        // то есть прямо на старте приложения, ещё до того, как откроется
        // первый экран. Раньше здесь был синхронный вызов QueuePersist.restore(),
        // который бил по MediaStore по одному запросу на каждый трек в
        // сохранённой очереди — на библиотеке с сотней с лишним треков в
        // очереди это ощущалось как многосекундное зависание на старте
        // (приложение просто не могло отрисовать первый кадр, пока главный
        // поток был занят). Теперь запрос и так один батч вместо N (см.
        // MediaScanner.getSongsByPaths), но даже один IPC-запрос к
        // ContentResolver не должен выполняться на главном потоке.
        registerScreenReceiver();
        // Если процесс убили, пока плеер на блокировке подменял тайм-аут экрана,
        // вернём исходное значение (при живом LockScreenActivity не трогаем).
        if (!LockScreenActivity.showing) {
            com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.restore(this);
        }
        if (queue.isEmpty()) {
            restoreInProgress = true;
            final int generation = restoreGeneration;
            new AsyncTask<Void, Void, QueuePersist.Restored>() {
                @Override
                protected QueuePersist.Restored doInBackground(Void... voids) {
                    return QueuePersist.restore(PlayerService.this);
                }

                @Override
                protected void onPostExecute(QueuePersist.Restored saved) {
                    if (generation != restoreGeneration) return; // за это время был явный Stop
                    restoreInProgress = false;
                    boolean pendingPlay = pendingPlayAfterRestore;
                    pendingPlayAfterRestore = false;
                    // Пока задача выполнялась, пользователь мог успеть сам
                    // запустить воспроизведение (playQueue из списка) —
                    // тогда queue уже не пуста, и восстановленное старое
                    // состояние только помешало бы, затерев свежий выбор.
                    if (saved == null || saved.queue.isEmpty() || !queue.isEmpty()) {
                        // Очередь уже запущена вручную — отложенное нажатие
                        // Play уже не нужно, playQueue сам начал играть.
                        return;
                    }
                    queue.addAll(saved.queue);
                    currentIndex = saved.index;
                    lastRestoredPositionMs = saved.positionMs;
                    resetShuffleState();
                    // onTrackChanged(), а не onPlaybackStateChanged() — у нас
                    // появился новый текущий трек (которого не было), а не
                    // просто сменилось play/pause. Мини-плеер в BaseActivity
                    // перерисовывает название/обложку именно по этому колбэку.
                    if (listener != null) listener.onTrackChanged();
                    if (pendingPlay) togglePlayPause();
                }
            }.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
        }
    }

    /**
     * На API 21+ можно зарезервировать audioSessionId ещё до старта
     * воспроизведения через AudioManager.generateAudioSessionId() и сразу
     * создать на нём Equalizer/BassBoost/LoudnessEnhancer. Раньше сессия
     * бралась только из player.getAudioSessionId() внутри attachAudioSession(),
     * то есть эффекты появлялись только после первого реально запущенного
     * трека — до этого экран настроек эквалайзера был вынужден показывать
     * полосы как "недоступные", хотя на самом деле они просто ещё не были
     * созданы. Теперь они готовы сразу, как только сервис создан (то есть
     * как только что-либо к нему привязалось), а первый реальный MediaPlayer
     * в attachAudioSession() просто подключается к уже готовой сессии через
     * setAudioSessionId() — ветка "audioSessionId == 0" там больше не
     * сработает. На API < 21 generateAudioSessionId() недоступен, поэтому
     * там поведение прежнее: сессия появляется только с первым проигранным треком.
     */
    private void reserveAudioSession() {
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        }
        if (audioManager == null) return;
        try {
            audioSessionId = audioManager.generateAudioSessionId();
            initAudioEffects(audioSessionId);
        } catch (Exception ignored) {
            audioSessionId = 0;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_START_QUEUE.equals(action)) {
                consecutiveErrors = 0;
                // Новая очередь с экрана списка — не продолжаем с позиции
                // предыдущего restore (иначе «давно забытый» трек стартует
                // с чужой lastRestoredPositionMs).
                lastRestoredPositionMs = 0;
                pendingPlayAfterRestore = false;
                playCurrent();
            } else if (ACTION_TOGGLE_PLAY.equals(action)) {
                if (queue.isEmpty() && restoreInProgress) {
                    // Очередь ещё восстанавливается в фоне — запомним нажатие
                    // и выполним его сразу после restore, иначе оно потеряется.
                    pendingPlayAfterRestore = true;
                } else {
                    togglePlayPause();
                }
            } else if (ACTION_PLAY.equals(action)) {
                if (queue.isEmpty() && restoreInProgress) {
                    pendingPlayAfterRestore = true;
                } else if (!isPlaying()) {
                    togglePlayPause();
                }
            } else if (ACTION_PAUSE.equals(action)) {
                if (isPlaying()) togglePlayPause();
            } else if (ACTION_NEXT.equals(action)) {
                next();
            } else if (ACTION_PREVIOUS.equals(action)) {
                previous();
            } else if (ACTION_STOP.equals(action)) {
                stop();
            }
        }
        return START_NOT_STICKY;
    }

    public void setListener(PlaybackListener l) {
        this.listener = l;
        // Таймер прогресса на паузе остановлен, поэтому экран, который
        // только что подключился (поворот, возврат в приложение), сам
        // позицию не получит — отдаём её сразу.
        if (l != null && mediaPlayer != null && playerPrepared) {
            l.onProgress(getCurrentPosition(), getDuration());
        }
        // Пока экрана не было, таймер сам себя остановил — запускаем заново.
        if (l != null && (isPlaying() || preparing)) {
            scheduleProgress();
        }
    }

    /**
     * Снимает слушателя, только если он всё ещё совпадает с l. Раньше
     * onStop() экрана вызывал setListener(null) безусловно — но при переходе
     * MainActivity -> NowPlayingActivity оба экрана на короткое время "живы"
     * одновременно (Android запускает новый экран раньше, чем останавливает
     * старый). Если NowPlayingActivity успевала зарегистрироваться первой,
     * а MainActivity.onStop() срабатывал позже — она затирала уже актуального
     * слушателя обратно в null. Действия (пауза/next/shuffle) при этом
     * реально выполнялись в сервисе, но колбэк никто не получал — экран
     * и мини-плеер переставали обновлять иконки/текст. Сравнение по ссылке
     * перед очисткой убирает эту гонку.
     */
    public void clearListener(PlaybackListener l) {
        if (this.listener == l) {
            this.listener = null;
        }
    }

    // ---------- Управление воспроизведением ----------

    private void playCurrent() {
        if (currentIndex < 0 || currentIndex >= queue.size()) return;
        final Song song = queue.get(currentIndex);

        if (!requestAudioFocus()) {
            // Фокус не дали (например, другое приложение играет эксклюзивно) —
            // по правилам Android в этом случае играть не начинаем.
            return;
        }
        registerNoisyReceiverIfNeeded();

        releasePlayer();
        final MediaPlayer player = new MediaPlayer();
        mediaPlayer = player;
        playerPrepared = false;
        preparing = true;

        try {
            attachAudioSession(player);
            // Без wake lock на части прошивок при погашенном экране CPU
            // засыпает и воспроизведение с локального файла подвисает
            // (разрешение WAKE_LOCK в манифесте уже есть).
            try {
                player.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            } catch (Exception ignored) {
            }
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            // На Android 10+ (API 29) прямой доступ к файлам по пути из
            // MediaStore.DATA постепенно закрывается: MANAGE_EXTERNAL_STORAGE
            // пока спасает, но при переходе на targetSdk 30+ это сломается
            // полностью. Content URI через MediaStore устойчив к любому
            // targetSdk и не требует файловых разрешений совсем.
            // На API 16–28 song.path всё ещё надёжнее: ContentResolver на
            // некоторых старых прошивках не умеет открывать аудио-URI через
            // MediaPlayer.setDataSource(Context, Uri) — падает с IOException.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && song.id > 0) {
                android.net.Uri uri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id);
                player.setDataSource(getApplicationContext(), uri);
            } else {
                player.setDataSource(song.path);
            }

            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    // Пока файл готовился асинхронно, пользователь мог успеть
                    // нажать next/previous ещё раз — тогда releasePlayer()
                    // уже отпустил именно этот mp и создал новый. Сравниваем
                    // по ссылке с текущим активным плеером: если это уже не
                    // он, просто ничего не делаем (повторный release() не
                    // нужен и не безопасен — mp уже освобождён).
                    if (mp != mediaPlayer) return;
                    playerPrepared = true;
                    preparing = false;
                    consecutiveErrors = 0;
                    // Если это первый трек после восстановления очереди при
                    // убийстве процесса — перематываем на сохранённую позицию
                    // (seekTo безопасен после prepare, до start).
                    if (lastRestoredPositionMs > 0) {
                        mp.seekTo(lastRestoredPositionMs);
                        lastRestoredPositionMs = 0;
                    }
                    mp.start();
                    // Сохраняем состояние очереди сразу после успешного старта
                    // нового трека (indext + position=0), чтобы после убийства
                    // процесса восстановиться на этом же треке с начала.
                    QueuePersist.save(PlayerService.this, queue, currentIndex, 0);
                    updateSessionPlaybackState(true);
                    if (listener != null) listener.onPlaybackStateChanged(true);
                    postNotification(song, true);
                    scheduleProgress();
                }
            });

            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    if (mp != mediaPlayer) return true;
                    // После ошибки MediaPlayer находится в состоянии Error —
                    // isPlaying()/getCurrentPosition() на нём небезопасны,
                    // поэтому сразу помечаем плеер как неготовый.
                    playerPrepared = false;
                    preparing = false;
                    // Битый первый трек после восстановления не должен
                    // "передавать" сохранённую позицию следующему треку.
                    lastRestoredPositionMs = 0;
                    // Битый/неподдерживаемый файл — не зависаем молча,
                    // едем дальше по очереди. Намеренно не next(): под
                    // REPEAT_ONE он бы просто перезапустил этот же битый
                    // файл и тут же снова упал в onError. Переход откладываем
                    // через Handler — освобождать плеер прямо внутри его же
                    // колбэка ошибки нежелательно.
                    scheduleSkipDueToError(mp);
                    return true;
                }
            });

            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    if (mp != mediaPlayer) return;
                    onTrackFinished();
                }
            });

            player.prepareAsync();
        } catch (Exception e) {
            // Файл недоступен (удалён, нет прав, повреждён): раньше ошибка
            // только печаталась, а дальше интерфейс показывал "играет" при
            // том, что плеера по факту нет. Считаем это такой же ошибкой
            // воспроизведения, как и onError.
            e.printStackTrace();
            playerPrepared = false;
            preparing = false;
            lastRestoredPositionMs = 0;
            scheduleSkipDueToError(player);
            return;
        }

        currentArt = null;
        // Уведомление и сессию обновляем сразу (название/артист видны
        // мгновенно), не дожидаясь фактического старта воспроизведения —
        // так отклик на нажатие ощущается мгновенным. Как только onPrepared
        // реально запустит плеер, состояние play/pause в уведомлении
        // перерисуется повторно с актуальным статусом.
        postNotification(song, true);
        updateSessionMetadata(song);
        updateSessionPlaybackState(true);
        loadArtForNotification(song);

        if (listener != null) listener.onTrackChanged();
        // Не post() напрямую: каждый вызов запускал бы ещё одну
        // самоперезапускающуюся цепочку таймера, и после N переключений
        // треков их работало бы N параллельно.
        scheduleProgress();
    }

    private void onTrackFinished() {
        if (repeatMode == REPEAT_ONE) {
            playCurrent();
            return;
        }
        next();
    }

    public void togglePlayPause() {
        if (mediaPlayer == null || (!playerPrepared && !preparing)) {
            // Плеера нет или он в ошибке (после сбоя/конца очереди с
            // ошибкой) — запускаем текущий трек заново.
            consecutiveErrors = 0;
            playCurrent();
            return;
        }
        if (!playerPrepared) {
            // Плеер ещё грузится асинхронно (узкое окно в несколько
            // десятков мс) — вызывать start()/pause()/isPlaying() сейчас
            // небезопасно, MediaPlayer бросит IllegalStateException.
            // onPrepared сам запустит воспроизведение, когда будет готов.
            return;
        }
        if (mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
            // Сохраняем позицию паузы — если процесс убьют пока мы на паузе
            // (наиболее вероятный момент), восстановимся с этого же места.
            QueuePersist.save(this, queue, currentIndex, getCurrentPosition());
        } else {
            if (!requestAudioFocus()) return; // не дали фокус — не возобновляем
            registerNoisyReceiverIfNeeded();
            mediaPlayer.start();
            scheduleProgress();
        }
        Song song = getCurrentSong();
        if (song != null) {
            postNotification(song, mediaPlayer.isPlaying());
        }
        updateSessionPlaybackState(isPlaying());
        if (listener != null) {
            listener.onPlaybackStateChanged(isPlaying());
            // Таймер на паузе остановится — отдаём последнюю позицию сейчас.
            listener.onProgress(getCurrentPosition(), getDuration());
        }
    }

    public void next() {
        if (queue.isEmpty()) return;
        lastRestoredPositionMs = 0;
        consecutiveErrors = 0;
        if (repeatMode == REPEAT_ONE) {
            // Повтор одного трека — Next не должен уводить по очереди
            // дальше, только перезапускать текущий трек. Раньше это
            // обеспечивалось только для естественного завершения трека
            // (onTrackFinished), а вручную нажатый Next в конце очереди
            // просто перезапускал последний трек — так же выглядело
            // "работает", но по совпадению с тем же багом, что чинили
            // для REPEAT_OFF (п.1 прошлого релиза). Когда тот баг убрали,
            // REPEAT_ONE с ним заодно перестал "перезапускать" и здесь
            // выглядел сломанным. Явно обрабатываем режим здесь — работает
            // одинаково из любой позиции в очереди, не только на границе.
            playCurrent();
            return;
        }
        advanceToNextInQueue();
    }

    /**
     * Отдельный путь для восстановления после ошибки воспроизведения —
     * всегда уходит на следующий трек в очереди, даже если включён
     * REPEAT_ONE. Если звать здесь next(), битый/неподдерживаемый файл
     * под REPEAT_ONE запускался бы через playCurrent() заново, тут же
     * снова падал в onError и уходил в бесконечный цикл повторных попыток.
     */
    private void skipDueToError() {
        lastRestoredPositionMs = 0;
        consecutiveErrors++;
        if (queue.isEmpty() || consecutiveErrors >= queue.size()) {
            // Подряд не открылся ни один трек очереди — перебирать дальше
            // бессмысленно (под REPEAT_ALL это был бы бесконечный цикл).
            consecutiveErrors = 0;
            haltAfterErrors();
            return;
        }
        advanceToNextInQueue();
    }

    /** Откладывает переход к следующему треку на следующий проход Looper'а; mp — плеер, давший сбой. */
    private void scheduleSkipDueToError(final MediaPlayer failed) {
        progressHandler.post(new Runnable() {
            @Override
            public void run() {
                // За это время пользователь мог уже переключить трек.
                if (failed != mediaPlayer) return;
                skipDueToError();
            }
        });
    }

    /** Останавливаемся на месте после серии ошибок: плеер освобождён, очередь и текущий трек остаются. */
    private void haltAfterErrors() {
        releasePlayer();
        playerPrepared = false;
        preparing = false;
        progressHandler.removeCallbacks(progressRunnable);
        updateSessionPlaybackState(false);
        Song song = getCurrentSong();
        if (song != null) postNotification(song, false);
        if (listener != null) listener.onPlaybackStateChanged(false);
        Toast.makeText(this, R.string.playback_error_all, Toast.LENGTH_LONG).show();
    }

    private void advanceToNextInQueue() {
        if (queue.isEmpty()) return;
        if (shuffle) {
            if (shuffleHistoryPos < shuffleHistory.size() - 1) {
                // Мы до этого уже уходили "назад" по shuffle-истории —
                // просто идём вперёд по уже пройденному пути, не трогая мешок.
                shuffleHistoryPos++;
                currentIndex = shuffleHistory.get(shuffleHistoryPos);
            } else {
                if (shuffleBag.isEmpty()) {
                    if (repeatMode != REPEAT_ALL) {
                        // Все треки раунда сыграли по разу и повтор всей
                        // очереди не запрошен — стоп на месте, как и в
                        // обычном режиме без shuffle.
                        notifyStoppedAtQueueEnd();
                        return;
                    }
                    trimShuffleHistory();
                    refillShuffleBag();
                }
                int nextIndex = shuffleBag.remove(0);
                shuffleHistory.add(nextIndex);
                shuffleHistoryPos = shuffleHistory.size() - 1;
                currentIndex = nextIndex;
            }
        } else {
            int nextIndex = currentIndex + 1;
            if (nextIndex >= queue.size()) {
                if (repeatMode == REPEAT_ALL) {
                    currentIndex = 0;
                } else {
                    // Дошли до конца очереди без повтора — раньше тут всё
                    // равно вызывался playCurrent(), из-за чего последний
                    // трек перезапускался по кругу. Вместо этого просто
                    // останавливаемся на месте, как уже делает shuffle-ветка
                    // выше в этом же методе.
                    notifyStoppedAtQueueEnd();
                    return;
                }
            } else {
                currentIndex = nextIndex;
            }
        }
        playCurrent();
    }

    /**
     * Очередь без повтора дошла до конца — либо естественно (через
     * onCompletion, MediaPlayer уже сам остановился), либо вручную нажали
     * Next на последнем треке. В первом случае isPlaying() честно вернёт
     * false; во втором трек мог всё ещё физически играть — берём реальное
     * состояние плеера, а не считаем его остановленным заранее, иначе
     * уведомление/мини-плеер соврут о паузе поверх реально играющего трека.
     * currentIndex и очередь не трогаем — последний трек остаётся
     * выбранным и виден в мини-плеере.
     */
    private void notifyStoppedAtQueueEnd() {
        boolean playing = isPlaying();
        updateSessionPlaybackState(playing);
        Song song = getCurrentSong();
        if (song != null) {
            postNotification(song, playing);
        }
        if (listener != null) listener.onPlaybackStateChanged(playing);
    }

    public void previous() {
        if (queue.isEmpty()) return;
        lastRestoredPositionMs = 0;
        consecutiveErrors = 0;
        // Стандартное поведение всех плееров: если трек уже играет
        // достаточно долго — перемотать в начало, а не уходить назад.
        // 3 секунды — та же граница, что используют Spotify, VLC и AOSP.
        if (playerPrepared && getCurrentPosition() > 3000) {
            seekTo(0);
            return;
        }
        if (repeatMode == REPEAT_ONE) {
            // Симметрично next() — Previous тоже просто перезапускает
            // текущий трек, а не уводит по очереди назад.
            playCurrent();
            return;
        }
        if (shuffle) {
            if (shuffleHistoryPos > 0) {
                shuffleHistoryPos--;
                currentIndex = shuffleHistory.get(shuffleHistoryPos);
                playCurrent();
            }
            // Некуда возвращаться назад по shuffle-истории — просто ничего не делаем.
            return;
        }
        currentIndex--;
        if (currentIndex < 0) {
            currentIndex = (repeatMode == REPEAT_ALL) ? queue.size() - 1 : 0;
        }
        playCurrent();
    }

    /** Перемешивает индексы ещё не сыгранных в этом "раунде" треков, избегая немедленного повтора текущего. */
    private void refillShuffleBag() {
        shuffleBag.clear();
        for (int i = 0; i < queue.size(); i++) {
            shuffleBag.add(i);
        }
        java.util.Collections.shuffle(shuffleBag);
        if (!shuffleBag.isEmpty() && shuffleBag.get(0) == currentIndex && shuffleBag.size() > 1) {
            java.util.Collections.swap(shuffleBag, 0, 1);
        }
    }

    /**
     * Полная остановка — не пауза. Останавливает плеер, убирает уведомление
     * и сбрасывает очередь. В отличие от паузы, после стопа мини-плеер
     * должен исчезнуть с экранов (это решает вызывающий UI по колбэку).
     */
    public void stop() {
        selfStarted = false;
        sleepTimer.cancel();
        // Отменяем восстановление очереди, если оно ещё идёт (см. restoreGeneration).
        restoreGeneration++;
        restoreInProgress = false;
        pendingPlayAfterRestore = false;
        releasePlayer();
        playerPrepared = false;
        preparing = false;
        consecutiveErrors = 0;
        lastRestoredPositionMs = 0;
        currentIndex = -1;
        queue.clear();
        currentArt = null;
        // Пользователь явно нажал Stop — убираем сохранённое состояние,
        // чтобы следующий запуск приложения начался с чистого листа.
        QueuePersist.clear(this);
        progressHandler.removeCallbacks(progressRunnable);
        abandonAudioFocus();
        unregisterNoisyReceiver();
        releaseAudioEffects();
        if (mediaSession != null) {
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, 0, 1.0f)
                    .build());
            // Деактивируем сессию: отпускаем кнопки гарнитуры и управление
            // экраном блокировки. Симметрично setActive(true) в updateSessionPlaybackState.
            mediaSession.setActive(false);
        }
        stopForeground(true);
        foregroundActive = false;
        // stopForeground(true) снимает уведомление только пока сервис в
        // foreground. На паузе foreground уже снят (stopForeground(false) в
        // postNotification), уведомление стало обычным — и после Stop оно
        // оставалось висеть. Убираем его явно, в любом состоянии.
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        stopSelf();
        if (listener != null) {
            listener.onPlaybackStateChanged(false);
            listener.onTrackChanged();
        }
    }

    // ---------- Плеер поверх экрана блокировки ----------

    private BroadcastReceiver screenOnReceiver;

    private void registerScreenReceiver() {
        if (screenOnReceiver != null) return;
        screenOnReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                maybeShowLockScreenPlayer();
            }
        };
        registerReceiver(screenOnReceiver, new IntentFilter(Intent.ACTION_SCREEN_ON));
    }

    private void unregisterScreenReceiver() {
        if (screenOnReceiver == null) return;
        try {
            unregisterReceiver(screenOnReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        screenOnReceiver = null;
    }

    /**
     * Экран включили: если устройство заблокировано, играет музыка и функция
     * включена, показываем LockScreenActivity. Запуск Activity из фона на
     * Android 10+ разрешён только приложениям с правом «Поверх других окон» —
     * без него просто ничего не делаем (настройки сами просят это право).
     */
    private void maybeShowLockScreenPlayer() {
        if (!SortPrefs.isLockscreenPlayer(this)) return;
        if (getCurrentSong() == null || !isPlaying()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return;
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isKeyguardLocked()) return;
        Intent intent = new Intent(this, LockScreenActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(intent);
        } catch (RuntimeException ignored) {
        }
    }

    // ---------- Таймер сна: API для UI ----------

    public void startSleepTimer(int minutes) {
        sleepTimer.start(minutes);
    }

    public void cancelSleepTimer() {
        sleepTimer.cancel();
    }

    /** Оставшееся время таймера сна (мс); 0 — не запущен. */
    public long getSleepTimerRemainingMs() {
        return sleepTimer.getRemainingMs();
    }

    private void setPlayerVolume(float volume) {
        MediaPlayer mp = mediaPlayer;
        if (mp == null || !playerPrepared) return;
        try {
            mp.setVolume(volume, volume);
        } catch (IllegalStateException ignored) {
        }
    }

    public void seekTo(int ms) {
        if (mediaPlayer != null && playerPrepared) mediaPlayer.seekTo(ms);
        updateSessionPlaybackState(isPlaying());
        // На паузе таймер прогресса не работает — без этого ползунок после
        // перемотки не сдвинулся бы до следующего Play.
        if (listener != null && mediaPlayer != null && playerPrepared) {
            listener.onProgress(ms, getDuration());
        }
    }

    public boolean isPlaying() {
        return mediaPlayer != null && playerPrepared && mediaPlayer.isPlaying();
    }

    public int getCurrentPosition() {
        return (mediaPlayer != null && playerPrepared) ? mediaPlayer.getCurrentPosition() : 0;
    }

    public int getDuration() {
        return (mediaPlayer != null && playerPrepared) ? mediaPlayer.getDuration() : 0;
    }

    public Song getCurrentSong() {
        if (currentIndex < 0 || currentIndex >= queue.size()) return null;
        return queue.get(currentIndex);
    }

    /**
     * Порядок реального воспроизведения — индексы в queue в том порядке,
     * в котором треки будут (или уже) сыграны: текущий трек первым, дальше
     * ещё не пройденный хвост shuffle-истории (если до этого жали "назад"),
     * затем остаток мешка. Без shuffle это просто 0..queue.size()-1.
     *
     * Раньше "Очередь воспроизведения" всегда показывала queue в порядке
     * добавления, даже когда включён shuffle — реальный порядок хранится
     * отдельно в shuffleBag/shuffleHistory и не совпадает с ним. Список
     * выглядел так, будто перемешивание не работает, хотя по факту играло
     * правильно, просто отображался не тот порядок.
     */
    public List<Integer> getQueueOrderIndices() {
        List<Integer> order = new ArrayList<>();
        if (!shuffle) {
            for (int i = 0; i < queue.size(); i++) order.add(i);
            return order;
        }
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            order.add(currentIndex);
        }
        for (int i = shuffleHistoryPos + 1; i < shuffleHistory.size(); i++) {
            order.add(shuffleHistory.get(i));
        }
        order.addAll(shuffleBag);
        return order;
    }

    /** Треки в реальном порядке воспроизведения — см. getQueueOrderIndices(). */
    public List<Song> getQueueSnapshot() {
        List<Song> result = new ArrayList<>();
        for (int idx : getQueueOrderIndices()) {
            if (idx >= 0 && idx < queue.size()) result.add(queue.get(idx));
        }
        return result;
    }

    public int getCurrentQueueIndex() {
        return currentIndex;
    }

    /**
     * Перейти на конкретный трек уже загруженной очереди. index — это
     * настоящий индекс в queue (НЕ позиция в списке getQueueSnapshot()!).
     * Экраны, показывающие getQueueSnapshot(), должны брать реальный индекс
     * из getQueueOrderIndices() по позиции в списке, а не передавать позицию
     * напрямую — иначе при включённом shuffle тап попадёт не в тот трек.
     */
    public void playAtIndex(int index) {
        if (index < 0 || index >= queue.size()) return;
        lastRestoredPositionMs = 0;
        currentIndex = index;
        if (shuffle) {
            // Синхронизируем shuffle-историю с ручным переходом, иначе
            // previous() внутри shuffle поведёт себя странно после такого прыжка.
            shuffleHistory.add(index);
            shuffleHistoryPos = shuffleHistory.size() - 1;
            shuffleBag.remove(Integer.valueOf(index));
        }
        playCurrent();
    }

    /**
     * Вставить трек сразу после текущего — "играть следующим".
     * Остальная очередь после него сохраняется без изменений.
     *
     * ВАЖНО: вставка сдвигает индексы всех треков после insertAt на +1, а
     * shuffleBag/shuffleHistory хранят именно индексы — после вставки они
     * были бы битые. Проще и безопаснее пересобрать shuffle-состояние с нуля,
     * чем пытаться пересчитать сдвиг во всех местах, где эти индексы лежат.
     */
    public void playNext(Song song) {
        if (queue.isEmpty()) {
            queue.add(song);
            currentIndex = 0;
            lastRestoredPositionMs = 0;
            resetShuffleState();
            playCurrent();
            return;
        }
        int insertAt = currentIndex + 1;
        queue.add(insertAt, song);
        if (shuffle) {
            // Индексы после insertAt сдвинулись — пересчитываем их в мешке
            // и истории, не сбрасывая весь shuffle-раунд. Новый трек должен
            // реально играть следующим: если мы уже ушли "назад" по истории,
            // он вклинивается сразу после текущей позиции, иначе встаёт в
            // начало мешка.
            shiftShuffleIndices(insertAt);
            if (shuffleHistoryPos < shuffleHistory.size() - 1) {
                shuffleHistory.add(shuffleHistoryPos + 1, insertAt);
            } else {
                shuffleBag.add(0, insertAt);
            }
        }
    }

    /** Добавить трек в конец очереди, не прерывая текущее воспроизведение. */
    public void addToQueueEnd(Song song) {
        if (queue.isEmpty()) {
            // Раньше «Добавить в очередь» при пустой очереди неожиданно
            // начинало воспроизведение. Добавление не должно стартовать
            // плеер — только наполнить очередь и показать её в мини-плеере.
            queue.add(song);
            currentIndex = 0;
            resetShuffleState();
            QueuePersist.save(this, queue, currentIndex, 0);
            if (listener != null) listener.onTrackChanged();
            return;
        }
        queue.add(song);
        // Добавление в конец не сдвигает существующие индексы, но новый
        // трек должен попасть в мешок, если shuffle включён — в случайное
        // место, чтобы несколько добавленных подряд треков не шли строго
        // друг за другом. Раньше добавление работало только при непустом
        // мешке, поэтому в конце раунда новый трек не доигрывался.
        if (shuffle) {
            shuffleBag.add(RANDOM.nextInt(shuffleBag.size() + 1), queue.size() - 1);
        }
    }

    public void toggleShuffle() {
        shuffle = !shuffle;
        SortPrefs.setShuffle(this, shuffle);
        if (shuffle) {
            resetShuffleState();
        }
    }

    /** В отличие от toggleShuffle(), явно включает/выключает — нужно кнопке "Перемешать" над списком. */
    public void setShuffle(boolean enabled) {
        if (shuffle == enabled) return;
        shuffle = enabled;
        SortPrefs.setShuffle(this, shuffle);
        if (shuffle) {
            resetShuffleState();
        }
    }

    public boolean isShuffle() {
        return shuffle;
    }

    public void cycleRepeatMode() {
        repeatMode = (repeatMode + 1) % 3;
        SortPrefs.setRepeatMode(this, repeatMode);
    }

    public int getRepeatMode() {
        return repeatMode;
    }

    // ---------- Прогресс ----------

    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            PlaybackListener l = listener;
            int position = getCurrentPosition();
            if (mediaPlayer != null && l != null) {
                l.onProgress(position, getDuration());
            }
            // Тик нужен только экрану (полоса и счётчик времени), поэтому:
            //  — на паузе и без подключённого экрана главный поток не будим
            //    (таймер возобновляется в setListener() и при старте трека);
            //  — раз в секунду, и точно в момент смены отображаемой секунды,
            //    а не каждые 500 мс. Уведомление и экран блокировки системы
            //    от этого таймера не зависят — они сами считают от PlaybackState.
            if (l != null && (isPlaying() || preparing)) {
                long untilNextSecond = 1000 - (position % 1000) + 30;
                progressHandler.postDelayed(this, Math.max(100, Math.min(1000, untilNextSecond)));
            }
        }
    };

    /** Запускает ровно одну цепочку таймера прогресса (дубликаты снимаются). */
    private void scheduleProgress() {
        progressHandler.removeCallbacks(progressRunnable);
        progressHandler.post(progressRunnable);
    }

    // ---------- MediaSession (API 21+) ----------

    private void setupMediaSession() {
        mediaSession = new MediaSession(this, "HoloMusicSession");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                if (!isPlaying()) togglePlayPause();
            }

            @Override
            public void onPause() {
                if (isPlaying()) togglePlayPause();
            }

            @Override
            public void onSkipToNext() {
                next();
            }

            @Override
            public void onSkipToPrevious() {
                previous();
            }

            @Override
            public void onSeekTo(long pos) {
                seekTo((int) pos);
            }

            @Override
            public void onStop() {
                // Явная команда Stop от Bluetooth-устройства, Android Auto
                // или Wear — без этого переопределения она игнорировалась.
                stop();
            }
        });
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        // Сессию не активируем сразу — она создаётся в onCreate() при первом
        // bind() с любого экрана, ещё до запуска воспроизведения. Если
        // активировать здесь, приложение захватит кнопки гарнитуры и
        // управление на экране блокировки даже когда ничего не играет.
        // setActive(true) вызывается в первом playCurrent(), false — в stop().
    }

    /**
     * Точечно обновляет title/artist/album уже загруженного в очередь трека
     * после правки его тегов "на лету" — сам Song в очереди был прочитан ДО
     * правки и всё ещё хранит старые значения, а полную перезагрузку
     * очереди ради одного трека делать незачем. Если это ещё и текущий
     * трек — обновляем заодно уведомление/MediaSession и зовём listener,
     * чтобы экран "Сейчас играет" тоже перерисовался.
     */
    public void refreshSongMetadata(long songId, String title, String artist, String album) {
        boolean isCurrent = false;
        for (Song s : queue) {
            if (s.id == songId) {
                s.title = title;
                s.artist = artist;
                s.album = album;
            }
        }
        if (currentIndex >= 0 && currentIndex < queue.size() && queue.get(currentIndex).id == songId) {
            isCurrent = true;
        }
        if (isCurrent) {
            Song current = getCurrentSong();
            if (current != null) {
                updateSessionMetadata(current);
                postNotification(current, isPlaying());
            }
            if (listener != null) listener.onTrackChanged();
        }
    }

    private void updateSessionMetadata(Song song) {
        if (mediaSession == null) return;
        MediaMetadata.Builder builder = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, song.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, song.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, song.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, song.duration);
        if (currentArt != null && SortPrefs.isShowArtOnLockscreen(this)) {
            // Обложка на экране блокировки и в медиа-плеере шторки берётся из
            // метаданных сессии. Android 13+ ищет её не только в ALBUM_ART:
            // кладём тот же bitmap под все три ключа, под которые системные
            // экраны ищут картинку (ART и DISPLAY_ICON — запасные).
            builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArt);
            builder.putBitmap(MediaMetadata.METADATA_KEY_ART, currentArt);
            builder.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, currentArt);
        }
        mediaSession.setMetadata(builder.build());
    }

    private void updateSessionPlaybackState(boolean playing) {
        if (mediaSession == null) return;
        // Активируем сессию при первом запуске воспроизведения, а не при
        // создании сервиса: это гарантирует, что кнопки гарнитуры и
        // управление блокировкой достаются нам только когда мы реально играем.
        if (playing && !mediaSession.isActive()) {
            mediaSession.setActive(true);
        }
        // ACTION_PLAY_PAUSE одного недостаточно для AVRCP, Android Auto и
        // Wear: они ждут раздельных ACTION_PLAY / ACTION_PAUSE / ACTION_STOP,
        // а некоторые Bluetooth-стеки не умеют интерпретировать составное действие.
        long actions = PlaybackState.ACTION_PLAY
                | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                | PlaybackState.ACTION_SEEK_TO;
        PlaybackState state = new PlaybackState.Builder()
                .setActions(actions)
                .setState(playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        getCurrentPosition(), 1.0f)
                .build();
        mediaSession.setPlaybackState(state);
    }

    /** Грузим обложку в фоне и, если это ещё актуальный трек, обновляем уведомление и сессию. */
    private void loadArtForNotification(final Song song) {
        if (!SortPrefs.isShowArtOnLockscreen(this) && !SortPrefs.isShowArtInNotification(this)) {
            // Обе настройки выключены — не тратим время на декодирование.
            // Куда именно пойдёт bitmap, решают отдельные настройки:
            // MediaSession (экран блокировки) и large icon уведомления.
            return;
        }
        new AsyncTask<Void, Void, Bitmap>() {
            @Override
            protected Bitmap doInBackground(Void... voids) {
                return AlbumArtLoader.decodeEmbeddedArt(getApplicationContext(), song.id, song.path, ART_TARGET_SIZE);
            }

            @Override
            protected void onPostExecute(Bitmap bitmap) {
                Song stillCurrent = getCurrentSong();
                if (bitmap == null || stillCurrent == null || stillCurrent.id != song.id) return;
                currentArt = bitmap;
                updateSessionMetadata(song);
                postNotification(song, isPlaying());
            }
        }.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    // ---------- Уведомление ----------

    /**
     * Показывает уведомление плеера. Пока трек играет — сервис в
     * foreground-режиме (иначе система может убить его в фоне). На паузе
     * foreground снимается, а уведомление остаётся обычным и его можно
     * смахнуть; раньше оно оставалось неубираемым, пока жив сервис.
     * Если система не разрешила startForeground (например, запуск из
     * фона на Android 12+), показываем обычное уведомление вместо падения.
     */
    private void postNotification(Song song, boolean playing) {
        Notification notification = buildNotification(song, playing);
        if (playing) {
            ensureStarted();
            try {
                startForeground(NOTIFICATION_ID, notification);
                foregroundActive = true;
                return;
            } catch (RuntimeException ignored) {
                // падаем в обычный notify() ниже
            }
        } else if (foregroundActive) {
            stopForeground(false);
            foregroundActive = false;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, notification);
    }

    private boolean selfStarted = false;

    /**
     * Делает сервис «запущенным» (started), а не только привязанным (bound).
     * Сервис, созданный через bindService() (так экраны подключаются при
     * старте приложения, в том числе перед восстановленной очередью), но
     * ни разу не получивший startService(), система уничтожает, как только
     * отвяжется последняя Activity — даже если он в foreground. Из-за этого
     * музыка, запущенная кнопкой Play без выбора трека в списке, обрывалась
     * при выходе из приложения или блокировке. Вызываем перед каждым
     * переходом в foreground; повторный вызов безвреден.
     */
    private void ensureStarted() {
        if (selfStarted) return;
        try {
            startService(new Intent(this, PlayerService.class));
            selfStarted = true;
        } catch (RuntimeException ignored) {
            // Запуск из фона запрещён — тогда сервис уже и так запущен
            // системным путём (кнопка в уведомлении, гарнитура).
        }
    }

    private Notification buildNotification(Song song, boolean playing) {
        createChannelIfNeeded();

        Intent contentIntent = new Intent(this, NowPlayingActivity.class);
        PendingIntent contentPending = PendingIntent.getActivity(this, 0, contentIntent,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT);

        PendingIntent playPending = actionPendingIntent(ACTION_TOGGLE_PLAY, 1);
        PendingIntent nextPending = actionPendingIntent(ACTION_NEXT, 2);
        PendingIntent prevPending = actionPendingIntent(ACTION_PREVIOUS, 3);
        PendingIntent stopPending = actionPendingIntent(ACTION_STOP, 4);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        String notifTitle  = isUnknownTag(song.title)  ? getString(R.string.unknown_title)  : song.title;
        String notifArtist = isUnknownTag(song.artist) ? getString(R.string.unknown_artist) : song.artist;
        builder.setContentTitle(notifTitle)
                .setContentText(notifArtist)
                .setSmallIcon(R.drawable.ic_media_play)
                .setContentIntent(contentPending)
                .setOngoing(playing)
                .addAction(R.drawable.ic_media_previous, getString(R.string.notif_action_prev), prevPending)
                .addAction(playing ? R.drawable.ic_media_pause : R.drawable.ic_media_play, getString(R.string.notif_action_play_pause), playPending)
                .addAction(R.drawable.ic_media_next, getString(R.string.notif_action_next), nextPending)
                .addAction(R.drawable.ic_close, getString(R.string.notif_action_stop), stopPending);

        if (currentArt != null && SortPrefs.isShowArtInNotification(this)) {
            builder.setLargeIcon(currentArt);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && mediaSession != null) {
            // MediaStyle: система сама рисует обложку крупно, компактные
            // кнопки и — на Android 13+ — прогресс-бар по данным сессии.
            // В компактном виде оставляем только prev/play-pause/next (индексы
            // 0,1,2) — Stop добавлен четвёртым действием и виден в развёрнутом
            // уведомлении, чтобы не перегружать компактный вид шторки.
            builder.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSession.getSessionToken())
                    .setShowActionsInCompactView(0, 1, 2));
        }

        return builder.build();
    }

    private static boolean isUnknownTag(String s) {
        if (s == null || s.trim().isEmpty()) return true;
        String t = s.trim();
        return t.equalsIgnoreCase("<unknown>") || t.equalsIgnoreCase("unknown");
    }

    private PendingIntent actionPendingIntent(String action, int requestCode) {
        Intent intent = new Intent(this, PlayerService.class);
        intent.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        // PendingIntent.getService — напрямую в сервис, без промежуточного
        // BroadcastReceiver. Раньше нажатие в уведомлении шло через
        // NotificationActionReceiver.onReceive() -> startService(), что
        // добавляло лишний хоп и попадало под системный троттлинг доставки
        // broadcast'ов — отсюда была заметная задержка перед реакцией.
        return PendingIntent.getService(this, requestCode, intent, flags);
    }

    private void createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID, getString(R.string.notification_channel_playback), NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
        }
    }

    // ---------- Эквалайзер / бас / громкость ----------

    /**
     * Привязывает MediaPlayer к общему audioSessionId. На API 21+ сессия
     * (и эффекты на ней) уже зарезервирована заранее в reserveAudioSession(),
     * так что сюда всегда попадаем в ветку "else" — просто переключаем новый
     * MediaPlayer на готовый ID. Ветка "audioSessionId == 0" остаётся только
     * для API < 21 (или если reserveAudioSession() по какой-то причине не
     * сработала) — тогда, как и раньше, берём дефолтный ID первого реального
     * MediaPlayer и на нём один раз создаём эффекты. В обоих случаях все
     * следующие MediaPlayer (на каждый новый трек) просто переключаются
     * на тот же ID — эффекты пересоздавать не нужно, они продолжают
     * действовать на любой MediaPlayer с этим audioSessionId.
     */
    private void attachAudioSession(MediaPlayer player) {
        if (audioSessionId == 0) {
            audioSessionId = player.getAudioSessionId();
            initAudioEffects(audioSessionId);
        } else {
            try {
                player.setAudioSessionId(audioSessionId);
            } catch (Exception ignored) {
            }
        }
    }

    private void initAudioEffects(int sessionId) {
        boolean enabled = EqualizerPrefs.isEnabled(this);

        try {
            equalizer = new Equalizer(0, sessionId);
            equalizer.setEnabled(enabled);
            applyBandsWithPreamp();
        } catch (Exception ignored) {
            equalizer = null;
        }

        try {
            bassBoost = new BassBoost(0, sessionId);
            bassBoost.setEnabled(enabled);
            bassBoost.setStrength((short) EqualizerPrefs.getBassBoostStrength(this));
        } catch (Exception ignored) {
            bassBoost = null;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            try {
                loudnessEnhancer = new LoudnessEnhancer(sessionId);
                loudnessEnhancer.setEnabled(enabled);
                loudnessEnhancer.setTargetGain(EqualizerPrefs.getLoudnessGainMb(this));
            } catch (Exception ignored) {
                loudnessEnhancer = null;
            }
        }
    }

    /** Применяет сохранённые уровни полос + преамп (преамп — общий сдвиг всей кривой, а не отдельная полоса). */
    private void applyBandsWithPreamp() {
        if (equalizer == null) return;
        try {
            short bands = equalizer.getNumberOfBands();
            int[] stored = EqualizerPrefs.getBandLevels(this, bands);
            int preamp = EqualizerPrefs.getPreamp(this);
            short[] range = equalizer.getBandLevelRange();
            for (short i = 0; i < bands; i++) {
                int level = stored[i] + preamp;
                level = Math.max(range[0], Math.min(range[1], level));
                equalizer.setBandLevel(i, (short) level);
            }
        } catch (Exception ignored) {
        }
    }

    public boolean isEqualizerAvailable() {
        return equalizer != null;
    }

    public int getNumberOfBands() {
        try {
            return equalizer != null ? equalizer.getNumberOfBands() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public short[] getBandLevelRange() {
        try {
            return equalizer != null ? equalizer.getBandLevelRange() : new short[]{-1500, 1500};
        } catch (Exception e) {
            return new short[]{-1500, 1500};
        }
    }

    public int getBandFrequencyHz(int band) {
        try {
            return equalizer != null ? equalizer.getCenterFreq((short) band) / 1000 : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public String[] getEqualizerPresetNames() {
        try {
            if (equalizer == null) return new String[0];
            short count = equalizer.getNumberOfPresets();
            String[] names = new String[count];
            for (short i = 0; i < count; i++) {
                names[i] = equalizer.getPresetName(i);
            }
            return names;
        } catch (Exception e) {
            return new String[0];
        }
    }

    public void setEqualizerEnabled(boolean enabled) {
        EqualizerPrefs.setEnabled(this, enabled);
        if (equalizer != null) {
            try {
                equalizer.setEnabled(enabled);
            } catch (Exception ignored) {
            }
        }
        if (bassBoost != null) {
            try {
                bassBoost.setEnabled(enabled);
            } catch (Exception ignored) {
            }
        }
        if (loudnessEnhancer != null) {
            try {
                loudnessEnhancer.setEnabled(enabled);
            } catch (Exception ignored) {
            }
        }
    }

    /** Ручная правка полосы — сразу переключает пресет в "пользовательский" (-1), как в любом обычном эквалайзере. */
    public void setBandLevel(int band, int level) {
        int bands = getNumberOfBands();
        EqualizerPrefs.setBandLevel(this, band, level, Math.max(bands, band + 1));
        EqualizerPrefs.setPresetIndex(this, -1);
        applyBandsWithPreamp();
    }

    public void applyPreset(int presetIndex) {
        EqualizerPrefs.setPresetIndex(this, presetIndex);
        if (equalizer == null) return;
        try {
            equalizer.usePreset((short) presetIndex);
            short bands = equalizer.getNumberOfBands();
            int[] levels = new int[bands];
            for (short i = 0; i < bands; i++) {
                levels[i] = equalizer.getBandLevel(i);
            }
            // Сохраняем реальные уровни после применения пресета — если
            // потом пользователь чуть подвинет полосу вручную, преамп
            // должен считаться от них, а не от нуля.
            EqualizerPrefs.setBandLevels(this, levels);
        } catch (Exception ignored) {
        }
    }

    public void setPreamp(int mB) {
        EqualizerPrefs.setPreamp(this, mB);
        applyBandsWithPreamp();
    }

    public void setBassBoostStrength(int strength) {
        EqualizerPrefs.setBassBoostStrength(this, strength);
        if (bassBoost != null) {
            try {
                bassBoost.setStrength((short) strength);
            } catch (Exception ignored) {
            }
        }
    }

    public void setLoudnessGain(int mB) {
        EqualizerPrefs.setLoudnessGainMb(this, mB);
        if (loudnessEnhancer != null) {
            try {
                loudnessEnhancer.setTargetGain(mB);
            } catch (Exception ignored) {
            }
        }
    }

    private void releaseAudioEffects() {
        if (equalizer != null) {
            try {
                equalizer.release();
            } catch (Exception ignored) {
            }
            equalizer = null;
        }
        if (bassBoost != null) {
            try {
                bassBoost.release();
            } catch (Exception ignored) {
            }
            bassBoost = null;
        }
        if (loudnessEnhancer != null) {
            try {
                loudnessEnhancer.release();
            } catch (Exception ignored) {
            }
            loudnessEnhancer = null;
        }
        audioSessionId = 0;
    }

    private void releasePlayer() {
        if (mediaPlayer != null) {
            try {
                mediaPlayer.release();
            } catch (Exception ignored) {
            }
            mediaPlayer = null;
        }
    }

    @Override
    public void onDestroy() {
        sleepTimer.cancel();
        unregisterScreenReceiver();
        progressHandler.removeCallbacks(progressRunnable);
        foregroundActive = false;
        releasePlayer();
        abandonAudioFocus();
        unregisterNoisyReceiver();
        releaseAudioEffects();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        } else {
            // API 16–20: снимаем регистрацию ресивера, которую поставили в onCreate().
            ComponentName receiver = new ComponentName(this, MediaButtonReceiver.class);
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                //noinspection deprecation
                am.unregisterMediaButtonEventReceiver(receiver);
            }
        }
        super.onDestroy();
    }
}
