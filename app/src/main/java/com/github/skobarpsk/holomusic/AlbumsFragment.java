package com.github.skobarpsk.holomusic;

import android.app.Fragment;
import android.content.Context;
import android.content.Intent;
import android.os.AsyncTask;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ListView;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.adapter.AlbumAdapter;
import com.github.skobarpsk.holomusic.model.Album;
import com.github.skobarpsk.holomusic.util.MediaScanner;
import com.github.skobarpsk.holomusic.util.ScrollMemory;

import java.util.ArrayList;
import java.util.List;

/**
 * Вкладка ALBUMS — список альбомов, при нажатии открывается TrackListActivity.
 * Альбомы строятся группировкой реальных отфильтрованных треков, а не
 * отдельной таблицей MediaStore.Audio.Albums (см. MediaScanner.getAlbumsFromSongs).
 */
public class AlbumsFragment extends Fragment implements NowPlayingAware, Searchable {

    private static final String SCROLL_KEY = "albums";

    private final List<Album> albums = new ArrayList<>();
    // Полный список — filter() режет из него в albums (который держит adapter).
    private final List<Album> allAlbums = new ArrayList<>();
    private String currentQuery = "";
    private final List<com.github.skobarpsk.holomusic.model.Song> loadedSongs = new ArrayList<>();
    private AlbumAdapter adapter;
    private ListView listView;
    private int[] pendingScroll;
    private View emptyContainer;
    private TextView emptyText;
    private TextView emptyHint;

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        pendingScroll = ScrollMemory.take(SCROLL_KEY);
        View root = inflater.inflate(R.layout.fragment_song_list, container, false);
        listView = root.findViewById(R.id.list_view);
        emptyContainer = root.findViewById(R.id.empty_container);
        emptyText = root.findViewById(R.id.empty_text);
        emptyHint = root.findViewById(R.id.empty_hint);

        adapter = new AlbumAdapter(getActivity(), albums);
        listView.setAdapter(adapter);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                Album album = albums.get(position);
                Intent intent = new Intent(getActivity(), TrackListActivity.class);
                intent.putExtra(TrackListActivity.EXTRA_MODE, TrackListActivity.MODE_ALBUM);
                intent.putExtra(TrackListActivity.EXTRA_ALBUM_ID, album.id);
                intent.putExtra(TrackListActivity.EXTRA_TITLE, album.name);
                startActivity(intent);
            }
        });

        new LoadTask().executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
        return root;
    }

    @Override
    public void onPause() {
        super.onPause();
        // isRemoving() — раздел заменяют другим, а не Activity уходит в паузу.
        if (!isRemoving()) ScrollMemory.save(SCROLL_KEY, listView);
    }

    @Override
    public void onResume() {
        super.onResume();
        // Фрагмент никто не пересоздавал — он сам держит позицию.
        ScrollMemory.discard(SCROLL_KEY);
    }

    private class LoadTask extends AsyncTask<Void, Void, List<Album>> {
        @Override
        protected List<Album> doInBackground(Void... voids) {
            // См. аналогичный комментарий в MusicsFragment.LoadTask.
            Context activity = getActivity();
            if (activity == null) return new ArrayList<>();
            Context context = activity.getApplicationContext();
            List<com.github.skobarpsk.holomusic.model.Song> songs = LibraryRepository.getSongs(context, MediaScanner.SORT_TITLE);
            songs = MediaScanner.filterByFolders(songs, SortPrefs.getLibraryFolders(context));
            loadedSongs.clear();
            loadedSongs.addAll(songs);
            return MediaScanner.getAlbumsFromSongs(songs);
        }

        @Override
        protected void onPostExecute(List<Album> result) {
            if (getActivity() == null) return;
            allAlbums.clear();
            allAlbums.addAll(result);
            applyFilter();
            if (pendingScroll != null) {
                ScrollMemory.apply(listView, pendingScroll);
                pendingScroll = null;
            }
            if (getActivity() instanceof BaseActivity) {
                BaseActivity base = (BaseActivity) getActivity();
                if (base.serviceBound) {
                    com.github.skobarpsk.holomusic.model.Song current = base.playerService.getCurrentSong();
                    onNowPlayingChanged(current != null ? current.id : -1);
                }
            }
        }
    }

    @Override
    public void filter(String query) {
        currentQuery = query == null ? "" : query;
        applyFilter();
    }

    private void applyFilter() {
        albums.clear();
        if (currentQuery.trim().isEmpty()) {
            albums.addAll(allAlbums);
        } else {
            // Ищем только по названию альбома — то, что показано крупным
            // шрифтом в строке списка этого раздела (не по исполнителю).
            String q = currentQuery.toLowerCase();
            for (Album a : allAlbums) {
                if (a.name != null && a.name.toLowerCase().contains(q)) {
                    albums.add(a);
                }
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
        showEmpty(albums.isEmpty(), R.string.empty_library, R.string.empty_library_hint);
    }

    @Override
    public void onNowPlayingChanged(long currentSongId) {
        if (adapter == null) return;
        long albumId = -1;
        for (com.github.skobarpsk.holomusic.model.Song s : loadedSongs) {
            if (s.id == currentSongId) {
                albumId = s.albumId;
                break;
            }
        }
        adapter.setCurrentlyPlayingAlbumId(albumId);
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
