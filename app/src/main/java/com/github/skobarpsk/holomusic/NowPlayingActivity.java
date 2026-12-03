package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Outline;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.widget.AdapterView;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.adapter.SongAdapter;
import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.ActionBarUtils;
import com.github.skobarpsk.holomusic.util.AlbumArtLoader;

import java.util.List;
import java.util.Locale;

public class NowPlayingActivity extends Activity implements PlaybackListener {

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, NowPlayingActivity.class);
        context.startActivity(intent);
    }

    private TextView textTitle, textArtistAlbum, textPosition, textDuration;
    private ImageView textNoArt;
    private ImageButton btnPlayPause, btnPrevious, btnNext, btnShuffle, btnRepeat, btnFavorite;
    private ImageButton btnQueue, btnSongMenu;
    private ImageView imageCover;
    private FrameLayout coverContainer;
    private SeekBar seekProgress;

    private PlayerService playerService;
    private boolean bound = false;
    // См. BaseActivity.bindRequested — тот же случай независимой привязки.
    private boolean bindRequested = false;
    private boolean activityStarted = false;
    private boolean userSeeking = false;

    // Пока диалог очереди открыт, держим ссылки на его adapter/список
    // индексов, чтобы обновлять его при смене трека извне (например, кнопкой
    // в уведомлении) — раньше это был статический снимок, который не
    // обновлялся, пока диалог открыт.
    private SongAdapter queueDialogAdapter;
    private List<Integer> queueDialogOrderIndices;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            playerService = ((PlayerService.PlayerBinder) service).getService();
            bound = true;
            if (activityStarted) {
                playerService.setListener(NowPlayingActivity.this);
                refreshUi();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_now_playing);

        if (getActionBar() != null) {
            getActionBar().setDisplayHomeAsUpEnabled(true);
            // Значок приложения убран (см. ActionBarUtils) — заголовок при
            // этом сохраняет отступ от стрелки назад.
            ActionBarUtils.hideAppIconKeepGap(getActionBar(), this);
            getActionBar().setTitle(R.string.now_playing);
        }

        textTitle = findViewById(R.id.text_track_title);
        textArtistAlbum = findViewById(R.id.text_track_artist_album);
        textPosition = findViewById(R.id.text_position);
        textDuration = findViewById(R.id.text_duration);
        textNoArt = findViewById(R.id.text_no_art);
        imageCover = findViewById(R.id.image_cover);
        coverContainer = findViewById(R.id.cover_container);
        seekProgress = findViewById(R.id.seek_progress);

        btnPlayPause = findViewById(R.id.btn_play_pause);
        btnPrevious = findViewById(R.id.btn_previous);
        btnNext = findViewById(R.id.btn_next);
        btnShuffle = findViewById(R.id.btn_shuffle);
        btnRepeat = findViewById(R.id.btn_repeat);
        btnQueue = findViewById(R.id.btn_queue);
        btnSongMenu = findViewById(R.id.btn_song_menu);

        makeCoverSquare();
        setupCoverGestures();
        setupRoundedCover();
        adjustControlRowToScreenWidth();

        btnQueue.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showQueueDialog();
            }
        });
        btnFavorite = findViewById(R.id.btn_favorite);
        btnFavorite.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!bound) return;
                Song current = playerService.getCurrentSong();
                if (current == null) return;
                SortPrefs.toggleFavorite(NowPlayingActivity.this, current.id);
                current.favorite = SortPrefs.isFavorite(NowPlayingActivity.this, current.id);
                updateFavoriteUi(current);
            }
        });
        btnSongMenu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!bound) return;
                Song song = playerService.getCurrentSong();
                if (song == null) return;
                SongActions.showMenu(NowPlayingActivity.this, song, new SongActions.Callback() {
                    @Override
                    public void onSongDeleted() {
                        // Сам плеер уже умеет само-восстанавливаться при ошибке
                        // воспроизведения (OnErrorListener -> next()), так что
                        // тут просто закрываем экран — специально дёргать
                        // next() отсюда не нужно и рискует гонкой при очереди
                        // из одного трека.
                        finish();
                    }

                    @Override
                    public void onSongUpdated() {
                        // В отличие от удаления, трек никуда не делся — экран
                        // закрывать не нужно. Но playerService.getCurrentSong()
                        // всё ещё держит Song, прочитанный ДО правки тегов —
                        // сначала подтягиваем свежие title/artist/album из
                        // MediaStore (он уже актуален — SongActions успел его
                        // пересканировать) и патчим ими живую очередь, и только
                        // потом перерисовываем экран.
                        if (bound) {
                            Song refreshed = com.github.skobarpsk.holomusic.util.MediaScanner.getSongById(
                                    NowPlayingActivity.this, song.id);
                            if (refreshed != null) {
                                playerService.refreshSongMetadata(
                                        refreshed.id, refreshed.title, refreshed.artist, refreshed.album);
                            }
                        }
                        refreshUi();
                    }
                });
            }
        });

        btnPlayPause.setOnClickListener(new View.OnClickListener() {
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
        btnPrevious.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound) playerService.previous();
            }
        });
        btnShuffle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound) {
                    playerService.toggleShuffle();
                    updateShuffleRepeatUi();
                }
            }
        });
        btnRepeat.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound) {
                    playerService.cycleRepeatMode();
                    updateShuffleRepeatUi();
                }
            }
        });

        seekProgress.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) textPosition.setText(formatTime(progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                userSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                userSeeking = false;
                if (bound) playerService.seekTo(seekBar.getProgress());
            }
        });
    }

    /** Кнопка слева от названия — показывает текущую очередь в диалоге, тап переключает трек. */
    private void showQueueDialog() {
        if (!bound) return;

        queueDialogOrderIndices = playerService.getQueueOrderIndices();
        List<Song> queueSongs = playerService.getQueueSnapshot();
        Song current = playerService.getCurrentSong();

        ListView listView = new ListView(this);
        queueDialogAdapter = new SongAdapter(this, queueSongs);
        if (current != null) queueDialogAdapter.setCurrentlyPlayingId(current.id);
        listView.setAdapter(queueDialogAdapter);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.section_queue)
                .setView(listView)
                .setNegativeButton(R.string.cancel, null)
                .create();

        // Пока диалог открыт, следующая смена трека (в том числе из
        // уведомления) должна обновить и его — см. onTrackChanged().
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                queueDialogAdapter = null;
                queueDialogOrderIndices = null;
            }
        });

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (bound && queueDialogOrderIndices != null && position < queueDialogOrderIndices.size()) {
                    // position — место в отображаемом списке, playAtIndex() же
                    // ждёт настоящий индекс в очереди сервиса.
                    playerService.playAtIndex(queueDialogOrderIndices.get(position));
                }
                dialog.dismiss();
            }
        });

        dialog.show();
    }

    /** Обновляет открытый диалог очереди (если он сейчас открыт) на смену трека. */
    private void refreshQueueDialogIfOpen() {
        if (queueDialogAdapter == null || !bound) return;
        queueDialogOrderIndices = playerService.getQueueOrderIndices();
        List<Song> freshQueue = playerService.getQueueSnapshot();
        queueDialogAdapter.clear();
        queueDialogAdapter.addAll(freshQueue);
        Song current = playerService.getCurrentSong();
        queueDialogAdapter.setCurrentlyPlayingId(current != null ? current.id : -1);
    }

    /**
     * Лёгкое скругление углов обложки через ViewOutlineProvider — штатный
     * способ на API 21+, не требует ручной обрезки битмапа. На API 16-20
     * (совсем старые устройства) просто останутся прямые углы — не критично.
     */
    private void setupRoundedCover() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            final float radiusPx = 16 * getResources().getDisplayMetrics().density;
            coverContainer.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
                }
            });
            coverContainer.setClipToOutline(true);
        }
    }

    /**
     * Делаем область обложки квадратной программно (без ConstraintLayout):
     * высота выставляется равной фактической ширине после первого layout-прохода.
     */
    /**
     * Делаем область обложки квадратной программно (без ConstraintLayout).
     * В портретной ориентации ширина — это то, что задано layout'ом, а
     * высота свободна, поэтому подгоняем высоту под ширину (как раньше).
     * В ландшафте наоборот: cover_container в альбомном layout уже получает
     * фиксированную высоту (match_parent по вертикали экрана), а ширина
     * wrap_content — там дефицитный размер именно ширина, подгоняем её под
     * высоту. Без этой развилки в ландшафте обложка считалась бы от очень
     * широкого экрана и получалась гигантской по высоте, выталкивая кнопки
     * управления за пределы видимой области.
     */
    /**
     * Ряд кнопок управления (shuffle/prev/play/next/repeat) задан в XML
     * фиксированными размерами — на узких/невысоких экранах это могло
     * приводить к обрезанию крайних кнопок (не помещались по ширине).
     * Подгоняем размер каждой кнопки (сохраняя её круглой — width всегда
     * равен height) и отступы под реально доступную ширину, если нужно.
     * Не снимаем листенер — тогда это же самое отработает и при повороте
     * экрана, пересчитывая масштаб заново от исходных, ещё не уменьшенных
     * XML-размеров (сохранённых в теге при первом проходе), а не от уже
     * применённого в прошлый раз масштаба — иначе кнопки бы схлопывались
     * при каждом новом layout-проходе всё сильнее.
     */
    private void adjustControlRowToScreenWidth() {
        final View controlRow = findViewById(R.id.control_row);
        if (controlRow == null) return;
        final ImageButton[] buttons = {btnShuffle, btnPrevious, btnPlayPause, btnNext, btnRepeat};

        controlRow.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                int availableWidth = controlRow.getWidth();
                if (availableWidth <= 0) return;

                int[] baseSize = new int[buttons.length];
                int[] baseMargin = new int[buttons.length];
                int[] basePadding = new int[buttons.length];
                int neededWidth = 0;

                for (int i = 0; i < buttons.length; i++) {
                    ImageButton btn = buttons[i];
                    int[] base = (int[]) btn.getTag(R.id.control_row);
                    ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) btn.getLayoutParams();
                    if (base == null) {
                        // Первый проход — запоминаем исходные XML-размеры, чтобы
                        // при следующих вызовах (например, после поворота экрана)
                        // масштабировать всегда от них, а не от уже уменьшенных.
                        base = new int[]{lp.width, lp.leftMargin + lp.rightMargin, btn.getPaddingLeft()};
                        btn.setTag(R.id.control_row, base);
                    }
                    baseSize[i] = base[0];
                    baseMargin[i] = base[1];
                    basePadding[i] = base[2];
                    neededWidth += baseSize[i] + baseMargin[i];
                }

                float scale = neededWidth > availableWidth ? (float) availableWidth / neededWidth : 1f;

                for (int i = 0; i < buttons.length; i++) {
                    ImageButton btn = buttons[i];
                    ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) btn.getLayoutParams();
                    int newSize = Math.round(baseSize[i] * scale);
                    int newMargin = Math.round((baseMargin[i] / 2f) * scale);
                    if (lp.width == newSize && lp.leftMargin == newMargin) continue; // без изменений — не дёргаем layout зря
                    lp.width = newSize;
                    lp.height = newSize;
                    lp.leftMargin = newMargin;
                    lp.rightMargin = newMargin;
                    btn.setLayoutParams(lp);
                    int newPadding = Math.round(basePadding[i] * scale);
                    btn.setPadding(newPadding, newPadding, newPadding, newPadding);
                }
            }
        });
    }

    private void makeCoverSquare() {
        final boolean isLandscape = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;

        coverContainer.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                ViewGroup.LayoutParams params = coverContainer.getLayoutParams();
                if (isLandscape) {
                    int height = coverContainer.getHeight();
                    if (height > 0 && params.width != height) {
                        params.width = height;
                        coverContainer.setLayoutParams(params);
                    }
                } else {
                    int width = coverContainer.getWidth();
                    if (width > 0 && params.height != width) {
                        params.height = width;
                        coverContainer.setLayoutParams(params);
                    }
                }
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        bindRequested = bindService(new Intent(this, PlayerService.class), connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        super.onStop();
        activityStarted = false;
        if (bound) {
            playerService.clearListener(this);
        }
        if (bindRequested) {
            unbindService(connection);
            bindRequested = false;
        }
        bound = false;
    }

    private void refreshUi() {
        Song song = playerService.getCurrentSong();
        if (song == null) {
            // После Stop/очистки очереди на экране оставались название и
            // обложка последнего трека. Явно показываем пустое состояние.
            textTitle.setText("");
            textArtistAlbum.setText("");
            textPosition.setText(formatTime(0));
            textDuration.setText(formatTime(0));
            seekProgress.setMax(0);
            seekProgress.setProgress(0);
            imageCover.setImageDrawable(null);
            textNoArt.setVisibility(View.VISIBLE);
            updateFavoriteUi(null);
            updateShuffleRepeatUi();
            onPlaybackStateChanged(false);
            return;
        }
        textTitle.setText(song.title);
        textArtistAlbum.setText(song.artist + " — " + song.album);
        seekProgress.setMax(playerService.getDuration());
        updateFavoriteUi(song);
        updateShuffleRepeatUi();
        onPlaybackStateChanged(playerService.isPlaying());
        loadCoverArt(song);
    }

    private void loadCoverArt(Song song) {
        textNoArt.setVisibility(View.VISIBLE);
        // Не берём coverContainer.getWidth() — сразу после поворота экрана
        // он может быть ещё не окончательным: makeCoverSquare() донастраивает
        // размер контейнера под квадрат отдельным, независимым
        // GlobalLayoutListener'ом, который в этот момент мог ещё не успеть
        // сработать. Раньше это иногда приводило к декодированию обложки под
        // промежуточный (меньший) размер с последующим растягиванием под
        // реальный — отсюда и "мыльность" после поворота. Берём размер от
        // самого экрана вместо контейнера — он не зависит от того, на каком
        // именно layout-проходе мы сейчас находимся. Именно min(width,
        // height), не max: контейнер — квадрат по короткой стороне экрана
        // что в портретной ориентации (сторона = ширина экрана), что в
        // альбомной (сторона = высота экрана) — это всегда одна и та же
        // физическая короткая сторона телефона; max() декодировал бы
        // заметно крупнее, чем контейнеру вообще когда-либо нужно.
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int targetSize = Math.min(dm.widthPixels, dm.heightPixels);
        final long requestedSongId = song.id;
        AlbumArtLoader.loadInto(song.id, song.path, imageCover, targetSize, new AlbumArtLoader.Callback() {
            @Override
            public void onArtLoaded(android.graphics.Bitmap bitmap) {
                // Экран мог уйти на другой трек, пока грузилась картинка —
                // не трогаем плейсхолдер, если он уже не про этот запрос.
                if (currentSongId() != requestedSongId) return;
                textNoArt.setVisibility(bitmap == null ? View.VISIBLE : View.GONE);
            }
        });
    }

    private long currentSongId() {
        if (!bound) return -1;
        Song current = playerService.getCurrentSong();
        return current != null ? current.id : -1;
    }

    private void updateFavoriteUi(Song song) {
        boolean fav = song != null && SortPrefs.isFavorite(this, song.id);
        btnFavorite.setImageResource(fav ? R.drawable.ic_heart_filled : R.drawable.ic_heart_outline);
    }

    private void updateShuffleRepeatUi() {
        int activeColor = getResources().getColor(R.color.holo_blue);
        int inactiveColor = getResources().getColor(R.color.text_secondary);

        btnShuffle.setColorFilter(playerService.isShuffle() ? activeColor : inactiveColor);

        int repeat = playerService.getRepeatMode();
        btnRepeat.setColorFilter(repeat == PlayerService.REPEAT_OFF ? inactiveColor : activeColor);
        btnRepeat.setImageResource(repeat == PlayerService.REPEAT_ONE ? R.drawable.ic_repeat_one : R.drawable.ic_repeat);
    }

    @Override
    public void onTrackChanged() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                refreshUi();
                refreshQueueDialogIfOpen();
            }
        });
    }

    @Override
    public void onPlaybackStateChanged(final boolean isPlaying) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                btnPlayPause.setImageResource(isPlaying
                        ? R.drawable.ic_media_pause
                        : R.drawable.ic_media_play);
            }
        });
    }

    @Override
    public void onProgress(final int positionMs, final int durationMs) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!userSeeking) {
                    seekProgress.setMax(durationMs);
                    seekProgress.setProgress(positionMs);
                    textPosition.setText(formatTime(positionMs));
                    textDuration.setText(formatTime(durationMs));
                }
            }
        });
    }

    private String formatTime(int ms) {
        int totalSeconds = ms / 1000;
        int minutes = totalSeconds / 60;
        int seconds = totalSeconds % 60;
        return String.format(Locale.getDefault(), "%d:%02d", minutes, seconds);
    }

    /**
     * Жесты на обложке. Каждый включается отдельно в настройках интерфейса
     * (по умолчанию все выключены), поэтому настройки читаем в момент жеста.
     * Если ни один не включён, обложка ведёт себя как раньше.
     */
    private void setupCoverGestures() {
        final float minSwipePx = 64 * getResources().getDisplayMetrics().density;
        final android.view.GestureDetector detector = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(android.view.MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(android.view.MotionEvent e) {
                        if (!bound || !SortPrefs.isGestureEnabled(NowPlayingActivity.this,
                                SortPrefs.GESTURE_PLAYER_DOUBLE_TAP)) return false;
                        playerService.togglePlayPause();
                        return true;
                    }

                    @Override
                    public boolean onFling(android.view.MotionEvent e1, android.view.MotionEvent e2,
                                           float velocityX, float velocityY) {
                        if (e1 == null || e2 == null || !bound) return false;
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        if (Math.abs(dx) >= minSwipePx && Math.abs(dx) > Math.abs(dy) * 2) {
                            if (!SortPrefs.isGestureEnabled(NowPlayingActivity.this,
                                    SortPrefs.GESTURE_PLAYER_SWIPE)) return false;
                            if (dx < 0) {
                                playerService.next();
                            } else {
                                playerService.previous();
                            }
                            return true;
                        }
                        if (dy >= minSwipePx && dy > Math.abs(dx) * 2) {
                            if (!SortPrefs.isGestureEnabled(NowPlayingActivity.this,
                                    SortPrefs.GESTURE_PLAYER_CLOSE)) return false;
                            finish();
                            return true;
                        }
                        return false;
                    }
                });
        coverContainer.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                return detector.onTouchEvent(event);
            }
        });
    }

    @Override
    public boolean onCreateOptionsMenu(android.view.Menu menu) {
        getMenuInflater().inflate(R.menu.menu_now_playing, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        if (item.getItemId() == R.id.action_settings) {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        }
        if (item.getItemId() == R.id.action_sleep_timer) {
            if (bound) com.github.skobarpsk.holomusic.util.SleepTimerDialog.show(this, playerService);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

}
