package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.AlbumArtLoader;
import com.github.skobarpsk.holomusic.util.DeviceStats;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Плеер поверх экрана блокировки: обложка, управление, крупные часы и
 * (опционально) панелька с зарядом, температурой батареи и ОЗУ.
 *
 * Запускается из PlayerService при включении экрана, если устройство
 * заблокировано и музыка играет (нужно разрешение «Поверх других окон» —
 * без него Android 10+ не даёт фону запускать Activity). Закрывается сам
 * при разблокировке и при выключении экрана; «Назад» просто возвращает
 * обычный экран блокировки.
 */
public class LockScreenActivity extends Activity implements PlaybackListener {

    private TextView textTime, textDate;
    private View infoPanel;
    private TextView textChargeValue, textChargeCaption, textTempValue, textRamValue;
    private ImageView imageCover;
    private TextView textTitle, textArtist, textBitrate;
    private ProgressBar progress;
    private TextView textPosition, textDuration;
    private ImageButton btnShuffle, btnPrev, btnPlay, btnNext, btnRepeat, btnLike;

    private PlayerService playerService;
    private boolean bound = false;
    private boolean bindRequested = false;
    private boolean started = false;
    private boolean receiverRegistered = false;

    /** true, пока экран на виду; по нему сервис не восстанавливает тайм-аут из-под нас. */
    static volatile boolean showing = false;


    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            playerService = ((PlayerService.PlayerBinder) service).getService();
            bound = true;
            if (started) {
                playerService.setListener(LockScreenActivity.this);
                refreshUi();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
        }
    };

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (action == null) return;
            if (Intent.ACTION_USER_PRESENT.equals(action) || Intent.ACTION_SCREEN_OFF.equals(action)) {
                // Разблокировали или погасили экран — наш экран больше не нужен.
                finish();
            } else if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                updateBattery(intent);
            } else {
                updateClock();
                updateRam();
            }
        }
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        // Язык, выбранный в настройках приложения (как у остальных экранов).
        // Без этого строки и дата на экране блокировки брались из языка системы.
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }

    /** Язык приложения (а не системы): им форматируем дату и числа. */
    private Locale appLocale() {
        return getResources().getConfiguration().locale;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            // Строка состояния и навигационная панель остаются, но полупрозрачные —
            // обои видны до краёв, а контент отступает от панелей (fitsSystemWindows).
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        }
        try {
            setContentView(R.layout.activity_lock_screen);
        } catch (RuntimeException e) {
            // Экран блокировки не должен ронять процесс — вместе с ним остановилась бы музыка.
            finish();
            return;
        }

        textTime = findViewById(R.id.lock_time);
        textDate = findViewById(R.id.lock_date);
        infoPanel = findViewById(R.id.lock_info_panel);
        textChargeValue = findViewById(R.id.lock_info_charge_value);
        textChargeCaption = findViewById(R.id.lock_info_charge_caption);
        textTempValue = findViewById(R.id.lock_info_temp_value);
        textRamValue = findViewById(R.id.lock_info_ram_value);
        imageCover = findViewById(R.id.lock_cover);
        textTitle = findViewById(R.id.lock_title);
        textArtist = findViewById(R.id.lock_artist);
        textBitrate = findViewById(R.id.lock_bitrate);
        progress = findViewById(R.id.lock_progress);
        textPosition = findViewById(R.id.lock_time_position);
        textDuration = findViewById(R.id.lock_time_duration);
        btnShuffle = findViewById(R.id.lock_btn_shuffle);
        btnPrev = findViewById(R.id.lock_btn_prev);
        btnPlay = findViewById(R.id.lock_btn_play);
        btnNext = findViewById(R.id.lock_btn_next);
        btnRepeat = findViewById(R.id.lock_btn_repeat);
        btnLike = findViewById(R.id.lock_btn_like);

        infoPanel.setVisibility(SortPrefs.isLockscreenInfo(this) ? View.VISIBLE : View.GONE);

        btnPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound) playerService.togglePlayPause();
            }
        });
        btnNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound) playerService.next();
            }
        });
        btnPrev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound) playerService.previous();
            }
        });
        btnShuffle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!bound) return;
                playerService.toggleShuffle();
                updateShuffleRepeatUi();
            }
        });
        btnRepeat.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!bound) return;
                playerService.cycleRepeatMode();
                updateShuffleRepeatUi();
            }
        });
        btnLike.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!bound) return;
                Song song = playerService.getCurrentSong();
                if (song == null) return;
                SortPrefs.toggleFavorite(LockScreenActivity.this, song.id);
                song.favorite = SortPrefs.isFavorite(LockScreenActivity.this, song.id);
                updateLikeUi(song);
            }
        });
        findViewById(R.id.lock_btn_unlock).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                unlock();
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        showing = true;
        com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.apply(this,
                SortPrefs.getLockscreenTimeoutSec(this));
        bindRequested = bindService(new Intent(this, PlayerService.class), connection, BIND_AUTO_CREATE);

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_TIME_TICK);
        filter.addAction(Intent.ACTION_TIME_CHANGED);
        filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        Intent sticky = registerReceiver(systemReceiver, filter);
        receiverRegistered = true;

        updateClock();
        updateRam();
        if (sticky != null && Intent.ACTION_BATTERY_CHANGED.equals(sticky.getAction())) {
            updateBattery(sticky);
        }
        if (bound) {
            playerService.setListener(this);
            refreshUi();
        }
    }

    @Override
    protected void onStop() {
        started = false;
        showing = false;
        // Системный тайм-аут экрана возвращаем сразу, как только плеер ушёл с экрана.
        com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.restore(this);
        if (receiverRegistered) {
            unregisterReceiver(systemReceiver);
            receiverRegistered = false;
        }
        if (bound) {
            playerService.clearListener(this);
        }
        if (bindRequested) {
            unbindService(connection);
            bindRequested = false;
        }
        bound = false;
        super.onStop();
    }

    // ---------- Разблокировка ----------

    private void unlock() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null) {
                // Покажет ввод PIN/паттерна системным окном; наш экран закроется после успеха.
                km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                    @Override
                    public void onDismissSucceeded() {
                        finish();
                    }
                });
                return;
            }
        }
        // На старых Android просто убираем наш экран — под ним обычный экран блокировки.
        finish();
    }

    // ---------- Часы и системная информация ----------

    private void updateClock() {
        Date now = new Date();
        textTime.setText(android.text.format.DateFormat.getTimeFormat(this).format(now));
        textDate.setText(new SimpleDateFormat("EEE, d MMMM", appLocale()).format(now));
    }

    private void updateBattery(Intent intent) {
        DeviceStats.Battery b = DeviceStats.readBattery(intent);
        if (b == null) return;
        textChargeValue.setText(b.percent + "%");
        textChargeCaption.setText(b.charging ? R.string.lock_info_charging : R.string.lock_info_charge);
        textTempValue.setText(b.hasTemp
                ? String.format(appLocale(), "%.1f°C", b.tempC) : "—");
        updateRam();
    }

    private void updateRam() {
        textRamValue.setText(DeviceStats.ramText(this));
    }

    // ---------- Плеер ----------

    private void refreshUi() {
        if (!bound) return;
        Song song = playerService.getCurrentSong();
        if (song == null) {
            // Очередь очистили (Stop) — показывать нечего.
            finish();
            return;
        }
        textTitle.setText(song.title);
        textArtist.setText(song.artist);
        textBitrate.setText(formatInfo(song));
        updateShuffleRepeatUi();
        updateLikeUi(song);
        updatePlayIcon(playerService.isPlaying());
        updateProgress(playerService.getCurrentPosition(), playerService.getDuration());

        imageCover.setImageResource(R.drawable.ic_no_art_placeholder);
        final long requestedId = song.id;
        float density = getResources().getDisplayMetrics().density;
        AlbumArtLoader.loadInto(song.id, song.path, imageCover, (int) (152 * density),
                new AlbumArtLoader.Callback() {
                    @Override
                    public void onArtLoaded(android.graphics.Bitmap bitmap) {
                        if (bitmap == null && bound) {
                            Song cur = playerService.getCurrentSong();
                            if (cur != null && cur.id == requestedId) {
                                imageCover.setImageResource(R.drawable.ic_no_art_placeholder);
                            }
                        }
                    }
                });
    }

    /** Мелкая строка под исполнителем: формат файла и оценка битрейта, например «MP3 · 320 kbps». */
    private String formatInfo(Song song) {
        StringBuilder sb = new StringBuilder();
        String path = song.path;
        int dot = path == null ? -1 : path.lastIndexOf('.');
        if (dot >= 0 && dot < path.length() - 1) {
            sb.append(path.substring(dot + 1).toUpperCase(Locale.ROOT));
        }
        long size = 0;
        try {
            if (path != null) size = new java.io.File(path).length();
        } catch (Exception ignored) {
        }
        // Оценка по размеру файла и длительности (как в «Информации о треке»),
        // но без пометки «estimated» — строка мелкая и узкая.
        if (size > 0 && song.duration > 0) {
            int kbps = (int) (size * 8.0 / (song.duration / 1000.0) / 1000);
            if (sb.length() > 0) sb.append(" · ");
            sb.append(kbps).append(" kbps");
        }
        return sb.toString();
    }

    private void updateShuffleRepeatUi() {
        int active = getResources().getColor(R.color.holo_blue);
        int inactive = getResources().getColor(R.color.text_secondary);
        btnShuffle.setColorFilter(playerService.isShuffle() ? active : inactive);
        int repeat = playerService.getRepeatMode();
        btnRepeat.setColorFilter(repeat == PlayerService.REPEAT_OFF ? inactive : active);
        btnRepeat.setImageResource(repeat == PlayerService.REPEAT_ONE
                ? R.drawable.ic_repeat_one : R.drawable.ic_repeat);
    }

    private void updateLikeUi(Song song) {
        btnLike.setImageResource(SortPrefs.isFavorite(this, song.id)
                ? R.drawable.ic_heart_filled : R.drawable.ic_heart_outline);
    }

    private void updatePlayIcon(boolean playing) {
        btnPlay.setImageResource(playing ? R.drawable.ic_media_pause : R.drawable.ic_media_play);
    }

    private void updateProgress(int position, int duration) {
        progress.setProgress(duration > 0 ? (int) (1000L * position / duration) : 0);
        textPosition.setText(formatTime(position));
        textDuration.setText(formatTime(duration));
    }

    /** Минуты:секунды (минут может быть больше 59 — у длинных записей). */
    private static String formatTime(int ms) {
        int totalSec = Math.max(0, ms) / 1000;
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60);
    }

    @Override
    public void onTrackChanged() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                refreshUi();
            }
        });
    }

    @Override
    public void onPlaybackStateChanged(final boolean playing) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                updatePlayIcon(playing);
            }
        });
    }

    @Override
    public void onProgress(final int position, final int duration) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                updateProgress(position, duration);
            }
        });
    }
}
