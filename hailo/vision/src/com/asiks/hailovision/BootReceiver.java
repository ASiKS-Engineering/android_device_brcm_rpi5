package com.asiks.hailovision;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

/** Starts the camera pipeline after boot. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        // A camera foreground service without the CAMERA permission throws SecurityException.
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Log.w(HailoVisionService.TAG, "CAMERA not granted, not starting; open the app to grant it");
            return;
        }
        Log.i(HailoVisionService.TAG, "boot completed, starting pipeline");
        context.startForegroundService(new Intent(context, HailoVisionService.class));
    }
}
