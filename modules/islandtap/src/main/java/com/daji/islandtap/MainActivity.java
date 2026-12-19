package com.daji.islandtap;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** 极简说明页 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(60, 120, 60, 120);
        tv.setTextSize(16);
        tv.setText("灵动岛点击\n\n"
                + "在 LSPosed 中启用本模块，作用域勾选「系统界面（com.android.systemui）」，\n"
                + "然后重启系统界面（或重启手机）。\n\n"
                + "生效后：\n"
                + "· 单击灵动岛 → 直接进入对应 App（不再展开）；\n"
                + "· 长按灵动岛 → 展开灵动岛（不再触发拖拽/分享）。");
        setContentView(tv);
    }
}
