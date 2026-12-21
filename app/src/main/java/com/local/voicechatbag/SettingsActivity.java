package com.local.voicechatbag;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public final class SettingsActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText("VoiceChat Bag Local Settings");
        setContentView(t);
    }
}
