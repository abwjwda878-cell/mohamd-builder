package com.local.rexabag;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * واجهة الموديول: رابط Firebase (والمفتاح السري الاختياري). الحزم العشر بتقرأه عبر XSharedPreferences،
 * وإذا ما اشتغلت على جهازك استعمل زر ⚙ داخل كل نسخة من ريكسا.
 */
public final class SettingsActivity extends Activity {

    private EditText url;
    private EditText key;
    private TextView out;

    @Override
    @SuppressWarnings({"deprecation", "WorldReadableFiles"})
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * d);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad * 2, pad, pad);
        root.setBackgroundColor(0xFF0B0F14);

        TextView title = text("إعدادات REXA Bag Local", 20, Color.WHITE);
        title.setGravity(Gravity.START);
        root.addView(title);
        root.addView(text("رابط Firebase Realtime Database", 13, 0xFF8A97A6));

        url = edit("https://xxxx-default-rtdb.firebaseio.com");
        key = edit("المفتاح السري (اختياري)");
        SharedPreferences p = prefs();
        url.setText(p.getString(FirebaseSync.KEY_URL, ""));
        key.setText(p.getString(FirebaseSync.KEY_AUTH, ""));
        root.addView(url);
        root.addView(key);

        Button save = button("حفظ", 0xFF1E7A5A);
        save.setOnClickListener(v -> save());
        Button test = button("اختبار الاتصال", 0xFF263238);
        test.setOnClickListener(v -> test());
        root.addView(save);
        root.addView(test);

        out = text("الحزم العشر بتقرأ هالإعداد خلال ~20 ثانية (أو بزر ⚙ داخل كل نسخة).", 12, 0xFF8A97A6);
        root.addView(out);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    @SuppressWarnings({"deprecation", "WorldReadableFiles"})
    private SharedPreferences prefs() {
        try {
            // LSPosed بيسمح بـ MODE_WORLD_READABLE للموديولات (XSharedPreferences)
            return getSharedPreferences(FirebaseSync.CONFIG_PREFS, Context.MODE_WORLD_READABLE);
        } catch (Throwable t) {
            return getSharedPreferences(FirebaseSync.CONFIG_PREFS, Context.MODE_PRIVATE);
        }
    }

    private void save() {
        prefs().edit().putString(FirebaseSync.KEY_URL, url.getText().toString().trim())
                .putString(FirebaseSync.KEY_AUTH, key.getText().toString().trim()).apply();
        out.setText("تم الحفظ ✓");
    }

    private void test() {
        final String base = url.getText().toString().trim().replaceAll("/+$", "");
        final String auth = key.getText().toString().trim();
        out.setText("عم يختبر…");
        new Thread(() -> {
            String result;
            try {
                String u = base + "/control.json" + (auth.isEmpty() ? "" : "?auth=" + URLEncoder.encode(auth, "UTF-8"));
                HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
                c.setConnectTimeout(6000);
                c.setReadTimeout(8000);
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String body = "";
                if (in != null) {
                    byte[] buf = new byte[512];
                    int n = in.read(buf);
                    body = n > 0 ? new String(buf, 0, n, "UTF-8") : "";
                }
                result = code == 200 ? "✓ الاتصال ناجح: " + body : "✗ رمز " + code + " " + body;
            } catch (Throwable t) {
                result = "✗ فشل: " + t.getMessage();
            }
            final String r = result;
            runOnUiThread(() -> out.setText(r));
        }).start();
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, (int) (8 * getResources().getDisplayMetrics().density), 0, 0);
        return t;
    }

    private EditText edit(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        e.setTextColor(Color.WHITE);
        e.setHintTextColor(0xFF5B6673);
        return e;
    }

    private Button button(String s, int color) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(color);
        return b;
    }
}
