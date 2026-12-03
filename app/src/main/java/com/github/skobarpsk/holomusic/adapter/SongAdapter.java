package com.github.skobarpsk.holomusic.adapter;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.R;
import com.github.skobarpsk.holomusic.SortPrefs;
import com.github.skobarpsk.holomusic.model.Song;
import com.github.skobarpsk.holomusic.util.AlbumArtLoader;

import java.util.List;
import java.util.Locale;

public class SongAdapter extends ArrayAdapter<Song> {

    private static final int THUMBNAIL_SIZE_PX = 120; // с запасом под 40dp на любой плотности

    private final LayoutInflater inflater;
    private long currentlyPlayingId = -1;

    public SongAdapter(Context context, List<Song> songs) {
        super(context, 0, songs);
        inflater = LayoutInflater.from(context);
    }

    /** Помечает трек как играющий сейчас — треугольник + акцентный цвет названия. */
    public void setCurrentlyPlayingId(long songId) {
        if (this.currentlyPlayingId != songId) {
            this.currentlyPlayingId = songId;
            notifyDataSetChanged();
        }
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        ViewHolder holder;
        if (convertView == null) {
            convertView = inflater.inflate(R.layout.list_item_two_line, parent, false);
            holder = new ViewHolder();
            holder.marker = convertView.findViewById(R.id.text_now_playing_marker);
            holder.thumbnail = convertView.findViewById(R.id.image_thumbnail);
            holder.title = convertView.findViewById(R.id.text_title);
            holder.subtitle = convertView.findViewById(R.id.text_subtitle);
            holder.favorite = convertView.findViewById(R.id.text_favorite);
            holder.broken = convertView.findViewById(R.id.text_broken_marker);
            holder.duration = convertView.findViewById(R.id.text_duration);
            convertView.setTag(holder);
        } else {
            holder = (ViewHolder) convertView.getTag();
        }

        Song song = getItem(position);
        if (song != null) {
            Context ctx = getContext();
            // MediaStore подставляет "<unknown>" когда не может разобрать тег —
            // показываем локализованную строку вместо технического placeholder'а.
            String title  = isUnknown(song.title)  ? ctx.getString(R.string.unknown_title)  : song.title;
            String artist = isUnknown(song.artist) ? ctx.getString(R.string.unknown_artist) : song.artist;
            String album  = isUnknown(song.album)  ? ctx.getString(R.string.unknown_album)  : song.album;
            holder.title.setText(title);
            holder.subtitle.setText(artist + " — " + album);
            holder.favorite.setText(song.favorite ? "\u2605" : "");
            holder.broken.setVisibility(song.isBroken ? View.VISIBLE : View.GONE);
            holder.duration.setText(formatDuration(song.duration));

            boolean isPlaying = song.id == currentlyPlayingId;
            holder.marker.setVisibility(isPlaying ? View.VISIBLE : View.INVISIBLE);
            int color = getContext().getResources().getColor(isPlaying ? R.color.holo_blue : R.color.text_primary);
            holder.title.setTextColor(color);

            if (SortPrefs.isShowThumbnailsInLists(getContext())) {
                holder.thumbnail.setVisibility(View.VISIBLE);
                AlbumArtLoader.loadInto(song.id, song.path, holder.thumbnail, THUMBNAIL_SIZE_PX);
            } else {
                holder.thumbnail.setVisibility(View.GONE);
            }
        }

        return convertView;
    }

    private static boolean isUnknown(String s) {
        if (s == null || s.trim().isEmpty()) return true;
        String t = s.trim();
        return t.equalsIgnoreCase("<unknown>") || t.equalsIgnoreCase("unknown");
    }

    private static String formatDuration(long durationMs) {
        int totalSeconds = (int) (durationMs / 1000);
        return String.format(Locale.getDefault(), "%d:%02d", totalSeconds / 60, totalSeconds % 60);
    }

    private static class ViewHolder {
        TextView marker;
        ImageView thumbnail;
        TextView title;
        TextView subtitle;
        TextView favorite;
        TextView broken;
        TextView duration;
    }
}
