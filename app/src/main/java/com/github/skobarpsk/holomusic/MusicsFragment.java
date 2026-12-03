package com.github.skobarpsk.holomusic;

import android.app.Fragment;
import android.content.Context;
import android.os.AsyncTask;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ListView;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.adapter.SongAdapter;
import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.MediaScanner;
import com.github.skobarpsk.holomusic.util.ScrollMemory;

import java.util.ArrayList;
import java.util.List;

/**
 * Вкладка MUSICS — плоский список всех треков на устройстве.
 * Загрузка идёт в фоне: чтение MediaStore + докачка отсутствующих тегов
 * через MediaMetadataRetriever может занять заметное время на большой
 * библиотеке, поэтому UI-поток не блокируем.
 */
public class MusicsFragment extends Fragment implements NowPlayingAware, Searchable {

    private static final String ARG_FAVORITES_ONLY = "favorites_only";

    /** Раздел «Избранное» — тот же список, но только с отмеченными треками. */
    public static MusicsFragment newInstance(boolean favoritesOnly) {
        MusicsFragment f = new MusicsFragment();
        Bundle args = new Bundle();
        args.putBoolean(ARG_FAVORITES_ONLY, favoritesOnly);
        f.setArguments(args);
        return f;
    }

    private boolean favoritesOnly;
    private boolean resumedOnce = false;
    private int[] pendingScroll;

    private ListView listView;
    private View emptyContainer;
    private TextView emptyText;
    private TextView emptyHint;
    private SongAdapter adapter;
    private final List<Song> songs = new ArrayList<>();
    private final List<Song> allSongs = new ArrayList<>();
    private LoadTask activeTask;

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        favoritesOnly = getArguments() != null && getArguments().getBoolean(ARG_FAVORITES_ONLY, false);
        pendingScroll = ScrollMemory.take(scrollKey());
        View root = inflater.inflate(R.layout.fragment_song_list, container, false);
        listView = root.findViewById(R.id.list_view);
        emptyContainer = root.findViewById(R.id.empty_container);
        emptyText = root.findViewById(R.id.empty_text);
        emptyHint = root.findViewById(R.id.empty_hint);

        adapter = new SongAdapter(getActivity(), songs);
        listView.setAdapter(adapter);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                PlayerService.playQueue(getActivity(), songs, position);
                NowPlayingActivity.start(getActivity());
            }
        });

        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                SongActions.showMenu(getActivity(), songs.get(position), new SongActions.Callback() {
                    @Override
                    public void onSongDeleted() {
                        reload();
                    }
                });
                return true;
            }
        });

        reload();
        return root;
    }

    /** Избранное изменили снаружи (кнопка в мини-плеере) — обновляем список. */
    public void refreshFavorites() {
        if (favoritesOnly) {
            reload();
        } else if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private String scrollKey() {
        return favoritesOnly ? "musics_favorites" : "musics_all";
    }

    @Override
    public void onPause() {
        super.onPause();
        // isRemoving() — фрагмент заменяют другим разделом, а не Activity
        // уходит в паузу: тогда позицию сохранять не нужно.
        if (!isRemoving()) ScrollMemory.save(scrollKey(), listView);
    }

    @Override
    public void onResume() {
        super.onResume();
        // Фрагмент никто не пересоздавал — он сам держит позицию, запись не нужна.
        ScrollMemory.discard(scrollKey());
        // В «Избранном» трек могли убрать/добавить на другом экране
        // («Сейчас играет») — при возврате обновляем список.
        if (favoritesOnly && resumedOnce) reload();
        resumedOnce = true;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        if (activeTask != null) {
            activeTask.cancel(true);
        }
    }

    public void reload() {
        if (getActivity() == null) return;
        if (activeTask != null) {
            activeTask.cancel(true);
        }
        showEmpty(songs.isEmpty(), R.string.loading_library, null);

        activeTask = new LoadTask();
        activeTask.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
    }

    /** Простой локальный фильтр по названию/артисту/альбому для SearchView. */
    @Override
    public void filter(String query) {
        songs.clear();
        if (query == null || query.trim().isEmpty()) {
            songs.addAll(allSongs);
        } else {
            // Ищем по названию, исполнителю и альбому — любое из трёх полей.
            String q = query.trim().toLowerCase();
            for (Song s : allSongs) {
                if (containsIgnoreCase(s.title, q)
                        || containsIgnoreCase(s.artist, q)
                        || containsIgnoreCase(s.album, q)) {
                    songs.add(s);
                }
            }
        }
        adapter.notifyDataSetChanged();
        updateEmptyState();
    }

    private static boolean containsIgnoreCase(String field, String lowerQuery) {
        return field != null && field.toLowerCase().contains(lowerQuery);
    }

    private void updateEmptyState() {
        if (favoritesOnly) {
            showEmpty(songs.isEmpty(), R.string.empty_favorites, R.string.empty_favorites_hint);
        } else {
            showEmpty(songs.isEmpty(), R.string.empty_library, R.string.empty_library_hint);
        }
    }

    @Override
    public void onNowPlayingChanged(long currentSongId) {
        if (adapter != null) adapter.setCurrentlyPlayingId(currentSongId);
    }

    private class LoadTask extends AsyncTask<Void, Void, List<Song>> {
        @Override
        protected List<Song> doInBackground(Void... voids) {
            // getActivity() можно безопасно спросить только один раз: фрагмент
            // может открепиться (пользователь ушёл с экрана) в любой момент,
            // пока задача выполняется в фоне, и тогда getActivity() вернёт
            // null на каждом следующем вызове. Раньше этот метод обращался
            // к ней несколько раз подряд — второй вызов посреди работы мог
            // внезапно получить null и уронить всё в NullPointerException.
            Context context = getActivity();
            if (context == null) return new ArrayList<>();
            context = context.getApplicationContext();

            List<Song> loaded = LibraryRepository.getSongs(context, SortPrefs.getSortMode(context));
            loaded = MediaScanner.filterByFolders(loaded, SortPrefs.getLibraryFolders(context));

            List<Song> result = favoritesOnly ? new ArrayList<Song>() : loaded;
            for (Song s : loaded) {
                if (isCancelled()) break;
                s.favorite = SortPrefs.isFavorite(context, s.id);
                if (favoritesOnly && s.favorite) result.add(s);
            }
            return result;
        }

        @Override
        protected void onPostExecute(List<Song> result) {
            if (getActivity() == null) return;
            allSongs.clear();
            allSongs.addAll(result);
            songs.clear();
            songs.addAll(allSongs);
            adapter.notifyDataSetChanged();
            updateEmptyState();
            if (pendingScroll != null) {
                ScrollMemory.apply(listView, pendingScroll);
                pendingScroll = null;
            }
            if (getActivity() instanceof BaseActivity) {
                BaseActivity base = (BaseActivity) getActivity();
                if (base.serviceBound) {
                    Song current = base.playerService.getCurrentSong();
                    adapter.setCurrentlyPlayingId(current != null ? current.id : -1);
                }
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
