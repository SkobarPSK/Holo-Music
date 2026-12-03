package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.model.Song;

/**
 * Общий предок экранов, на которых должна быть видна мини-плашка плеера
 * снизу (все, кроме NowPlayingActivity и SettingsActivity). Наследник
 * вызывает setBaseContentView(int layoutRes) вместо обычного setContentView —
 * реальный layout встраивается в контейнер, под которым остаётся место
 * для мини-плеера.
 */
public abstract class BaseActivity extends Activity implements PlaybackListener {

    private FrameLayout contentContainer;
    private View miniPlayerRoot;
    private TextView miniTitle, miniArtist;
    private ImageButton miniPlayPause, miniPrevious, miniNext, miniStop, miniLike;
    private android.widget.ProgressBar miniProgress;

    // Мини-плеер должен прятаться, пока открыто боковое меню (иначе он
    // остаётся поверх затемнённого контента и торчит поверх панели меню).
    // hasCurrentSong — есть ли вообще что показывать; hiddenByDrawer —
    // временно скрыт извне (MainActivity дёргает при открытии/закрытии
    // DrawerContainer). Реальная видимость — пересечение обоих условий.
    private boolean hasCurrentSong = false;
    private boolean hiddenByDrawer = false;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }

    protected PlayerService playerService;
    protected boolean serviceBound = false;
    private boolean activityStarted = false;
    // Отдельно от serviceBound: serviceBound становится true только в
    // колбэке onServiceConnected(), а он асинхронный и может не успеть
    // прийти до onStop(), если пользователь очень быстро ушёл с экрана.
    // bindService() при этом уже вернул true, и привязка реально висит —
    // проверка onStop() по одному serviceBound такую привязку пропускала,
    // и unbindService() для неё никогда не вызывался (утечка). Этот флаг
    // отражает сам факт успешного bindService(), а не момент подключения.
    private boolean bindRequested = false;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            playerService = ((PlayerService.PlayerBinder) service).getService();
            serviceBound = true;
            if (activityStarted) {
                // Коннект — асинхронный колбэк; редко, но возможно, что он
                // прилетает уже после onStop() (например, если пользователь
                // успел быстро уйти с экрана). Регистрировать слушателя
                // в этом случае не нужно — иначе он "зависнет" в сервисе
                // и его придётся ждать следующего onStop() для очистки.
                playerService.setListener(BaseActivity.this);
                refreshMiniPlayer();
                // Пока экран был не виден (например, ушли на NowPlayingActivity
                // и там переключили пару треков), он не был подписан на
                // события — live onTrackChanged() эти смены просто пропустил.
                // Раньше метка играющего трека в списке оставалась старой до
                // следующей живой смены трека. Тут при каждом переподключении
                // принудительно синхронизируем метку с реальным состоянием
                // сервиса, а не полагаемся только на то, что событие успеет
                // прилететь, пока экран активен.
                Song current = playerService.getCurrentSong();
                onNowPlayingChanged(current != null ? current.id : -1);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound = false;
        }
    };

    /**
     * Наследники вызывают это вместо setContentView(). Раньше мини-плеер
     * лежал поверх контента (FrameLayout + gravity=bottom) — на экранах,
     * где список треков почти ровно заполнял высоту экрана, последняя
     * строка оказывалась под плашкой и была недоступна для тапа. Теперь
     * контент и мини-плеер — соседи в вертикальном LinearLayout: контент
     * сжимается (layout_weight=1), плеер занимает своё место снизу,
     * ничего не перекрывая.
     */
    protected void setBaseContentView(int layoutRes) {
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        contentContainer = new FrameLayout(this);
        android.widget.LinearLayout.LayoutParams contentParams = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(contentContainer, contentParams);

        LayoutInflater.from(this).inflate(layoutRes, contentContainer, true);

        miniPlayerRoot = LayoutInflater.from(this).inflate(R.layout.view_mini_player, root, false);
        android.widget.LinearLayout.LayoutParams miniParams = new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        root.addView(miniPlayerRoot, miniParams);

        setContentView(root);
        bindMiniPlayerViews();
    }


    private void bindMiniPlayerViews() {
        miniTitle = miniPlayerRoot.findViewById(R.id.mini_title);
        miniArtist = miniPlayerRoot.findViewById(R.id.mini_artist);
        miniPlayPause = miniPlayerRoot.findViewById(R.id.mini_btn_play_pause);
        miniPrevious = miniPlayerRoot.findViewById(R.id.mini_btn_previous);
        miniNext = miniPlayerRoot.findViewById(R.id.mini_btn_next);
        miniStop = miniPlayerRoot.findViewById(R.id.mini_btn_stop);
        miniLike = miniPlayerRoot.findViewById(R.id.mini_btn_like);
        miniLike.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!serviceBound) return;
                Song song = playerService.getCurrentSong();
                if (song == null) return;
                SortPrefs.toggleFavorite(BaseActivity.this, song.id);
                song.favorite = SortPrefs.isFavorite(BaseActivity.this, song.id);
                updateMiniLike(song);
                onFavoritesChanged();
            }
        });
        miniProgress = miniPlayerRoot.findViewById(R.id.mini_progress);

        // Тап по плашке открывает «Сейчас играет», горизонтальный свайп —
        // следующий/предыдущий трек (влево — next, вправо — previous).
        // Касания разбирает GestureDetector, а не OnClickListener: иначе
        // после свайпа View всё равно засчитал бы его как клик.
        final float minSwipePx = 48 * getResources().getDisplayMetrics().density;
        final android.view.GestureDetector swipeDetector = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(android.view.MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onSingleTapUp(android.view.MotionEvent e) {
                        NowPlayingActivity.start(BaseActivity.this);
                        return true;
                    }

                    @Override
                    public boolean onFling(android.view.MotionEvent e1, android.view.MotionEvent e2,
                                           float velocityX, float velocityY) {
                        if (e1 == null || e2 == null || !serviceBound) return false;
                        if (!SortPrefs.isGestureEnabled(BaseActivity.this, SortPrefs.GESTURE_MINI_SWIPE)) return false;
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        // Только преимущественно горизонтальный жест достаточной длины.
                        if (Math.abs(dx) < minSwipePx || Math.abs(dx) < Math.abs(dy) * 2) return false;
                        if (dx < 0) {
                            playerService.next();
                        } else {
                            playerService.previous();
                        }
                        return true;
                    }
                });
        miniPlayerRoot.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                return swipeDetector.onTouchEvent(event);
            }
        });
        miniPlayPause.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (serviceBound) playerService.togglePlayPause();
            }
        });
        miniPrevious.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (serviceBound) playerService.previous();
            }
        });
        miniNext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (serviceBound) playerService.next();
            }
        });
        miniStop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (serviceBound) playerService.stop();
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
        if (serviceBound) {
            playerService.clearListener(this);
        }
        if (bindRequested) {
            // unbindService() нужно вызывать для каждого успешного
            // bindService(), даже если onServiceConnected() ещё не
            // прилетел к этому моменту — иначе привязка остаётся висеть
            // в ActivityManager на весь срок жизни процесса.
            unbindService(connection);
            bindRequested = false;
        }
        serviceBound = false;
    }

    private void refreshMiniPlayer() {
        if (miniPlayerRoot == null || !serviceBound) return;
        Song song = playerService.getCurrentSong();
        hasCurrentSong = song != null;
        applyMiniPlayerVisibility();
        if (song == null) return;
        miniTitle.setText(song.title);
        miniArtist.setText(song.artist);
        miniPlayPause.setImageResource(playerService.isPlaying()
                ? R.drawable.ic_media_pause
                : R.drawable.ic_media_play);
        updateMiniLike(song);
    }

    /** Кнопка «нравится» в мини-плеере: скрывается настройкой, иначе отражает состояние трека. */
    private void updateMiniLike(Song song) {
        if (miniLike == null) return;
        if (!SortPrefs.isShowLikeInMini(this)) {
            miniLike.setVisibility(View.GONE);
            return;
        }
        miniLike.setVisibility(View.VISIBLE);
        miniLike.setImageResource(SortPrefs.isFavorite(this, song.id)
                ? R.drawable.ic_heart_filled : R.drawable.ic_heart_outline);
    }

    /** Избранное изменено из мини-плеера — экран может обновить свой список. */
    protected void onFavoritesChanged() {
    }

    /** Вызывается извне (MainActivity) при открытии/закрытии бокового меню. */
    protected void setMiniPlayerHiddenByDrawer(boolean hidden) {
        hiddenByDrawer = hidden;
        applyMiniPlayerVisibility();
    }

    private static final int MINI_PLAYER_FADE_MS = 150;

    private void applyMiniPlayerVisibility() {
        if (miniPlayerRoot == null) return;
        boolean shouldShow = hasCurrentSong && !hiddenByDrawer;

        // Снимаем слушателя перед cancel(): у Android cancel() тоже
        // вызывает onAnimationEnd() отменяемой анимации, и если это была
        // недоигравшая fade-out (с setVisibility(GONE) в конце), она бы
        // спрятала плеер именно в момент, когда мы решили его показать.
        // Раньше здесь ещё было сравнение с getVisibility(), но во время
        // fade-out он остаётся VISIBLE до самого конца анимации — это
        // давало ложное "уже в нужном состоянии" и плеер пропадал молча.
        miniPlayerRoot.animate().setListener(null).cancel();

        if (shouldShow) {
            if (miniPlayerRoot.getVisibility() != View.VISIBLE) {
                miniPlayerRoot.setAlpha(0f);
                miniPlayerRoot.setVisibility(View.VISIBLE);
            }
            miniPlayerRoot.animate().alpha(1f).setDuration(MINI_PLAYER_FADE_MS).start();
        } else {
            miniPlayerRoot.animate().alpha(0f).setDuration(MINI_PLAYER_FADE_MS)
                    .setListener(new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            miniPlayerRoot.setVisibility(View.GONE);
                        }
                    }).start();
        }
    }

    @Override
    public void onTrackChanged() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                refreshMiniPlayer();
                Song current = serviceBound ? playerService.getCurrentSong() : null;
                onNowPlayingChanged(current != null ? current.id : -1);
            }
        });
    }

    /**
     * Хук для наследников — вызывается на смену трека (после обновления
     * мини-плеера), чтобы подсветить текущий трек в своих списках.
     * По умолчанию ничего не делает.
     */
    protected void onNowPlayingChanged(long currentSongId) {
    }

    @Override
    public void onPlaybackStateChanged(final boolean isPlaying) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (miniPlayPause != null) {
                    miniPlayPause.setImageResource(isPlaying
                            ? R.drawable.ic_media_pause
                            : R.drawable.ic_media_play);
                }
                if (miniPlayerRoot != null && !isPlaying && serviceBound && playerService.getCurrentSong() == null) {
                    hasCurrentSong = false;
                    applyMiniPlayerVisibility();
                }
            }
        });
    }

    @Override
    public void onProgress(int positionMs, int durationMs) {
        if (miniProgress == null) return;
        int progress = (durationMs > 0) ? (int) (1000L * positionMs / durationMs) : 0;
        miniProgress.setProgress(progress);
    }
}
