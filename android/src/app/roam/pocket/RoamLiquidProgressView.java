package app.roam.pocket;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * Small liquid progress indicator inspired by Operit's runtime bootstrap
 * screen: a rounded track with a soft moving gradient fill and a liquid wave.
 *
 * It shows either unbounded motion (starting/waiting) or a real determinate
 * fraction (payload extraction). Purely decorative; all state text is real.
 */
public final class RoamLiquidProgressView extends View {
    private static final long PERIOD_MS = 2200L;
    private static final int TRACK_COLOR = Color.parseColor("#DCE5E0");
    private static final int FILL_DARK = Color.parseColor("#123A2C");
    private static final int FILL_LIGHT = Color.parseColor("#4E9B78");

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wavePath = new Path();
    private final RectF bounds = new RectF();
    private final RectF fillRect = new RectF();

    private float progress = 0f;
    private boolean indeterminate = true;
    private boolean active = true;

    public RoamLiquidProgressView(Context context) {
        super(context);
        init();
    }

    public RoamLiquidProgressView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public RoamLiquidProgressView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setWillNotDraw(false);
    }

    public void setActive(boolean active) {
        if (this.active != active) {
            this.active = active;
            invalidate();
        }
    }

    public void setIndeterminate(boolean indeterminate) {
        if (this.indeterminate != indeterminate) {
            this.indeterminate = indeterminate;
            invalidate();
        }
    }

    /** Sets a real fraction in 0..1 (used while extracting the payload). */
    public void setProgress(float progress) {
        float clamped = Math.max(0f, Math.min(1f, progress));
        if (Math.abs(this.progress - clamped) > 0.0001f) {
            this.progress = clamped;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float radius = h / 2f;
        bounds.set(0, 0, w, h);

        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(TRACK_COLOR);
        canvas.drawRoundRect(bounds, radius, radius, paint);

        canvas.save();
        canvas.clipPath(roundRectPath(bounds, radius));

        float phase = ((SystemClock.uptimeMillis() % PERIOD_MS) / (float) PERIOD_MS);
        float angle = phase * (float) Math.PI * 2f;

        float fillWidth;
        float fillLeft;
        if (indeterminate) {
            fillWidth = w * (0.36f + 0.10f * (float) Math.sin(phase * Math.PI * 2f));
            fillLeft = Math.max(-fillWidth, Math.min(w, (w + fillWidth) * phase - fillWidth));
        } else {
            fillWidth = Math.max(h, w * progress);
            fillLeft = 0f;
        }
        fillRect.set(fillLeft, 0, fillLeft + fillWidth, h);

        int[] colors = new int[]{FILL_DARK, FILL_LIGHT, Color.parseColor("#8FCBA8"), FILL_LIGHT};
        float[] stops = new float[]{0f, 0.42f, 0.68f, 1f};
        paint.setShader(new LinearGradient(fillRect.left, 0, fillRect.right, 0,
                colors, stops, Shader.TileMode.CLAMP));
        canvas.drawRect(fillRect, paint);

        // Thin liquid wave along the fill band.
        paint.setShader(null);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.argb(78, 255, 255, 255));
        paint.setStrokeWidth(Math.max(1f, h * 0.09f));
        paint.setStrokeCap(Paint.Cap.ROUND);
        wavePath.reset();
        float left = Math.max(0f, fillRect.left);
        float right = Math.min(w, fillRect.right);
        if (right - left > h * 0.4f) {
            float step = Math.max(3f, w / 42f);
            boolean first = true;
            for (float x = left; x <= right; x += step) {
                float y = h * 0.52f + (float) Math.sin((x / w) * Math.PI * 4f + angle) * (h * 0.14f);
                if (first) {
                    wavePath.moveTo(x, y);
                    first = false;
                } else {
                    wavePath.lineTo(x, y);
                }
            }
            canvas.drawPath(wavePath, paint);
        }
        canvas.restore();

        if (active && isAttachedToWindow()) {
            postInvalidateOnAnimation();
        }
    }

    private static Path roundRectPath(RectF rect, float radius) {
        Path path = new Path();
        path.addRoundRect(rect, radius, radius, Path.Direction.CW);
        return path;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        active = true;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        active = false;
        super.onDetachedFromWindow();
    }
}
