package com.signage.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Abre el reproductor al encender el TV box. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(i);
    }
}
