package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.util.ActionBarUtils;

/**
 * Главный экран настроек — просто список разделов (Интерфейс / Библиотека /
 * Воспроизведение / О приложении), тап открывает соответствующий подэкран.
 * Раньше это был один длинный скролл со всеми настройками сразу — стало
 * заметно длиннее по мере добавления новых пунктов, разбил по разделам.
 */
public class SettingsActivity extends Activity {

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }


    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings_categories);

        if (getActionBar() != null) {
            getActionBar().setDisplayHomeAsUpEnabled(true);
            // Значок приложения убран (см. ActionBarUtils) — заголовок при
            // этом сохраняет отступ от стрелки назад.
            ActionBarUtils.hideAppIconKeepGap(getActionBar(), this);
            getActionBar().setTitle(R.string.settings);
        }

        ListView listView = findViewById(R.id.list_settings_categories);
        final SettingsCategory[] categories = SettingsCategory.values();

        ArrayAdapter<SettingsCategory> adapter = new ArrayAdapter<SettingsCategory>(this, 0, categories) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View view = convertView;
                if (view == null) {
                    view = LayoutInflater.from(getContext()).inflate(R.layout.list_item_drawer, parent, false);
                }
                TextView title = view.findViewById(R.id.text_section_title);
                // list_item_drawer — общий layout с индикатором выбранного пункта;
                // в списке разделов настроек индикатор не нужен.
                View indicator = view.findViewById(R.id.drawer_selected_indicator);
                if (indicator != null) indicator.setVisibility(View.INVISIBLE);
                if (title != null) {
                    title.setText(categories[position].titleRes);
                    title.setTextColor(getContext().getResources().getColor(R.color.text_primary));
                }
                return view;
            }
        };
        listView.setAdapter(adapter);

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                startActivity(new Intent(SettingsActivity.this, categories[position].activityClass));
            }
        });
    }

    @Override
    public boolean onOptionsItemSelected(android.view.MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }
}
