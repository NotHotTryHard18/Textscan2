package io.github.phototext;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * An explicitly enabled service: no accessibility text or event data is read.
 * Only takes a screenshot following the user's tap on the visible button.
 */
public class ScreenOcrService extends AccessibilityService {
    private static volatile ScreenOcrService activeInstance;
    private WindowManager windowManager;
    private WindowManager.LayoutParams bubbleParams;
    private TextView bubble;
    private ScreenSelectionView selector;
    private Bitmap screenshot;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private boolean capturing;
    private boolean recognizing;
    private boolean destroyed;

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        destroyed = false;
        activeInstance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        showBubble();
    }

    /** Settings may show this service as enabled even when Android has stopped it. */
    public static boolean isConnected() {
        ScreenOcrService service = activeInstance;
        return service != null && !service.destroyed && service.windowManager != null;
    }

    public static boolean isBubbleShown() {
        ScreenOcrService service = activeInstance;
        return service != null && !service.destroyed
                && service.bubble != null
                && service.bubble.isAttachedToWindow()
                && service.bubble.getVisibility() == View.VISIBLE;
    }

    /** Explicitly invoked on each launcher visit or from the Restore button. */
    public static void restoreBubble() {
        ScreenOcrService service = activeInstance;
        if (service != null && !service.destroyed) {
            service.main.post(() -> {
                if (service.destroyed || service.capturing || service.selector != null) return;
                // Reattach even if WindowManager still reports an old invisible view.
                service.hideBubble();
                service.showBubble();
            });
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        // Do not read the user's UI tree or accessibility event content.
        // On some devices Android detaches the accessibility overlay while the
        // service is still connected; repair that when the foreground window changes.
        if (event != null
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && !destroyed && !capturing && selector == null && !recognizing) {
            main.post(() -> {
                if (destroyed || capturing || selector != null || recognizing) return;
                if (bubble == null || !bubble.isAttachedToWindow()) {
                    hideBubble();
                    showBubble();
                }
            });
        }
    }

    @Override public void onInterrupt() {
        // No continuous scanning to interrupt.
    }

    private void showBubble() {
        if (destroyed || windowManager == null || bubble != null) return;
        TextView view = new TextView(this);
        view.setText("▣");
        view.setTextSize(27);
        view.setTextColor(Color.WHITE);
        view.setGravity(Gravity.CENTER);
        view.setContentDescription("Выделить текст с экрана");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2563EB);
        bg.setCornerRadius(dp(30));
        bg.setStroke(dp(2), Color.WHITE);
        view.setBackground(bg);
        view.setElevation(dp(8));

        bubbleParams = new WindowManager.LayoutParams(
                dp(56), dp(56),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.TOP | Gravity.RIGHT;
        bubbleParams.x = getSharedPreferences("floating_button", MODE_PRIVATE)
                .getInt("x", dp(12));
        bubbleParams.y = getSharedPreferences("floating_button", MODE_PRIVATE)
                .getInt("y", dp(150));

        view.setOnTouchListener(new View.OnTouchListener() {
            private float downX, downY;
            private int startX, startY;
            private boolean dragged;

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = bubbleParams.x;
                        startY = bubbleParams.y;
                        dragged = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = e.getRawX() - downX;
                        float dy = e.getRawY() - downY;
                        if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) dragged = true;
                        if (dragged) {
                            bubbleParams.x = Math.max(0, startX - Math.round(dx));
                            bubbleParams.y = Math.max(0, startY + Math.round(dy));
                            try {
                                windowManager.updateViewLayout(v, bubbleParams);
                            } catch (IllegalArgumentException ignored) {}
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!dragged) {
                            startCapture();
                        } else {
                            getSharedPreferences("floating_button", MODE_PRIVATE).edit()
                                    .putInt("x", bubbleParams.x)
                                    .putInt("y", bubbleParams.y)
                                    .apply();
                        }
                        return true;
                    default:
                        return true;
                }
            }
        });
        try {
            windowManager.addView(view, bubbleParams);
            bubble = view;
        } catch (RuntimeException e) {
            toast("Не удалось показать плавающую кнопку");
        }
    }

    private void hideBubble() {
        if (bubble != null && windowManager != null) {
            try { windowManager.removeView(bubble); }
            catch (RuntimeException ignored) {}
            bubble = null;
        }
    }

    private void startCapture() {
        if (capturing || recognizing || destroyed) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            toast("Для снимка экрана нужен Android 11+");
            return;
        }
        capturing = true;
        hideBubble();
        // Wait until the floating control is removed from the compositor.
        main.postDelayed(() -> {
            if (destroyed) return;
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(),
                        new TakeScreenshotCallback() {
                    @Override public void onSuccess(ScreenshotResult result) {
                        capturing = false;
                        HardwareBuffer buffer = result.getHardwareBuffer();
                        Bitmap copy = null;
                        try {
                            ColorSpace cs = result.getColorSpace();
                            Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, cs);
                            if (hardware != null) {
                                copy = hardware.copy(Bitmap.Config.ARGB_8888, false);
                                hardware.recycle();
                            }
                        } catch (RuntimeException e) {
                            toast("Не удалось обработать снимок");
                        } finally {
                            if (buffer != null) buffer.close();
                        }
                        if (copy == null) {
                            showBubble();
                        } else {
                            showSelector(copy);
                        }
                    }

                    @Override public void onFailure(int errorCode) {
                        capturing = false;
                        toast("Экран недоступен для снимка (код " + errorCode + ")");
                        showBubble();
                    }
                });
            } catch (Exception e) {
                capturing = false;
                toast("Разрешите снимок экрана в специальных возможностях");
                showBubble();
            }
        }, 180);
    }

    private void showSelector(Bitmap image) {
        if (destroyed || windowManager == null) {
            image.recycle();
            return;
        }
        screenshot = image;
        selector = new ScreenSelectionView(this, image, new ScreenSelectionView.Listener() {
            @Override public void onSelected(Rect area) {
                closeSelector();
                recognizeArea(image, area);
            }
            @Override public void onCancelled() {
                closeSelector();
                image.recycle();
                showBubble();
            }
        });

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        try {
            windowManager.addView(selector, params);
        } catch (RuntimeException e) {
            selector = null;
            screenshot = null;
            image.recycle();
            toast("Не удалось показать выделение");
            showBubble();
        }
    }

    private void closeSelector() {
        if (selector != null && windowManager != null) {
            try { windowManager.removeView(selector); }
            catch (RuntimeException ignored) {}
            selector = null;
            screenshot = null;
        }
    }

    private void recognizeArea(Bitmap image, Rect area) {
        recognizing = true;
        showBubble();
        toast("Распознаём текст…");
        worker.execute(() -> {
            String recognized = "";
            String problem = null;
            try {
                recognized = OcrEngine.recognize(getApplicationContext(), image, area);
            } catch (Exception e) {
                problem = e.getMessage();
            } finally {
                image.recycle();
            }
            final String output = recognized;
            final String error = problem;
            main.post(() -> {
                recognizing = false;
                if (destroyed) return;
                if (error != null) {
                    toast("Ошибка распознавания: " + error);
                } else if (output.trim().isEmpty()) {
                    toast("Текст не найден, попробуйте выделить точнее");
                } else {
                    ClipboardManager clipboard = (ClipboardManager)
                            getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("Текст с экрана", output));
                        toast("Текст скопирован");
                    }
                }
            });
        });
    }

    private void toast(String message) {
        if (!destroyed) {
            Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (activeInstance == this) activeInstance = null;
        main.removeCallbacksAndMessages(null);
        closeSelector();
        hideBubble();
        if (screenshot != null) screenshot.recycle();
        worker.shutdownNow();
        super.onDestroy();
    }
}
