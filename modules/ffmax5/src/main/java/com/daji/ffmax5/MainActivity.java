package com.daji.ffmax5;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setText("小窗上限 5 个\n\n请在 LSPosed 中确认本模块作用域包含「系统框架」（system），然后重启设备。");
        tv.setPadding(60, 120, 60, 60);
        tv.setTextSize(16);
        setContentView(tv);
    }
}
