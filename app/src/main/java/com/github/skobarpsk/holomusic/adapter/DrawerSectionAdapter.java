package com.github.skobarpsk.holomusic.adapter;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.DrawerSection;
import com.github.skobarpsk.holomusic.R;

import java.util.List;

public class DrawerSectionAdapter extends ArrayAdapter<DrawerSection> {

    private final LayoutInflater inflater;
    private DrawerSection selected;

    public DrawerSectionAdapter(Context context, List<DrawerSection> sections) {
        super(context, 0, sections);
        inflater = LayoutInflater.from(context);
    }

    public void setSelected(DrawerSection section) {
        this.selected = section;
        notifyDataSetChanged();
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View view = convertView;
        if (view == null) {
            view = inflater.inflate(R.layout.list_item_drawer, parent, false);
        }

        TextView title = view.findViewById(R.id.text_section_title);
        View indicator = view.findViewById(R.id.drawer_selected_indicator);

        DrawerSection section = getItem(position);
        if (section != null) {
            title.setText(section.titleRes);
            boolean isSelected = section == selected;
            title.setTextColor(getContext().getResources().getColor(
                    isSelected ? R.color.holo_blue : R.color.text_primary));
            if (indicator != null) {
                indicator.setVisibility(isSelected ? View.VISIBLE : View.INVISIBLE);
            }
        }
        return view;
    }
}
