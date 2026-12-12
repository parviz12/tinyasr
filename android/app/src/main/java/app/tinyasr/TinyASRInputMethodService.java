package app.tinyasr;

import android.content.Intent;
import android.graphics.Color;
import android.inputmethodservice.InputMethodService;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Voice-first IME. Recognition is performed by the existing offline TinyASR WebAssembly app. */
public class TinyASRInputMethodService extends InputMethodService {
    private static volatile String pendingText;

    public static void setPendingText(String text) {
        if (text != null && !text.trim().isEmpty()) pendingText = text;
    }

    @Override public View onCreateInputView() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));
        row.setBackgroundColor(Color.rgb(242, 244, 248));

        TextView title = new TextView(this);
        title.setText("TinyASR");
        title.setTextColor(Color.rgb(35, 45, 65));
        title.setTextSize(15);
        title.setGravity(Gravity.CENTER);
        row.addView(title, new LinearLayout.LayoutParams(0, dp(52), 1));

        Button dictate = new Button(this);
        dictate.setText("🎙  Dictate");
        dictate.setAllCaps(false);
        dictate.setOnClickListener(v -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra("ime_mode", true);
            startActivity(i);
        });
        row.addView(dictate, new LinearLayout.LayoutParams(0, dp(52), 2));

        Button next = new Button(this);
        next.setText("ABC");
        next.setAllCaps(false);
        next.setOnClickListener(v -> {
            try { switchToNextInputMethod(false); }
            catch (Exception ignored) { requestHideSelf(0); }
        });
        row.addView(next, new LinearLayout.LayoutParams(0, dp(52), 1));

        Button hide = new Button(this);
        hide.setText("⌄");
        hide.setContentDescription("Hide keyboard");
        hide.setOnClickListener(v -> requestHideSelf(0));
        row.addView(hide, new LinearLayout.LayoutParams(dp(48), dp(52)));
        return row;
    }

    @Override public void onStartInputView(android.view.inputmethod.EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        commitPending();
    }

    @Override public void onStartInput(android.view.inputmethod.EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        commitPending();
    }

    private void commitPending() {
        String text = pendingText;
        if (text == null || text.isEmpty()) return;
        pendingText = null;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) ic.commitText(text, 1);
        else pendingText = text;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
