package com.github.skobarpsk.holomusic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.Switch;
import android.widget.TextView;

import com.github.skobarpsk.holomusic.util.ActionBarUtils;

/** Настройки — раздел "Воспроизведение": обложка на блокировке, оптимизация батареи. */
public class SettingsPlaybackActivity extends Activity {

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(com.github.skobarpsk.holomusic.util.LocaleHelper.wrap(newBase));
    }


    private TextView batteryButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings_playback);

        if (getActionBar() != null) {
            getActionBar().setDisplayHomeAsUpEnabled(true);
            // Значок приложения убран (см. ActionBarUtils) — заголовок при
            // этом сохраняет отступ от стрелки назад.
            ActionBarUtils.hideAppIconKeepGap(getActionBar(), this);
            getActionBar().setTitle(R.string.settings_category_playback);
        }

        setupLockscreenArtSection();
        setupLockscreenPlayerSection();
        setupBatteryOptimizationSection();
        setupEqualizerSection();
    }

    // ---------- Эквалайзер ----------

    private void setupEqualizerSection() {
        findViewById(R.id.btn_equalizer).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(SettingsPlaybackActivity.this, SettingsEqualizerActivity.class));
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Пользователь мог сходить в системные настройки и там что-то
        // поменять (например, вручную снять исключение) — статус мог
        // измениться, пока экран был не виден.
        refreshBatteryOptimizationStatus();
        refreshLockscreenPlayerUi();
    }

    // ---------- Обложка на экране блокировки ----------

    private void setupLockscreenArtSection() {
        Switch toggle = findViewById(R.id.switch_show_art_lockscreen);
        toggle.setChecked(SortPrefs.isShowArtOnLockscreen(this));
        toggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                SortPrefs.setShowArtOnLockscreen(SettingsPlaybackActivity.this, isChecked);
            }
        });

        Switch notifToggle = findViewById(R.id.switch_show_art_notification);
        notifToggle.setChecked(SortPrefs.isShowArtInNotification(this));
        notifToggle.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                SortPrefs.setShowArtInNotification(SettingsPlaybackActivity.this, isChecked);
            }
        });
    }

    // ---------- Оптимизация батареи ----------

    private void setupBatteryOptimizationSection() {
        batteryButton = findViewById(R.id.btn_battery_optimization);
        refreshBatteryOptimizationStatus();

        batteryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    return;
                }
                try {
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    // На некоторых прошивках этот интент недоступен — молча игнорируем.
                }
            }
        });
    }

    // ---------- Плеер на экране блокировки ----------

    private Switch switchLockPlayer, switchLockInfo;
    private View rowLockTimeout;
    private Switch switchOverrideTimeout;
    private boolean awaitingWriteSettings = false;
    private static final int[] LOCK_TIMEOUTS = {10, 15, 20, 30, 45, 60};
    private boolean awaitingOverlayPermission = false;
    private boolean updatingLockUi = false;

    private boolean hasOverlayPermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this);
    }

    private void setupLockscreenPlayerSection() {
        switchLockPlayer = findViewById(R.id.switch_lockscreen_player);
        switchLockInfo = findViewById(R.id.switch_lockscreen_info);
        rowLockTimeout = findViewById(R.id.row_lockscreen_timeout);
        switchOverrideTimeout = findViewById(R.id.switch_lockscreen_override_timeout);
        switchOverrideTimeout.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingLockUi) return;
                if (!isChecked) {
                    SortPrefs.setLockscreenOverrideTimeout(SettingsPlaybackActivity.this, false);
                    com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.restore(SettingsPlaybackActivity.this);
                    refreshLockscreenPlayerUi();
                } else if (com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.canWrite(SettingsPlaybackActivity.this)) {
                    SortPrefs.setLockscreenOverrideTimeout(SettingsPlaybackActivity.this, true);
                    refreshLockscreenPlayerUi();
                } else {
                    // Нужно право «Изменение системных настроек» — просим и возвращаем переключатель.
                    updatingLockUi = true;
                    buttonView.setChecked(false);
                    updatingLockUi = false;
                    askWriteSettingsPermission();
                }
            }
        });
        rowLockTimeout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLockscreenTimeoutDialog();
            }
        });
        refreshLockscreenPlayerUi();

        switchLockPlayer.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (updatingLockUi) return;
                if (!isChecked) {
                    SortPrefs.setLockscreenPlayer(SettingsPlaybackActivity.this, false);
                    switchLockInfo.setEnabled(false);
                } else if (hasOverlayPermission()) {
                    SortPrefs.setLockscreenPlayer(SettingsPlaybackActivity.this, true);
                    switchLockInfo.setEnabled(true);
                } else {
                    // Без права «Поверх других окон» функция не заработает:
                    // возвращаем переключатель назад и просим разрешение.
                    updatingLockUi = true;
                    buttonView.setChecked(false);
                    updatingLockUi = false;
                    askOverlayPermission();
                }
            }
        });
        switchLockInfo.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (!updatingLockUi) {
                    SortPrefs.setLockscreenInfo(SettingsPlaybackActivity.this, isChecked);
                }
            }
        });
    }

    private void refreshLockscreenPlayerUi() {
        if (switchLockPlayer == null) return;
        boolean permitted = hasOverlayPermission();
        if (awaitingOverlayPermission) {
            // Вернулись с экрана системных настроек: если право дали — включаем.
            awaitingOverlayPermission = false;
            if (permitted) SortPrefs.setLockscreenPlayer(this, true);
        }
        // Право отозвали в системе — функция не может работать, выключаем.
        if (!permitted) SortPrefs.setLockscreenPlayer(this, false);
        boolean on = SortPrefs.isLockscreenPlayer(this);
        updatingLockUi = true;
        switchLockPlayer.setChecked(on);
        switchLockInfo.setChecked(SortPrefs.isLockscreenInfo(this));
        switchLockInfo.setEnabled(on);
        // Право на запись системных настроек: если дали — включаем опцию, если отозвали — выключаем.
        boolean canWrite = com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.canWrite(this);
        if (awaitingWriteSettings) {
            awaitingWriteSettings = false;
            if (canWrite) SortPrefs.setLockscreenOverrideTimeout(this, true);
        }
        if (!canWrite && SortPrefs.isLockscreenOverrideTimeout(this)) {
            SortPrefs.setLockscreenOverrideTimeout(this, false);
            com.github.skobarpsk.holomusic.util.ScreenTimeoutOverride.restore(this);
        }
        switchOverrideTimeout.setChecked(SortPrefs.isLockscreenOverrideTimeout(this));
        switchOverrideTimeout.setEnabled(on);
        // Время имеет смысл только вместе с подменой системного тайм-аута.
        boolean timeoutActive = on && SortPrefs.isLockscreenOverrideTimeout(this);
        rowLockTimeout.setEnabled(timeoutActive);
        rowLockTimeout.setAlpha(timeoutActive ? 1f : 0.4f);
        ((TextView) findViewById(R.id.text_lockscreen_timeout_value))
                .setText(lockTimeoutLabel(SortPrefs.getLockscreenTimeoutSec(this)));
        updatingLockUi = false;
    }

    private String lockTimeoutLabel(int seconds) {
        return seconds >= 60
                ? getString(R.string.lockscreen_timeout_minute)
                : getString(R.string.lockscreen_timeout_seconds, seconds);
    }

    private void showLockscreenTimeoutDialog() {
        String[] labels = new String[LOCK_TIMEOUTS.length];
        int checked = 0;
        int current = SortPrefs.getLockscreenTimeoutSec(this);
        for (int i = 0; i < LOCK_TIMEOUTS.length; i++) {
            labels[i] = lockTimeoutLabel(LOCK_TIMEOUTS[i]);
            if (LOCK_TIMEOUTS[i] <= current) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.lockscreen_timeout_title)
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        SortPrefs.setLockscreenTimeoutSec(SettingsPlaybackActivity.this, LOCK_TIMEOUTS[which]);
                        refreshLockscreenPlayerUi();
                        dialog.dismiss();
                    }
                })
                .show();
    }

    private void askWriteSettingsPermission() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.overlay_permission_title)
                .setMessage(R.string.write_settings_permission_message)
                .setPositiveButton(R.string.overlay_permission_open, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        awaitingWriteSettings = true;
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (RuntimeException e) {
                            awaitingWriteSettings = false;
                        }
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void askOverlayPermission() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.overlay_permission_title)
                .setMessage(R.string.overlay_permission_message)
                .setPositiveButton(R.string.overlay_permission_open, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        awaitingOverlayPermission = true;
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (RuntimeException e) {
                            awaitingOverlayPermission = false;
                        }
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void refreshBatteryOptimizationStatus() {
        if (batteryButton == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            batteryButton.setText(R.string.battery_optimization_excluded);
            batteryButton.setEnabled(false);
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean excluded = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        batteryButton.setText(excluded ? R.string.battery_optimization_excluded : R.string.battery_optimization_not_excluded);
        batteryButton.setEnabled(!excluded);
        batteryButton.setTextColor(getResources().getColor(excluded ? R.color.text_secondary : R.color.holo_blue));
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
