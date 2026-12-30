package org.blooddash.car;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;

/**
 * Thin Android WindowManager host for the cross-app "Return to Dash" pill.
 * Visibility, permission and arming decisions live in Blood; this service only
 * attaches a compact Graphite-styled non-focusable overlay while DashActivity is
 * in the background and detaches it cleanly in onDestroy().
 */
public class OverlayService extends Service {
    private static final String TAG = "BloodDash";
    private static final String PREFS = "blood_dash_overlay_pill";
    private static final String PREF_X = "pill_x";
    private static final String PREF_Y = "pill_y";
    private static final String ACTION_SHOW = "org.blooddash.car.action.SHOW_RETURN_PILL";
    private static final int TYPE_APPLICATION_OVERLAY_COMPAT = 2038;

    private WindowManager windowManager;
    private SharedPreferences prefs;
    private PillView pillView;
    private WindowManager.LayoutParams layoutParams;
    private int screenW = 1024;
    private int screenH = 600;
    private float density = 1f;

    public static boolean hasOverlayPermission(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT < 23) return true;
        try {
            return Settings.canDrawOverlays(context);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void show(Context context) {
        if (context == null || !hasOverlayPermission(context)) return;
        try {
            Intent intent = new Intent(context, OverlayService.class);
            intent.setAction(ACTION_SHOW);
            context.startService(intent);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to start return pill service: " + t.getMessage());
        }
    }

    public static void hide(Context context) {
        if (context == null) return;
        try {
            context.stopService(new Intent(context, OverlayService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        density = getResources().getDisplayMetrics().density;
        refreshScreenSize();
    }

    private void refreshScreenSize() {
        if (windowManager == null) return;
        try {
            DisplayMetrics metrics = new DisplayMetrics();
            windowManager.getDefaultDisplay().getMetrics(metrics);
            screenW = metrics.widthPixels;
            screenH = metrics.heightPixels;
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!hasOverlayPermission(this)) {
            removePill();
            stopSelf();
            return START_NOT_STICKY;
        }
        showPill();
        return START_NOT_STICKY;
    }

    private void showPill() {
        if (windowManager == null) return;
        refreshScreenSize();
        if (pillView != null) {
            clampIntoBounds();
            return;
        }
        int w = Math.round(96f * density);
        int h = Math.round(44f * density);
        int type = Build.VERSION.SDK_INT >= 26
                ? TYPE_APPLICATION_OVERLAY_COMPAT
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                w,
                h,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        int margin = Math.round(12f * density);
        int defaultX = Math.max(0, screenW - w - margin);
        int defaultY = Math.round(screenH * 0.42f);
        lp.x = clamp(prefs.getInt(PREF_X, defaultX), 0, Math.max(0, screenW - w));
        lp.y = clamp(prefs.getInt(PREF_Y, defaultY), 0, Math.max(0, screenH - h));
        pillView = new PillView(this, lp, w, h);
        try {
            windowManager.addView(pillView, lp);
            layoutParams = lp;
        } catch (Throwable t) {
            Log.w(TAG, "Unable to attach return pill: " + t.getMessage());
            pillView = null;
            layoutParams = null;
        }
    }

    private void clampIntoBounds() {
        if (layoutParams == null || pillView == null || windowManager == null) return;
        int w = pillView.getWidth() > 0 ? pillView.getWidth() : layoutParams.width;
        int h = pillView.getHeight() > 0 ? pillView.getHeight() : layoutParams.height;
        layoutParams.x = clamp(layoutParams.x, 0, Math.max(0, screenW - w));
        layoutParams.y = clamp(layoutParams.y, 0, Math.max(0, screenH - h));
        try {
            windowManager.updateViewLayout(pillView, layoutParams);
        } catch (Throwable ignored) {
        }
    }

    private void removePill() {
        if (pillView != null && windowManager != null) {
            try {
                windowManager.removeView(pillView);
            } catch (Throwable ignored) {
            }
        }
        pillView = null;
        layoutParams = null;
    }

    @Override
    public void onDestroy() {
        removePill();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final class PillView extends View {
        private final float densityScaled;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path iconPath = new Path();
        private final RectF pillRect = new RectF();
        private final WindowManager.LayoutParams lp;
        private final int widthPx;
        private final int heightPx;
        private final int touchSlop;
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean dragging;
        private boolean pressed;

        PillView(Context context, WindowManager.LayoutParams lp, int widthPx, int heightPx) {
            super(context);
            this.lp = lp;
            this.widthPx = widthPx;
            this.heightPx = heightPx;
            this.densityScaled = context.getResources().getDisplayMetrics().density;
            this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            fillPaint.setColor(Color.argb(246, 0x20, 0x20, 0x20));
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(Math.max(1f, 1f * densityScaled));
            borderPaint.setColor(Color.rgb(0x48, 0x48, 0x48));
            iconBgPaint.setColor(Color.rgb(0x49, 0x8B, 0xE8));
            iconPaint.setStyle(Paint.Style.STROKE);
            iconPaint.setStrokeWidth(1.8f * densityScaled);
            iconPaint.setStrokeCap(Paint.Cap.ROUND);
            iconPaint.setStrokeJoin(Paint.Join.ROUND);
            iconPaint.setColor(Color.WHITE);
            textPaint.setColor(Color.rgb(0xF7, 0xF7, 0xF7));
            textPaint.setTextSize(15f * densityScaled);
            textPaint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            textPaint.setTextAlign(Paint.Align.LEFT);
            setContentDescription("Return to Dash");
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float inset = 1.5f * densityScaled;
            float radius = heightPx * 0.5f;
            pillRect.set(inset, inset, widthPx - inset, heightPx - inset);
            canvas.drawRoundRect(pillRect, radius, radius, fillPaint);
            canvas.drawRoundRect(pillRect, radius, radius, borderPaint);

            float iconCx = heightPx * 0.5f;
            float iconCy = heightPx * 0.5f;
            float iconR = heightPx * 0.31f;
            canvas.drawCircle(iconCx, iconCy, iconR, iconBgPaint);
            float s = iconR * 0.56f;
            iconPath.reset();
            iconPath.moveTo(iconCx - s, iconCy - s * 0.05f);
            iconPath.lineTo(iconCx, iconCy - s * 0.9f);
            iconPath.lineTo(iconCx + s, iconCy - s * 0.05f);
            iconPath.moveTo(iconCx - s * 0.62f, iconCy - s * 0.05f);
            iconPath.lineTo(iconCx - s * 0.62f, iconCy + s * 0.72f);
            iconPath.lineTo(iconCx + s * 0.62f, iconCy + s * 0.72f);
            iconPath.lineTo(iconCx + s * 0.62f, iconCy - s * 0.05f);
            canvas.drawPath(iconPath, iconPaint);

            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float tx = heightPx * 0.86f;
            float ty = heightPx * 0.5f - (fm.ascent + fm.descent) * 0.5f;
            canvas.drawText("Dash", tx, ty, textPaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    dragging = false;
                    pressed = true;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        dragging = true;
                        pressed = false;
                    }
                    if (dragging) {
                        int maxX = Math.max(0, screenW - widthPx);
                        int maxY = Math.max(0, screenH - heightPx);
                        lp.x = clamp(startX + Math.round(dx), 0, maxX);
                        lp.y = clamp(startY + Math.round(dy), 0, maxY);
                        try {
                            windowManager.updateViewLayout(this, lp);
                        } catch (Throwable ignored) {
                        }
                        invalidate();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    pressed = false;
                    if (dragging) {
                        snapToEdgeAndPersist();
                        invalidate();
                    } else {
                        launchDash();
                    }
                    dragging = false;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressed = false;
                    dragging = false;
                    invalidate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        private void snapToEdgeAndPersist() {
            int margin = Math.round(8f * densityScaled);
            int maxX = Math.max(0, screenW - widthPx);
            int leftX = Math.min(margin, maxX);
            int rightX = Math.max(0, maxX - margin);
            int targetX = (lp.x + widthPx / 2 < screenW / 2) ? leftX : rightX;
            int maxY = Math.max(0, screenH - heightPx);
            lp.y = clamp(lp.y, 0, maxY);
            lp.x = targetX;
            try {
                windowManager.updateViewLayout(this, lp);
            } catch (Throwable ignored) {
            }
            if (prefs != null) {
                prefs.edit().putInt(PREF_X, lp.x).putInt(PREF_Y, lp.y).apply();
            }
        }

        private void launchDash() {
            try {
                Intent intent = new Intent(OverlayService.this, DashActivity.class);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(intent);
            } catch (Throwable t) {
                Log.w(TAG, "Unable to return to Dash: " + t.getMessage());
            }
        }
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) return min;
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }
}
