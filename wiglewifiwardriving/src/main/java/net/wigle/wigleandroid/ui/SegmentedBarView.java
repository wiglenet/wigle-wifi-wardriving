package net.wigle.wigleandroid.ui;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import net.wigle.wigleandroid.R;

/**
 * A horizontal bar divided into colored segments, with rounded ends. Anything left over shows as an
 * empty track.
 */
public final class SegmentedBarView extends View {
    private static final int TRACK_ALPHA = 0x4D;
    private static final float MIN_SEGMENT_DP = 2f;

    private final Paint paint = new Paint();
    private final int trackColor;
    private long[] values = new long[0];
    private int[] colors = new int[0];
    private long total = 0L;

    public SegmentedBarView(final Context context, @Nullable final AttributeSet attrs) {
        super(context, attrs);
        final TypedArray themed = context.obtainStyledAttributes(new int[]{android.R.attr.colorControlNormal});
        final int normal = themed.getColor(0, ContextCompat.getColor(context, R.color.storage_other));
        themed.recycle();
        trackColor = (normal & 0x00FFFFFF) | (TRACK_ALPHA << 24);
        final float radius = getResources().getDimension(R.dimen.storage_usage_bar_corner_radius);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(final View view, final Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        setClipToOutline(true);
    }

    /**
     * @param values the size of each segment
     * @param colors the color of each segment
     * @param total what the full width represents; at least the sum of the values
     */
    public void setSegments(final long[] values, final int[] colors, final long total) {
        this.values = values.clone();
        this.colors = colors.clone();
        this.total = total;
        invalidate();
    }

    @Override
    protected void onDraw(final Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(trackColor);
        if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) {
            canvas.scale(-1f, 1f, getWidth() / 2f, 0f);
        }
        final float density = getResources().getDisplayMetrics().density;
        final float[] widths = segmentWidths(values, total, getWidth(), MIN_SEGMENT_DP * density);
        float left = 0f;
        for (int i = 0; i < widths.length; i++) {
            paint.setColor(colors[i]);
            canvas.drawRect(left, 0f, left + widths[i], getHeight(), paint);
            left += widths[i];
        }
    }

    /**
     * Divide up the width in proportion, except that any segment with a value is wide enough to see; the
     * widest gives up the difference.
     */
    static float[] segmentWidths(final long[] values, final long total, final float width, final float minimum) {
        final float[] widths = new float[values.length];
        if (total <= 0L) {
            return widths;
        }
        float added = 0f;
        int widest = -1;
        for (int i = 0; i < values.length; i++) {
            if (values[i] <= 0L) {
                continue;
            }
            final float exact = (float) ((double) width * values[i] / total);
            widths[i] = Math.max(exact, minimum);
            added += widths[i] - exact;
            if (widest == -1 || widths[i] > widths[widest]) {
                widest = i;
            }
        }
        if (widest != -1) {
            widths[widest] = Math.max(minimum, widths[widest] - added);
        }
        return widths;
    }
}
