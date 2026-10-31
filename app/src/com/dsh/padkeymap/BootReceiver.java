package com.dsh.padkeymap;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机自启：拉起常驻服务，让引擎尽快恢复 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        Log.i("PadKeyMap", "开机自启：拉起常驻服务");
        KeepAliveService.start(c);
    }
}
