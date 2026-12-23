package com.erick.spotifycarro;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/** Componentes visuais no estilo iOS. */
public class Ui {
    public interface OnToggle { void on(boolean value); }

    /** Interruptor igual ao do iOS, com animação. */
    public static class IosSwitch extends View {
        private boolean on;
        private float f;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final int hPx;
        private OnToggle listener;
        private ValueAnimator anim;

        public IosSwitch(Context c, int heightPx, boolean on, OnToggle l) {
            super(c);
            this.hPx = heightPx;
            this.on = on;
            this.f = on ? 1f : 0f;
            this.listener = l;
            setOnClickListener(v -> toggle());
        }

        public void toggle() { set(!on, true); }

        public void set(boolean v, boolean notify) {
            on = v;
            if (anim != null) anim.cancel();
            anim = ValueAnimator.ofFloat(f, v ? 1f : 0f);
            anim.setDuration(220);
            anim.addUpdateListener(a -> { f = (Float) a.getAnimatedValue(); invalidate(); });
            anim.start();
            if (notify && listener != null) listener.on(v);
        }

        @Override protected void onMeasure(int w, int hh) { setMeasuredDimension((int) (hPx * 1.62f), hPx); }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            int off = 0xFF3A3A3C, onC = 0xFF34C759;
            int a = (int) (((off >> 16) & 255) + (((onC >> 16) & 255) - ((off >> 16) & 255)) * f);
            int g = (int) (((off >> 8) & 255) + (((onC >> 8) & 255) - ((off >> 8) & 255)) * f);
            int b = (int) ((off & 255) + ((onC & 255) - (off & 255)) * f);
            p.setColor(0xFF000000 | (a << 16) | (g << 8) | b);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, h / 2f, h / 2f, p);
            float m = h * .07f, kr = h / 2f - m;
            float cx = h / 2f + f * (w - h);
            p.setColor(0x33000000);
            c.drawCircle(cx, h / 2f + h * .03f, kr, p);
            p.setColor(0xFFFFFFFF);
            c.drawCircle(cx, h / 2f, kr, p);
        }
    }

    /** Barras de sinal do Wi-Fi, com cadeado quando a rede é protegida. */
    public static class Signal extends View {
        private final int level;
        private final boolean lock;
        private final int hPx;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        public Signal(Context c, int heightPx, int level, boolean lock) {
            super(c);
            this.hPx = heightPx;
            this.level = level;
            this.lock = lock;
        }

        @Override protected void onMeasure(int w, int hh) { setMeasuredDimension((int) (hPx * (lock ? 2.3f : 1.2f)), hPx); }

        @Override protected void onDraw(Canvas c) {
            float h = getHeight(), w = getWidth();
            float bw = h * .17f, gap = h * .09f;
            float x0 = w - 4 * bw - 3 * gap;
            for (int i = 0; i < 4; i++) {
                float bh = h * (.35f + .2f * i);
                p.setColor(i <= level - 1 || (level >= 4) ? 0xFFFFFFFF : 0x40FFFFFF);
                r.set(x0 + i * (bw + gap), h - bh, x0 + i * (bw + gap) + bw, h);
                c.drawRoundRect(r, bw / 2, bw / 2, p);
            }
            if (lock) {
                float lw = h * .38f, lh = h * .3f, lx = x0 - h * .55f, ly = h * .5f;
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xB3FFFFFF);
                r.set(lx, ly, lx + lw, ly + lh);
                c.drawRoundRect(r, h * .05f, h * .05f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(h * .07f);
                r.set(lx + lw * .18f, ly - lh * .75f, lx + lw * .82f, ly + lh * .25f);
                c.drawArc(r, 180, 180, false, p);
                p.setStyle(Paint.Style.FILL);
            }
        }
    }
}
