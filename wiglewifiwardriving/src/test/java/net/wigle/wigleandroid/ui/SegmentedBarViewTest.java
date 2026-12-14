package net.wigle.wigleandroid.ui;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Test;

public class SegmentedBarViewTest {
    private static final float DELTA = 0.001f;

    @Test
    public void proportional() {
        assertArrayEquals(new float[]{50f, 0f, 25f},
                SegmentedBarView.segmentWidths(new long[]{2, 0, 1}, 4, 100f, 2f), DELTA);
    }

    @Test
    public void smallSegmentsTakeFromTheWidest() {
        assertArrayEquals(new float[]{98f, 2f},
                SegmentedBarView.segmentWidths(new long[]{9999, 1}, 10000, 100f, 2f), 0.02f);
    }

    @Test
    public void nothingToShow() {
        assertArrayEquals(new float[]{0f, 0f},
                SegmentedBarView.segmentWidths(new long[]{0, 0}, 0, 100f, 2f), DELTA);
    }
}
