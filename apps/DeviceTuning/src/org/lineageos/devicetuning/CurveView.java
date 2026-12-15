package org.lineageos.devicetuning;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/** 電壓／頻率曲線：橫軸是電壓檔，縱軸是電壓，各點可上下拖曳。 */
public class CurveView extends View {
    private static final int STEP_UV = 4000;

    private final Paint mLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mGuide = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private List<Tuning.Point> mPoints = new ArrayList<>();
    private IntConsumer mListener;
    private int mLow;
    private int mHigh;
    private int mSelected = -1;
    private int mGuideColor;
    private boolean mShowCurrent = true;
    private boolean mShowStock;
    private boolean mShowSaving;

    public CurveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        TypedValue color = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.colorAccent, color, true);
        mLine.setColor(color.data);
        mLine.setStrokeWidth(dp(2));
        context.getTheme().resolveAttribute(android.R.attr.textColorSecondary, color, true);
        int secondary = color.resourceId != 0 ? context.getColor(color.resourceId) : color.data;
        mGuideColor = secondary;
        mGuide.setColor(secondary);
        mGuide.setStyle(Paint.Style.STROKE);
        mGuide.setStrokeWidth(dp(1));
        mText.setColor(secondary);
        mText.setTextSize(dp(10));
    }

    /** 選擇要畫哪些曲線：目前（實線）、原廠（虛線）、省電（點線）。 */
    void setShown(boolean current, boolean stock, boolean saving) {
        mShowCurrent = current;
        mShowStock = stock;
        mShowSaving = saving;
        invalidate();
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    /** points 會直接被拖曳修改；listener 收到被選取點的索引。 */
    void setPoints(List<Tuning.Point> points, IntConsumer listener) {
        mPoints = points;
        mListener = listener;
        mLow = Integer.MAX_VALUE;
        mHigh = 0;
        for (Tuning.Point p : points) {
            mLow = Math.min(mLow, p.min);
            mHigh = Math.max(mHigh, p.stock);
        }
        invalidate();
    }

    private float x(int i) {
        float left = dp(36);
        float width = getWidth() - left - dp(10);
        return left + (mPoints.size() > 1 ? width * i / (mPoints.size() - 1) : width / 2);
    }

    private float y(int uv) {
        float top = dp(10);
        float height = getHeight() - top - dp(22);
        return top + height * (mHigh - uv) / Math.max(1, mHigh - mLow);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mPoints.isEmpty()) {
            return;
        }
        for (int uv : new int[] {mLow, (mLow + mHigh) / 2, mHigh}) {
            canvas.drawText(Integer.toString(uv / 1000), 0, y(uv) + dp(4), mText);
        }
        Path stock = new Path();
        Path saving = new Path();
        Path current = new Path();
        int labelEvery = Math.max(1, mPoints.size() / 6);
        for (int i = 0; i < mPoints.size(); i++) {
            Tuning.Point p = mPoints.get(i);
            if (i == 0) {
                stock.moveTo(x(i), y(p.stock));
                saving.moveTo(x(i), y(p.fb48));
                current.moveTo(x(i), y(p.current));
            } else {
                stock.lineTo(x(i), y(p.stock));
                saving.lineTo(x(i), y(p.fb48));
                current.lineTo(x(i), y(p.current));
            }
            if (i % labelEvery == 0) {
                canvas.drawText(Integer.toString(p.mhz), x(i) - dp(10), getHeight() - dp(4), mText);
            }
        }
        if (mShowStock) {
            mGuide.setPathEffect(new DashPathEffect(new float[] {dp(6), dp(4)}, 0));
            canvas.drawPath(stock, mGuide);
        }
        if (mShowSaving) {
            mGuide.setPathEffect(new DashPathEffect(new float[] {dp(1), dp(3)}, 0));
            canvas.drawPath(saving, mGuide);
        }
        if (!mShowCurrent) {
            return;
        }
        mLine.setStyle(Paint.Style.STROKE);
        canvas.drawPath(current, mLine);
        mLine.setStyle(Paint.Style.FILL);
        for (int i = 0; i < mPoints.size(); i++) {
            canvas.drawCircle(x(i), y(mPoints.get(i).current),
                    dp(i == mSelected ? 7 : 4), mLine);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled() || !mShowCurrent || mPoints.isEmpty()) {
            return false;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mSelected = 0;
            for (int i = 1; i < mPoints.size(); i++) {
                if (Math.abs(x(i) - event.getX()) < Math.abs(x(mSelected) - event.getX())) {
                    mSelected = i;
                }
            }
            // 拖曳曲線時不讓清單跟著捲動
            getParent().requestDisallowInterceptTouchEvent(true);
        } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE && mSelected >= 0) {
            Tuning.Point p = mPoints.get(mSelected);
            float top = dp(10);
            float height = getHeight() - top - dp(22);
            int uv = mHigh - (int) ((event.getY() - top) * (mHigh - mLow) / height);
            uv = p.stock - Math.round((p.stock - uv) / (float) STEP_UV) * STEP_UV;
            p.current = Math.max(p.min, Math.min(p.stock, uv));
        }
        if (mSelected >= 0 && mListener != null) {
            mListener.accept(mSelected);
        }
        invalidate();
        return true;
    }
}
