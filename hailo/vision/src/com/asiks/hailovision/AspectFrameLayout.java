package com.asiks.hailovision;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.view.Gravity;
import android.widget.FrameLayout;

/** Container that keeps the preview and the overlay at the camera's aspect ratio, centered. */
final class AspectFrameLayout extends FrameLayout {
    private float mAspect = 4f / 3f;

    AspectFrameLayout(Context context) {
        super(context);
    }

    void setAspect(int width, int height) {
        if (width > 0 && height > 0) {
            mAspect = (float) width / height;
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int availW = MeasureSpec.getSize(widthSpec);
        int availH = MeasureSpec.getSize(heightSpec);
        int w = availW;
        int h = Math.round(w / mAspect);
        if (h > availH) {
            h = availH;
            w = Math.round(h * mAspect);
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    static FrameLayout.LayoutParams centered() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
    }
}
