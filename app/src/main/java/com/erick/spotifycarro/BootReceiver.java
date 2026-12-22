package com.erick.spotifycarro;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        SharedPreferences p = c.getSharedPreferences("spotify", Context.MODE_PRIVATE);
        long last = p.getLong("lastPlayAt", 0);
        if (!p.getBoolean("autoResume", true) || p.getBoolean("userPaused", false) || last == 0
            || System.currentTimeMillis() - last > 12L * 3600 * 1000) return;
        // com a Sandero Launcher instalada, é ela quem abre o Spotify Auto depois da animação de inicialização
        try { c.getPackageManager().getPackageInfo("br.com.sandero.launcher", 0); return; } catch (Exception ignored) { }
        try { c.startActivity(new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception ignored) { }
    }
}
