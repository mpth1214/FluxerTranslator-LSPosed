package com.fluxer.translator;

import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

/**
 * A small always-on-top toggle that lets the user turn the whole translation
 * feature on/off at any time, without opening the settings screen.
 *
 * It is hosted by {@link FluxerA11yService} and uses TYPE_ACCESSIBILITY_OVERLAY,
 * the same window type as the result dialog, so it needs no SYSTEM_ALERT_WINDOW
 * permission. The view is draggable (so it never permanently covers a message)
 * and a short tap flips {@link Config#enabled()}.
 */
public final class FloatingSwitch {

    private static final String TAG = "FluxerSwitch";

    private final Context mContext;
    private final WindowManager mWM;
    private TextView mButton;
    private WindowManager.LayoutParams mParams;
    private boolean mShowing;
    private int mScreenW, mScreenH;

    // Drag bookkeeping.
    private int mStartX, mStartY;
    private float mTouchX, mTouchY;
    private boolean mDragged;

    private OnToggleListener mListener;

    public interface OnToggleListener {
        void onToggled(boolean enabled);
    }

    public FloatingSwitch(Context context) {
        mContext = context;
        mWM = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    public void setOnToggleListener(OnToggleListener listener) {
        mListener = listener;
    }

    /** Add the overlay to the screen. Safe to call more than once. */
    public void show() {
        if (mShowing || mWM == null) return;
        try {
            if (mButton == null) buildView();
            mWM.addView(mButton, mParams);
            mShowing = true;
            refresh();
            Log.i(TAG, "floating switch shown");
        } catch (Throwable t) {
            Log.w(TAG, "show failed: " + t);
        }
    }

    public void hide() {
        if (!mShowing || mWM == null) return;
        try {
            mWM.removeView(mButton);
        } catch (Throwable ignored) {
        }
        mShowing = false;
    }

    public void destroy() {
        hide();
    }

    /** Re-read the enabled state and repaint the button (call on resume/toggle). */
    public void refresh() {
        if (mButton == null) return;
        boolean on = Config.enabled();
        mButton.setText(on ? R.string.switch_on : R.string.switch_off);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(16));
        bg.setColor(on ? 0xFF5865F2 : 0xFF5A5F6A); // Fluxer blurple / muted gray
        bg.setStroke(dp(1), 0x33FFFFFF);
        mButton.setBackground(bg);
    }

    private void buildView() {
        mScreenW = mContext.getResources().getDisplayMetrics().widthPixels;
        mScreenH = mContext.getResources().getDisplayMetrics().heightPixels;

        mButton = new TextView(mContext);
        mButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mButton.setTextColor(0xFFFFFFFF);
        mButton.setGravity(Gravity.CENTER);
        mButton.setPadding(dp(14), dp(7), dp(14), dp(7));
        mButton.setAlpha(0.92f);
        mButton.setShadowLayer(dp(4), 0, dp(2), 0x66000000);
        mButton.setClickable(true);
        mButton.setContentDescription(mContext.getString(R.string.switch_desc));

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        mParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        mParams.gravity = Gravity.TOP | Gravity.START;
        // Top-right, below the status bar; the user can drag it anywhere.
        mParams.x = Math.max(0, mScreenW - dp(112));
        mParams.y = dp(170);

        mButton.setOnTouchListener(this::handleTouch);
    }

    private boolean handleTouch(View v, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mStartX = mParams.x;
                mStartY = mParams.y;
                mTouchX = event.getRawX();
                mTouchY = event.getRawY();
                mDragged = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                int dx = (int) (event.getRawX() - mTouchX);
                int dy = (int) (event.getRawY() - mTouchY);
                if (Math.abs(dx) > 8 || Math.abs(dy) > 8) mDragged = true;
                if (mDragged) {
                    mParams.x = clamp(mStartX + dx, 0, mScreenW - dp(90));
                    mParams.y = clamp(mStartY + dy, 0, mScreenH - dp(48));
                    try {
                        mWM.updateViewLayout(mButton, mParams);
                    } catch (Throwable ignored) {
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!mDragged) toggle();
                return true;
            case MotionEvent.ACTION_CANCEL:
                return true;
            default:
                return true;
        }
    }

    private void toggle() {
        boolean next = !Config.enabled();
        Config.setEnabled(next, mContext);
        refresh();
        try {
            Toast.makeText(mContext,
                    next ? R.string.switch_toast_on : R.string.switch_toast_off,
                    Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
        if (mListener != null) {
            try {
                mListener.onToggled(next);
            } catch (Throwable ignored) {
            }
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                value, mContext.getResources().getDisplayMetrics()));
    }
}
