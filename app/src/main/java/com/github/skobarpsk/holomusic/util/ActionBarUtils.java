package com.github.skobarpsk.holomusic.util;

import android.app.ActionBar;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RectShape;
import android.util.TypedValue;

/**
 * Прячет значок приложения в ActionBar, но без setDisplayShowHomeEnabled(false).
 *
 * У setDisplayShowHomeEnabled(false) есть побочный эффект: область под
 * значок схлопывается полностью, и стрелка "назад" (или гамбургер на
 * MainActivity) начинает стоять почти вплотную к заголовку — ActionBar
 * ведь обычно резервирует под значок отдельное место, а без него ничего
 * не резервируется.
 *
 * Вместо этого показываем в слоте значка полностью прозрачный Drawable
 * заданной ширины через setIcon() — showHome остаётся включённым (по
 * умолчанию он и так включён), место под значок по-прежнему резервируется,
 * просто само изображение невидимо. Заголовок, который ActionBar кладёт
 * сразу после измеренной ширины этого слота, автоматически получает
 * ровно такой отступ от стрелки/гамбургера, какой задан здесь — в
 * миллиметрах, а не "на глаз" пробелами в строке заголовка.
 */
public final class ActionBarUtils {

    private ActionBarUtils() {}

    /** Отступ между стрелкой/гамбургером и заголовком — см. комментарий класса. */
    private static final float ICON_GAP_MM = 4f;

    public static void hideAppIconKeepGap(ActionBar actionBar, Context context) {
        if (actionBar == null || context == null) return;
        int px = (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_MM, ICON_GAP_MM, context.getResources().getDisplayMetrics());

        ShapeDrawable spacer = new ShapeDrawable(new RectShape());
        spacer.getPaint().setColor(Color.TRANSPARENT);
        spacer.getPaint().setAlpha(0);
        spacer.setIntrinsicWidth(Math.max(px, 1));
        // Высота не влияет на итоговую высоту ActionBar (та берётся из темы),
        // но должна быть ненулевой — часть реализаций ActionBar у очень старых
        // версий Android игнорирует drawable с нулевой высотой целиком.
        spacer.setIntrinsicHeight(1);

        actionBar.setIcon(spacer);
    }
}
