package com.erick.spotifycarro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.*;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import org.json.*;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.*;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    private static final int VOICE = 7;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService cmd = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile String localDevice, lastContext;
    private int playSeq;
    private volatile boolean lastSeenActive;
    private volatile boolean forceWake;
    private int verifySeq;
    private volatile boolean btMode;
    private android.media.session.MediaController bt;
    private String btKey;
    private long btPos = -1, btStamp = -1, btTrackAt, btNextTry;
    private boolean btPlaceholder, inSetup;
    private volatile int radioSeq;
    private String mode = "auto";
    private long transferAt, lastMark;
    private volatile long pendingBt;
    private volatile String curName, curArtist;
    private final ExecutorService radio = Executors.newSingleThreadExecutor();
    private final Runnable live = () -> {
        if (this.panel.getVisibility() != View.VISIBLE || this.searchBar.getVisibility() != View.VISIBLE) return;
        String q = this.query.getText().toString().trim();
        if (q.length() >= 2) runSearch(q);
    };
    private Spotify sp;
    private ImageView bg, bgNext, cover, play, shuffle, heart, repeat;
    private String repeatMode = "off";
    private boolean seeking;
    private long holdSeek, holdRepeat;
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    private final android.util.LruCache<String, Bitmap> thumbs = new android.util.LruCache<String, Bitmap>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };
    private TextView title, artist, status, action, source, elapsed, remaining, panelTitle;
    private ProgressBar bar;
    private View player;
    private LinearLayout panel, searchBar, list;
    private EditText query;
    private Runnable back;
    private int h;
    private volatile int panelToken;
    private volatile String uri, device, me;
    private String uriShown;
    private String coverUrl;
    private boolean playing, shuffling, liked, visible, hasTrack;
    private long pausedUntil, progress, duration, tickAt;
    private long holdPlay, holdShuffle;

    private final Runnable poll = new Runnable() {
        public void run() {
            if (!visible) return;
            io.execute(MainActivity.this::refresh);
            ui.postDelayed(this, 3000);
        }
    };
    private final Runnable tick = new Runnable() {
        public void run() {
            if (!visible) return;
            checkBluetooth();
            wakeCheck();
            if (nightOn) nightSync(false);
            motionCheck();
            long now = SystemClock.elapsedRealtime();
            if (playing && !seeking) progress = Math.min(duration, progress + now - tickAt);
            tickAt = now;
            drawTime();
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = new Spotify(getSharedPreferences("spotify", MODE_PRIVATE));
        device = getSharedPreferences("spotify", MODE_PRIVATE).getString("device", null);
        localDevice = getSharedPreferences("spotify", MODE_PRIVATE).getString("local", null);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mode = cfg().getString("mode", "auto");
        if (!wkRx) {
            wkRx = true;
            android.content.IntentFilter wf = new android.content.IntentFilter();
            wf.addAction(Intent.ACTION_SCREEN_OFF); wf.addAction(Intent.ACTION_SCREEN_ON); wf.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(wakeRx, wf);
        }
        build();
        if (mode.equals("bt")) waitingBt(); else restoreLast();
        callback(getIntent());
    }
    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); callback(i); }
    /** Avisa a Sandero Launcher se o app está na tela e, se pedido, liga/desliga a cor da capa (quem guarda o ajuste é ela). */
    private void tellLauncher(boolean front) { tellLauncher(front, false); }
    private void tellLauncher(boolean front, boolean toggle) {
        Intent i = new Intent("br.com.sandero.launcher.SPOTIFY_FRONT");
        i.setClassName("br.com.sandero.launcher", "br.com.sandero.launcher.SpotifyFront");
        i.putExtra("front", front);
        i.putExtra("toggle", toggle);
        sendOrderedBroadcast(i, null, new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, Intent x) {
                int state = getResultCode();
                if (lights != null && state > 0) lights.setAlpha(state == 1 ? 1f : 0.4f);
                if (toggle) toast(state == 1 ? "Luzes na cor da capa: ligado" : state == 2 ? "Luzes na cor da capa: desligado"
                        : "Atualize a Sandero Launcher para usar este botão");
            }
        }, null, 0, null, null);
    }
    private android.view.View lights;
    @Override protected void onStart() { super.onStart(); tellLauncher(true); }
    @Override protected void onStop() { tellLauncher(false); super.onStop(); }
    @Override protected void onResume() {
        super.onResume(); visible = true;
        wakeCheck();
        maybeAutoResume();
        maybeSetup();
        tickAt = SystemClock.elapsedRealtime();
        ui.removeCallbacks(poll); ui.post(poll);
        ui.removeCallbacks(tick); ui.post(tick);
    }
    @Override protected void onPause() { visible = false; ui.removeCallbacks(poll); ui.removeCallbacks(tick); super.onPause(); }
    @Override public void onBackPressed() {
        if (nightOn) leaveNight();
        else if (panel.getVisibility() == View.VISIBLE) back.run(); else super.onBackPressed();
    }

    private void callback(Intent i) {
        Uri u = i == null ? null : i.getData();
        if (u == null || !"spotifycarro".equals(u.getScheme())) return;
        i.setData(null);
        io.execute(() -> {
            try { sp.finishLogin(u); ui.post(this::maybeSetup); refresh(); }
            catch (Exception e) { toast(e.getMessage()); }
        });
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private ImageView button(int icon, int size, int glyph, View.OnClickListener l) {
        ImageView v = new ImageView(this);
        v.setImageResource(icon);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int p = (size - glyph) / 2;
        v.setPadding(p, p, p, p);
        v.setOnClickListener(x -> {
            x.animate().cancel();
            x.setScaleX(.84f); x.setScaleY(.84f);
            x.animate().scaleX(1).scaleY(1).setDuration(180);
            l.onClick(x);
        });
        return v;
    }

    private void build() {
        h = getResources().getDisplayMetrics().heightPixels;
        int w = getResources().getDisplayMetrics().widthPixels;
        int gap = (int) (h * .07f);
        int size = Math.min(h - 2 * gap, (int) (w * .42f));
        FrameLayout root = new FrameLayout(this);
        rootFl = root;
        root.setBackgroundColor(0xFF111111);
        bg = new ImageView(this);
        bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bg.setColorFilter(0x70000000, PorterDuff.Mode.SRC_ATOP);
        root.addView(bg, new FrameLayout.LayoutParams(-1, -1));
        bgNext = new ImageView(this);
        bgNext.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bgNext.setColorFilter(0x70000000, PorterDuff.Mode.SRC_ATOP);
        bgNext.setAlpha(0f);
        root.addView(bgNext, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final int side = Math.round(w * 58 / 1280f); // botões virtuais da multimídia, à esquerda
        row.setPadding(Math.max(gap, side + h / 50), gap, gap, gap);
        cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable cb = new GradientDrawable();
        cb.setColor(0x22FFFFFF); cb.setCornerRadius(h * .035f);
        cover.setBackground(cb);
        cover.setClipToOutline(true);
        cover.setCameraDistance(12000 * getResources().getDisplayMetrics().density);
        row.addView(cover, new LinearLayout.LayoutParams(size, size));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(gap, 0, 0, 0);

        int small = (int) (h * .13f), sg = (int) (h * .065f);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        source = text(h * .032f, 0xFF1ED760, 1);
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        heart = button(R.drawable.ic_heart_off, small, sg, v -> toggleLike());
        top.addView(heart, new LinearLayout.LayoutParams(small, small));
        top.addView(button(R.drawable.ic_search, small, sg, v -> showSearch()), new LinearLayout.LayoutParams(small, small));
        top.addView(button(R.drawable.ic_library, small, sg, v -> showLibrary()), new LinearLayout.LayoutParams(small, small));
        top.addView(button(R.drawable.ic_queue, small, sg, v -> showQueue()), new LinearLayout.LayoutParams(small, small));
        top.addView(button(R.drawable.ic_add, small, sg, v -> showAdd()), new LinearLayout.LayoutParams(small, small));
        col.addView(top, new LinearLayout.LayoutParams(-1, -2));
        col.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));

        col.addView(source, new LinearLayout.LayoutParams(-1, -2));
        title = text(h * .058f, Color.WHITE, 2);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        artist = text(h * .042f, 0xA6FFFFFF, 1);
        col.addView(title, new LinearLayout.LayoutParams(-1, -2));
        col.addView(artist, new LinearLayout.LayoutParams(-1, -2));
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        GradientDrawable track = new GradientDrawable(), fill = new GradientDrawable();
        track.setColor(0x30FFFFFF); track.setCornerRadius(h);
        fill.setColor(0xD9FFFFFF); fill.setCornerRadius(h);
        android.graphics.drawable.LayerDrawable ld = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{track,
            new android.graphics.drawable.ClipDrawable(fill, Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)});
        ld.setId(0, android.R.id.background); ld.setId(1, android.R.id.progress);
        bar.setProgressDrawable(ld);
        FrameLayout seek = new FrameLayout(this);
        seek.addView(bar, new FrameLayout.LayoutParams(-1, Math.max(dp(5), h / 70), Gravity.CENTER_VERTICAL));
        seek.setOnTouchListener((v, e) -> {
            if (!hasTrack || duration <= 0) return false;
            int a = e.getActionMasked();
            long pos = (long) (duration * Math.max(0f, Math.min(1f, e.getX() / Math.max(1, v.getWidth()))));
            if (a == MotionEvent.ACTION_DOWN) {
                seeking = true;
                v.getParent().requestDisallowInterceptTouchEvent(true);
                bar.animate().scaleY(1.9f).setDuration(120);
            }
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) { progress = pos; drawTime(); }
            if (a == MotionEvent.ACTION_UP) {
                seeking = false;
                progress = Math.min(pos, Math.max(0, duration - 1000));
                tickAt = SystemClock.elapsedRealtime();
                holdSeek = tickAt + 4500;
                drawTime();
                if (btMode && bt != null) bt.getTransportControls().seekTo(progress);
                else command("PUT", "/me/player/seek?position_ms=" + progress, null, 0);
            }
            if (a == MotionEvent.ACTION_CANCEL) seeking = false;
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) bar.animate().scaleY(1f).setDuration(120);
            return true;
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, (int) (h * .1f));
        bp.topMargin = h / 120;
        col.addView(seek, bp);
        LinearLayout times = new LinearLayout(this);
        elapsed = text(h * .03f, 0x80FFFFFF, 1);
        remaining = text(h * .03f, 0x80FFFFFF, 1);
        remaining.setGravity(Gravity.END);
        times.addView(elapsed, new LinearLayout.LayoutParams(0, -2, 1));
        times.addView(remaining, new LinearLayout.LayoutParams(0, -2, 1));
        col.addView(times, new LinearLayout.LayoutParams(-1, -2));
        col.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));

        int cell = (int) (h * .17f);
        LinearLayout c = new LinearLayout(this);
        c.setGravity(Gravity.CENTER_VERTICAL);
        shuffle = button(R.drawable.ic_shuffle, cell, (int) (h * .065f), v -> {
            shuffling = !shuffling; holdShuffle = SystemClock.elapsedRealtime() + 6000; paint();
            command("PUT", "/me/player/shuffle?state=" + shuffling, null, 0);
        });
        play = button(R.drawable.ic_play, cell, (int) (h * .125f), v -> togglePlay());
        repeat = button(R.drawable.ic_repeat, cell, (int) (h * .065f), v -> {
            repeatMode = repeatMode.equals("off") ? "track" : repeatMode.equals("track") ? "context" : "off";
            holdRepeat = SystemClock.elapsedRealtime() + 6000; paint();
            command("PUT", "/me/player/repeat?state=" + repeatMode, null, 0);
        });
        slot(c, shuffle, cell);
        slot(c, button(R.drawable.ic_prev, cell, (int) (h * .105f), v -> skip("/me/player/previous", KeyEvent.KEYCODE_MEDIA_PREVIOUS)), cell);
        slot(c, play, cell);
        slot(c, button(R.drawable.ic_next, cell, (int) (h * .105f), v -> skip("/me/player/next", KeyEvent.KEYCODE_MEDIA_NEXT)), cell);
        slot(c, repeat, cell);
        col.addView(c, new LinearLayout.LayoutParams(-1, -2));
        row.addView(col, new LinearLayout.LayoutParams(0, size, 1));
        player = row;
        root.addView(row, new FrameLayout.LayoutParams(-1, -1));
        TextClock corner = new TextClock(this);
        corner.setFormat12Hour("HH:mm"); corner.setFormat24Hour("HH:mm");
        corner.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, h * .042f);
        corner.setTextColor(0xCCFFFFFF);
        corner.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        corner.setIncludeFontPadding(false);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        cp.setMargins((int) (h * .075f), (int) (h * .028f), 0, 0);
        root.addView(corner, cp);

        LinearLayout msg = new LinearLayout(this);
        msg.setOrientation(LinearLayout.VERTICAL);
        msg.setGravity(Gravity.CENTER);
        msg.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF050505, 0xFF110203, 0xFF4A060B}));
        TextClock time = new TextClock(this);
        time.setFormat12Hour("HH:mm"); time.setFormat24Hour("HH:mm");
        time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, h * .24f);
        time.setTextColor(Color.WHITE);
        time.setTypeface(Typeface.create("sans-serif-thin", Typeface.NORMAL));
        time.setIncludeFontPadding(false);
        msg.addView(time, new LinearLayout.LayoutParams(-2, -2));
        View line = new View(this);
        GradientDrawable lineBg = new GradientDrawable();
        lineBg.setColor(0xFFE11D2A); lineBg.setCornerRadius(h);
        line.setBackground(lineBg);
        LinearLayout.LayoutParams lineP = new LinearLayout.LayoutParams(h / 8, Math.max(3, h / 140));
        lineP.topMargin = h / 40; lineP.bottomMargin = h / 25;
        msg.addView(line, lineP);
        status = text(h * .055f, Color.WHITE, 4);
        status.setGravity(Gravity.CENTER);
        action = pill("", 0xFFD7192A, Color.WHITE);
        msg.addView(status);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-2, -2);
        ap.topMargin = gap / 2;
        msg.addView(action, ap);
        TextView lib = pill("Minhas músicas", 0x26FFFFFF, Color.WHITE);
        lib.setOnClickListener(v -> showLibrary());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = gap / 3;
        msg.addView(lib, lp);
        msg.setTag(lib);
        msg.setPadding(side, 0, 0, 0);
        root.addView(msg, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout tools = new LinearLayout(this);
        int tb = (int) (h * .1f), tg = (int) (h * .055f);
        lights = button(R.drawable.ic_bulb, tb, tg, v -> tellLauncher(true, true));
        tools.addView(lights, new LinearLayout.LayoutParams(tb, tb));
        tools.addView(button(R.drawable.ic_moon, tb, tg, v -> enterNight()), new LinearLayout.LayoutParams(tb, tb));
        tools.addView(button(R.drawable.ic_radio, tb, tg, v -> startRadio()), new LinearLayout.LayoutParams(tb, tb));
        tools.addView(button(R.drawable.ic_wifi, tb, tg, v -> showWifi()), new LinearLayout.LayoutParams(tb, tb));
        tools.addView(button(R.drawable.ic_settings, tb, tg, v -> showSettings()), new LinearLayout.LayoutParams(tb, tb));
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        tp.setMargins(0, (int) (h * .012f), (int) (h * .05f), 0);
        root.addView(tools, tp);
        source.setOnClickListener(v -> showSettings());

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xF2101012);
        panel.setClickable(true);
        panel.setFocusableInTouchMode(true);
        panel.setVisibility(View.GONE);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        int hb = (int) (h * .15f);
        head.addView(button(R.drawable.ic_back, hb, (int) (h * .065f), v -> back.run()), new LinearLayout.LayoutParams(hb, hb));
        panelTitle = text(h * .052f, Color.WHITE, 1);
        panelTitle.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(panelTitle, new LinearLayout.LayoutParams(0, -2, 1));
        panel.addView(head);
        searchBar = new LinearLayout(this);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        searchBar.setPadding(gap, 0, gap / 2, 0);
        query = new EditText(this);
        query.setHint("Música ou artista");
        query.setHintTextColor(0x70FFFFFF);
        query.setTextColor(Color.WHITE);
        query.setSingleLine();
        query.setInputType(InputType.TYPE_CLASS_TEXT);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        query.setOnEditorActionListener((t, id, e) -> { search(); return true; });
        query.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            public void onTextChanged(CharSequence c, int a, int b, int d) { }
            public void afterTextChanged(android.text.Editable e) {
                ui.removeCallbacks(live);
                if (panel.getVisibility() != View.VISIBLE || searchBar.getVisibility() != View.VISIBLE) return;
                if (e.toString().trim().length() < 2) { panelToken++; list.removeAllViews(); }
                else ui.postDelayed(live, 450);
            }
        });
        searchBar.addView(query, new LinearLayout.LayoutParams(0, hb, 1));
        searchBar.addView(button(R.drawable.ic_search, hb, (int) (h * .07f), v -> search()), new LinearLayout.LayoutParams(hb, hb));
        searchBar.addView(button(R.drawable.ic_mic, hb, (int) (h * .07f), v -> voice()), new LinearLayout.LayoutParams(hb, hb));
        panel.addView(searchBar);
        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(gap, 0, gap, gap);
        scroll.addView(list);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        panel.setPadding(side, 0, 0, 0);
        root.addView(panel, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        if (sp.loggedIn()) message("Conectando…", null, null); else loginScreen();
    }

    private TextView pill(String s, int back, int front) {
        TextView t = text(h * .045f, front, 1);
        t.setText(s);
        t.setPadding(h / 15, h / 35, h / 15, h / 35);
        GradientDrawable d = new GradientDrawable();
        d.setColor(back); d.setCornerRadius(h);
        t.setBackground(d);
        return t;
    }
    private TextView text(float px, int color, int lines) {
        TextView t = new TextView(this);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px);
        t.setTextColor(color);
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }
    private void slot(LinearLayout l, View v, int size) {
        FrameLayout f = new FrameLayout(this);
        f.addView(v, new FrameLayout.LayoutParams(-1, size, Gravity.CENTER));
        l.addView(f, new LinearLayout.LayoutParams(0, size, 1));
    }

    private void message(String s, String btn, Runnable r) {
        player.setVisibility(View.INVISIBLE);
        View box = (View) status.getParent();
        box.setVisibility(View.VISIBLE);
        ((View) box.getTag()).setVisibility(sp.loggedIn() ? View.VISIBLE : View.GONE);
        status.setText(s);
        action.setVisibility(btn == null ? View.GONE : View.VISIBLE);
        if (btn != null) { action.setText(btn); action.setOnClickListener(v -> r.run()); }
    }
    private void loginScreen() {
        panel.setVisibility(View.GONE);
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

    private static String clock(long ms) {
        long s = ms / 1000;
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }
    private void drawTime() {
        bar.setProgress((int) (1000 * progress / Math.max(1, duration)));
        elapsed.setText(clock(progress));
        remaining.setText("-" + clock(Math.max(0, duration - progress)));
        String via = btMode ? "Bluetooth" : "Spotify";
        source.setText(playing ? "● Reproduzindo " + (btMode ? "via " : "pelo ") + via : "Pausado · " + via);
        source.setTextColor(playing ? 0xFF1ED760 : 0x80FFFFFF);
    }

    private static String artists(JSONObject t) {
        StringBuilder who = new StringBuilder();
        JSONArray as = t.optJSONArray("artists");
        for (int k = 0; as != null && k < as.length(); k++) {
            JSONObject a = as.optJSONObject(k);
            if (a == null) continue;
            if (who.length() > 0) who.append(", ");
            who.append(a.optString("name"));
        }
        return who.toString();
    }

    private void refresh() {
        if (!sp.loggedIn()) { ui.post(this::loginScreen); return; }
        if (System.currentTimeMillis() < pausedUntil) return;
        if (btMode || mode.equals("bt")) return;
        try {
            Spotify.Res r = sp.api("GET", "/me/player", null);
            if (btMode) return;
            if (r.code == 204) {
                lastSeenActive = false;
                ui.post(() -> {
                    if (btMode) return;
                    if (hasTrack) {
                        if (SystemClock.elapsedRealtime() > holdPlay) playing = false;
                        paint();
                    } else message("O que vamos ouvir hoje?", "Buscar música", this::showSearch);
                });
                return;
            }
            if (r.code == 429) { pausedUntil = System.currentTimeMillis() + 30000; return; }
            if (r.code == 403) { ui.post(() -> message("O Spotify recusou o acesso (403):\n" + r.body, null, null)); return; }
            if (!r.ok()) return;
            JSONObject j = new JSONObject(r.body);
            lastSeenActive = true;
            JSONObject d = j.optJSONObject("device");
            if (d != null && !d.isNull("id")) {
                String activeId = d.optString("id");
                boolean ours = d.optString("name").equalsIgnoreCase(Build.MODEL);
                if (j.optBoolean("is_playing") && (ours || (localDevice == null && !btMode && audio().isMusicActive())))
                    setLocal(activeId);
                if (mode.equals("spotify") && !activeId.equals(localDevice) && System.currentTimeMillis() > transferAt) {
                    transferAt = System.currentTimeMillis() + 15000;
                    if (localDevice == null) { String f = findDevice(1); if (f != null) setLocal(f); }
                    if (localDevice != null && !activeId.equals(localDevice)) {
                        sp.api("PUT", "/me/player", new JSONObject().put("device_ids", new JSONArray().put(localDevice))
                            .put("play", j.optBoolean("is_playing")).toString());
                        ui.post(this::refreshSoon);
                        return;
                    }
                }
                remember(activeId);
            }
            JSONObject cx = j.optJSONObject("context");
            String ctx = cx == null ? null : cx.optString("uri", null);
            if (ctx == null) lastContext = null;
            else if (!ctx.equals(lastContext)) {
                lastContext = ctx;
                if (ctx.contains(":playlist:")) {
                    android.content.SharedPreferences u = getSharedPreferences("usage", MODE_PRIVATE);
                    String key = ctx.substring(ctx.lastIndexOf(':') + 1);
                    u.edit().putInt(key, u.getInt(key, 0) + 1).apply();
                }
            }
            JSONObject t = j.optJSONObject("item");
            if (t == null) return;
            String newUri = t.getString("uri");
            JSONObject al = t.optJSONObject("album");
            JSONArray im = al != null ? al.optJSONArray("images") : t.optJSONArray("images");
            String img = im != null && im.length() > 0 ? im.getJSONObject(0).getString("url") : null;
            Boolean like = null;
            if (!newUri.equals(uri)) {
                Spotify.Res c = sp.api("GET", "/me/library/contains?uris=" + Uri.encode(newUri), null);
                like = c.ok() && new JSONArray(c.body).optBoolean(0);
            }
            final Boolean lk = like;
            boolean isPlaying = j.optBoolean("is_playing"), sh = j.optBoolean("shuffle_state");
            if (SystemClock.elapsedRealtime() > holdPlay) mark(isPlaying);
            long pr = j.optLong("progress_ms"), du = t.optLong("duration_ms");
            String rep = j.optString("repeat_state", "off");
            String name = t.optString("name"), who = artists(t);
            JSONArray fa = t.optJSONArray("artists");
            String first = fa != null && fa.length() > 0 ? fa.getJSONObject(0).optString("name") : "";
            ui.post(() -> {
                if (btMode) return;
                uri = newUri; curName = name; curArtist = first; hasTrack = true;
                getSharedPreferences("last", MODE_PRIVATE).edit().putString("uri", newUri)
                    .putString("name", name).putString("artist", who).putString("img", img)
                    .putString("ctx", ctx).putLong("progress", pr).putLong("duration", du).apply();
                if (lk != null) liked = lk;
                long now = SystemClock.elapsedRealtime();
                if (now > holdPlay || isPlaying == playing) {
                    if (isPlaying == playing) holdPlay = 0;
                    playing = isPlaying;
                }
                if (now > holdShuffle || sh == shuffling) { holdShuffle = 0; shuffling = sh; }
                if (now > holdRepeat || rep.equals(repeatMode)) { holdRepeat = 0; repeatMode = rep; }
                if (!newUri.equals(uriShown)) { uriShown = newUri; holdSeek = 0; }
                if (!seeking && now > holdSeek && (holdPlay == 0 || playing)) { progress = pr; tickAt = now; }
                duration = du;
                title.setText(name); artist.setText(who);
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
                saveCover(name, who, bm);
                Bitmap blurred = blur(bm);
                ui.post(() -> { if (!btMode) showCover(bm, blurred); });
            }
        } catch (Exception e) {
            ui.post(() -> {
                if (!sp.loggedIn()) loginScreen();
                else if (!hasTrack) message("Sem conexão. Confira a internet do carro.", null, null);
            });
        }
    }

    private void restoreLast() {
        android.content.SharedPreferences l = getSharedPreferences("last", MODE_PRIVATE);
        String u = l.getString("uri", null);
        if (u == null || !sp.loggedIn()) return;
        hasTrack = true; playing = false;
        progress = l.getLong("progress", 0); duration = l.getLong("duration", 0);
        title.setText(l.getString("name", "")); artist.setText(l.getString("artist", ""));
        player.setVisibility(View.VISIBLE);
        ((View) status.getParent()).setVisibility(View.GONE);
        paint();
        String img = l.getString("img", null);
        if (img != null) images.execute(() -> loadCover(img));
    }
    private void loadCover(String img) {
        try {
            URLConnection uc = new URL(img).openConnection();
            uc.setConnectTimeout(8000); uc.setReadTimeout(8000);
            Bitmap bm;
            try (InputStream in = uc.getInputStream()) { bm = BitmapFactory.decodeStream(in); }
            if (bm == null) return;
            Bitmap blurred = blur(bm);
            ui.post(() -> {
                if (!btMode && coverUrl == null) showCover(bm, blurred);
            });
        } catch (Exception ignored) { }
    }

    private boolean listenerAllowed() {
        String on = android.provider.Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return on != null && on.contains(getPackageName());
    }
    private List<android.media.session.MediaController> sessions() {
        if (!listenerAllowed()) return Collections.emptyList();
        try {
            return ((android.media.session.MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE))
                .getActiveSessions(new android.content.ComponentName(this, MediaListener.class));
        } catch (SecurityException e) { return Collections.emptyList(); }
    }
    private static boolean isPlayingState(android.media.session.MediaController c) {
        android.media.session.PlaybackState st = c.getPlaybackState();
        return st != null && st.getState() == android.media.session.PlaybackState.STATE_PLAYING;
    }
    private void checkBluetooth() {
        if (mode.equals("spotify")) { if (btMode) leaveBluetooth(); return; }
        android.media.session.MediaController found = null;
        boolean spotifyPlaying = false;
        for (android.media.session.MediaController c : sessions()) {
            String pkg = c.getPackageName().toLowerCase(Locale.ROOT);
            if (pkg.equals("com.spotify.music")) spotifyPlaying = isPlayingState(c);
            else if ((pkg.contains("bluetooth") || pkg.matches(".*(^|[._])(bt|a2dp|avrcp).*")) && (found == null || isPlayingState(c))) found = c;
        }
        if (found != null && pendingBt > SystemClock.elapsedRealtime() && !isPlayingState(found)) {
            found.getTransportControls().play(); pendingBt = 0;
        }
        boolean btPlaying = found != null && isPlayingState(found);
        boolean forced = mode.equals("bt");
        if (btMode && (found == null || (spotifyPlaying && !btPlaying && !forced))) { leaveBluetooth(); return; }
        if (!btMode && (found == null || (!btPlaying && !forced))) return;
        android.media.MediaMetadata m = found.getMetadata();
        String name = m == null ? null : m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
        String who = m == null ? null : m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
        if (name == null || name.isEmpty()) { if (!btMode) return; name = "Áudio via Bluetooth"; }
        if (who == null) who = "";
        boolean entering = !btMode;
        btMode = true; bt = found; hasTrack = true;
        if (SystemClock.elapsedRealtime() > holdPlay) mark(btPlaying);
        boolean was = playing;
        if (SystemClock.elapsedRealtime() > holdPlay) playing = btPlaying;
        duration = m == null ? 0 : Math.max(0, m.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION));
        String key = name + "|" + who;
        android.media.session.PlaybackState st = found.getPlaybackState();
        long now = SystemClock.elapsedRealtime();
        boolean newTrack = !entering && !key.equals(btKey);
        if (entering) { btPos = -1; btStamp = -1; btTrackAt = 0; }
        if (newTrack) {
            progress = 0; tickAt = now; btTrackAt = now; holdSeek = 0;
            if (st != null) { btPos = st.getPosition(); btStamp = st.getLastPositionUpdateTime(); }
        } else if (st != null && !seeking && now > holdSeek && st.getPosition() >= 0
                && (st.getPosition() != btPos || st.getLastPositionUpdateTime() != btStamp)) {
            btPos = st.getPosition(); btStamp = st.getLastPositionUpdateTime();
            long pos = btPos;
            if (btPlaying && btStamp > 0 && btStamp <= now) {
                float speed = st.getPlaybackSpeed() > 0 ? st.getPlaybackSpeed() : 1f;
                pos += (long) ((now - btStamp) * speed);
            }
            boolean stale = btTrackAt > 0 && now - btTrackAt < 15000 && pos > now - btTrackAt + 4000;
            if (!stale) {
                progress = duration > 0 ? Math.min(pos, duration) : pos;
                tickAt = now;
            }
        }
        if (entering || !key.equals(btKey)) {
            btKey = key;
            title.setText(name); artist.setText(who);
            panelMessageOff();
            paint();
            Bitmap art = btArt(m);
            if (art != null) saveCover(name, who, art);
            else art = cachedCover(name, who);
            btPlaceholder = art == null;
            if (art == null) art = placeholder(key);
            showCover(art, blur(art));
            btNextTry = 0;
        } else {
            if (was != playing) paint();
            if (btPlaceholder) {
                Bitmap late = btArt(m);
                if (late != null) {
                    btPlaceholder = false;
                    saveCover(name, who, late);
                    showCover(late, blur(late));
                }
            }
        }
        if (btPlaceholder && now > btNextTry) {
            btNextTry = now + 30000;
            String n = name, w = who, k = key;
            images.execute(() -> itunesCover(n, w, k));
        }
    }
    private void panelMessageOff() {
        player.setVisibility(View.VISIBLE);
        ((View) status.getParent()).setVisibility(View.GONE);
    }
    private Bitmap btArt(android.media.MediaMetadata m) {
        if (m == null) return null;
        for (String k : new String[]{"android.media.metadata.ALBUM_ART", "android.media.metadata.ART", "android.media.metadata.DISPLAY_ICON"}) {
            Bitmap b = m.getBitmap(k);
            if (b != null) return b;
        }
        for (String k : new String[]{"android.media.metadata.ALBUM_ART_URI", "android.media.metadata.ART_URI", "android.media.metadata.DISPLAY_ICON_URI"}) {
            String u = m.getString(k);
            if (u == null || !(u.startsWith("content://"))) continue;
            try (InputStream in = getContentResolver().openInputStream(Uri.parse(u))) {
                Bitmap b = BitmapFactory.decodeStream(in);
                if (b != null) return b;
            } catch (Exception ignored) { }
        }
        return null;
    }
    private java.io.File coverFile(String name, String who) {
        String first = who.split("[,&;/]")[0];
        String key = (name.trim() + "|" + first.trim()).toLowerCase(Locale.ROOT);
        try {
            byte[] d = java.security.MessageDigest.getInstance("MD5").digest(key.getBytes("UTF-8"));
            java.io.File dir = new java.io.File(getFilesDir(), "capas");
            dir.mkdirs();
            return new java.io.File(dir, new java.math.BigInteger(1, d).toString(16) + ".jpg");
        } catch (Exception e) { return null; }
    }
    private void saveCover(String name, String who, Bitmap bm) {
        java.io.File f = coverFile(name, who);
        if (f == null || f.exists()) return;
        java.io.File[] all = f.getParentFile().listFiles();
        if (all != null && all.length > 800) return;
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            bm.compress(Bitmap.CompressFormat.JPEG, 85, out);
        } catch (Exception e) { f.delete(); }
    }
    private Bitmap cachedCover(String name, String who) {
        java.io.File f = coverFile(name, who);
        return f != null && f.exists() ? BitmapFactory.decodeFile(f.getPath()) : null;
    }
    private Bitmap placeholder(String key) {
        int[][] palettes = {
            {0xFF050505, 0xFF3D0509, 0xFFB3101C}, {0xFF0A0A0A, 0xFF5C070D, 0xFFD7192A},
            {0xFF000000, 0xFF2A0306, 0xFF8E0C15}, {0xFF111111, 0xFF4A060B, 0xFFC4121F}};
        int hash = key.hashCode();
        int[] c = palettes[Math.floorMod(hash, palettes.length)];
        int n = 600;
        Bitmap b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG);
        pt.setShader(new LinearGradient(0, 0, n, n, c, null, Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, n, n, pt);
        pt.setShader(null);
        Random rnd = new Random(hash);
        for (int k = 0; k < 4; k++) {
            float x = rnd.nextInt(n), y = rnd.nextInt(n), r = 140 + rnd.nextInt(200);
            pt.setShader(new RadialGradient(x, y, r, 0x45FF2A36, 0x00FF2A36, Shader.TileMode.CLAMP));
            cv.drawCircle(x, y, r, pt);
        }
        pt.setShader(null);
        pt.setColor(0x99000000);
        cv.drawCircle(n / 2f, n / 2f, 165, pt);
        pt.setStyle(Paint.Style.STROKE);
        pt.setStrokeWidth(7);
        pt.setColor(0xFFE11D2A);
        cv.drawCircle(n / 2f, n / 2f, 165, pt);
        pt.setStyle(Paint.Style.FILL);
        android.graphics.drawable.Drawable note = getDrawable(R.drawable.ic_app).mutate();
        note.setBounds(175, 175, 425, 425);
        note.draw(cv);
        return b;
    }

    private void itunesCover(String name, String who, String key) {
        try {
            URLConnection c = new URL("https://itunes.apple.com/search?country=BR&entity=song&limit=1&term=" + Uri.encode(name + " " + who)).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(8000);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            JSONArray a = new JSONObject(out.toString("UTF-8")).optJSONArray("results");
            if (a == null || a.length() == 0) return;
            String url = a.getJSONObject(0).optString("artworkUrl100").replace("100x100", "600x600");
            if (!url.startsWith("https://")) return;
            URLConnection ic = new URL(url).openConnection();
            ic.setConnectTimeout(8000); ic.setReadTimeout(8000);
            Bitmap bm;
            try (InputStream in = ic.getInputStream()) { bm = BitmapFactory.decodeStream(in); }
            if (bm == null) return;
            saveCover(name, who, bm);
            Bitmap blurred = blur(bm);
            ui.post(() -> {
                if (btMode && btPlaceholder && key.equals(btKey)) { btPlaceholder = false; showCover(bm, blurred); }
            });
        } catch (Exception ignored) { }
    }
    private void leaveBluetooth() {
        if (!btMode) return;
        btMode = false; bt = null; btKey = null;
        coverUrl = null; uri = null; playing = false; holdPlay = 0; progress = 0; duration = 0;
        hasTrack = false;
        cover.setImageDrawable(null); bg.setImageDrawable(null);
        if (mode.equals("bt")) waitingBt();
        else {
            restoreLast();
            if (!hasTrack) message("O que vamos ouvir hoje?", "Buscar música", this::showSearch);
        }
        paint();
        io.execute(this::refresh);
    }

    private void showCover(Bitmap bm, Bitmap blurred) {
        cover.animate().cancel();
        bgNext.animate().cancel();
        if (cover.getDrawable() == null || !visible) {
            cover.setRotationY(0);
            cover.setImageBitmap(bm); bg.setImageBitmap(blurred); bgNext.setAlpha(0f);
            return;
        }
        cover.animate().rotationY(90).setDuration(230).withEndAction(() -> {
            cover.setImageBitmap(bm);
            cover.setRotationY(-90);
            cover.animate().rotationY(0).setDuration(280);
        });
        bgNext.setImageBitmap(blurred);
        bgNext.setAlpha(0f);
        bgNext.animate().alpha(1f).setDuration(750).withEndAction(() -> {
            bg.setImageBitmap(blurred); bgNext.setAlpha(0f);
        });
    }

    private AudioManager audio() { return (AudioManager) getSystemService(AUDIO_SERVICE); }
    private void mediaKey(int key) {
        audio().dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        audio().dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
    }
    private void refreshSoon() {
        for (int ms : new int[]{350, 1100, 2200}) ui.postDelayed(() -> io.execute(this::refresh), ms);
    }

    private void remember(String id) {
        if (id.isEmpty() || id.equals(device)) return;
        device = id;
        getSharedPreferences("spotify", MODE_PRIVATE).edit().putString("device", id).apply();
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
        heart.setColorFilter(liked ? 0xFFFA2D48 : Color.WHITE);
        shuffle.setColorFilter(shuffling ? 0xFF1ED760 : 0x99FFFFFF);
        repeat.setImageResource(repeatMode.equals("track") ? R.drawable.ic_repeat_one : R.drawable.ic_repeat);
        repeat.setColorFilter(repeatMode.equals("off") ? 0x99FFFFFF : 0xFF1ED760);
        int extra = btMode ? View.INVISIBLE : View.VISIBLE;
        heart.setVisibility(extra); shuffle.setVisibility(extra); repeat.setVisibility(extra);
        drawTime();
    }

    private void togglePlay() {
        playing = !playing; holdPlay = SystemClock.elapsedRealtime() + (btMode ? 1500 : 8000); paint();
        int seq = ++playSeq;
        boolean want = playing;
        mark(want);
        if (btMode && bt != null) {
            if (want) bt.getTransportControls().play(); else bt.getTransportControls().pause();
            return;
        }
        String path = want ? "/me/player/play" : "/me/player/pause";
        int key = want ? KeyEvent.KEYCODE_MEDIA_PLAY : KeyEvent.KEYCODE_MEDIA_PAUSE;
        if (!want && device != null && device.equals(localDevice)) {
            mediaKey(key);
            refreshSoon();
            ui.postDelayed(() -> cmd.execute(() -> {
                try {
                    Spotify.Res r = sp.api("GET", "/me/player", null);
                    if (seq == playSeq && r.code == 200 && new JSONObject(r.body).optBoolean("is_playing"))
                        withDevice("PUT", path, null);
                } catch (Exception ignored) { }
            }), 2500);
        } else if (want && device != null && device.equals(localDevice) && spotifySessionAlive()) {
            mediaKey(key);
            refreshSoon();
            ui.postDelayed(() -> cmd.execute(() -> {
                try {
                    Spotify.Res r = sp.api("GET", "/me/player", null);
                    if (seq != playSeq) return;
                    if (r.code == 204 || (r.code == 200 && !new JSONObject(r.body).optBoolean("is_playing"))) playAnywhere(null);
                } catch (Exception ignored) { }
            }), 2500);
        } else command("PUT", path, null, want ? 0 : key);
        if (want) verifyAudible(seq);
    }
    /** Depois do play: se não saiu som de verdade (sessão velha após ligar o carro), acorda o Spotify e retoma do zero. */
    private void verifyAudible(int seq) {
        final int vs = ++verifySeq;
        ui.postDelayed(() -> cmd.execute(() -> {
            try {
                if (vs != verifySeq || seq != playSeq || !playing || btMode) return;
                if (audio().isMusicActive()) return;
                if (device != null && !device.equals(localDevice)) return;
                forceWake = true;
                try { playAnywhere(null); } finally { forceWake = false; }
            } catch (Exception ignored) { }
        }), 5000);
    }
    private boolean spotifySessionAlive() {
        if (!listenerAllowed()) return audio().isMusicActive() || progress > 0 && lastSeenActive;
        for (android.media.session.MediaController c : sessions())
            if (c.getPackageName().equals("com.spotify.music")) return true;
        return false;
    }
    private void skip(String path, int key) {
        progress = 0; tickAt = SystemClock.elapsedRealtime(); drawTime();
        if (btMode && bt != null) { btSkip(key); return; }
        if (playing && device != null && device.equals(localDevice)) {
            mediaKey(key);
            refreshSoon();
        } else command("POST", path, null, key);
    }
    private void toggleLike() {
        String target = uri;
        if (target == null) return;
        liked = !liked; paint();
        boolean want = liked;
        cmd.execute(() -> {
            boolean ok = false;
            try { ok = sp.api(want ? "PUT" : "DELETE", "/me/library?uris=" + Uri.encode(target), null).ok(); }
            catch (Exception ignored) { }
            if (!ok) {
                toast("Não consegui atualizar a curtida");
                ui.post(() -> { if (target.equals(uri)) { liked = !want; paint(); } });
            }
        });
    }

    private Spotify.Res withDevice(String method, String path, String json) throws Exception {
        if (mode.equals("spotify") && localDevice != null && !path.contains("device_id="))
            path = path + (path.contains("?") ? "&" : "?") + "device_id=" + Uri.encode(localDevice);
        Spotify.Res r = sp.api(method, path, json);
        if (r.code != 404) return r;
        Spotify.Res ds = sp.api("GET", "/me/player/devices", null);
        if (!ds.ok()) return r;
        JSONArray a = new JSONObject(ds.body).optJSONArray("devices");
        String pick = null;
        for (int k = 0; a != null && k < a.length(); k++) {
            JSONObject d = a.getJSONObject(k);
            if (d.isNull("id") || d.optBoolean("is_restricted")) continue;
            if (d.optString("id").equals(device)) { pick = device; break; }
            if (pick == null && a.length() == 1) pick = d.optString("id");
        }
        if (pick == null) return r;
        return sp.api(method, path + (path.contains("?") ? "&" : "?") + "device_id=" + Uri.encode(pick), json);
    }

    private void command(String method, String path, String json, int key) {
        cmd.execute(() -> {
            try {
                if (path.equals("/me/player/play")) { playAnywhere(json); }
                else {
                    Spotify.Res r = withDevice(method, path, json);
                    if (r.code == 404 && key != 0) mediaKey(key);
                    else if (r.code == 404) toast("Dê play primeiro pra acordar o Spotify.");
                    else if (!r.ok() && r.code != 403) toast("O Spotify não respondeu (" + r.code + ")");
                }
            } catch (Exception e) { toast("Sem conexão"); }
            ui.post(this::refreshSoon);
        });
    }

    private void playAnywhere(String json) throws Exception {
        if (json != null || (lastSeenActive && !forceWake)) {
            Spotify.Res r = withDevice("PUT", "/me/player/play", json);
            if (r.ok() || r.code == 403) return;
            if (r.code != 404) { toast("O Spotify não respondeu (" + r.code + ")"); return; }
        }
        String id = findDevice(1);
        if (id == null) {
            Intent wake = new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage("com.spotify.music");
            wake.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY));
            sendBroadcast(wake);
            wake.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY));
            sendBroadcast(wake);
            id = findDevice(5);
        }
        if (id == null) {
            toast("Acordando o Spotify…");
            ui.post(() -> {
                openSpotify();
                ui.postDelayed(() -> startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)), 4000);
            });
            id = findDevice(12);
        }
        if (id == null) { toast("Não consegui acordar o Spotify. Confira a internet."); return; }
        remember(id);
        String path = "/me/player/play?device_id=" + Uri.encode(id);
        if (json != null) { sp.api("PUT", path, json); return; }
        android.content.SharedPreferences l = getSharedPreferences("last", MODE_PRIVATE);
        String u = l.getString("uri", null), c = l.getString("ctx", null);
        if (u == null) { sp.api("PUT", path, null); return; }
        long pos = l.getLong("progress", 0);
        if (c != null && (c.contains(":playlist:") || c.contains(":album:"))) {
            Spotify.Res r = sp.api("PUT", path, new JSONObject().put("context_uri", c)
                .put("offset", new JSONObject().put("uri", u)).put("position_ms", pos).toString());
            if (r.ok()) return;
        }
        Spotify.Res r = sp.api("PUT", path, new JSONObject().put("uris", new JSONArray().put(u)).put("position_ms", pos).toString());
        if (!r.ok()) toast("O Spotify não retomou a música (" + r.code + ")");
    }
    private String findDevice(int tries) throws Exception {
        for (int t = 0; t < tries; t++) {
            if (t > 0) Thread.sleep(1000);
            Spotify.Res ds = sp.api("GET", "/me/player/devices", null);
            if (!ds.ok()) continue;
            JSONArray a = new JSONObject(ds.body).optJSONArray("devices");
            String only = null; int usable = 0;
            for (int k = 0; a != null && k < a.length(); k++) {
                JSONObject d = a.getJSONObject(k);
                if (d.isNull("id") || d.optBoolean("is_restricted")) continue;
                String id = d.optString("id");
                if (id.equals(localDevice)) return id;
                if (d.optString("name").equalsIgnoreCase(Build.MODEL)) return id;
                usable++; only = id;
            }
            if (localDevice == null && usable == 1) return only;
        }
        return null;
    }

    private void hideKeyboard() {
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
            .hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
        query.clearFocus();
    }
    private int open(String name, boolean search, Runnable onBack) {
        hideKeyboard();
        inSetup = false;
        ui.removeCallbacks(live);
        panel.setVisibility(View.VISIBLE);
        panelTitle.setText(name);
        searchBar.setVisibility(search ? View.VISIBLE : View.GONE);
        list.removeAllViews();
        back = onBack;
        return ++panelToken;
    }
    private void close() { hideKeyboard(); panel.setVisibility(View.GONE); panelToken++; }

    private View item(String main, String sub, Runnable r) { return item(main, sub, null, r); }
    private View item(String main, String sub, String image, Runnable r) {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setPadding(h / 50, h / 60, h / 25, h / 60);
        v.setMinimumHeight((int) (h * .14f));
        GradientDrawable d = new GradientDrawable();
        d.setColor(0x14FFFFFF); d.setCornerRadius(h * .03f);
        v.setBackground(d);
        if (image != null) {
            ImageView pic = new ImageView(this);
            pic.setScaleType(ImageView.ScaleType.CENTER_CROP);
            GradientDrawable pb = new GradientDrawable();
            pb.setColor(0x1FFFFFFF); pb.setCornerRadius(h * .02f);
            pic.setBackground(pb);
            pic.setClipToOutline(true);
            int side = (int) (h * .125f);
            v.addView(pic, new LinearLayout.LayoutParams(side, side));
            if (!image.isEmpty()) thumb(pic, image, panelToken);
        }
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(h / 40, 0, 0, 0);
        TextView a = text(h * .044f, Color.WHITE, 1);
        a.setText(main);
        words.addView(a);
        if (sub != null && !sub.isEmpty()) {
            TextView s = text(h * .032f, 0x99FFFFFF, 1);
            s.setText(sub);
            words.addView(s);
        }
        v.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        v.setOnClickListener(x -> r.run());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.bottomMargin = h / 60;
        list.addView(v, p);
        return v;
    }
    private static String art(JSONObject o) {
        JSONObject al = o.optJSONObject("album");
        JSONArray im = (al != null ? al : o).optJSONArray("images");
        if (im == null || im.length() == 0) return "";
        for (int k = im.length() - 1; k >= 0; k--) {
            JSONObject x = im.optJSONObject(k);
            if (x != null && x.optInt("width", 0) >= 120) return x.optString("url");
        }
        JSONObject first = im.optJSONObject(0);
        return first == null ? "" : first.optString("url");
    }
    private void thumb(ImageView target, String url, int token) {
        Bitmap hit = thumbs.get(url);
        if (hit != null) { target.setImageBitmap(hit); return; }
        images.execute(() -> {
            if (token != panelToken) return;
            try {
                URLConnection c = new URL(url).openConnection();
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[4096]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                byte[] data = out.toByteArray();
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                o.inSampleSize = 1;
                while (Math.min(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= h * .125f) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                Bitmap bm = BitmapFactory.decodeByteArray(data, 0, data.length, o);
                if (bm == null) return;
                thumbs.put(url, bm);
                ui.post(() -> target.setImageBitmap(bm));
            } catch (Exception ignored) { }
        });
    }
    private void note(String s) {
        TextView t = text(h * .04f, 0x99FFFFFF, 4);
        t.setText(s);
        t.setPadding(0, h / 30, 0, h / 30);
        list.addView(t);
    }

    private interface Page { void done(Spotify.Res r) throws Exception; }
    private void get(int token, String path, Page p) {
        io.execute(() -> {
            Spotify.Res r;
            try {
                if (me == null) {
                    Spotify.Res who = sp.api("GET", "/me", null);
                    if (who.ok()) me = new JSONObject(who.body).optString("id");
                }
                r = sp.api("GET", path, null);
            } catch (Exception e) { r = new Spotify.Res(0, ""); }
            Spotify.Res out = r;
            ui.post(() -> {
                if (token != panelToken) return;
                try { p.done(out); } catch (Exception e) { note("Não consegui ler a resposta do Spotify."); }
            });
        });
    }

    private void start(JSONObject body) {
        radioSeq++;
        close();
        if (btMode) { if (bt != null) bt.getTransportControls().pause(); leaveBluetooth(); }
        panelMessageOff();
        playing = true; holdPlay = SystemClock.elapsedRealtime() + 8000;
        command("PUT", "/me/player/play", body.toString(), 0);
    }
    private void playUris(List<String> uris, int from) {
        try {
            JSONArray a = new JSONArray();
            for (int k = from; k < Math.min(uris.size(), from + 100); k++) a.put(uris.get(k));
            start(new JSONObject().put("uris", a));
        } catch (JSONException ignored) { }
    }
    private void playContext(String context, String track) {
        try {
            JSONObject b = new JSONObject().put("context_uri", context);
            if (track != null) b.put("offset", new JSONObject().put("uri", track));
            start(b);
        } catch (JSONException ignored) { }
    }

    private void showLibrary() {
        int t = open("Minhas músicas", false, this::close);
        note("Carregando…");
        playlists(t, 0, new ArrayList<>());
    }
    private void playlists(int token, int offset, List<JSONObject> all) {
        get(token, "/me/playlists?limit=50&offset=" + offset, r -> {
            if (!r.ok()) {
                list.removeAllViews();
                item("♥  Músicas curtidas", null, this::showLiked);
                note("Não consegui carregar as playlists (" + r.code + ").");
                return;
            }
            JSONObject j = new JSONObject(r.body);
            JSONArray a = j.getJSONArray("items");
            for (int k = 0; k < a.length(); k++) {
                JSONObject p = a.optJSONObject(k);
                if (p != null && p.has("id") && p.has("uri")) all.add(p);
            }
            if (!j.isNull("next")) { playlists(token, offset + 50, all); return; }
            android.content.SharedPreferences u = getSharedPreferences("usage", MODE_PRIVATE);
            Collections.sort(all, (x, y) -> u.getInt(y.optString("id"), 0) - u.getInt(x.optString("id"), 0));
            list.removeAllViews();
            int top = Math.min(5, all.size());
            LinearLayout line = null;
            for (int k = 0; k <= top; k++) {
                if (k % 3 == 0) {
                    line = new LinearLayout(this);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, (int) (h * .17f));
                    lp.bottomMargin = h / 50;
                    list.addView(line, lp);
                }
                View c;
                if (k == 0) c = card("Músicas curtidas", null, this::showLiked);
                else {
                    JSONObject p = all.get(k - 1);
                    String id = p.optString("id"), name = p.optString("name"), uri = p.optString("uri");
                    c = card(name, art(p), () -> showPlaylist(id, name, uri));
                }
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -1, 1);
                if (k % 3 != 2) cp.rightMargin = h / 50;
                line.addView(c, cp);
            }
            for (int k = (top + 1) % 3; k != 0 && k < 3; k++) {
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -1, 1);
                if (k != 2) cp.rightMargin = h / 50;
                line.addView(new View(this), cp);
            }
            if (all.size() > top) note("Outras playlists");
            for (int k = top; k < all.size(); k++) {
                JSONObject p = all.get(k);
                String id = p.optString("id"), name = p.optString("name"), uri = p.optString("uri");
                item(name, null, art(p), () -> showPlaylist(id, name, uri));
            }
        });
    }
    private void showSettings() {
        open("Ajustes", false, this::close);
        section("De onde vem a música");
        LinearLayout g = group();
        String[][] opts = {
            {"auto", "Automático", "Usa o que estiver tocando"},
            {"spotify", "Spotify da multimídia", "Ignora o celular e toca sempre aqui"},
            {"bt", "Só Bluetooth", "Mostra apenas a música que vem do celular"}};
        for (String[] o : opts) row(g, R.drawable.ic_radio, 0xFF0A84FF, o[1], o[2], mode.equals(o[0]) ? tick() : null, () -> setMode(o[0]));

        section("Ao ligar o carro");
        g = group();
        switchRow(g, R.drawable.ic_play, 0xFF34C759, "Continuar a música", "Retoma de onde parou quando o carro liga", cfg().getBoolean("autoResume", true),
            v -> cfg().edit().putBoolean("autoResume", v).apply());

        section("Tela");
        g = group();
        switchRow(g, R.drawable.ic_library, 0xFFBF5AF2, "Capa em movimento", "Movimento suave na capa e no fundo enquanto toca", cfg().getBoolean("animCover", true),
            v -> { cfg().edit().putBoolean("animCover", v).apply(); motionCheck(); });
        row(g, R.drawable.ic_moon, 0xFF5E5CE6, "Modo noturno", "Fundo preto com o nome da música e a hora", chev(), this::enterNight);

        section("Internet");
        g = group();
        String cur = currentSsid();
        row(g, R.drawable.ic_wifi, 0xFF0A84FF, "Wi-Fi", "Escolha o hotspot do celular", cur.isEmpty() ? chev() : valueChev(cur), this::showWifi);

        section("Permissões");
        g = group();
        boolean bl = listenerAllowed(), over = android.provider.Settings.canDrawOverlays(this);
        row(g, R.drawable.ic_settings, 0xFFFF9F0A, "Música do Bluetooth", bl ? "Ativado" : "Toque para permitir em Acesso a notificações", bl ? tick() : chev(), () -> {
            try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); }
            catch (Exception e) { toast("Sua multimídia não abre essa tela de ajustes"); }
        });
        row(g, R.drawable.ic_settings, 0xFFFF9F0A, "Voltar sozinho e abrir ao ligar", over ? "Ativado" : "Toque para permitir em Sobrepor a outros apps", over ? tick() : chev(), () -> {
            try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); }
            catch (Exception e) { toast("Sua multimídia não abre essa tela de ajustes"); }
        });
        boolean loc = locOk();
        row(g, R.drawable.ic_settings, 0xFFFF9F0A, "Localização (lista de Wi-Fi)", loc ? "Ativado" : "O Android exige para listar as redes", loc ? tick() : chev(), () -> {
            if (!loc && Build.VERSION.SDK_INT >= 23) requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 78);
        });

        section("Problemas");
        g = group();
        row(g, R.drawable.ic_settings, 0xFF8E8E93, "Esquecer qual é o Spotify da multimídia", "Use se ele tocar no lugar errado", chev(), () -> {
            localDevice = null; device = null;
            cfg().edit().remove("local").remove("device").apply();
            toast("Pronto. Dê play na multimídia pra ele reconhecer de novo.");
        });
        row(g, R.drawable.ic_settings, 0xFF8E8E93, "Atualizar esta tela", null, null, this::showSettings);

        section("Diagnóstico do Bluetooth");
        g = group();
        List<android.media.session.MediaController> all = sessions();
        if (all.isEmpty()) row(g, 0, 0, listenerAllowed() ? "Nenhum player visível pro app" : "Sem permissão ainda", "Tire uma foto desta tela com a música tocando", null, null);
        for (android.media.session.MediaController c : all) {
            android.media.MediaMetadata m = c.getMetadata();
            row(g, 0, 0, c.getPackageName(), (isPlayingState(c) ? "Tocando · " : "Parado · ") + (m == null ? "sem informações" : m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)), null, null);
        }
    }

    // ------------------------------------------------------------------ componentes estilo iOS
    private void section(String t) {
        TextView v = text(h * .028f, 0x8CFFFFFF, 1);
        v.setText(t.toUpperCase(new Locale("pt", "BR")));
        v.setLetterSpacing(.06f);
        v.setPadding(h / 40, h / 22, 0, h / 75);
        list.addView(v);
    }
    private LinearLayout group() {
        LinearLayout g = new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable d = new GradientDrawable();
        d.setColor(0xFF1C1C1E); d.setCornerRadius(h * .035f);
        g.setBackground(d);
        g.setClipToOutline(true);
        list.addView(g, new LinearLayout.LayoutParams(-1, -2));
        return g;
    }
    private TextView tick() {
        TextView t = text(h * .055f, 0xFF0A84FF, 1);
        t.setText("✓");
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }
    private TextView chev() {
        TextView t = text(h * .06f, 0x59FFFFFF, 1);
        t.setText("›");
        return t;
    }
    private View valueChev(String value) {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        TextView a = text(h * .036f, 0x8CFFFFFF, 1);
        a.setText(value);
        a.setMaxWidth((int) (h * .5f));
        l.addView(a);
        TextView c = chev();
        c.setPadding(h / 60, 0, 0, 0);
        l.addView(c);
        return l;
    }
    private View row(LinearLayout g, int icon, int tile, String title, String sub, View trailing, Runnable r) {
        if (g.getChildCount() > 0) {
            View div = new View(this);
            div.setBackgroundColor(0x1FFFFFFF);
            LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(-1, 1);
            dp.leftMargin = icon != 0 ? (int) (h * .135f) : h / 40;
            g.addView(div, dp);
        }
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setPadding(h / 40, h / 50, h / 32, h / 50);
        v.setMinimumHeight((int) (h * .125f));
        if (icon != 0) {
            FrameLayout t = new FrameLayout(this);
            GradientDrawable tb = new GradientDrawable();
            tb.setColor(tile); tb.setCornerRadius(h * .02f);
            t.setBackground(tb);
            ImageView gl = new ImageView(this);
            gl.setImageResource(icon);
            int gs = (int) (h * .052f);
            t.addView(gl, new FrameLayout.LayoutParams(gs, gs, Gravity.CENTER));
            int ts = (int) (h * .075f);
            v.addView(t, new LinearLayout.LayoutParams(ts, ts));
        }
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(icon != 0 ? h / 40 : 0, 0, h / 60, 0);
        TextView a = text(h * .041f, Color.WHITE, 2);
        a.setText(title);
        words.addView(a);
        if (sub != null && !sub.isEmpty()) {
            TextView b = text(h * .03f, 0x8CFFFFFF, 2);
            b.setText(sub);
            words.addView(b);
        }
        v.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        if (trailing != null) v.addView(trailing, new LinearLayout.LayoutParams(-2, -2));
        if (r != null) {
            v.setOnTouchListener((x, e) -> {
                if (e.getAction() == MotionEvent.ACTION_DOWN) x.setAlpha(.55f);
                else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) x.setAlpha(1f);
                return false;
            });
            v.setOnClickListener(x -> r.run());
        }
        g.addView(v, new LinearLayout.LayoutParams(-1, -2));
        return v;
    }
    private void switchRow(LinearLayout g, int icon, int tile, String title, String sub, boolean on, Ui.OnToggle l) {
        final Ui.IosSwitch sw = new Ui.IosSwitch(this, (int) (h * .06f), on, l);
        View r = row(g, icon, tile, title, sub, sw, null);
        r.setOnClickListener(x -> sw.toggle());
    }

    // ------------------------------------------------------------------ Wi-Fi
    private LinearLayout wifiNets;
    private android.net.wifi.WifiManager wm() {
        return (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
    }
    private boolean locOk() {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 77) showWifi();
        else if (code == 78) showSettings();
    }
    private String currentSsid() {
        try {
            android.net.wifi.WifiManager w = wm();
            if (w == null || !w.isWifiEnabled()) return "";
            android.net.wifi.WifiInfo i = w.getConnectionInfo();
            if (i == null || i.getSupplicantState() != android.net.wifi.SupplicantState.COMPLETED) return "";
            String n = i.getSSID();
            if (n == null || n.contains("unknown ssid")) return "";
            return n.replace("\"", "");
        } catch (Throwable e) { return ""; }
    }
    private void showWifi() {
        int t = open("Wi-Fi", false, this::close);
        android.net.wifi.WifiManager w = wm();
        if (w == null) { note("Esta multimídia não tem Wi-Fi."); return; }
        LinearLayout g = group();
        final boolean on = w.isWifiEnabled();
        final Ui.IosSwitch sw = new Ui.IosSwitch(this, (int) (h * .06f), on, v -> {
            try { w.setWifiEnabled(v); } catch (Throwable e) { toast("O Android não deixou mudar o Wi-Fi"); }
            ui.postDelayed(() -> { if (t == panelToken) showWifi(); }, 1400);
        });
        View r = row(g, R.drawable.ic_wifi, 0xFF0A84FF, "Wi-Fi", on ? (currentSsid().isEmpty() ? "Ligado" : "Conectado a " + currentSsid()) : "Desligado", sw, null);
        r.setOnClickListener(x -> sw.toggle());
        if (!on) return;
        if (!locOk()) {
            section("Permissão");
            LinearLayout g2 = group();
            row(g2, R.drawable.ic_settings, 0xFFFF9F0A, "Permitir localização", "O Android exige isso para listar as redes", chev(), () -> {
                if (Build.VERSION.SDK_INT >= 23) requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 77);
            });
            return;
        }
        section("Redes disponíveis");
        wifiNets = group();
        fillWifi(t);
        scanLoop(t);
        section("Se não conectar");
        LinearLayout g3 = group();
        row(g3, R.drawable.ic_settings, 0xFF8E8E93, "Abrir ajustes do Android", "Tela padrão do sistema", chev(), this::openWifi);
    }
    private void scanLoop(int t) {
        if (t != panelToken) return;
        try { wm().startScan(); } catch (Throwable ignored) { }
        ui.postDelayed(() -> { if (t == panelToken && wifiNets != null) fillWifi(t); }, 2500);
        ui.postDelayed(() -> scanLoop(t), 8000);
    }
    private void fillWifi(int t) {
        if (t != panelToken || wifiNets == null) return;
        wifiNets.removeAllViews();
        android.net.wifi.WifiManager w = wm();
        List<android.net.wifi.ScanResult> rs = null;
        try { rs = w.getScanResults(); } catch (Throwable ignored) { }
        String cur = currentSsid();
        Map<String, android.net.wifi.ScanResult> best = new LinkedHashMap<>();
        if (rs != null) for (android.net.wifi.ScanResult x : rs) {
            if (x.SSID == null || x.SSID.isEmpty()) continue;
            android.net.wifi.ScanResult o = best.get(x.SSID);
            if (o == null || o.level < x.level) best.put(x.SSID, x);
        }
        Map<String, Integer> saved = new HashMap<>();
        try {
            List<android.net.wifi.WifiConfiguration> cf = w.getConfiguredNetworks();
            if (cf != null) for (android.net.wifi.WifiConfiguration c : cf) if (c.SSID != null) saved.put(c.SSID.replace("\"", ""), c.networkId);
        } catch (Throwable ignored) { }
        List<android.net.wifi.ScanResult> sorted = new ArrayList<>(best.values());
        final String fc = cur;
        Collections.sort(sorted, (a, b) -> {
            if (a.SSID.equals(fc) != b.SSID.equals(fc)) return a.SSID.equals(fc) ? -1 : 1;
            return b.level - a.level;
        });
        if (sorted.isEmpty()) {
            TextView e = text(h * .036f, 0x8CFFFFFF, 2);
            e.setText("Procurando redes…");
            e.setPadding(h / 30, h / 30, h / 30, h / 30);
            wifiNets.addView(e);
            return;
        }
        for (android.net.wifi.ScanResult x : sorted) {
            final String ssid = x.SSID, caps = x.capabilities == null ? "" : x.capabilities;
            final boolean secured = caps.contains("WPA") || caps.contains("WEP") || caps.contains("PSK") || caps.contains("SAE") || caps.contains("EAP");
            final boolean conn = ssid.equals(cur);
            final Integer sid = saved.get(ssid);
            int lv = android.net.wifi.WifiManager.calculateSignalLevel(x.level, 5);
            LinearLayout tr = new LinearLayout(this);
            tr.setGravity(Gravity.CENTER_VERTICAL);
            if (conn) {
                TextView ck = tick();
                ck.setPadding(0, 0, h / 50, 0);
                tr.addView(ck);
            }
            tr.addView(new Ui.Signal(this, (int) (h * .05f), lv, secured));
            String sub = conn ? "Conectado" : sid != null ? "Salva" : secured ? "Protegida" : "Aberta";
            row(wifiNets, R.drawable.ic_wifi, conn ? 0xFF34C759 : 0xFF3A3A3C, ssid, sub, tr, () -> tapWifi(ssid, caps, secured, conn, sid == null ? -1 : sid));
        }
    }
    private void tapWifi(String ssid, String caps, boolean secured, boolean conn, int savedId) {
        if (conn) { showWifiNet(ssid, savedId); return; }
        if (savedId >= 0) { connectWifi(ssid, caps, secured, null, savedId); return; }
        if (secured) showWifiPass(ssid, caps);
        else connectWifi(ssid, caps, false, null, -1);
    }
    private void showWifiNet(String ssid, int savedId) {
        open(ssid, false, this::showWifi);
        LinearLayout g = group();
        row(g, R.drawable.ic_wifi, 0xFF34C759, "Conectado", ssid, tick(), null);
        section("Opções");
        g = group();
        row(g, R.drawable.ic_wifi, 0xFF8E8E93, "Desconectar", "Mantém a rede salva", null, () -> {
            try { wm().disconnect(); } catch (Throwable ignored) { }
            ui.postDelayed(this::showWifi, 700);
        });
        row(g, R.drawable.ic_wifi, 0xFFFF453A, "Esquecer esta rede", "Apaga a senha salva", null, () -> {
            try { if (savedId >= 0) wm().removeNetwork(savedId); wm().saveConfiguration(); } catch (Throwable ignored) { }
            ui.postDelayed(this::showWifi, 700);
        });
    }
    private void showWifiPass(String ssid, String caps) {
        open("Senha", false, this::showWifi);
        LinearLayout g = group();
        TextView n = text(h * .046f, Color.WHITE, 1);
        n.setTypeface(Typeface.DEFAULT_BOLD);
        n.setText(ssid);
        n.setPadding(h / 30, h / 40, h / 30, h / 90);
        g.addView(n);
        TextView hint = text(h * .03f, 0x8CFFFFFF, 1);
        hint.setText(caps.contains("WEP") ? "Rede protegida (WEP)" : "Rede protegida");
        hint.setPadding(h / 30, 0, h / 30, h / 60);
        g.addView(hint);
        View div = new View(this);
        div.setBackgroundColor(0x1FFFFFFF);
        g.addView(div, new LinearLayout.LayoutParams(-1, 1));
        final EditText pw = new EditText(this);
        pw.setHint("Senha da rede");
        pw.setHintTextColor(0x66FFFFFF);
        pw.setTextColor(Color.WHITE);
        pw.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, h * .046f);
        pw.setSingleLine();
        pw.setBackgroundColor(Color.TRANSPARENT);
        pw.setPadding(h / 30, h / 40, h / 30, h / 40);
        pw.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pw.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        g.addView(pw, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout g2 = group();
        final Ui.IosSwitch sw = new Ui.IosSwitch(this, (int) (h * .06f), false, v -> {
            int sel = pw.getSelectionStart();
            pw.setInputType(InputType.TYPE_CLASS_TEXT | (v ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD));
            pw.setSelection(Math.max(0, sel));
        });
        View r = row(g2, 0, 0, "Mostrar senha", null, sw, null);
        r.setOnClickListener(x -> sw.toggle());
        final Runnable go = () -> {
            String p = pw.getText().toString();
            boolean wep = caps.contains("WEP");
            if (p.length() < (wep ? 5 : 8)) { toast(wep ? "A senha WEP tem pelo menos 5 caracteres" : "A senha precisa ter pelo menos 8 caracteres"); return; }
            hideKeyboardFrom(pw);
            connectWifi(ssid, caps, true, p, -1);
        };
        pw.setOnEditorActionListener((tv, id, e) -> { go.run(); return true; });
        TextView btn = pill("Conectar", 0xFF0A84FF, Color.WHITE);
        btn.setGravity(Gravity.CENTER);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setOnClickListener(x -> go.run());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
        bp.topMargin = h / 40;
        list.addView(btn, bp);
        pw.requestFocus();
        ui.postDelayed(() -> ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(pw, 0), 300);
    }
    private void hideKeyboardFrom(View v) {
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(v.getWindowToken(), 0);
    }
    private void connectWifi(String ssid, String caps, boolean secured, String pass, int savedId) {
        final int t = open("Wi-Fi", false, this::showWifi);
        TextView a = text(h * .05f, Color.WHITE, 2);
        a.setGravity(Gravity.CENTER);
        a.setText("Conectando a " + ssid + "…");
        a.setPadding(0, h / 5, 0, h / 30);
        list.addView(a, new LinearLayout.LayoutParams(-1, -2));
        ProgressBar pb = new ProgressBar(this);
        list.addView(pb, new LinearLayout.LayoutParams(-1, (int) (h * .12f)));
        io.execute(() -> {
            String msg;
            try {
                android.net.wifi.WifiManager w = wm();
                int id = savedId;
                if (id < 0 || pass != null) {
                    android.net.wifi.WifiConfiguration c = new android.net.wifi.WifiConfiguration();
                    c.SSID = "\"" + ssid + "\"";
                    if (!secured) c.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.NONE);
                    else if (caps.contains("WEP")) {
                        c.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.NONE);
                        c.wepKeys[0] = "\"" + pass + "\"";
                        c.wepTxKeyIndex = 0;
                    } else c.preSharedKey = "\"" + pass + "\"";
                    if (savedId >= 0) w.removeNetwork(savedId);
                    id = w.addNetwork(c);
                }
                if (id < 0) msg = "O Android não deixou salvar essa rede. Tente em \"Abrir ajustes do Android\".";
                else {
                    w.disconnect();
                    w.enableNetwork(id, true);
                    w.reconnect();
                    msg = null;
                    for (int k = 0; k < 22; k++) {
                        Thread.sleep(1000);
                        if (ssid.equals(currentSsid())) { msg = "ok"; break; }
                    }
                    if (msg == null) {
                        msg = secured ? "Não consegui conectar. Confira a senha." : "Não consegui conectar a essa rede.";
                        if (pass != null) w.removeNetwork(id);
                    } else { w.saveConfiguration(); msg = "Conectado a " + ssid; }
                }
            } catch (Throwable e) { msg = "Erro ao conectar: " + e.getClass().getSimpleName(); }
            final String m = msg;
            ui.post(() -> { toast(m); if (t == panelToken) showWifi(); });
        });
    }

    // ------------------------------------------------------------------ modo noturno
    private long wkBase, askedAt, offAt;
    private boolean wkRx;
    /** Quando o carro liga (saiu do standby), pede à Sandero Launcher para fazer a animação de abertura antes de voltar pra cá. */
    private void wakeCheck() {
        long now = SystemClock.elapsedRealtime(), up = SystemClock.uptimeMillis();
        if (wkBase != 0 && ((now - up) - wkBase) >= 45000L) askLauncher("standby");
        wkBase = now - up;
    }
    private void askLauncher(String why) {
        long now = SystemClock.elapsedRealtime();
        if (askedAt != 0 && now - askedAt < 30000L) return;
        if (!cfg().getBoolean("launcherWake", true)) return;
        try {
            getPackageManager().getPackageInfo("br.com.sandero.launcher", 0);
            askedAt = now;
            Intent i = new Intent("br.com.sandero.launcher.WAKE_SPLASH");
            i.setClassName("br.com.sandero.launcher", "br.com.sandero.launcher.MainActivity");
            i.putExtra("from", getPackageName());
            i.putExtra("why", why);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Throwable ignored) { }
    }
    private final android.content.BroadcastReceiver wakeRx = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, Intent i) {
            String a = i.getAction();
            long now = SystemClock.elapsedRealtime();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) offAt = now;
            else if (offAt != 0 && now - offAt >= 45000L) { offAt = 0; askLauncher("tela"); }
        }
    };
    private FrameLayout rootFl, night;
    private TextView nTitle, nArtist;
    private boolean nightOn;
    private void buildNight() {
        night = new FrameLayout(this);
        night.setBackgroundColor(0xFF000000);
        night.setClickable(true);
        night.setVisibility(View.GONE);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setGravity(Gravity.CENTER);
        c.setPadding(h / 5, 0, h / 5, 0);
        nTitle = text(h * .07f, 0xFFFFFFFF, 2);
        nTitle.setGravity(Gravity.CENTER);
        nTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        nArtist = text(h * .045f, 0xA6FFFFFF, 1);
        nArtist.setGravity(Gravity.CENTER);
        c.addView(nTitle, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(-1, -2);
        ap.topMargin = h / 60;
        c.addView(nArtist, ap);
        night.addView(c, new FrameLayout.LayoutParams(-1, -1));
        TextClock clk = new TextClock(this);
        clk.setFormat12Hour("HH:mm"); clk.setFormat24Hour("HH:mm");
        clk.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, h * .075f);
        clk.setTextColor(0xCCFFFFFF);
        clk.setTypeface(Typeface.create("sans-serif-thin", Typeface.NORMAL));
        clk.setIncludeFontPadding(false);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        cp.bottomMargin = (int) (h * .09f);
        night.addView(clk, cp);
        night.setOnClickListener(v -> leaveNight());
        rootFl.addView(night, new FrameLayout.LayoutParams(-1, -1));
    }
    private void enterNight() {
        close();
        if (night == null) buildNight();
        nightOn = true;
        nightSync(true);
        night.setAlpha(0f);
        night.setVisibility(View.VISIBLE);
        night.bringToFront();
        night.animate().alpha(1f).setDuration(600);
        motionCheck();
    }
    private void leaveNight() {
        if (!nightOn) return;
        nightOn = false;
        night.animate().alpha(0f).setDuration(350).withEndAction(() -> { if (!nightOn) night.setVisibility(View.GONE); });
    }
    private void nightSync(boolean force) {
        if (night == null) return;
        CharSequence t = hasTrack ? title.getText() : "Nada tocando", a = hasTrack ? artist.getText() : "";
        if (force || !t.toString().contentEquals(nTitle.getText())) nTitle.setText(t);
        if (force || !a.toString().contentEquals(nArtist.getText())) nArtist.setText(a);
    }

    // ------------------------------------------------------------------ capa em movimento
    private boolean motionOn;
    private android.animation.ValueAnimator motion;
    private void motionCheck() {
        boolean want = cfg().getBoolean("animCover", true) && playing && hasTrack && visible && !nightOn
            && panel.getVisibility() != View.VISIBLE && player.getVisibility() == View.VISIBLE;
        if (want && !motionOn) {
            motionOn = true;
            motion = android.animation.ValueAnimator.ofFloat(0f, 1f);
            motion.setDuration(9000);
            motion.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            motion.setRepeatMode(android.animation.ValueAnimator.REVERSE);
            motion.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
            motion.addUpdateListener(an -> {
                float f = (Float) an.getAnimatedValue();
                float sc = 1.12f + .09f * f;
                for (ImageView v : new ImageView[]{bg, bgNext}) {
                    v.setScaleX(sc); v.setScaleY(sc);
                    v.setTranslationX((f - .5f) * dp(30));
                    v.setTranslationY((.5f - f) * dp(16));
                }
                cover.setScaleX(1f + .03f * f); cover.setScaleY(1f + .03f * f);
                cover.setTranslationY(-f * dp(5));
            });
            motion.start();
        } else if (!want && motionOn) {
            motionOn = false;
            if (motion != null) motion.cancel();
            for (ImageView v : new ImageView[]{bg, bgNext}) { v.setScaleX(1f); v.setScaleY(1f); v.setTranslationX(0); v.setTranslationY(0); }
            cover.setScaleX(1f); cover.setScaleY(1f); cover.setTranslationY(0);
        }
    }

    // ------------------------------------------------------------------ próxima/anterior pelo Bluetooth
    private void btSkip(int key) {
        final android.media.session.MediaController c = bt;
        final long p0 = btPos, s0 = btStamp;
        final String k0 = btKey;
        if (key == KeyEvent.KEYCODE_MEDIA_NEXT) c.getTransportControls().skipToNext();
        else c.getTransportControls().skipToPrevious();
        ui.postDelayed(() -> {
            if (!btMode || bt != c || changedBt(k0, p0, s0)) return;
            try {
                c.dispatchMediaButtonEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
                c.dispatchMediaButtonEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
            } catch (Throwable ignored) { }
            ui.postDelayed(() -> {
                if (!btMode || bt != c || changedBt(k0, p0, s0)) return;
                mediaKey(key);
            }, 1500);
        }, 1500);
    }
    private boolean changedBt(String k0, long p0, long s0) {
        return !java.util.Objects.equals(k0, btKey) || btPos != p0 || btStamp != s0;
    }
    private void setMode(String m) {
        mode = m;
        cfg().edit().putString("mode", m).apply();
        transferAt = 0;
        if (m.equals("spotify")) { if (btMode) leaveBluetooth(); }
        else if (m.equals("bt")) { if (!btMode) waitingBt(); }
        showSettings();
        io.execute(this::refresh);
    }

    private void maybeSetup() {
        if (!sp.loggedIn() || getSharedPreferences("spotify", MODE_PRIVATE).getBoolean("setupDone", false)) return;
        if (inSetup && panel.getVisibility() == View.VISIBLE || panel.getVisibility() != View.VISIBLE) showSetup();
    }
    private void showSetup() {
        open("Vamos configurar", false, this::finishSetup);
        inSetup = true;
        note("É só uma vez. Toque em cada item, ative o Spotify Auto e volte pra cá.");
        boolean bl = listenerAllowed(), over = android.provider.Settings.canDrawOverlays(this);
        item((bl ? "✓  " : "1.  ") + "Música do Bluetooth", bl ? "Ativado" : "Acesso a notificações", () -> {
            try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); }
            catch (Exception e) { toast("Sua multimídia não abre essa tela de ajustes"); }
        });
        item((over ? "✓  " : "2.  ") + "Voltar sozinho do Spotify", over ? "Ativado" : "Sobrepor a outros apps", () -> {
            try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); }
            catch (Exception e) { toast("Sua multimídia não abre essa tela de ajustes"); }
        });
        item(bl && over ? "Tudo pronto, começar" : "Fazer depois", null, this::finishSetup);
    }
    private void finishSetup() {
        getSharedPreferences("spotify", MODE_PRIVATE).edit().putBoolean("setupDone", true).apply();
        close();
    }

    private void showQueue() {
        if (btMode) { toast("A fila só aparece quando está tocando pelo Spotify"); return; }
        int t = open("A seguir", false, this::close);
        get(t, "/me/player/queue", r -> {
            if (r.code == 401 || r.code == 403) {
                note("O Spotify precisa de uma permissão nova pra mostrar a fila.");
                item("Entrar de novo", null, () -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, sp.loginUri())); }
                    catch (Exception e) { toast("Não achei um navegador"); }
                });
                return;
            }
            if (!r.ok()) { note("Não consegui carregar a fila (" + r.code + ")."); return; }
            JSONArray a = new JSONObject(r.body).optJSONArray("queue");
            if (a == null || a.length() == 0) { note("A fila está vazia. Toque uma música primeiro."); return; }
            List<String> uris = new ArrayList<>();
            String ctx = lastContext;
            for (int k = 0; k < a.length(); k++) {
                JSONObject s = a.optJSONObject(k);
                if (s == null || !s.has("uri")) continue;
                int idx = uris.size();
                String u = s.getString("uri");
                uris.add(u);
                item(s.optString("name"), artists(s), art(s), () -> {
                    if (ctx != null && (ctx.contains(":playlist:") || ctx.contains(":album:"))) playContext(ctx, u);
                    else playUris(uris, idx);
                });
            }
        });
    }
    private View card(String name, String image, Runnable r) {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable d = new GradientDrawable();
        d.setColor(0x1FFFFFFF); d.setCornerRadius(h * .03f);
        v.setBackground(d);
        v.setClipToOutline(true);
        int side = (int) (h * .17f);
        ImageView pic = new ImageView(this);
        if (image == null) {
            pic.setImageResource(R.drawable.ic_heart);
            int pad = side / 4;
            pic.setPadding(pad, pad, pad, pad);
            pic.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF4A19F0, 0xFF8FB8AE}));
        } else {
            pic.setScaleType(ImageView.ScaleType.CENTER_CROP);
            pic.setBackgroundColor(0x1FFFFFFF);
            if (!image.isEmpty()) thumb(pic, image, panelToken);
        }
        v.addView(pic, new LinearLayout.LayoutParams(side, side));
        TextView t = text(h * .036f, Color.WHITE, 2);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setText(name);
        t.setPadding(h / 45, 0, h / 60, 0);
        v.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        v.setOnClickListener(x -> r.run());
        return v;
    }

    private void showLiked() {
        int t = open("Músicas curtidas", false, this::showLibrary);
        liked(t, 0, new ArrayList<>());
    }
    private void liked(int token, int offset, List<String> uris) {
        get(token, "/me/tracks?limit=50&offset=" + offset, r -> {
            if (!r.ok()) { note("Não consegui carregar as curtidas (" + r.code + ")."); return; }
            JSONObject j = new JSONObject(r.body);
            JSONArray a = j.getJSONArray("items");
            for (int k = 0; k < a.length(); k++) {
                JSONObject row = a.optJSONObject(k);
                JSONObject s = row == null ? null : row.optJSONObject("track");
                if (s == null && row != null) s = row.optJSONObject("item");
                if (s == null) continue;
                int idx = uris.size();
                uris.add(s.getString("uri"));
                item(s.optString("name"), artists(s), art(s), () -> playUris(uris, idx));
            }
            if (!j.isNull("next")) {
                View[] more = new View[1];
                more[0] = item("Carregar mais", null, () -> { list.removeView(more[0]); liked(token, offset + 50, uris); });
            }
        });
    }

    private void showPlaylist(String id, String name, String context) {
        int t = open(name, false, this::showLibrary);
        item("▶  Tocar playlist", null, () -> playContext(context, null));
        tracks(t, id, context, 0);
    }
    private void tracks(int token, String id, String context, int offset) {
        get(token, "/playlists/" + id + "/items?limit=50&offset=" + offset, r -> {
            if (r.code == 403 || r.code == 404) { note("O Spotify não mostra as músicas dessa playlist, mas dá pra tocar ela no botão acima."); return; }
            if (!r.ok()) { note("Não consegui carregar as músicas (" + r.code + ")."); return; }
            JSONObject j = new JSONObject(r.body);
            JSONArray a = j.getJSONArray("items");
            for (int k = 0; k < a.length(); k++) {
                JSONObject row = a.optJSONObject(k);
                JSONObject s = row == null ? null : row.optJSONObject("item");
                if (s == null && row != null) s = row.optJSONObject("track");
                if (s == null || !s.has("uri")) continue;
                String u = s.getString("uri");
                item(s.optString("name"), artists(s), art(s), () -> playContext(context, u));
            }
            if (!j.isNull("next")) {
                View[] more = new View[1];
                more[0] = item("Carregar mais", null, () -> { list.removeView(more[0]); tracks(token, id, context, offset + 50); });
            }
        });
    }

    private void showSearch() {
        open("Buscar", true, this::close);
        query.setText("");
    }
    private void search() {
        ui.removeCallbacks(live);
        String q = query.getText().toString().trim();
        if (q.isEmpty()) return;
        hideKeyboard();
        runSearch(q);
    }
    private void runSearch(String q) {
        int t = ++panelToken;
        get(t, "/search?type=track&limit=10&q=" + Uri.encode(q), r -> {
            list.removeAllViews();
            if (!r.ok()) { note("A busca falhou (" + r.code + ")."); return; }
            JSONArray a = new JSONObject(r.body).getJSONObject("tracks").getJSONArray("items");
            if (a.length() == 0) note("Nada encontrado.");
            for (int k = 0; k < a.length(); k++) {
                JSONObject s = a.optJSONObject(k);
                if (s == null) continue;
                String u = s.getString("uri"), songName = s.optString("name");
                JSONArray as = s.optJSONArray("artists");
                JSONObject a0 = as == null ? null : as.optJSONObject(0);
                String mainArtist = a0 == null ? "" : a0.optString("name");
                item(songName, artists(s), art(s), () -> {
                    playUris(Collections.singletonList(u), 0);
                    int seq = radioSeq;
                    radio.execute(() -> buildRadio(seq, u, songName, mainArtist, false));
                });
            }
        });
    }
    // O Spotify não continua sozinho depois de uma faixa avulsa iniciada pela API,
    // então a sequência de parecidas é montada aqui (rádio do artista no Deezer).
    private void buildRadio(int seq, String seed, String songName, String mainArtist, boolean announce) {
        try {
            LinkedHashSet<String> uris = new LinkedHashSet<>();
            uris.add(seed);
            try {
                JSONArray found = getJson("https://api.deezer.com/search/artist?limit=1&q=" + Uri.encode(mainArtist)).optJSONArray("data");
                if (found != null && found.length() > 0) {
                    JSONArray mix = getJson("https://api.deezer.com/artist/" + found.getJSONObject(0).getLong("id") + "/radio").optJSONArray("data");
                    List<JSONObject> songs = new ArrayList<>();
                    for (int k = 0; mix != null && k < mix.length(); k++) songs.add(mix.getJSONObject(k));
                    Collections.shuffle(songs);
                    for (JSONObject d : songs) {
                        if (seq != radioSeq || uris.size() >= 16) break;
                        String t = d.optString("title");
                        JSONObject da = d.optJSONObject("artist");
                        if (t.isEmpty() || da == null || t.equalsIgnoreCase(songName)) continue;
                        Spotify.Res r = sp.api("GET", "/search?type=track&limit=1&q=" + Uri.encode(t + " " + da.optString("name")), null);
                        if (r.code == 429) break;
                        if (!r.ok()) continue;
                        JSONArray hit = new JSONObject(r.body).getJSONObject("tracks").getJSONArray("items");
                        if (hit.length() > 0) uris.add(hit.getJSONObject(0).getString("uri"));
                    }
                }
            } catch (Exception deezerFailed) { }
            if (uris.size() < 4 && !mainArtist.isEmpty() && seq == radioSeq) {
                Spotify.Res r = sp.api("GET", "/search?type=track&limit=10&q=" + Uri.encode("artist:\"" + mainArtist + "\""), null);
                if (r.ok()) {
                    JSONArray hit = new JSONObject(r.body).getJSONObject("tracks").getJSONArray("items");
                    for (int k = 0; k < hit.length(); k++)
                        if (!hit.getJSONObject(k).optString("name").equalsIgnoreCase(songName)) uris.add(hit.getJSONObject(k).getString("uri"));
                }
            }
            if (uris.size() < 2 || seq != radioSeq || btMode) { if (announce && seq == radioSeq) toast("Não achei músicas parecidas"); return; }
            cmd.execute(() -> {
                try {
                    if (seq != radioSeq || btMode) return;
                    Spotify.Res now = sp.api("GET", "/me/player", null);
                    if (now.code != 200) return;
                    JSONObject j = new JSONObject(now.body);
                    JSONObject it = j.optJSONObject("item");
                    if (it == null) return;
                    String cur = it.optString("uri");
                    JSONObject from = it.optJSONObject("linked_from");
                    boolean same = cur.equals(seed) || (from != null && seed.equals(from.optString("uri")))
                        || it.optString("name").equalsIgnoreCase(songName);
                    if (!same || seq != radioSeq) return;
                    boolean isPlaying = j.optBoolean("is_playing");
                    long pos = j.optLong("progress_ms"), dur = it.optLong("duration_ms");
                    boolean ended = !isPlaying && (pos < 1500 || dur - pos < 3000);
                    if (!isPlaying && !ended && !announce) {
                        // pausada pelo usuário no meio: enfileira sem dar play
                        int n = 0;
                        for (String u : uris) if (n++ > 0) sp.api("POST", "/me/player/queue?uri=" + Uri.encode(u), null);
                        return;
                    }
                    JSONArray list = new JSONArray();
                    int skip = ended ? 1 : 0, n = 0;
                    for (String u : uris) if (n++ >= skip) list.put(u);
                    JSONObject body = new JSONObject().put("uris", list);
                    if (!ended) body.put("position_ms", pos);
                    withDevice("PUT", "/me/player/play", body.toString());
                    if (announce) toast("Rádio de " + mainArtist + " tocando");
                    ui.post(this::refreshSoon);
                } catch (Exception ignored) { }
            });
        } catch (Exception ignored) { }
    }
    private static JSONObject getJson(String url) throws Exception {
        URLConnection c = new URL(url).openConnection();
        c.setConnectTimeout(6000); c.setReadTimeout(6000);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return new JSONObject(out.toString("UTF-8"));
    }

    private void startRadio() {
        String u = uri, n = curName, a = curArtist;
        if (btMode) { toast("A rádio só funciona com música do Spotify"); return; }
        if (u == null || a == null || a.isEmpty()) { toast("Toque uma música primeiro"); return; }
        int seq = ++radioSeq;
        toast("Montando a rádio de " + a + "…");
        radio.execute(() -> buildRadio(seq, u, n, a, true));
    }
    private void openWifi() {
        try { startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)); }
        catch (Exception e) {
            try { startActivity(new Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)); }
            catch (Exception e2) { toast("Sua multimídia não abre os ajustes de Wi-Fi por aqui"); }
        }
    }

    private android.content.SharedPreferences cfg() { return getSharedPreferences("spotify", MODE_PRIVATE); }
    private void setLocal(String id) {
        if (id == null || id.equals(localDevice)) return;
        localDevice = id;
        cfg().edit().putString("local", id).apply();
    }
    private void waitingBt() {
        hasTrack = false;
        message(listenerAllowed() ? "Aguardando música do Bluetooth…" : "Ative a música do Bluetooth em Ajustes", null, null);
    }
    private void mark(boolean play) {
        long now = System.currentTimeMillis();
        android.content.SharedPreferences c = cfg();
        if (play && now - lastMark < 20000 && !c.getBoolean("userPaused", false)) return;
        lastMark = now;
        c.edit().putBoolean("userPaused", !play).putLong("lastPlayAt", now)
            .putString("lastSource", btMode ? "bt" : "spotify").apply();
    }
    private boolean online() {
        android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        android.net.NetworkInfo n = cm == null ? null : cm.getActiveNetworkInfo();
        return n != null && n.isConnected();
    }
    private void maybeAutoResume() {
        android.content.SharedPreferences c = cfg();
        long now = System.currentTimeMillis();
        if (!sp.loggedIn() || !c.getBoolean("autoResume", true) || c.getBoolean("userPaused", false)) return;
        long last = c.getLong("lastPlayAt", 0);
        if (last == 0 || now - last > 12L * 3600 * 1000 || Math.abs(now - c.getLong("resumeTried", 0)) < 3 * 60 * 1000) return;
        if (playing || (btMode && bt != null && isPlayingState(bt))) return;
        String src = c.getString("lastSource", "spotify");
        c.edit().putLong("resumeTried", now).apply();
        if (mode.equals("bt") || (!mode.equals("spotify") && src.equals("bt"))) {
            pendingBt = SystemClock.elapsedRealtime() + 90000;
            return;
        }
        cmd.execute(() -> {
            try {
                for (int k = 0; k < 25 && !online(); k++) Thread.sleep(2000);
                if (!online()) return;
                Spotify.Res r = sp.api("GET", "/me/player", null);
                if (r.code == 200 && new JSONObject(r.body).optBoolean("is_playing")) return;
                ui.post(() -> { playing = true; holdPlay = SystemClock.elapsedRealtime() + 8000; paint(); });
                playAnywhere(null);
                ui.post(this::refreshSoon);
            } catch (Exception ignored) { }
        });
    }

    private void voice() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR");
        try { startActivityForResult(i, VOICE); }
        catch (Exception e) { toast("Essa multimídia não tem busca por voz instalada (app do Google)"); }
    }
    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req != VOICE || res != RESULT_OK || data == null) return;
        ArrayList<String> said = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (said == null || said.isEmpty()) return;
        query.setText(said.get(0));
        search();
    }

    private void showAdd() {
        String song = uri;
        if (song == null) return;
        int t = open("Adicionar à playlist", false, this::close);
        item("+  Nova playlist", null, () -> newPlaylist(song));
        targets(t, 0, song);
    }
    private void targets(int token, int offset, String song) {
        get(token, "/me/playlists?limit=50&offset=" + offset, r -> {
            if (!r.ok()) { note("Não consegui carregar as playlists (" + r.code + ")."); return; }
            JSONObject j = new JSONObject(r.body);
            JSONArray a = j.getJSONArray("items");
            for (int k = 0; k < a.length(); k++) {
                JSONObject p = a.optJSONObject(k);
                if (p == null) continue;
                JSONObject o = p.optJSONObject("owner");
                if (!p.optBoolean("collaborative") && (o == null || !o.optString("id").equals(me))) continue;
                String id = p.getString("id"), name = p.optString("name");
                item(name, null, art(p), () -> { close(); io.execute(() -> addTo(id, name, song)); });
            }
            if (!j.isNull("next")) targets(token, offset + 50, song);
        });
    }
    private void addTo(String id, String name, String song) {
        try {
            Spotify.Res r = sp.api("POST", "/playlists/" + id + "/items",
                new JSONObject().put("uris", new JSONArray().put(song)).toString());
            toast(r.ok() ? "Adicionada em " + name : "Não consegui adicionar (" + r.code + ")");
        } catch (Exception e) { toast("Sem conexão"); }
    }
    private void newPlaylist(String song) {
        EditText e = new EditText(this);
        e.setSingleLine();
        e.setHint("Nome da playlist");
        e.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Nova playlist").setView(e)
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Criar e adicionar", (d, w) -> {
                String name = e.getText().toString().trim();
                if (name.isEmpty()) { toast("Digite um nome"); return; }
                close();
                io.execute(() -> {
                    try {
                        Spotify.Res r = sp.api("POST", "/me/playlists",
                            new JSONObject().put("name", name).put("public", false).toString());
                        if (!r.ok()) { toast("Não consegui criar (" + r.code + ")"); return; }
                        addTo(new JSONObject(r.body).getString("id"), name, song);
                    } catch (Exception x) { toast("Sem conexão"); }
                });
            }).show();
    }
}
