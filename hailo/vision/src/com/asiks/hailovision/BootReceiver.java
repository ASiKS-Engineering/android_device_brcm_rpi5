package com.asiks.hailovision;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Starts the camera pipeline after boot. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            Log.i(HailoVisionService.TAG, "boot completed, starting pipeline");
            context.startForegroundService(new Intent(context, HailoVisionService.class));
        }
    }
}
