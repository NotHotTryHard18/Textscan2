package io.github.phototext;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** User draws a rectangle on a frozen screenshot; release starts OCR. */
public class ScreenSelectionView extends View {
    public interface Listener {
        void onSelected(Rect imageBounds);
        void onCancelled();
    }

    private final Bitmap screenshot;
    private final Listener listener;
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint dimPaint = new Paint();
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private boolean selecting;
    private float startX, startY;
    private final float density;

    public ScreenSelectionView(Context context, Bitmap screenshot, Listener listener) {
        super(context);
        this.screenshot = screenshot;
        this.listener = listener;
        density = getResources().getDisplayMetrics().density;
        dimPaint.setColor(0x99061120);
        borderPaint.setColor(0xFF60A5FA);
        borderPaint.setStrokeWidth(dp(2.5f));
        borderPaint.setStyle(Paint.Style.STROKE);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(dp(14));
        textPaint.setFakeBoldText(true);
        setClickable(true);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawBitmap(screenshot, null,
                new Rect(0, 0, getWidth(), getHeight()), imagePaint);
        canvas.drawRect(0, 0, getWidth(), getHeight(), dimPaint);
        if (selecting && rect.width() > 0 && rect.height() > 0) {
            canvas.save();
            canvas.clipRect(rect);
            canvas.drawBitmap(screenshot, null,
                    new Rect(0, 0, getWidth(), getHeight()), imagePaint);
            canvas.restore();
            canvas.drawRect(rect, borderPaint);
        }
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(0xD916243B);
        canvas.drawRoundRect(dp(10), dp(40), getWidth() - dp(10), dp(92),
                dp(12), dp(12), bg);
        canvas.drawText("Обведите текст — отпустите для копирования",
                dp(20), dp(70), textPaint);
        Paint xBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        xBg.setColor(0xFFEF4444);
        canvas.drawCircle(getWidth() - dp(31), dp(65), dp(18), xBg);
        Paint xPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        xPaint.setColor(Color.WHITE);
        xPaint.setTextSize(dp(20));
        xPaint.setTextAlign(Paint.Align.CENTER);
        canvas.drawText("×", getWidth() - dp(31), dp(72), xPaint);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float x = Math.max(0, Math.min(getWidth(), event.getX()));
        float y = Math.max(0, Math.min(getHeight(), event.getY()));
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (y < dp(100) && x > getWidth() - dp(65)) {
                    listener.onCancelled();
                    return true;
                }
                startX = x;
                startY = y;
                selecting = true;
                rect.set(x, y, x, y);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (selecting) {
                    rect.set(Math.min(startX, x), Math.min(startY, y),
                            Math.max(startX, x), Math.max(startY, y));
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (!selecting) return true;
                rect.set(Math.min(startX, x), Math.min(startY, y),
                        Math.max(startX, x), Math.max(startY, y));
                selecting = false;
                invalidate();
                if (rect.width() < dp(12) || rect.height() < dp(12)) return true;
                float scaleX = screenshot.getWidth() / (float) Math.max(1, getWidth());
                float scaleY = screenshot.getHeight() / (float) Math.max(1, getHeight());
                int left = clamp((int) Math.floor(rect.left * scaleX), 0, screenshot.getWidth() - 1);
                int top = clamp((int) Math.floor(rect.top * scaleY), 0, screenshot.getHeight() - 1);
                int right = clamp((int) Math.ceil(rect.right * scaleX), left + 1, screenshot.getWidth());
                int bottom = clamp((int) Math.ceil(rect.bottom * scaleY), top + 1, screenshot.getHeight());
                listener.onSelected(new Rect(left, top, right, bottom));
                return true;
            case MotionEvent.ACTION_CANCEL:
                selecting = false;
                invalidate();
                return true;
            default:
                return true;
        }
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private float dp(float value) {
        return value * density;
    }
}
