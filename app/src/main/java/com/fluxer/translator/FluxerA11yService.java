package com.fluxer.translator;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Accessibility service that resolves "which message did the user tap".
 *
 * Fluxer draws chat with Flutter/Skia; only the system accessibility node tree
 * carries each message's text + on-screen bounds. The Xposed hook in
 * SingleTapTranslate reports a tap's raw coordinates via broadcast; this
 * service keeps a snapshot of Fluxer's node tree, finds the node whose bounds
 * contain the tap, translates that one message, and shows a dialog with the
 * original on top and the translation below.
 *
 * The user must enable this service once in system Settings > Accessibility.
 * No APK repackaging, no proxy, no real-time/background translation.
 */
public class FluxerA11yService extends AccessibilityService {

    private static final String TAG = "FluxerA11y";
    private static final String TARGET = "com.fluxer";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    private static final class TextNode {
        final String text;
        final Rect rect;
        TextNode(String text, Rect rect) { this.text = text; this.rect = rect; }
    }

    // Latest snapshot of Fluxer's visible text nodes (screen coordinates).
    private volatile List<TextNode> mNodes = new ArrayList<>();
    private BroadcastReceiver mTapReceiver;
    private volatile boolean mRegistered = false;

    // On-screen master toggle for the whole translation feature.
    private FloatingSwitch mSwitch;
    // A tap that landed on the floating switch can still be dispatched to the
    // Fluxer Activity underneath; ignore the next tap-broadcast for a moment.
    private volatile long sLastSwitchTapAt = 0L;
    // Whether Fluxer is currently in the foreground (drives switch visibility).
    private volatile boolean mFluxerForeground = false;
    private volatile long mLastBackgroundAt = 0L;
    private final Runnable mHideSwitchTask = this::hideSwitch;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(TAG, "accessibility service connected");
        // Request only the flags needed to read Flutter's node tree. We
        // deliberately do NOT request touch exploration: that flag makes the
        // system intercept every touch (single tap = focus, double tap =
        // activate), which breaks normal screen control. FLAG_INCLUDE_NOT_
        // IMPORTANT_VIEWS makes Flutter expose its semantics nodes; it does
        // not affect how touches are dispatched.
        try {
            android.accessibilityservice.AccessibilityServiceInfo info = getServiceInfo();
            int flags = android.accessibilityservice.AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                    | android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            info.flags &= ~android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE;
            info.flags |= flags;
            setServiceInfo(info);
            Log.i(TAG, "a11y flags set (no touch exploration): " + info.flags);
        } catch (Throwable t) {
            Log.w(TAG, "set flags: " + t);
        }
        registerTapReceiver();
        installFloatingSwitch();
    }

    /** Show the draggable on/off button over Fluxer. */
    private void installFloatingSwitch() {
        try {
            if (mSwitch == null) {
                mSwitch = new FloatingSwitch(this);
                mSwitch.setOnToggleListener(enabled -> {
                    sLastSwitchTapAt = System.currentTimeMillis();
                    Log.i(TAG, "translation toggled via floating switch: " + enabled);
                });
            }
            mSwitch.refresh();
            // Do NOT show unconditionally: the switch must appear only while
            // Fluxer is in the foreground. The lifecycle hook tells us when.
            Log.i(TAG, "floating switch installed (hidden until Fluxer foreground)");
        } catch (Throwable t) {
            Log.w(TAG, "install floating switch: " + t);
        }
    }

    /** Show/hide the floating switch to match Fluxer's foreground state. */
    private void setFluxerForeground(boolean foreground) {
        mFluxerForeground = foreground;
        try {
            if (mSwitch == null) return;
            if (foreground) {
                // Cancel a pending hide (handles quick Activity transitions).
                MAIN.removeCallbacks(mHideSwitchTask);
                mSwitch.refresh();
                mSwitch.show();
            } else {
                mLastBackgroundAt = System.currentTimeMillis();
                // Slight delay avoids flicker between two Fluxer activities.
                MAIN.removeCallbacks(mHideSwitchTask);
                MAIN.postDelayed(mHideSwitchTask, 250L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setFluxerForeground: " + t);
        }
    }

    private void hideSwitch() {
        try {
            if (mSwitch != null) mSwitch.hide();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Config.init(this);
        registerTapReceiver();
    }

    private void registerTapReceiver() {
        if (mRegistered) return;
        try {
            mTapReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    String action = intent.getAction();
                    if (ForegroundWatcher.ACTION_FOREGROUND.equals(action)) {
                        boolean foreground = intent.getBooleanExtra(
                                ForegroundWatcher.EXTRA_FOREGROUND, false);
                        setFluxerForeground(foreground);
                        return;
                    }
                    if (!SingleTapTranslate.ACTION_TAP.equals(action)) return;
                    float x = intent.getFloatExtra(SingleTapTranslate.EXTRA_X, -1f);
                    float y = intent.getFloatExtra(SingleTapTranslate.EXTRA_Y, -1f);
                    if (x >= 0 && y >= 0) handleTap(x, y);
                }
            };
            IntentFilter filter = new IntentFilter(SingleTapTranslate.ACTION_TAP);
            filter.addAction(ForegroundWatcher.ACTION_FOREGROUND);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                // Xposed hook runs in com.fluxer (a different process/package),
                // so the broadcast is external -> RECEIVER_EXPORTED.
                registerReceiver(mTapReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(mTapReceiver, filter);
            }
            mRegistered = true;
            Log.i(TAG, "tap receiver registered");
        } catch (Throwable t) {
            Log.w(TAG, "register receiver: " + t);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (!TARGET.equals(event.getPackageName())) return;
        // Fallback: if the service connected while Fluxer was already open,
        // there is no onResume broadcast to catch. A window-state event from
        // Fluxer means it is on screen -> make sure the switch is shown.
        // Ignore stray events arriving right after we went to background.
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && !mFluxerForeground
                && System.currentTimeMillis() - mLastBackgroundAt > 600L) {
            setFluxerForeground(true);
        }
        refreshSnapshot();
    }

    private void refreshSnapshot() {
        List<TextNode> nodes = new ArrayList<>();
        int windowCount = 0;
        try {
            // Flutter content may live in a separate accessibility window;
            // walk every window, not just getRootInActiveWindow().
            List<android.view.accessibility.AccessibilityWindowInfo> wins = getWindows();
            windowCount = wins == null ? 0 : wins.size();
            if (wins != null) {
                for (android.view.accessibility.AccessibilityWindowInfo w : wins) {
                    try {
                        if (w == null) continue;
                        AccessibilityNodeInfo r = w.getRoot();
                        if (r != null) collect(r, nodes, 0);
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "refresh windows: " + t);
        }
        // Fallback to the active window if no windows were enumerated.
        if (nodes.isEmpty()) {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) collect(root, nodes, 0);
            } catch (Throwable ignored) {
            }
        }
        mNodes = nodes;
        Log.d(TAG, "snapshot windows=" + windowCount + " textNodes=" + nodes.size());
    }

    @Override
    public void onInterrupt() {
    }

    private static void collect(AccessibilityNodeInfo node, List<TextNode> out, int depth) {
        if (node == null || depth > 40 || out.size() > 400) return;
        try {
            CharSequence cs = node.getText();
            String s = cs == null ? null : cs.toString();
            if (s == null || s.trim().isEmpty()) {
                CharSequence desc = node.getContentDescription();
                s = desc == null ? null : desc.toString();
            }
            if (s != null && !s.trim().isEmpty()) {
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                if (r.width() > 0 && r.height() > 0) out.add(new TextNode(s, r));
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                collect(node.getChild(i), out, depth + 1);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Find the widest/most-likely-message text node under (x, y). */
    private String findTextAt(float x, float y) {
        List<TextNode> nodes = mNodes;
        String best = null;
        int bestScore = -1;
        int ix = (int) x, iy = (int) y;
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        for (TextNode n : nodes) {
            if (!n.rect.contains(ix, iy)) continue;
            // Skip status bar, full-screen overlays ("关闭") and tiny labels.
            if (n.rect.top < 150) continue;
            if (n.rect.width() > screenW * 0.92 && n.rect.height() > screenH * 0.9) continue;
            if (n.text.length() < 3) continue;
            int score = Math.min(n.rect.width(), 900) + Math.min(n.text.length() * 4, 400);
            if (score > bestScore) {
                bestScore = score;
                best = n.text;
            }
        }
        return best;
    }

    private void handleTap(final float x, final float y) {
        // Master switch: when translation is off, tapping a message does nothing.
        if (!Config.enabled()) {
            Log.d(TAG, "translation disabled (floating switch off); ignoring tap");
            return;
        }
        // Ignore the tap broadcast produced by touching the floating switch.
        if (System.currentTimeMillis() - sLastSwitchTapAt < 600L) {
            Log.d(TAG, "tap suppressed right after switch toggle");
            return;
        }
        // Use the snapshot captured on accessibility events BEFORE the tap.
        // Re-reading here would see the profile page that Fluxer opens on tap.
        final String src = findTextAt(x, y);
        if (src == null || src.trim().isEmpty()) {
            Log.d(TAG, "no text node at (" + (int) x + "," + (int) y + ") nodes=" + mNodes.size());
            return;
        }
        Log.i(TAG, "tap hit len=" + src.length());
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                String out = null;
                try {
                    out = TranslationBridge.translate(src, "", "");
                } catch (Throwable t) {
                    Log.w(TAG, "translate failed: " + t);
                }
                int idx = out == null ? -1 : out.indexOf("\n〔原文〕");
                final String zh = (out == null || idx < 0) ? out : out.substring(0, idx);
                final boolean ok = zh != null && !zh.isEmpty() && !zh.equals(src);
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        TranslateDialog.show(FluxerA11yService.this, src, zh, ok, null, true);
                    }
                });
            }
        });
    }

    @Override
    public void onDestroy() {
        try {
            if (mTapReceiver != null) unregisterReceiver(mTapReceiver);
        } catch (Throwable ignored) {
        }
        try {
            if (mSwitch != null) mSwitch.destroy();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
