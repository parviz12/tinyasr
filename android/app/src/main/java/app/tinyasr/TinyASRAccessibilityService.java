package app.tinyasr;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

/** Draggable TinyASR button that leaves the selected system keyboard unchanged. */
public class TinyASRAccessibilityService extends AccessibilityService {
    private static volatile String pendingText;
    private static volatile TinyASRAccessibilityService instance;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private TextView bubble;
    private WindowManager.LayoutParams bubbleParams;
    private boolean bubbleAttached;
    private int touchSlop;
    private float downRawX, downRawY;
    private int downWindowX, downWindowY;
    private boolean dragging;
    private int liveAnchorStart = -1;
    private int liveAnchorEnd = -1;
    private String lastLiveText = "";

    public static void setPendingText(String text) {
        if (text != null && !text.trim().isEmpty()) pendingText = text;
    }

    public static void beginLiveDictation() {
        TinyASRAccessibilityService service = instance;
        if (service != null) service.mainHandler.post(service::captureLiveAnchor);
    }

    public static void updateLiveDictation(String text) {
        TinyASRAccessibilityService service = instance;
        if (service != null && text != null) service.mainHandler.post(() -> service.writeLiveText(text));
    }

    public static void endLiveDictation(String finalText) {
        TinyASRAccessibilityService service = instance;
        if (service != null) service.mainHandler.post(() -> {
            String text = finalText == null ? "" : finalText.trim();
            if (!text.isEmpty()) {
                // If any live text was already inserted, never paste the whole final
                // transcript again: that would duplicate the partial text. Try to
                // replace the live range; if the editor refuses selection, leave the
                // already inserted text untouched rather than corrupting the field.
                if (!service.lastLiveText.isEmpty()) {
                    service.writeLiveText(text);
                } else {
                    setPendingText(text);
                    service.pastePendingText();
                }
            }
            service.liveAnchorStart = -1;
            service.liveAnchorEnd = -1;
            service.lastLiveText = "";
        });
    }

    public static void deliverText(String text) {
        setPendingText(text);
        TinyASRAccessibilityService service = instance;
        if (service != null) service.mainHandler.post(service::pastePendingText);
    }

    public static void setBubbleStatus(String label, int color) {
        TinyASRAccessibilityService service = instance;
        if (service != null) service.mainHandler.post(() -> {
            if (service.bubble == null) return;
            service.bubble.setText(label);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(color);
            bg.setShape(GradientDrawable.OVAL);
            bg.setStroke(service.dp(1), Color.WHITE);
            service.bubble.setBackground(bg);
        });
    }

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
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
        bubble.setContentDescription("TinyASR voice typing. Drag to move; tap to start or stop.");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.rgb(38, 91, 170));
        bg.setShape(GradientDrawable.OVAL);
        bg.setStroke(dp(1), Color.WHITE);
        bubble.setBackground(bg);
        bubble.setElevation(dp(8));

        bubbleParams = new WindowManager.LayoutParams(
                dp(24), dp(24), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        bubbleParams.gravity = Gravity.BOTTOM | Gravity.LEFT;
        bubbleParams.x = getSharedPreferences("tinyasr", MODE_PRIVATE).getInt("bubble_x", dp(24));
        bubbleParams.y = getSharedPreferences("tinyasr", MODE_PRIVATE).getInt("bubble_y", dp(100));
        bubble.setOnTouchListener(this::handleBubbleTouch);
        try {
            windowManager.addView(bubble, bubbleParams);
            bubbleAttached = true;
        } catch (Exception e) {
            Toast.makeText(this, "TinyASR: نمایش دکمه ممکن نشد: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private boolean handleBubbleTouch(View view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                downWindowX = bubbleParams.x;
                downWindowY = bubbleParams.y;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && Math.hypot(dx, dy) > touchSlop) dragging = true;
                if (dragging) {
                    int maxX = Math.max(0, getResources().getDisplayMetrics().widthPixels - dp(24));
                    int maxY = Math.max(0, getResources().getDisplayMetrics().heightPixels - dp(24));
                    bubbleParams.x = Math.min(maxX, Math.max(0, downWindowX + Math.round(dx)));
                    bubbleParams.y = Math.min(maxY, Math.max(0, downWindowY - Math.round(dy)));
                    try { windowManager.updateViewLayout(bubble, bubbleParams); } catch (Exception ignored) { }
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    getSharedPreferences("tinyasr", MODE_PRIVATE).edit()
                            .putInt("bubble_x", bubbleParams.x)
                            .putInt("bubble_y", bubbleParams.y).apply();
                } else {
                    startOrStopDictation();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                return true;
            default:
                return true;
        }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && pendingText != null) pastePendingText();
    }

    private void startOrStopDictation() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setBubbleStatus("!", Color.rgb(190, 90, 20));
            Toast.makeText(this, "ابتدا TinyASR را یک‌بار باز کن و اجازهٔ میکروفن را بده.", Toast.LENGTH_LONG).show();
            return;
        }
        setBubbleStatus("…", Color.rgb(190, 130, 20));
        try {
            Intent intent = new Intent(this, TinyASRRecordingService.class).setAction("app.tinyasr.TOGGLE");
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent);
            else startService(intent);
        } catch (RuntimeException e) {
            setBubbleStatus("!", Color.rgb(190, 70, 30));
            Toast.makeText(this, "شروع ضبط ممکن نشد: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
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

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void captureLiveAnchor() {
        liveAnchorStart = -1;
        liveAnchorEnd = -1;
        lastLiveText = "";
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target != null && target.isEditable()) {
            CharSequence value = target.getText();
            int length = value == null ? 0 : value.length();
            int start = target.getTextSelectionStart();
            int end = target.getTextSelectionEnd();
            if (start < 0 || end < 0) start = end = length;
            liveAnchorStart = Math.min(start, end);
            liveAnchorEnd = Math.max(start, end);
        }
        if (target != null) target.recycle();
        root.recycle();
    }

    private boolean writeLiveText(String text) {
        if (text == null || text.isEmpty()) return false;
        if (text.equals(lastLiveText)) return true;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null || !target.isEditable()) {
            if (target != null) target.recycle();
            root.recycle();
            return false;
        }

        // The overlay can start recording before Android exposes the focused editor.
        // Capture the cursor lazily on the first partial result as a second chance.
        if (liveAnchorStart < 0) {
            CharSequence value = target.getText();
            int length = value == null ? 0 : value.length();
            int start = target.getTextSelectionStart();
            int end = target.getTextSelectionEnd();
            if (start < 0 || end < 0) start = end = length;
            liveAnchorStart = Math.min(start, end);
            liveAnchorEnd = Math.max(start, end);
            lastLiveText = "";
        }

        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        boolean selected = true;

        // The first hypothesis is inserted at the current cursor. Requiring
        // ACTION_SET_SELECTION for an empty range prevents live dictation in
        // editors (including Samsung/Android fields) that reject collapsed-range
        // selection even though ACTION_PASTE is supported.
        if (!lastLiveText.isEmpty()) {
            android.os.Bundle selection = new android.os.Bundle();
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, liveAnchorStart);
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                    liveAnchorStart + lastLiveText.length());
            selected = target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
        }

        // If a previous hypothesis exists and its exact range cannot be selected,
        // do not append a second copy or corrupt the destination field.
        if (!selected) {
            target.recycle();
            root.recycle();
            return false;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("TinyASR", text));
        boolean pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
        if (pasted) lastLiveText = text;
        target.recycle();
        root.recycle();
        return pasted;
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
}
