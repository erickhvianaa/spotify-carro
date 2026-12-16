package com.erick.spotifycarro;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Spotify sp;
    private ImageView bg, cover, play, shuffle, heart;
    private TextView title, artist, status, action;
    private ProgressBar bar;
    private View player;
    private String uri, coverUrl;
    private boolean playing, shuffling, liked, visible;
    private long pausedUntil;

    private final Runnable poll = new Runnable() {
        public void run() {
            if (!visible) return;
            io.execute(MainActivity.this::refresh);
            ui.postDelayed(this, 3000);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = new Spotify(getSharedPreferences("spotify", MODE_PRIVATE));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build();
        callback(getIntent());
    }
    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); callback(i); }
    @Override protected void onResume() { super.onResume(); visible = true; ui.removeCallbacks(poll); ui.post(poll); }
    @Override protected void onPause() { visible = false; ui.removeCallbacks(poll); super.onPause(); }

    private void callback(Intent i) {
        Uri u = i == null ? null : i.getData();
        if (u == null || !"spotifycarro".equals(u.getScheme())) return;
        i.setData(null);
        io.execute(() -> {
            try { sp.finishLogin(u); refresh(); }
            catch (Exception e) { toast(e.getMessage()); }
        });
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private ImageView button(int icon, int pad, View.OnClickListener l) {
        ImageView v = new ImageView(this);
        v.setImageResource(icon);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setPadding(dp(pad), dp(pad), dp(pad), dp(pad));
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0x24FFFFFF);
        v.setBackground(d);
        v.setOnClickListener(l);
        return v;
    }

    private void build() {
        int h = getResources().getDisplayMetrics().heightPixels;
        int w = getResources().getDisplayMetrics().widthPixels;
        int gap = dp(20);
        int size = Math.min(h - 2 * gap, (int) (w * .46f));
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF111111);
        bg = new ImageView(this);
        bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bg.setColorFilter(0x70000000, PorterDuff.Mode.SRC_ATOP);
        root.addView(bg, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(gap, gap, gap, gap);
        cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable cb = new GradientDrawable();
        cb.setColor(0x22FFFFFF); cb.setCornerRadius(dp(18));
        cover.setBackground(cb);
        cover.setClipToOutline(true);
        row.addView(cover, new LinearLayout.LayoutParams(size, size));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setPadding(gap, 0, 0, 0);
        title = text(h * .065f, Color.WHITE, 2);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        artist = text(h * .045f, 0xC0FFFFFF, 1);
        col.addView(title, new LinearLayout.LayoutParams(-1, -2));
        col.addView(artist, new LinearLayout.LayoutParams(-1, -2));
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.getProgressDrawable().setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, dp(12));
        bp.setMargins(0, h / 30, 0, h / 30);
        col.addView(bar, bp);

        int big = (int) (h * .25f), mid = (int) (h * .19f);
        LinearLayout c1 = new LinearLayout(this);
        c1.setGravity(Gravity.CENTER);
        play = button(R.drawable.ic_play, 16, v -> togglePlay());
        add(c1, button(R.drawable.ic_prev, 12, v -> command("POST", "/me/player/previous")), mid);
        add(c1, play, big);
        add(c1, button(R.drawable.ic_next, 12, v -> command("POST", "/me/player/next")), mid);
        col.addView(c1, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout c2 = new LinearLayout(this);
        c2.setGravity(Gravity.CENTER);
        c2.setPadding(0, h / 30, 0, 0);
        shuffle = button(R.drawable.ic_shuffle, 14, v -> {
            shuffling = !shuffling; paint();
            command("PUT", "/me/player/shuffle?state=" + shuffling);
        });
        heart = button(R.drawable.ic_heart_off, 14, v -> toggleLike());
        add(c2, shuffle, mid);
        add(c2, heart, mid);
        col.addView(c2, new LinearLayout.LayoutParams(-1, -2));
        row.addView(col, new LinearLayout.LayoutParams(0, -1, 1));
        player = row;
        root.addView(row, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout msg = new LinearLayout(this);
        msg.setOrientation(LinearLayout.VERTICAL);
        msg.setGravity(Gravity.CENTER);
        status = text(h * .055f, Color.WHITE, 4);
        status.setGravity(Gravity.CENTER);
        action = text(h * .05f, Color.BLACK, 1);
        action.setPadding(dp(36), dp(18), dp(36), dp(18));
        GradientDrawable ab = new GradientDrawable();
        ab.setColor(Color.WHITE); ab.setCornerRadius(dp(40));
        action.setBackground(ab);
        msg.addView(status);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-2, -2);
        ap.topMargin = gap;
        msg.addView(action, ap);
        root.addView(msg, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        if (sp.loggedIn()) message("Conectando…", null, null); else loginScreen();
    }

    private TextView text(float px, int color, int lines) {
        TextView t = new TextView(this);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(color);
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }
    private void add(LinearLayout l, View v, int size) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(size, size);
        p.setMargins(dp(8), 0, dp(8), 0);
        l.addView(v, p);
    }

    private void message(String s, String btn, Runnable r) {
        player.setVisibility(View.INVISIBLE);
        ((View) status.getParent()).setVisibility(View.VISIBLE);
        status.setText(s);
        action.setVisibility(btn == null ? View.GONE : View.VISIBLE);
        if (btn != null) { action.setText(btn); action.setOnClickListener(v -> r.run()); }
    }
    private void loginScreen() {
        message("Spotify Auto", "Entrar com o Spotify", () -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, sp.loginUri())); }
            catch (Exception e) { toast("Não achei um navegador pra fazer o login. Instale o Chrome."); }
        });
    }
    private void openSpotify() {
        Intent i = getPackageManager().getLaunchIntentForPackage("com.spotify.music");
        if (i == null) toast("Spotify oficial não está instalado"); else startActivity(i);
    }
    private void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    private void refresh() {
        if (!sp.loggedIn()) { ui.post(this::loginScreen); return; }
        if (System.currentTimeMillis() < pausedUntil) return;
        try {
            Spotify.Res r = sp.api("GET", "/me/player", null);
            if (r.code == 204) {
                ui.post(() -> message("Nada tocando.\nAbra o Spotify, dê play numa música e volte aqui.", "Abrir Spotify", this::openSpotify));
                return;
            }
            if (r.code == 429) { pausedUntil = System.currentTimeMillis() + 30000; return; }
            if (r.code == 403) { ui.post(() -> message("O Spotify recusou o acesso (403):\n" + r.body, null, null)); return; }
            if (!r.ok()) return;
            JSONObject j = new JSONObject(r.body);
            JSONObject t = j.optJSONObject("item");
            if (t == null) { ui.post(() -> message("Aguardando música…", "Abrir Spotify", this::openSpotify)); return; }
            String newUri = t.getString("uri");
            StringBuilder who = new StringBuilder();
            JSONArray as = t.optJSONArray("artists");
            for (int k = 0; as != null && k < as.length(); k++) {
                if (k > 0) who.append(", ");
                who.append(as.getJSONObject(k).optString("name"));
            }
            JSONObject al = t.optJSONObject("album");
            JSONArray im = al != null ? al.optJSONArray("images") : t.optJSONArray("images");
            String img = im != null && im.length() > 0 ? im.getJSONObject(0).getString("url") : null;
            boolean changed = !newUri.equals(uri);
            Boolean like = null;
            if (changed) {
                Spotify.Res c = sp.api("GET", "/me/library/contains?uris=" + Uri.encode(newUri), null);
                like = c.ok() && new JSONArray(c.body).optBoolean(0);
            }
            final Boolean lk = like;
            boolean isPlaying = j.optBoolean("is_playing"), sh = j.optBoolean("shuffle_state");
            int prog = (int) (1000L * j.optLong("progress_ms") / Math.max(1, t.optLong("duration_ms")));
            String name = t.optString("name");
            ui.post(() -> {
                uri = newUri;
                if (lk != null) liked = lk;
                playing = isPlaying; shuffling = sh;
                title.setText(name); artist.setText(who);
                bar.setProgress(prog);
                player.setVisibility(View.VISIBLE);
                ((View) status.getParent()).setVisibility(View.GONE);
                paint();
            });
            if (img != null && !img.equals(coverUrl)) {
                URLConnection uc = new URL(img).openConnection();
                uc.setConnectTimeout(8000); uc.setReadTimeout(8000);
                Bitmap bm;
                try (InputStream in = uc.getInputStream()) { bm = BitmapFactory.decodeStream(in); }
                if (bm == null) return;
                coverUrl = img;
                Bitmap blurred = blur(bm);
                ui.post(() -> { cover.setImageBitmap(bm); bg.setImageBitmap(blurred); });
            }
        } catch (Exception e) {
            ui.post(() -> {
                if (!sp.loggedIn()) loginScreen();
                else if (player.getVisibility() != View.VISIBLE) message("Sem conexão. Confira a internet do carro.", null, null);
            });
        }
    }

    private static Bitmap blur(Bitmap src) {
        int n = 48, rad = 4;
        Bitmap s = Bitmap.createScaledBitmap(src, n, n, true);
        int[] a = new int[n * n], b = new int[n * n];
        s.getPixels(a, 0, n, 0, 0, n, n);
        for (int pass = 0; pass < 6; pass++) {
            boolean hz = pass % 2 == 0;
            for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
                int r = 0, g = 0, bl = 0, c = 0;
                for (int k = -rad; k <= rad; k++) {
                    int xx = hz ? x + k : x, yy = hz ? y : y + k;
                    if (xx < 0 || yy < 0 || xx >= n || yy >= n) continue;
                    int px = a[yy * n + xx];
                    r += Color.red(px); g += Color.green(px); bl += Color.blue(px); c++;
                }
                b[y * n + x] = Color.rgb(r / c, g / c, bl / c);
            }
            int[] t = a; a = b; b = t;
        }
        return Bitmap.createScaledBitmap(Bitmap.createBitmap(a, n, n, Bitmap.Config.ARGB_8888), 320, 320, true);
    }

    private void paint() {
        play.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        heart.setImageResource(liked ? R.drawable.ic_heart : R.drawable.ic_heart_off);
        heart.setColorFilter(liked ? 0xFF1ED760 : Color.WHITE);
        shuffle.setColorFilter(shuffling ? 0xFF1ED760 : Color.WHITE);
    }

    private void togglePlay() {
        playing = !playing; paint();
        command("PUT", playing ? "/me/player/play" : "/me/player/pause");
    }
    private void toggleLike() {
        if (uri == null) return;
        liked = !liked; paint();
        command(liked ? "PUT" : "DELETE", "/me/library?uris=" + Uri.encode(uri));
    }
    private void command(String method, String path) {
        String target = uri;
        io.execute(() -> {
            try {
                Spotify.Res r = sp.api(method, path, null);
                if (!r.ok()) {
                    toast(r.code == 404 ? "Abra o Spotify e dê play uma vez" : "O Spotify recusou (" + r.code + ")");
                    if (path.startsWith("/me/library") && target != null && target.equals(uri)) ui.post(() -> { liked = !liked; paint(); });
                }
            } catch (Exception e) { toast("Sem conexão"); }
            ui.postDelayed(() -> io.execute(this::refresh), 500);
        });
    }
}
