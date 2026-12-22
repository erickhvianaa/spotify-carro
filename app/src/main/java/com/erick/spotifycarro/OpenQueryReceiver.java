package com.erick.spotifycarro;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** A launcher pergunta aqui se o Spotify Auto deve abrir depois da inicialização (resultado 1 = abrir). */
public class OpenQueryReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        SharedPreferences p = c.getSharedPreferences("spotify", Context.MODE_PRIVATE);
        long last = p.getLong("lastPlayAt", 0);
        boolean open = p.getBoolean("autoResume", true) && !p.getBoolean("userPaused", false) && last != 0
            && System.currentTimeMillis() - last <= 12L * 3600 * 1000;
        setResultCode(open ? 1 : 0);
    }
}
