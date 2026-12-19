package com.daji.backpill;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(60, 120, 60, 120);
        tv.setTextSize(16);
        tv.setText("回到上一个 App\n\n"
                + "在 LSPosed 中启用本模块，作用域勾选「系统界面（com.android.systemui）」，\n"
                + "然后重启系统界面（或重启手机）。\n\n"
                + "生效后：当你从一个 App 切到另一个 App 时，状态栏左上角会出现\n"
                + "「‹ 上一个 App 名字」的小胶囊，点一下就能跳回去。");
        setContentView(tv);
    }
}
