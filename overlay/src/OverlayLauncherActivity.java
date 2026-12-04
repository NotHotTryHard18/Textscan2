package io.github.phototext;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Screen OCR is opt-in. The user explicitly enables the accessibility service
 * in system Settings. The service never requests screen content until a tap.
 */
public class OverlayLauncherActivity extends Activity {
    private TextView status;
    private TextView activateButton;
    private TextView keepAliveButton;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF0B1221);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(44), dp(24), dp(28));
        scroll.addView(root);
        setContentView(scroll);

        TextView heading = text("Текст с экрана", 29, Color.WHITE, true);
        root.addView(heading);
        TextView sub = text("Выделяйте текст поверх любых обычных приложений — он автоматически копируется в буфер обмена.", 16, 0xFFBAC8E1, false);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(-1, -2);
        subParams.topMargin = dp(12);
        root.addView(sub, subParams);

        status = text("", 15, 0xFF92C7FF, true);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(-1, -2);
        statusParams.topMargin = dp(28);
        root.addView(status, statusParams);

        activateButton = button("Включить плавающую кнопку", 0xFF2563EB);
        root.addView(activateButton, spaced(18));
        activateButton.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                status.setText("Для функции поверх экрана нужен Android 11 или новее.");
            } else if (ScreenOcrService.isConnected()) {
                ScreenOcrService.restoreBubble();
                status.setText("Восстанавливаем плавающую кнопку…");
                status.postDelayed(this::refreshStatus, 450);
            } else {
                // Android alone can reconnect an accessibility service.
                // Ask the user to toggle it off/on if enabled but inactive.
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });

        keepAliveButton = button("Поддерживать кнопку в фоне", 0xFF116C63);
        root.addView(keepAliveButton, spaced(12));
        keepAliveButton.setOnClickListener(v -> {
            if (KeepAliveService.isEnabled(this)) {
                KeepAliveService.disable(this);
            } else {
                // Starts a visible foreground notification from the user's tap.
                KeepAliveService.enable(this);
            }
            refreshStatus();
            status.postDelayed(this::refreshStatus, 600);
        });

        TextView batterySettings = button("Батарея и автозапуск (настройки)", 0xFF243550);
        root.addView(batterySettings, spaced(12));
        batterySettings.setOnClickListener(v -> {
            Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            settings.setData(Uri.parse("package:" + getPackageName()));
            startActivity(settings);
        });

        TextView photo = button("Распознать текст с фотографии", 0xFF243550);
        root.addView(photo, spaced(12));
        photo.setOnClickListener(v -> startActivity(new Intent(this, MainActivity.class)));

        TextView guide = text(
            "Как пользоваться:\n\n"
            + "1. В настройках «Специальные возможности» найдите «Текст с экрана» и включите службу.\n\n"
            + "2. Появится синяя кнопка в правой части экрана. Её можно перетаскивать.\n\n"
            + "3. Откройте любое приложение и нажмите на кнопку.\n\n"
            + "4. Обведите нужный текст одним пальцем. При отпускании пальца он распознаётся и копируется.\n\n"
            + "5. Чтобы уменьшить вероятность остановки, включите постоянную работу в фоне. На Xiaomi/Redmi разрешите автозапуск и режим батареи «Без ограничений». Для полного отключения выключите службу в специальных возможностях.\n\n"
            + "Распознавание выполняется на телефоне. Снимки не отправляются в интернет. "
            + "Защищённые экраны (например, некоторые банковские приложения) недоступны.",
            14, 0xFFD4DFF1, false);
        guide.setLineSpacing(dp(4), 1f);
        root.addView(guide, spaced(28));
    }

    @Override protected void onResume() {
        super.onResume();
        if (KeepAliveService.isEnabled(this)) {
            // Foreground Activity is allowed to restart the opt-in sticky
            // foreground service without another accessibility permission prompt.
            KeepAliveService.startIfEnabled(this);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && ScreenOcrService.isConnected()) {
            // Recover overlays lost after the app/background was restarted.
            ScreenOcrService.restoreBubble();
        }
        refreshStatus();
        if (status != null) {
            status.postDelayed(this::refreshStatus, 600);
        }
    }

    private void refreshStatus() {
        if (status == null || activateButton == null || keepAliveButton == null || isFinishing()) return;
        keepAliveButton.setText(KeepAliveService.isEnabled(this)
                ? "Отключить постоянную работу в фоне"
                : "Включить постоянную работу в фоне");
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            status.setText("Для захвата экрана требуется Android 11 или новее");
            activateButton.setText("Функция недоступна на этой версии Android");
            return;
        }
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String component = new ComponentName(this, ScreenOcrService.class).flattenToString();
        boolean permissionEnabled = enabled != null
                && (enabled.contains(component) || enabled.contains("io.github.phototext/.ScreenOcrService"));

        if (ScreenOcrService.isConnected()) {
            if (ScreenOcrService.isBubbleShown()) {
                status.setText("● Служба работает, плавающая кнопка показана");
            } else {
                status.setText("● Служба работает, кнопку можно восстановить");
            }
            activateButton.setText("Восстановить плавающую кнопку");
        } else if (permissionEnabled) {
            status.setText("⚠ Разрешение включено, но служба Android не работает. "
                    + "Отключите и снова включите её в специальных возможностях.");
            activateButton.setText("Перезапустить службу в настройках");
        } else {
            status.setText("○ Служба специальных возможностей выключена");
            activateButton.setText("Включить плавающую кнопку");
        }
        if (KeepAliveService.isEnabled(this)) {
            status.append(KeepAliveService.isRunning()
                    ? "\\n● Режим постоянной работы включён"
                    : "\\n○ Запускаем фоновую поддержку");
        } else {
            status.append("\\n○ Фоновая поддержка выключена");
        }
    }

    private LinearLayout.LayoutParams spaced(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private TextView button(String title, int background) {
        TextView b = text(title, 16, Color.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(54));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(background);
        shape.setCornerRadius(dp(14));
        b.setBackground(shape);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
