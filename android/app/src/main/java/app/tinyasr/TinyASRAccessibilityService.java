package app.tinyasr;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;

/**
 * Adds a small TinyASR action above the active keyboard without replacing Samsung Keyboard.
 * The user explicitly enables this service in Android Accessibility settings.
 */
public class TinyASRAccessibilityService extends AccessibilityService {
    private static volatile String pendingText;
    private static volatile TinyASRAccessibilityService instance;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private TextView bubble;
    private boolean bubbleAttached;

    public static void setPendingText(String text) {
        if (text != null && !text.trim().isEmpty()) pendingText = text;
    }

    public static void deliverText(String text) {
        setPendingText(text);
        TinyASRAccessibilityService service = instance;
        if (service != null) service.mainHandler.post(service::pastePendingText);
    }

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        createBubble();
    }

    private void createBubble() {
        if (bubbleAttached || windowManager == null) return;
        bubble = new TextView(this);
        bubble.setText("T");
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(11);
        bubble.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        bubble.setGravity(Gravity.CENTER);
        bubble.setContentDescription("TinyASR voice typing");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(38, 91, 170));
        bg.setShape(GradientDrawable.OVAL);
        bg.setStroke(dp(1), Color.WHITE);
        bubble.setBackground(bg);
        bubble.setElevation(dp(8));
        bubble.setOnClickListener(v -> {
            Intent intent = new Intent(this, TinyASRRecordingService.class)
                    .setAction("app.tinyasr.TOGGLE");
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
            else startService(intent);
        });

        int type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                dp(24), dp(24), type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.LEFT;
        lp.x = dp(24);
        // Fixed position: immediately to the right of the Google voice-typing control area.
        lp.y = dp(72);
        try {
            windowManager.addView(bubble, lp);
            bubbleAttached = true;
        } catch (Exception ignored) { }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        if (pendingText != null) pastePendingText();
    }

    private void pastePendingText() {
        String text = pendingText;
        if (text == null || text.isEmpty()) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null || !target.isEditable()) {
            root.recycle();
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("TinyASR", text));
        boolean pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        if (pasted && text.equals(pendingText)) pendingText = null;
        target.recycle();
        root.recycle();
    }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        if (bubbleAttached && windowManager != null && bubble != null) {
            try { windowManager.removeView(bubble); } catch (Exception ignored) { }
        }
        bubbleAttached = false;
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
