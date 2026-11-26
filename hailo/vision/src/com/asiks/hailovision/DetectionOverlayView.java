package com.asiks.hailovision;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.View;

import vendor.asiks.hailo.Detection;

/** Draws the detection boxes, labels and a status line over the camera preview. */
final class DetectionOverlayView extends View {
    private final Paint mBoxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint();
    private final Rect mTextBounds = new Rect();
    private final RectF mRect = new RectF();

    private Detection[] mDetections = new Detection[0];
    private String mStatus = "";
    private float mNpuPercent;

    DetectionOverlayView(Context context) {
        super(context);
        final float density = context.getResources().getDisplayMetrics().density;
        mDensity = density;
        mBoxPaint.setStyle(Paint.Style.STROKE);
        mBoxPaint.setStrokeWidth(3 * density);
        mTextPaint.setTextSize(16 * density);
        mTextPaint.setColor(Color.WHITE);
    }

    private final float mDensity;

    /** Hailo-8 utilization in percent, drawn as a bar in the top right corner. */
    void setNpu(float percent) {
        mNpuPercent = Math.max(0f, Math.min(100f, percent));
    }

    void setResult(Detection[] detections, String status) {
        mDetections = detections;
        mStatus = status;
        invalidate();
    }

    void setStatus(String status) {
        mStatus = status;
        invalidate();
    }

    /** Stable, distinct color per class. */
    static int colorFor(int classId) {
        return Color.HSVToColor(new float[] {(classId * 47) % 360, 0.85f, 1f});
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int w = getWidth();
        final int h = getHeight();
        final float pad = mTextPaint.getTextSize() * 0.3f;

        for (Detection d : mDetections) {
            mRect.set(d.left * w, d.top * h, d.right * w, d.bottom * h);
            final int color = colorFor(d.classId);
            mBoxPaint.setColor(color);
            canvas.drawRect(mRect, mBoxPaint);

            final String text = String.format("%s %.0f%%", d.label.isEmpty() ? "#" + d.classId : d.label,
                    d.score * 100);
            mTextPaint.getTextBounds(text, 0, text.length(), mTextBounds);
            final float textH = mTextBounds.height() + 2 * pad;
            final float top = Math.max(0, mRect.top - textH);
            mFillPaint.setColor(color);
            canvas.drawRect(mRect.left, top, mRect.left + mTextBounds.width() + 2 * pad, top + textH, mFillPaint);
            mTextPaint.setColor(Color.BLACK);
            canvas.drawText(text, mRect.left + pad, top + textH - pad, mTextPaint);
        }

        if (!mStatus.isEmpty()) {
            mTextPaint.getTextBounds(mStatus, 0, mStatus.length(), mTextBounds);
            mFillPaint.setColor(0xaa000000);
            canvas.drawRect(0, 0, mTextBounds.width() + 4 * pad, mTextBounds.height() + 3 * pad, mFillPaint);
            mTextPaint.setColor(Color.WHITE);
            canvas.drawText(mStatus, 2 * pad, mTextBounds.height() + 1.5f * pad, mTextPaint);
        }

        drawNpuBar(canvas, w, pad);
    }

    /** "NPU 7%" with a bar that turns from green to red with the load. */
    private void drawNpuBar(Canvas canvas, int w, float pad) {
        final String label = String.format("NPU %.0f%%", mNpuPercent);
        mTextPaint.getTextBounds(label, 0, label.length(), mTextBounds);
        final float barW = 140 * mDensity;
        final float barH = mTextBounds.height() + 3 * pad;
        final float left = w - barW - 4 * pad;
        final float top = 0;

        mFillPaint.setColor(0xaa000000);
        canvas.drawRect(left, top, w, barH + 2 * pad, mFillPaint);
        mFillPaint.setColor(0xff333333);
        canvas.drawRect(left + pad, top + barH - pad, w - pad, top + barH + pad, mFillPaint);
        final float t = mNpuPercent / 100f;
        mFillPaint.setColor(Color.HSVToColor(new float[] {120f * (1f - t), 0.9f, 1f}));
        canvas.drawRect(left + pad, top + barH - pad, left + pad + (w - left - 2 * pad) * t, top + barH + pad,
                mFillPaint);
        mTextPaint.setColor(Color.WHITE);
        canvas.drawText(label, left + pad, mTextBounds.height() + 1.2f * pad, mTextPaint);
    }
}
