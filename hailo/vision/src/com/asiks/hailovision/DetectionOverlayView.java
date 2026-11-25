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

    DetectionOverlayView(Context context) {
        super(context);
        final float density = context.getResources().getDisplayMetrics().density;
        mBoxPaint.setStyle(Paint.Style.STROKE);
        mBoxPaint.setStrokeWidth(3 * density);
        mTextPaint.setTextSize(16 * density);
        mTextPaint.setColor(Color.WHITE);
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
    }
}
