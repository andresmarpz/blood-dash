package org.blooddash.car;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.AudioManager;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.Calendar;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class DashActivity extends Activity {
    private static final String TAG = "BloodDash";

    private static final int FONT_W = 1024;
    private static final int FONT_H = 512;
    private static final int FONT_COLS = 16;
    private static final int FONT_CELL = 64;
    private static final int ICON_W = 256;
    private static final int ICON_H = 256;
    private static final int ICON_COUNT = 13;

    // Extra glyphs stored in atlas cells 95..111 (shared order with host.c).
    private static final int[] EXTRA_CODEPOINTS = {
            0x00B0, 0x2022, 0x2026, 0x2014, 0x2013, 0x00D7,
            0x2019, 0x201C, 0x201D, 0x2190, 0x2192, 0x2191,
            0x2193, 0x2665, 0x266A, 0x2713, 0x25B6
    };

    private static final int TOUCH_DOWN = 0;
    private static final int TOUCH_MOVE = 1;
    private static final int TOUCH_UP = 2;

    private GLSurfaceView glView;
    private byte[] fontPixels;
    private float[] glyphAdvances;
    private float ascentRatio = 0.80f;
    private float capHeightRatio = 0.714f;
    private byte[] iconPixels;
    private final Calendar calendar = Calendar.getInstance();
    private long lastFrameMs = 0;

    private BluetoothBridge bluetoothBridge;
    private CarPlayWatchdog carPlayWatchdog;
    private HardwareControl hardwareControl;

    private int btState = 0;
    private int carplayState = 0;
    private boolean isPlaying = false;
    private int pairedCount = 0;
    private int activePairedIdx = 0;
    private String btDevice = "";
    private String trackTitle = "";
    private String trackArtist = "";
    private String statusToast = "";
    private String lastBridgeToast = null;
    private String[] pairedNames = new String[0];

    static {
        System.loadLibrary("blood_dash");
    }

    private synchronized native void nativeInit(
            int width, int height,
            byte[] fontPixels, int fontW, int fontH, float[] glyphAdvances,
            float ascentRatio, float capHeightRatio,
            byte[] iconPixels, int iconW, int iconH);

    private synchronized native void nativeGLContextCreated();

    private synchronized native int nativeFrame(int hour, int minute, int dtMs);

    private synchronized native int nativeTouch(int kind, int x, int y);

    private synchronized native void nativeSetState(
            int btState, int carplayState, int isPlaying,
            int pairedCount, int activePairedIdx,
            String btDevice, String trackTitle, String trackArtist,
            String toast, String[] pairedNames);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();

        buildFontAtlas();
        buildIconAtlas();
        initControllers();

        glView = new GLSurfaceView(this);
        glView.setEGLContextClientVersion(2);
        glView.setPreserveEGLContextOnPause(true);
        glView.setRenderer(new GLSurfaceView.Renderer() {
            @Override
            public void onSurfaceCreated(GL10 gl, EGLConfig config) {
                nativeGLContextCreated();
            }

            @Override
            public void onSurfaceChanged(GL10 gl, int width, int height) {
                lastFrameMs = 0;
                nativeInit(width, height, fontPixels, FONT_W, FONT_H, glyphAdvances,
                        ascentRatio, capHeightRatio, iconPixels, ICON_W, ICON_H);
                pushState();
            }

            @Override
            public void onDrawFrame(GL10 gl) {
                long now = SystemClock.elapsedRealtime();
                int dt = lastFrameMs == 0 ? 16 : (int) (now - lastFrameMs);
                lastFrameMs = now;
                if (dt < 1) dt = 1;
                if (dt > 50) dt = 50;

                calendar.setTimeInMillis(System.currentTimeMillis());
                nativeFrame(
                        calendar.get(Calendar.HOUR_OF_DAY),
                        calendar.get(Calendar.MINUTE),
                        dt);
            }
        });
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);

        glView.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int kind;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        kind = TOUCH_DOWN;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        kind = TOUCH_MOVE;
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        kind = TOUCH_UP;
                        break;
                    default:
                        return true;
                }
                int action = nativeTouch(kind, (int) event.getX(), (int) event.getY());
                if (action != 0) {
                    handleAction(action);
                }
                return true;
            }
        });

        setContentView(glView);
    }

    private void initControllers() {
        bluetoothBridge = new BluetoothBridge(this);
        carPlayWatchdog = new CarPlayWatchdog(this);
        carPlayWatchdog.setBluetoothBridge(bluetoothBridge);
        hardwareControl = new HardwareControl(this);

        bluetoothBridge.setListener(new BluetoothBridge.Listener() {
            @Override
            public void onBluetoothStateChanged() {
                pushState();
                if (carPlayWatchdog != null) {
                    carPlayWatchdog.onBluetoothStateChanged(bluetoothBridge.getBtState());
                }
            }
        });

        carPlayWatchdog.setListener(new CarPlayWatchdog.Listener() {
            @Override
            public void onCarPlayStateChanged(int state) {
                pushState();
            }

            @Override
            public void onStatusMessage(String message) {
                statusToast = message == null ? "" : message;
                pushState();
                if (message != null && message.length() > 0) {
                    Toast.makeText(DashActivity.this, message, Toast.LENGTH_SHORT).show();
                }
            }
        });

        hardwareControl.setListener(new HardwareControl.Listener() {
            @Override
            public void onMediaNext() {
                mediaNext();
            }

            @Override
            public void onMediaPrevious() {
                mediaPrevious();
            }

            @Override
            public void onMediaPlayPause() {
                mediaPlayPause();
            }

            @Override
            public void onMediaPlay() {
                mediaPlay();
            }

            @Override
            public void onMediaPause() {
                mediaPause();
            }

            @Override
            public void onVolumeUp() {
                hardwareControl.adjustVolumeByStep(1);
            }

            @Override
            public void onVolumeDown() {
                hardwareControl.adjustVolumeByStep(-1);
            }

            @Override
            public void onMuteToggle() {
                boolean muted = hardwareControl.toggleMute();
                statusToast = muted ? "Muted" : "Unmuted";
                pushState();
            }

            @Override
            public void onVoiceDial() {
                if (bluetoothBridge != null) bluetoothBridge.voiceDial();
            }

            @Override
            public void onStatusMessage(String message) {
                statusToast = message == null ? "" : message;
                pushState();
                if (message != null && message.length() > 0) {
                    Toast.makeText(DashActivity.this, message, Toast.LENGTH_SHORT).show();
                }
            }
        });

        bluetoothBridge.start();
        carPlayWatchdog.start();
    }

    private void pushState() {
        if (bluetoothBridge != null) {
            btState = bluetoothBridge.getBtState();
            isPlaying = bluetoothBridge.isPlaying();
            btDevice = bluetoothBridge.getBtDevice();
            trackTitle = bluetoothBridge.getTrackTitle();
            trackArtist = bluetoothBridge.getTrackArtist();
            String bridgeToast = bluetoothBridge.getStatusToast();
            if (bridgeToast != null && !bridgeToast.equals(lastBridgeToast)) {
                lastBridgeToast = bridgeToast;
                if (bridgeToast.length() > 0) {
                    statusToast = bridgeToast;
                }
            }
            String[] names = bluetoothBridge.getPairedNames();
            pairedNames = names == null ? new String[0] : names;
            pairedCount = Math.min(pairedNames.length, BluetoothBridge.MAX_PAIRED);
            activePairedIdx = bluetoothBridge.getActivePairedIdx();
        }
        if (carPlayWatchdog != null) {
            carplayState = carPlayWatchdog.getState();
        }
        nativeSetState(btState, carplayState, isPlaying ? 1 : 0,
                pairedCount, activePairedIdx,
                btDevice, trackTitle, trackArtist, statusToast, pairedNames);
    }

    private void mediaNext() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.nextTrack();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT);
        }
    }

    private void mediaPrevious() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.previousTrack();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        }
    }

    private void mediaPlayPause() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.playPause();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        }
    }

    private void mediaPlay() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.play();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        }
    }

    private void mediaPause() {
        if (bluetoothBridge != null && bluetoothBridge.isConnected()) {
            bluetoothBridge.pause();
        } else {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        }
    }

    private void dispatchMediaKey(int keyCode) {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) return;
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
        lastFrameMs = 0;
        glView.onResume();
    }

    @Override
    protected void onDestroy() {
        if (bluetoothBridge != null) bluetoothBridge.release();
        if (carPlayWatchdog != null) carPlayWatchdog.release();
        if (hardwareControl != null) hardwareControl.release();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        glView.onPause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUI();
        }
    }

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private void handleAction(int code) {
        try {
            if (code == 1) {
                launchComponent("com.zjinnova.zlink",
                        "com.zjinnova.android.zlink.features.main.MainActivity",
                        "CarPlay");
            } else if (code == 2) {
                if (hardwareControl != null) hardwareControl.launchVideoApp();
            } else if (code == 3) {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } else if (code == 4) {
                mediaPrevious();
            } else if (code == 5) {
                mediaPlayPause();
            } else if (code == 6) {
                mediaNext();
            } else if (code >= 10 && code <= 12) {
                if (bluetoothBridge == null) return;
                if (code == 10) {
                    bluetoothBridge.enterPairMode();
                } else if (code == 11) {
                    bluetoothBridge.reconnect();
                } else {
                    bluetoothBridge.disconnect();
                }
            } else if (code >= 20 && code <= 23) {
                if (bluetoothBridge != null) bluetoothBridge.connectDevice(code - 20);
            } else if (code >= 30 && code <= 33) {
                if (bluetoothBridge != null) bluetoothBridge.forgetDevice(code - 30);
            } else if (code >= 40 && code <= 42) {
                if (carPlayWatchdog == null) return;
                if (code == 40) {
                    carPlayWatchdog.restartCarPlay();
                } else if (code == 41) {
                    carPlayWatchdog.restartBluetooth();
                } else {
                    carPlayWatchdog.rebootUnit();
                }
            } else if (code >= 1000 && code <= 1100) {
                if (hardwareControl != null) hardwareControl.setVolume((code - 1000) / 100.0f);
            } else if (code >= 2000 && code <= 2100) {
                if (hardwareControl != null) hardwareControl.setBrightness((code - 2000) / 100.0f);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to handle action " + code, e);
        }
    }

    private void launchComponent(String pkg, String cls, String label) {
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName(pkg, cls));
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            launchPackage(pkg, label);
        }
    }

    private void launchPackage(String pkg, String label) {
        Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } else {
            Log.w(TAG, label + " not installed (" + pkg + ")");
            Toast.makeText(this, label + " not installed", Toast.LENGTH_SHORT).show();
        }
    }

    private static int glyphCodePoint(int index) {
        if (index < 95) return 32 + index;
        int extra = index - 95;
        return extra < EXTRA_CODEPOINTS.length ? EXTRA_CODEPOINTS[extra] : 32;
    }

    private void buildFontAtlas() {
        Bitmap bitmap = Bitmap.createBitmap(FONT_W, FONT_H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        paint.setColor(0xFFFFFFFF);
        paint.setTextSize(48f);
        paint.setTextAlign(Paint.Align.LEFT);

        Paint.FontMetrics fm = paint.getFontMetrics();
        if (fm.ascent < 0f) {
            ascentRatio = -fm.ascent / 48f;
        }
        Rect capBounds = new Rect();
        paint.getTextBounds("H", 0, 1, capBounds);
        if (capBounds.height() > 0) {
            capHeightRatio = capBounds.height() / 48f;
        }

        glyphAdvances = new float[128];
        for (int i = 0; i < 128; i++) {
            String glyph = new String(Character.toChars(glyphCodePoint(i)));
            glyphAdvances[i] = paint.measureText(glyph);
            int col = i % FONT_COLS;
            int row = i / FONT_COLS;
            canvas.drawText(glyph, col * FONT_CELL + 4f, row * FONT_CELL + 50f, paint);
        }

        int[] pixels = new int[FONT_W * FONT_H];
        bitmap.getPixels(pixels, 0, FONT_W, 0, 0, FONT_W, FONT_H);
        fontPixels = new byte[FONT_W * FONT_H];
        for (int i = 0; i < pixels.length; i++) {
            fontPixels[i] = (byte) ((pixels[i] >>> 24) & 0xFF);
        }
        bitmap.recycle();
    }

    private void buildIconAtlas() {
        Bitmap bitmap = Bitmap.createBitmap(ICON_W, ICON_H, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFFFFFFFF);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(5f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(0xFFFFFFFF);

        Paint clear = new Paint(Paint.ANTI_ALIAS_FLAG);
        clear.setStyle(Paint.Style.FILL);
        clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));

        for (int id = 1; id <= ICON_COUNT; id++) {
            int col = (id - 1) % 4;
            int row = (id - 1) / 4;
            canvas.save();
            canvas.translate(col * FONT_CELL, row * FONT_CELL);
            drawIcon(canvas, id, fill, stroke, clear);
            canvas.restore();
        }

        int[] pixels = new int[ICON_W * ICON_H];
        bitmap.getPixels(pixels, 0, ICON_W, 0, 0, ICON_W, ICON_H);
        iconPixels = new byte[ICON_W * ICON_H];
        for (int i = 0; i < pixels.length; i++) {
            iconPixels[i] = (byte) ((pixels[i] >>> 24) & 0xFF);
        }
        bitmap.recycle();
    }

    private static void drawIcon(Canvas c, int id, Paint fill, Paint stroke, Paint clear) {
        Path p;
        switch (id) {
            case 1: // play
                p = new Path();
                p.moveTo(22f, 12f);
                p.lineTo(22f, 52f);
                p.lineTo(52f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 2: // pause
                c.drawRoundRect(new RectF(18f, 12f, 29f, 52f), 3f, 3f, fill);
                c.drawRoundRect(new RectF(35f, 12f, 46f, 52f), 3f, 3f, fill);
                break;

            case 3: // prev
                c.drawRoundRect(new RectF(12f, 14f, 20f, 50f), 3f, 3f, fill);
                p = new Path();
                p.moveTo(50f, 12f);
                p.lineTo(50f, 52f);
                p.lineTo(22f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 4: // next
                c.drawRoundRect(new RectF(44f, 14f, 52f, 50f), 3f, 3f, fill);
                p = new Path();
                p.moveTo(14f, 12f);
                p.lineTo(14f, 52f);
                p.lineTo(42f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 5: // carplay
                c.drawRoundRect(new RectF(10f, 16f, 54f, 48f), 10f, 10f, stroke);
                p = new Path();
                p.moveTo(27f, 23f);
                p.lineTo(27f, 41f);
                p.lineTo(42f, 32f);
                p.close();
                c.drawPath(p, fill);
                break;

            case 6: // youtube
                c.drawRoundRect(new RectF(8f, 16f, 56f, 48f), 14f, 14f, fill);
                p = new Path();
                p.moveTo(27f, 23f);
                p.lineTo(27f, 41f);
                p.lineTo(42f, 32f);
                p.close();
                c.drawPath(p, clear);
                break;

            case 7: // wifi
                c.drawCircle(32f, 48f, 4f, fill);
                for (int r : new int[]{13, 23, 33}) {
                    c.drawArc(new RectF(32f - r, 48f - r, 32f + r, 48f + r),
                            225f, 90f, false, stroke);
                }
                break;

            case 8: // bluetooth
                p = new Path();
                p.moveTo(32f, 8f);
                p.lineTo(32f, 56f);
                p.moveTo(32f, 8f);
                p.lineTo(43f, 19f);
                p.lineTo(20f, 42f);
                p.moveTo(32f, 56f);
                p.lineTo(43f, 45f);
                p.lineTo(20f, 22f);
                c.drawPath(p, stroke);
                break;

            case 9: // apps
                c.drawRoundRect(new RectF(13f, 13f, 27f, 27f), 3f, 3f, fill);
                c.drawRoundRect(new RectF(37f, 13f, 51f, 27f), 3f, 3f, fill);
                c.drawRoundRect(new RectF(13f, 37f, 27f, 51f), 3f, 3f, fill);
                c.drawRoundRect(new RectF(37f, 37f, 51f, 51f), 3f, 3f, fill);
                break;

            case 10: // volume
                p = new Path();
                p.moveTo(8f, 24f);
                p.lineTo(20f, 24f);
                p.lineTo(34f, 12f);
                p.lineTo(34f, 52f);
                p.lineTo(20f, 40f);
                p.lineTo(8f, 40f);
                p.close();
                c.drawPath(p, fill);
                c.drawArc(new RectF(22f, 20f, 46f, 44f), -45f, 90f, false, stroke);
                c.drawArc(new RectF(12f, 10f, 56f, 54f), -45f, 90f, false, stroke);
                break;

            case 11: // brightness
                c.drawCircle(32f, 32f, 8f, fill);
                for (int k = 0; k < 8; k++) {
                    double a = k * Math.PI / 4.0;
                    float cos = (float) Math.cos(a);
                    float sin = (float) Math.sin(a);
                    c.drawLine(32f + cos * 16f, 32f + sin * 16f,
                            32f + cos * 24f, 32f + sin * 24f, stroke);
                }
                break;

            case 12: // music note
                c.drawOval(new RectF(9f, 40f, 27f, 54f), fill);
                c.drawOval(new RectF(33f, 36f, 49f, 50f), fill);
                c.drawLine(25f, 46f, 25f, 16f, stroke);
                c.drawLine(46f, 42f, 46f, 12f, stroke);
                c.drawLine(25f, 16f, 46f, 12f, stroke);
                break;

            case 13: // chevron right
                p = new Path();
                p.moveTo(24f, 12f);
                p.lineTo(42f, 32f);
                p.lineTo(24f, 52f);
                c.drawPath(p, stroke);
                break;

            default:
                break;
        }
    }
}
