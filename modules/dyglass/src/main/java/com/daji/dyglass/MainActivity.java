package com.daji.dyglass;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("抖音液态玻璃模块已启用\n\n请到 LSPosed 中确认本模块作用域包含「抖音」，然后重启抖音。");
        tv.setPadding(60, 120, 60, 60);
        tv.setTextSize(16);
        setContentView(tv);
    }
}
