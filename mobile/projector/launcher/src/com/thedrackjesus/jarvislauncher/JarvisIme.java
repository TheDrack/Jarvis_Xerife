package com.thedrackjesus.jarvislauncher;

import android.graphics.Color;
import android.inputmethodservice.InputMethodService;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Jarvis keyboard (IME). When the user selects it as the keyboard, it can
 * send text and key events to the focused editor of the current app via
 * InputConnection — legitimate input, no accessibility, no root.
 *
 * Honest limit: an IME only reaches the focused editable view. It cannot
 * click arbitrary points or drive apps that never open an editor. For
 * full remote clicking inside any app, the Bluetooth HID companion on
 * the phone is the real route (the projector sees a physical mouse and
 * keyboard). The IME covers typing, search fields and D-pad keys while
 * an editor is focused, including LAN commands from the Jarvis token.
 */
public class JarvisIme extends InputMethodService {
    private static volatile JarvisIme instance;
    private static volatile long lastKeyTs;
    private static volatile int lastKeyCode = -1;

    static boolean isActive() {
        return instance != null;
    }

    static boolean sendKey(int keyCode) {
        long nowMs = System.currentTimeMillis();
        if (keyCode == lastKeyCode && nowMs - lastKeyTs < 90L) return true;
        lastKeyCode = keyCode;
        lastKeyTs = nowMs;
        JarvisIme ime = instance;
        if (ime == null) return false;
        InputConnection ic = ime.getCurrentInputConnection();
        if (ic == null) return false;
        long now = System.currentTimeMillis();
        boolean down = ic.sendKeyEvent(new KeyEvent(now, now,
                KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD));
        boolean up = ic.sendKeyEvent(new KeyEvent(now, now,
                KeyEvent.ACTION_UP, keyCode, 0, 0, -1, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD));
        return down || up;
    }

    static boolean sendText(String text) {
        JarvisIme ime = instance;
        if (ime == null || text == null) return false;
        InputConnection ic = ime.getCurrentInputConnection();
        if (ic == null) return false;
        return ic.commitText(text, 1);
    }

    static int keyCodeFor(String name) {
        if (name == null) return -1;
        switch (name.toLowerCase()) {
            case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "ok": case "center": case "enter":
                return KeyEvent.KEYCODE_DPAD_CENTER;
            case "back": return KeyEvent.KEYCODE_BACK;
            case "home": return KeyEvent.KEYCODE_HOME;
            case "menu": return KeyEvent.KEYCODE_MENU;
            case "tab": return KeyEvent.KEYCODE_TAB;
            case "esc": case "escape": return KeyEvent.KEYCODE_ESCAPE;
            case "del": case "backspace": return KeyEvent.KEYCODE_DEL;
            case "space": return KeyEvent.KEYCODE_SPACE;
            case "play_pause": return KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            case "next": return KeyEvent.KEYCODE_MEDIA_NEXT;
            case "prev": return KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            case "vol_up": return KeyEvent.KEYCODE_VOLUME_UP;
            case "vol_down": return KeyEvent.KEYCODE_VOLUME_DOWN;
            case "mute": return KeyEvent.KEYCODE_VOLUME_MUTE;
            default: return -1;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    @Override
    public View onCreateInputView() {
        instance = this;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(7, 13, 26));
        root.setPadding(16, 10, 16, 10);

        TextView title = new TextView(this);
        title.setText("Teclado Jarvis — setas, OK e mídia para o app em foco. "
                + "Texto completo chega pelo comando LAN ou pelo HID Bluetooth.");
        title.setTextColor(Color.rgb(160, 185, 215));
        title.setTextSize(13);
        root.addView(title);

        String[][] rows = {
                {"←", "left"}, {"↑", "up"}, {"↓", "down"}, {"→", "right"},
                {"OK", "ok"}, {"Voltar", "back"}, {"Home", "home"},
                {"Menu", "menu"}, {"Tab", "tab"}, {"Esc", "esc"},
                {"Apagar", "del"}, {"Espaço", "space"},
                {"Play/Pause", "play_pause"}, {"Anterior", "prev"},
                {"Próxima", "next"}, {"Vol−", "vol_down"}, {"Vol+", "vol_up"},
        };
        LinearLayout row = null;
        for (int i = 0; i < rows.length; i++) {
            if (i % 6 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                root.addView(row);
            }
            final String key = rows[i][1];
            Button b = new Button(this);
            b.setText(rows[i][0]);
            b.setTextSize(14);
            b.setTextColor(Color.WHITE);
            b.setFocusable(true);
            b.setBackgroundColor(Color.rgb(18, 34, 60));
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if ("space".equals(key)) {
                        sendText(" ");
                    } else {
                        sendKey(keyCodeFor(key));
                    }
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(4, 4, 4, 4);
            row.addView(b, lp);
        }
        return root;
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        instance = this;
    }
}
