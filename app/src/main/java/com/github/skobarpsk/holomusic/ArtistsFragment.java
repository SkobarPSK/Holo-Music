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

import com.github.skobarpsk.holomusic.adapter.ArtistAdapter;
import com.github.skobarpsk.holomusic.model.Artist;
import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.MediaScanner;
import com.github.skobarpsk.holomusic.util.ScrollMemory;

import java.util.ArrayList;
import java.util.List;

/**
 * Вкладка ARTISTS — список исполнителей, при нажатии открывается TrackListActivity.
 * Исполнители строятся группировкой реальных отфильтрованных треков (см.
 * MediaScanner.getArtistsFromSongs), а не отдельной таблицей
 * MediaStore.Audio.Artists — так список уважает ограничение по папкам
 * из настроек и не включает не-музыкальные "псевдо-исполнителей".
 */
public class ArtistsFragment extends Fragment implements NowPlayingAware, Searchable {

    private static final String SCROLL_KEY = "artists";

    private final List<Artist> artists = new ArrayList<>();
    // Полный список — filter() режет из него в artists (который держит adapter).
    private final List<Artist> allArtists = new ArrayList<>();
    private String currentQuery = "";
    // Кэш последнего загруженного списка треков — нужен, чтобы по id
    // текущего трека найти его primaryArtistName() без повторного похода
    // в MediaStore на каждую смену трека.
    private final List<Song> loadedSongs = new ArrayList<>();
    private ArtistAdapter adapter;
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

        adapter = new ArtistAdapter(getActivity(), artists);
        listView.setAdapter(adapter);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                Artist artist = artists.get(position);
                Intent intent = new Intent(getActivity(), TrackListActivity.class);
                intent.putExtra(TrackListActivity.EXTRA_MODE, TrackListActivity.MODE_ARTIST);
                intent.putExtra(TrackListActivity.EXTRA_ARTIST_ID, artist.id);
                intent.putExtra(TrackListActivity.EXTRA_ARTIST_NAME, artist.name);
                intent.putExtra(TrackListActivity.EXTRA_TITLE, artist.name);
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

    private class LoadTask extends AsyncTask<Void, Void, List<Artist>> {
        @Override
        protected List<Artist> doInBackground(Void... voids) {
            // См. аналогичный комментарий в MusicsFragment.LoadTask — getActivity()
            // спрашиваем ровно один раз, а не на каждой строчке.
            Context activity = getActivity();
            if (activity == null) return new ArrayList<>();
            Context context = activity.getApplicationContext();
            List<Song> songs = LibraryRepository.getSongs(context, MediaScanner.SORT_TITLE);
            songs = MediaScanner.filterByFolders(songs, SortPrefs.getLibraryFolders(context));
            loadedSongs.clear();
            loadedSongs.addAll(songs);
            return MediaScanner.getArtistsFromSongs(songs);
        }

        @Override
        protected void onPostExecute(List<Artist> result) {
            if (getActivity() == null) return;
            allArtists.clear();
            allArtists.addAll(result);
            applyFilter();
            if (pendingScroll != null) {
                ScrollMemory.apply(listView, pendingScroll);
                pendingScroll = null;
            }
            if (getActivity() instanceof BaseActivity) {
                BaseActivity base = (BaseActivity) getActivity();
                if (base.serviceBound) {
                    Song current = base.playerService.getCurrentSong();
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
        artists.clear();
        if (currentQuery.trim().isEmpty()) {
            artists.addAll(allArtists);
        } else {
            // Ищем только по имени исполнителя — это то, что показано
            // крупным шрифтом в строке списка этого раздела.
            String q = currentQuery.toLowerCase();
            for (Artist a : allArtists) {
                if (a.name != null && a.name.toLowerCase().contains(q)) {
                    artists.add(a);
                }
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
        showEmpty(artists.isEmpty(), R.string.empty_library, R.string.empty_library_hint);
    }

    @Override
    public void onNowPlayingChanged(long currentSongId) {
        if (adapter == null) return;
        String primaryName = null;
        for (Song s : loadedSongs) {
            if (s.id == currentSongId) {
                primaryName = MediaScanner.primaryArtistName(s.artist);
                break;
            }
        }
        adapter.setCurrentlyPlayingName(primaryName);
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
