package com.fluxer.translator;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.provider.Settings;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityManager;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/** Standalone settings UI, also reachable from the LSPosed module list. */
public class SettingsActivity extends Activity {

    private Spinner mSpinnerLang;
    private Spinner mSpinnerEngine;
    private Spinner mSpinnerTheme;
    private EditText mEndpoint;
    private CheckBox mEnabled;
    private CheckBox mShowOriginal;
    private CheckBox mTranslateOwn;
    private EditText mMinLen;
    private EditText mTestInput;
    private TextView mResult;

    private final Handler mMain = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Config.init(this);
        setContentView(R.layout.activity_settings);

        mSpinnerLang = findViewById(R.id.spinnerLang);
        mSpinnerEngine = findViewById(R.id.spinnerEngine);
        mSpinnerTheme = findViewById(R.id.spinnerTheme);
        mEndpoint = findViewById(R.id.editEndpoint);
        mEnabled = findViewById(R.id.checkEnabled);
        mShowOriginal = findViewById(R.id.checkShowOriginal);
        mTranslateOwn = findViewById(R.id.checkTranslateOwn);
        mMinLen = findViewById(R.id.editMinLen);
        mTestInput = findViewById(R.id.editTestText);
        mResult = findViewById(R.id.textResult);

        String[] langs = getResources().getStringArray(R.array.target_langs);
        String[] engines = getResources().getStringArray(R.array.engines);
        String[] themes = getResources().getStringArray(R.array.themes);
        mSpinnerLang.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, langs));
        mSpinnerEngine.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, engines));
        mSpinnerTheme.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, themes));

        load();

        findViewById(R.id.btnSave).setOnClickListener(v -> save());
        findViewById(R.id.btnTest).setOnClickListener(v -> testTranslation());
        findViewById(R.id.btnA11y).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Throwable t) {
                Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show();
            }
        });
        updateA11yStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateA11yStatus();
        // The floating switch may have changed the master state while we were away.
        if (mEnabled != null) mEnabled.setChecked(prefBool("enabled", true));
    }

    private void updateA11yStatus() {
        TextView tv = findViewById(R.id.textA11yStatus);
        if (tv == null) return;
        boolean on = false;
        try {
            AccessibilityManager am =
                    (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
            if (am != null) {
                List<android.accessibilityservice.AccessibilityServiceInfo> enabled =
                        am.getEnabledAccessibilityServiceList(
                                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                String id = new ComponentName(this, FluxerA11yService.class).flattenToString();
                for (android.accessibilityservice.AccessibilityServiceInfo info : enabled) {
                    if (id.equals(info.getId())) {
                        on = true;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        tv.setText(getString(R.string.a11y_status) + (on ? "已开启 ✅" : "未开启（点上方按钮开启）"));
    }

    private void load() {
        String lang = pref("target_lang", "zh-CN");
        String engine = pref("engine", "index-translate");
        String theme = String.valueOf(prefInt("theme", 0));
        String[] langValues = getResources().getStringArray(R.array.target_lang_values);
        String[] engineValues = getResources().getStringArray(R.array.engine_values);
        String[] themeValues = getResources().getStringArray(R.array.theme_values);
        mSpinnerLang.setSelection(indexOf(langValues, lang));
        mSpinnerEngine.setSelection(indexOf(engineValues, engine));
        mSpinnerTheme.setSelection(indexOf(themeValues, theme));
        mEndpoint.setText(pref("custom_endpoint", ""));
        mEnabled.setChecked(prefBool("enabled", true));
        mShowOriginal.setChecked(prefBool("show_original", true));
        mTranslateOwn.setChecked(prefBool("translate_own", false));
        mMinLen.setText(String.valueOf(prefInt("min_len", 2)));
    }

    private void save() {
        String[] langValues = getResources().getStringArray(R.array.target_lang_values);
        String[] engineValues = getResources().getStringArray(R.array.engine_values);
        String[] themeValues = getResources().getStringArray(R.array.theme_values);
        int minLen;
        try {
            minLen = Integer.parseInt(mMinLen.getText().toString().trim());
        } catch (NumberFormatException e) {
            minLen = 2;
        }
        int theme;
        try {
            theme = Integer.parseInt(themeValues[mSpinnerTheme.getSelectedItemPosition()]);
        } catch (NumberFormatException e) {
            theme = 0;
        }
        getSharedPreferences(ConfigConstants.PREF_NAME, MODE_PRIVATE).edit()
                .putBoolean("enabled", mEnabled.isChecked())
                .putString("target_lang", langValues[mSpinnerLang.getSelectedItemPosition()])
                .putString("engine", engineValues[mSpinnerEngine.getSelectedItemPosition()])
                .putInt("theme", theme)
                .putString("custom_endpoint", mEndpoint.getText().toString().trim())
                .putBoolean("show_original", mShowOriginal.isChecked())
                .putBoolean("translate_own", mTranslateOwn.isChecked())
                .putInt("min_len", minLen)
                .apply();
        Config.invalidate();
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show();
    }

    private void testTranslation() {
        String input = mTestInput.getText().toString().trim();
        if (input.isEmpty()) {
            Toast.makeText(this, R.string.test_hint, Toast.LENGTH_SHORT).show();
            return;
        }
        mResult.setText("translating...");
        new Thread(() -> {
            String out;
            try {
                out = TranslationBridge.selfTest(input);
            } catch (Throwable t) {
                out = "error: " + t;
            }
            final String finalOut = out;
            mMain.post(() -> mResult.setText(finalOut));
        }).start();
    }

    private String pref(String key, String def) {
        return getSharedPreferences(ConfigConstants.PREF_NAME, MODE_PRIVATE).getString(key, def);
    }

    private boolean prefBool(String key, boolean def) {
        return getSharedPreferences(ConfigConstants.PREF_NAME, MODE_PRIVATE).getBoolean(key, def);
    }

    private int prefInt(String key, int def) {
        return getSharedPreferences(ConfigConstants.PREF_NAME, MODE_PRIVATE).getInt(key, def);
    }

    private static int indexOf(String[] arr, String value) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(value)) return i;
        }
        return 0;
    }

    /** Keep the preference name in one place shared with Config. */
    static final class ConfigConstants {
        static final String PREF_NAME = "settings";
    }
}
