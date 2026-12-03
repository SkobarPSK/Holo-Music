package com.github.skobarpsk.holomusic;

import android.os.AsyncTask;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ListView;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.adapter.SongAdapter;
import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.ActionBarUtils;
import com.github.skobarpsk.holomusic.util.MediaScanner;

import java.util.ArrayList;
import java.util.List;

/**
 * Экран списка треков конкретного альбома или артиста.
 * Шапка: заголовок + "Играть все / Перемешать / В очередь".
 * Тап по треку сразу начинает воспроизведение и открывает плеер.
 */
public class TrackListActivity extends BaseActivity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_ALBUM_ID = "album_id";
    public static final String EXTRA_ARTIST_ID = "artist_id";
    public static final String EXTRA_ARTIST_NAME = "artist_name";
    public static final String EXTRA_TITLE = "title";

    public static final int MODE_ALBUM = 0;
    public static final int MODE_ARTIST = 1;

    private final List<Song> songs = new ArrayList<>();
    private SongAdapter adapter;
    private View emptyContainer;
    private TextView emptyText;
    private TextView emptyHint;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setBaseContentView(R.layout.activity_list_with_header);

        String title = getIntent().getStringExtra(EXTRA_TITLE);

        if (getActionBar() != null) {
            getActionBar().setDisplayHomeAsUpEnabled(true);
            if (title != null) getActionBar().setTitle(title);
            // Значок приложения убран (см. ActionBarUtils) — заголовок при
            // этом сохраняет отступ от стрелки назад, а не "слипается" с ней.
            ActionBarUtils.hideAppIconKeepGap(getActionBar(), this);
        }

        TextView listTitle = findViewById(R.id.text_list_title);
        TextView listSubtitle = findViewById(R.id.text_list_subtitle);
        listTitle.setText(title);
        listSubtitle.setVisibility(View.GONE);

        ListView listView = findViewById(R.id.list_view);
        emptyContainer = findViewById(R.id.empty_container);
        emptyText = findViewById(R.id.empty_text);
        emptyHint = findViewById(R.id.empty_hint);

        adapter = new SongAdapter(this, songs);
        listView.setAdapter(adapter);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                PlayerService.playQueue(TrackListActivity.this, songs, position);
                NowPlayingActivity.start(TrackListActivity.this);
            }
        });

        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                SongActions.showMenu(TrackListActivity.this, songs.get(position), new SongActions.Callback() {
                    @Override
                    public void onSongDeleted() {
                        new LoadTask().executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
                    }
                });
                return true;
            }
        });

        findViewById(R.id.btn_play_all).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (songs.isEmpty()) return;
                PlayerService.playQueue(TrackListActivity.this, songs, 0);
            }
        });
        findViewById(R.id.btn_shuffle_all).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (songs.isEmpty()) return;
                // Раньше тут всегда был индекс 0 — «перемешать» честно
                // мешало дальнейший порядок (Next/Prev), но самый первый
                // трек всегда оказывался первым в списке, а не случайным.
                int startIndex = new java.util.Random().nextInt(songs.size());
                PlayerService.playQueue(TrackListActivity.this, songs, startIndex);
                if (serviceBound) playerService.setShuffle(true);
            }
        });
        findViewById(R.id.btn_add_all_to_queue).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!serviceBound) return;
                for (Song s : songs) {
                    playerService.addToQueueEnd(s);
                }
            }
        });

        new LoadTask().executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    @Override
    protected void onNowPlayingChanged(long currentSongId) {
        if (adapter != null) adapter.setCurrentlyPlayingId(currentSongId);
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private class LoadTask extends AsyncTask<Void, Void, List<Song>> {
        @Override
        protected List<Song> doInBackground(Void... voids) {
            List<Song> result;
            int mode = getIntent().getIntExtra(EXTRA_MODE, MODE_ALBUM);
            if (mode == MODE_ALBUM) {
                long albumId = getIntent().getLongExtra(EXTRA_ALBUM_ID, -1);
                result = MediaScanner.getSongsForAlbum(TrackListActivity.this, albumId);
            } else {
                String artistName = getIntent().getStringExtra(EXTRA_ARTIST_NAME);
                result = MediaScanner.getSongsForArtistName(TrackListActivity.this, artistName);
            }
            // Та же папка-фильтрация, что и в "Все треки"/"Альбомы"/"Исполнители" —
            // иначе тут вылезали бы треки вне выбранных папок, хотя списки
            // альбомов/исполнителей их уже не показывают.
            result = MediaScanner.filterByFolders(result, SortPrefs.getLibraryFolders(TrackListActivity.this));
            // Фильтр типов файлов и мин. длительности — как в общей библиотеке.
            result = MediaScanner.filterByTypeAndDuration(result,
                    SortPrefs.getExcludedExtensions(TrackListActivity.this),
                    SortPrefs.getMinDurationSeconds(TrackListActivity.this));
            for (Song s : result) {
                MediaScanner.resolveMissingTags(s);
                s.isBroken = MediaScanner.isLikelyBroken(s.path);
            }
            return result;
        }

        @Override
        protected void onPostExecute(List<Song> result) {
            // Пользователь мог успеть уйти с экрана (Back) за время скана —
            // обновлять список и адаптер уже закрывающейся Activity незачем.
            if (isFinishing()) return;
            songs.clear();
            songs.addAll(result);
            adapter.notifyDataSetChanged();
            showEmpty(songs.isEmpty(), R.string.empty_library, R.string.empty_library_hint);
            if (serviceBound) {
                Song current = playerService.getCurrentSong();
                adapter.setCurrentlyPlayingId(current != null ? current.id : -1);
            }
        }
    }

    private void showEmpty(boolean show, int titleRes, Integer hintRes) {
        if (emptyContainer != null) {
            emptyContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        } else if (emptyText != null) {
            emptyText.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (emptyText != null && titleRes != 0) {
            emptyText.setText(titleRes);
        }
        if (emptyHint != null) {
            if (show && hintRes != null) {
                emptyHint.setText(hintRes);
                emptyHint.setVisibility(View.VISIBLE);
            } else {
                emptyHint.setVisibility(View.GONE);
            }
        }
    }

}
