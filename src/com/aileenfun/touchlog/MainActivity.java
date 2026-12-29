package com.aileenfun.touchlog;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.TextView;
import java.util.ArrayDeque;

/** Logs every pointer and key event it receives (logcat tag TPRAW). No network, no permissions. */
public class MainActivity extends Activity {
    private TextView view;
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private boolean capture;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        view = new TextView(this);
        view.setTextSize(11);
        view.setTextColor(Color.WHITE);
        view.setBackgroundColor(Color.BLACK);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setOnCapturedPointerListener((v, e) -> { log("CAPT", e); return true; });
        setContentView(view);
        view.requestFocus();
        apply(getIntent());
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); apply(i); }

    private void apply(Intent i) {
        capture = i.getBooleanExtra("capture", false);
        add("== TouchLog ready, capture=" + capture + " ==");
        if (capture) view.postDelayed(() -> view.requestPointerCapture(), 500);
        else view.releasePointerCapture();
    }

    @Override public void onPointerCaptureChanged(boolean has) { add("pointerCapture=" + has); }
    @Override public boolean dispatchTouchEvent(MotionEvent e) { log("TOUCH", e); return true; }
    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { log("GENERIC", e); return true; }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        add("KEY " + e);
        return e.getKeyCode() == KeyEvent.KEYCODE_BACK || super.dispatchKeyEvent(e);
    }

    private void log(String kind, MotionEvent e) {
        StringBuilder s = new StringBuilder(kind).append(' ')
            .append(MotionEvent.actionToString(e.getAction()))
            .append(" t=").append(e.getEventTime())
            .append(" dt=").append(e.getEventTime() - e.getDownTime())
            .append(" dev=").append(e.getDeviceId())
            .append(" src=0x").append(Integer.toHexString(e.getSource()))
            .append(" btn=").append(e.getButtonState())
            .append(" abtn=").append(e.getActionButton())
            .append(" flags=0x").append(Integer.toHexString(e.getFlags()))
            .append(" cls=").append(android.os.Build.VERSION.SDK_INT >= 29 ? e.getClassification() : -1)
            .append(" hist=").append(e.getHistorySize())
            .append(" n=").append(e.getPointerCount());
        for (int i = 0; i < e.getPointerCount(); i++) {
            s.append(" [id").append(e.getPointerId(i)).append(" tool").append(e.getToolType(i))
                .append(String.format(java.util.Locale.US, " %.1f,%.1f p%.2f rel%.1f,%.1f v%.2f h%.2f]",
                    e.getX(i), e.getY(i), e.getPressure(i),
                    e.getAxisValue(MotionEvent.AXIS_RELATIVE_X, i), e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y, i),
                    e.getAxisValue(MotionEvent.AXIS_VSCROLL, i), e.getAxisValue(MotionEvent.AXIS_HSCROLL, i)));
        }
        add(s.toString());
    }

    private void add(String s) {
        Log.i("TPRAW", s);
        lines.addLast(s);
        while (lines.size() > 45) lines.removeFirst();
        view.setText(String.join("\n", lines));
    }
}
