package com.fluxer.translator;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Unified, Fluxer-styled translation result dialog.
 *
 * Renders the original on top and the translation below it in a rounded card
 * using the module's own colors (values/ + values-night/). Theme can follow
 * the system or be forced to light/dark from the module settings.
 *
 * Works from two hosts:
 *   - FluxerA11yService  (module process, overlay window)
 *   - SingleMessageTranslate (inside com.fluxer, normal dialog)
 */
public final class TranslateDialog {

    private static final String TAG = "FluxerDlg";

    // Keep a single dialog: dismiss any previous one before showing a new one,
    // so rapid taps never stack multiple overlays.
    private static AlertDialog sCurrent;

    // theme values must match arrays.xml theme_values
    public static final int THEME_SYSTEM = 0;
    public static final int THEME_LIGHT = 1;
    public static final int THEME_DARK = 2;

    private TranslateDialog() {}

    private static void dismissCurrent() {
        try {
            if (sCurrent != null && sCurrent.isShowing()) sCurrent.dismiss();
        } catch (Throwable ignored) {
        }
        sCurrent = null;
    }

    /**
     * @param host       context used to show the dialog
     * @param original   source text
     * @param translated translation text (may be null on failure)
     * @param ok         whether translation succeeded
     * @param langLabel  short target-language chip text, e.g. "中"
     * @param overlay    true to use TYPE_ACCESSIBILITY_OVERLAY (a11y service)
     */
    public static void show(Context host, String original, String translated,
                            boolean ok, String langLabel, boolean overlay) {
        showInternal(host, original, translated, ok, langLabel, overlay);
    }

    private static void showInternal(final Context host, final String original,
                                     final String translated, final boolean ok,
                                     final String langLabel, final boolean overlay) {
        try {
            dismissCurrent();
            Context themed = themedContext(host);
            View v = View.inflate(themed, R.layout.dialog_translate, null);

            TextView src = v.findViewById(R.id.dlgSrc);
            TextView dst = v.findViewById(R.id.dlgDst);
            TextView lang = v.findViewById(R.id.dlgLang);
            TextView themeToggle = v.findViewById(R.id.dlgThemeToggle);
            Button btnClose = v.findViewById(R.id.dlgClose);
            Button btnCopy = v.findViewById(R.id.dlgCopy);

            src.setText(original == null ? "" : original);
            if (ok && translated != null && !translated.isEmpty()) {
                dst.setText(translated);
            } else {
                dst.setText(themed.getString(R.string.dlg_failed));
            }
            if (lang != null) {
                lang.setText(langLabel == null || langLabel.isEmpty() ? "译" : langLabel);
            }

            // Theme toggle in the header: follow-system -> light -> dark -> ...
            if (themeToggle != null) {
                final int current = Config.theme();
                themeToggle.setText(themeGlyph(current));
                themeToggle.setOnClickListener(x -> {
                    int next = (current + 1) % 3; // 0 system, 1 light, 2 dark
                    Config.setTheme(next, host);
                    try {
                        Toast.makeText(host, host.getString(
                                R.string.dlg_theme_toast, themeName(host, next)),
                                Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                    // Rebuild with the freshly applied theme so the change is instant.
                    showInternal(host, original, translated, ok, langLabel, overlay);
                });
            }

            final String copyText = (ok && translated != null && !translated.isEmpty())
                    ? translated : (original == null ? "" : original);

            // Build the dialog with the ORIGINAL host context: createConfigurationContext()
            // (used for forced light/dark) produces a new Context that has lost the
            // AccessibilityService window token, making TYPE_ACCESSIBILITY_OVERLAY fail
            // with BadTokenException. Themed colors still apply because the view was
            // inflated with `themed` above (values/ + values-night/ resources).
            AlertDialog.Builder b = new AlertDialog.Builder(host);
            b.setView(v);
            final AlertDialog dialog = b.create();
            sCurrent = dialog;

            btnClose.setOnClickListener(x -> dialog.dismiss());
            btnCopy.setOnClickListener(x -> {
                try {
                    ClipboardManager cm = (ClipboardManager)
                            host.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("translation", copyText));
                        Toast.makeText(host, R.string.dlg_copied, Toast.LENGTH_SHORT).show();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "copy: " + t);
                }
                dialog.dismiss();
            });

            if (overlay && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && dialog.getWindow() != null) {
                dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
            }
            try {
                dialog.show();
            } catch (Throwable overlayFail) {
                // Accessibility-overlay token can be briefly unavailable right after
                // the service (re)binds. Fall back to a normal application window.
                Log.w(TAG, "overlay show failed, retry as app window: " + overlayFail);
                if (dialog.getWindow() != null) {
                    dialog.getWindow().setType(WindowManager.LayoutParams.TYPE_APPLICATION);
                }
                dialog.show();
            }
            capHeight(dialog, v);
        } catch (Throwable t) {
            Log.w(TAG, "show failed: " + t);
        }
    }

    /** Limit dialog width and the content ScrollView height for long messages. */
    private static void capHeight(AlertDialog dialog, View content) {
        try {
            if (dialog.getWindow() == null) return;
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            dialog.getWindow().getWindowManager().getDefaultDisplay().getMetrics(dm);
            WindowManager.LayoutParams lp = dialog.getWindow().getAttributes();
            lp.width = (int) (dm.widthPixels * 0.92f);
            dialog.getWindow().setAttributes(lp);

            final int max = (int) (dm.heightPixels * 0.55f);
            final View sv = content.findViewById(R.id.dlgScroll);
            if (sv != null) {
                sv.post(() -> {
                    try {
                        if (sv.getHeight() > max) {
                            sv.getLayoutParams().height = max;
                            sv.requestLayout();
                        }
                    } catch (Throwable ignored) {
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    /** Wrap the host context with a forced uiMode when the user picked a theme. */
    private static Context themedContext(Context host) {
        try {
            int theme = Config.theme();
            if (theme == THEME_SYSTEM) return host;
            int uiMode = (theme == THEME_DARK)
                    ? Configuration.UI_MODE_NIGHT_YES
                    : Configuration.UI_MODE_NIGHT_NO;
            Configuration c = new Configuration(host.getResources().getConfiguration());
            c.uiMode = (c.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | uiMode;
            return host.createConfigurationContext(c);
        } catch (Throwable t) {
            Log.w(TAG, "themedContext: " + t);
            return host;
        }
    }

    /** Short glyph shown on the header toggle for the currently active theme. */
    private static String themeGlyph(int theme) {
        if (theme == THEME_LIGHT) return "☀";
        if (theme == THEME_DARK) return "☾";
        return "AUTO";
    }

    /** Human-readable theme name for the switch toast. */
    private static String themeName(Context host, int theme) {
        int res = (theme == THEME_LIGHT) ? R.string.dlg_theme_light
                : (theme == THEME_DARK) ? R.string.dlg_theme_dark
                : R.string.dlg_theme_system;
        return host.getString(res);
    }
}
