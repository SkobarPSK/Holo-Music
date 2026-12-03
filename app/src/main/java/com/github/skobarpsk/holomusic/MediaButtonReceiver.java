package com.github.skobarpsk.holomusic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.view.KeyEvent;

/**
 * Принимает нажатия кнопок гарнитуры/блютуза (ACTION_MEDIA_BUTTON)
 * на API 16–20, где MediaSession недоступна.
 *
 * Начиная с API 21 этот ресивер получает событие только в том случае,
 * если нет активной MediaSession — то есть он корректно сосуществует
 * с нашим MediaSession на новых версиях и не дублирует команды.
 *
 * Регистрируется в AndroidManifest.xml как <receiver> с фильтром
 * android.intent.action.MEDIA_BUTTON, а сам PlayerService на старте
 * вызывает AudioManager.registerMediaButtonEventReceiver(), чтобы
 * система знала, кому отдавать приоритет.
 */
public class MediaButtonReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;

        KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (event == null || event.getAction() != KeyEvent.ACTION_DOWN) return;
        // Долгое удержание кнопки приходит серией ACTION_DOWN с растущим
        // repeatCount — без этой проверки одно удержание превращалось в
        // серию переключений play/pause или треков.
        if (event.getRepeatCount() != 0) return;

        // Передаём команду в PlayerService через явный Intent с тем же
        // ACTION-константами, которые он уже умеет обрабатывать через
        // onStartCommand().  Это безопаснее, чем биндиться здесь к сервису:
        // сервис может ещё не существовать, а startService() запустит его.
        String action = null;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                // Раньше PLAY обрабатывался как toggle: нажатие «играть»
                // на уже играющем треке ставило его на паузу.
                action = PlayerService.ACTION_PLAY;
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                action = PlayerService.ACTION_PAUSE;
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                action = PlayerService.ACTION_TOGGLE_PLAY;
                break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                action = PlayerService.ACTION_NEXT;
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                action = PlayerService.ACTION_PREVIOUS;
                break;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                action = PlayerService.ACTION_STOP;
                break;
        }

        if (action != null) {
            Intent serviceIntent = new Intent(context, PlayerService.class);
            serviceIntent.setAction(action);
            context.startService(serviceIntent);
        }
    }
}
