package com.dsh.padkeymap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机 / 应用覆盖安装后恢复：仅在用户启用映射时拉起常驻服务 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (!Prefs.enabled(c)) {
            Log.i("PadKeyMap", "开机/更新自启跳过：用户已停用映射");
            return;
        }
        Log.i("PadKeyMap", "开机/更新自启：拉起常驻服务");
        KeepAliveService.start(c);
    }
}
