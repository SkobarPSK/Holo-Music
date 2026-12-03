package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.util.ActionBarUtils;
import com.github.skobarpsk.holomusic.util.MediaScanner;

import java.util.List;
import java.util.Set;

/** Настройки — раздел "Интерфейс": экран по умолчанию, боковое меню, сортировка, миниатюры. */
public class SettingsInterfaceActivity extends Activity {

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }


    private LinearLayout drawerSettingsContainer;
    private TextView defaultScreenText;
    private List<DrawerSection> order;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings_interface);

        if (getActionBar() != null) {
            getActionBar().setDisplayHomeAsUpEnabled(true);
            // Значок приложения убран (см. ActionBarUtils) — заголовок при
            // этом сохраняет отступ от стрелки назад.
            ActionBarUtils.hideAppIconKeepGap(getActionBar(), this);
            getActionBar().setTitle(R.string.settings_category_interface);
        }

        setupLanguageSection();
        setupDefaultScreenSection();
        setupDrawerSection();
        setupSortSection();
        setupThumbnailsSection();
        setupLikeInMiniSection();
        setupGesturesSection();
    }

    // ---------- Язык ----------

    private void setupLanguageSection() {
        final TextView languageText = findViewById(R.id.text_language);
        refreshLanguageText(languageText);

        languageText.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // "Системный" первым пунктом, дальше — поддерживаемые
                // языки в порядке SortPrefs.SUPPORTED_LANGUAGES (единственное
                // место, которое нужно расширить при добавлении языка).
                final String[] codes = new String[SortPrefs.SUPPORTED_LANGUAGES.length + 1];
                CharSequence[] labels = new CharSequence[codes.length];
                codes[0] = "";
                labels[0] = getString(R.string.language_system);
                for (int i = 0; i < SortPrefs.SUPPORTED_LANGUAGES.length; i++) {
                    codes[i + 1] = SortPrefs.SUPPORTED_LANGUAGES[i];
                    labels[i + 1] = languageDisplayName(SortPrefs.SUPPORTED_LANGUAGES[i]);
                }

                new AlertDialog.Builder(SettingsInterfaceActivity.this)
                        .setTitle(R.string.language_setting_title)
                        .setItems(labels, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                String chosen = codes[which];
                                if (chosen.equals(SortPrefs.getLanguage(SettingsInterfaceActivity.this))) {
                                    return; // тот же язык — перезапуск не нужен
                                }
                                confirmLanguageChange(chosen);
                            }
                        })
                        .show();
            }
        });
    }

    private void confirmLanguageChange(final String languageCode) {
        new AlertDialog.Builder(this)
                .setMessage(R.string.language_change_restart_message)
                .setPositiveButton(R.string.restart, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        SortPrefs.setLanguage(SettingsInterfaceActivity.this, languageCode);
                        restartApp();
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /**
     * "Настоящий" перезапуск процесса. Раньше здесь сразу после
     * startActivity() вызывался killProcess() — но Intent с NEW_TASK для
     * того же приложения не создаёт новый OS-процесс, это всё тот же PID,
     * что и у текущего экрана. killProcess() убивал заодно и только что
     * запрошенную Activity — приложение просто закрывалось, а не
     * перезапускалось, и смена языка выглядела так, будто "не работает".
     * Правильный способ — дать текущему процессу полностью умереть, а
     * перезапуск запланировать через AlarmManager с небольшой задержкой:
     * тогда система создаёт для него уже настоящий новый процесс.
     */
    private void restartApp() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        int flags = android.app.PendingIntent.FLAG_ONE_SHOT;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            flags |= android.app.PendingIntent.FLAG_IMMUTABLE;
        }
        android.app.PendingIntent pendingIntent = android.app.PendingIntent.getActivity(this, 0, intent, flags);
        android.app.AlarmManager alarmManager = (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
        if (alarmManager != null) {
            alarmManager.set(android.app.AlarmManager.RTC, System.currentTimeMillis() + 300, pendingIntent);
        }
        // finishAffinity() закрывает весь стек Activity этого приложения,
        // System.exit(0) гарантированно валит процесс целиком (включая
        // PlayerService, если он был запущен) — только после этого имеет
        // смысл запланированный выше перезапуск.
        finishAffinity();
        System.exit(0);
    }

    private void refreshLanguageText(TextView languageText) {
        String code = SortPrefs.getLanguage(this);
        languageText.setText(code.isEmpty() ? getString(R.string.language_system) : languageDisplayName(code));
    }

    /**
     * Названия языков традиционно показываются на самих себе ("Русский",
     * "English"), а не переводятся вместе с языком интерфейса — поэтому
     * это литералы в коде, а не строковый ресурс.
     */
    private static CharSequence languageDisplayName(String code) {
        switch (code) {
            case "ru":
                return "Русский";
            case "en":
                return "English";
            case "es":
                return "Español";
            case "uk":
                return "Українська";
            case "be":
                return "Беларуская";
            case "pl":
                return "Polski";
            case "fr":
                return "Français";
            case "pt-BR":
                return "Português (Brasil)";
            default:
                return code;
        }
    }

    // ---------- Экран по умолчанию ----------

    private void setupDefaultScreenSection() {
        defaultScreenText = findViewById(R.id.text_default_screen);
        refreshDefaultScreenText();

        defaultScreenText.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final DrawerSection[] all = DrawerSection.values();
                CharSequence[] labels = new CharSequence[all.length];
                for (int i = 0; i < all.length; i++) {
                    labels[i] = getString(all[i].titleRes);
                }
                new AlertDialog.Builder(SettingsInterfaceActivity.this)
                        .setTitle(R.string.default_screen_title)
                        .setItems(labels, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                SortPrefs.setDefaultScreen(SettingsInterfaceActivity.this, all[which]);
                                refreshDefaultScreenText();
                            }
                        })
                        .show();
            }
        });
    }

    private void refreshDefaultScreenText() {
        defaultScreenText.setText(getString(SortPrefs.getDefaultScreen(this).titleRes));
    }

    // ---------- Боковое меню: порядок + видимость ----------

    private void setupDrawerSection() {
        drawerSettingsContainer = findViewById(R.id.drawer_settings_container);
        order = SortPrefs.getDrawerOrder(this);
        refreshDrawerSettingsList();
    }

    private void refreshDrawerSettingsList() {
        drawerSettingsContainer.removeAllViews();
        Set<DrawerSection> hidden = SortPrefs.getHiddenSections(this);
        LayoutInflater inflater = LayoutInflater.from(this);

        for (int i = 0; i < order.size(); i++) {
            final DrawerSection section = order.get(i);
            final int index = i;

            View row = inflater.inflate(R.layout.list_item_drawer_setting, drawerSettingsContainer, false);
            CheckBox checkBox = row.findViewById(R.id.checkbox_visible);
            TextView nameText = row.findViewById(R.id.text_section_name);
            View upBtn = row.findViewById(R.id.btn_move_up);
            View downBtn = row.findViewById(R.id.btn_move_down);

            nameText.setText(section.titleRes);
            checkBox.setChecked(!hidden.contains(section));

            checkBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                    SortPrefs.setSectionHidden(SettingsInterfaceActivity.this, section, !isChecked);
                }
            });

            upBtn.setEnabled(index > 0);
            upBtn.setAlpha(index > 0 ? 1f : 0.3f);
            upBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index > 0) {
                        java.util.Collections.swap(order, index, index - 1);
                        SortPrefs.setDrawerOrder(SettingsInterfaceActivity.this, order);
                        refreshDrawerSettingsList();
                    }
                }
            });

            downBtn.setEnabled(index < order.size() - 1);
            downBtn.setAlpha(index < order.size() - 1 ? 1f : 0.3f);
            downBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (index < order.size() - 1) {
                        java.util.Collections.swap(order, index, index + 1);
                        SortPrefs.setDrawerOrder(SettingsInterfaceActivity.this, order);
                        refreshDrawerSettingsList();
                    }
                }
            });

            drawerSettingsContainer.addView(row);
        }
    }

    // ---------- Сортировка ----------

    private void setupSortSection() {
        RadioGroup group = findViewById(R.id.radio_sort);
        RadioButton title = findViewById(R.id.radio_sort_title);
        RadioButton artist = findViewById(R.id.radio_sort_artist);
        RadioButton album = findViewById(R.id.radio_sort_album);

        int current = SortPrefs.getSortMode(this);
        if (current == MediaScanner.SORT_ARTIST) artist.setChecked(true);
        else if (current == MediaScanner.SORT_ALBUM) album.setChecked(true);
        else title.setChecked(true);

        group.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (checkedId == R.id.radio_sort_artist) {
                    SortPrefs.setSortMode(SettingsInterfaceActivity.this, MediaScanner.SORT_ARTIST);
                } else if (checkedId == R.id.radio_sort_album) {
                    SortPrefs.setSortMode(SettingsInterfaceActivity.this, MediaScanner.SORT_ALBUM);
                } else {
                    SortPrefs.setSortMode(SettingsInterfaceActivity.this, MediaScanner.SORT_TITLE);
                }
            }
        });
    }

    // ---------- Миниатюры обложек в списках ----------

    private void setupLikeInMiniSection() {
        Switch toggle = findViewById(R.id.switch_show_like_mini);
        toggle.setChecked(SortPrefs.isShowLikeInMini(this));
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                SortPrefs.setShowLikeInMini(SettingsInterfaceActivity.this, isChecked);
            }
        });
    }

    /** Жесты: каждый переключатель независим, по умолчанию все выключены. */
    private void setupGesturesSection() {
        bindGestureSwitch(R.id.switch_gesture_mini_swipe, SortPrefs.GESTURE_MINI_SWIPE);
        bindGestureSwitch(R.id.switch_gesture_player_swipe, SortPrefs.GESTURE_PLAYER_SWIPE);
        bindGestureSwitch(R.id.switch_gesture_player_close, SortPrefs.GESTURE_PLAYER_CLOSE);
        bindGestureSwitch(R.id.switch_gesture_player_double_tap, SortPrefs.GESTURE_PLAYER_DOUBLE_TAP);
    }

    private void bindGestureSwitch(int viewId, final String gestureKey) {
        Switch toggle = findViewById(viewId);
        toggle.setChecked(SortPrefs.isGestureEnabled(this, gestureKey));
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                SortPrefs.setGestureEnabled(SettingsInterfaceActivity.this, gestureKey, isChecked);
            }
        });
    }

    private void setupThumbnailsSection() {
        Switch toggle = findViewById(R.id.switch_show_thumbnails);
        toggle.setChecked(SortPrefs.isShowThumbnailsInLists(this));
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                SortPrefs.setShowThumbnailsInLists(SettingsInterfaceActivity.this, isChecked);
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
