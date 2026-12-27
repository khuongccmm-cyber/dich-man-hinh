package com.dichmanhinh.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class FloatingTranslatorService extends Service {

    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_SOURCE_LANG = "source_lang";
    public static final String EXTRA_TARGET_LANG = "target_lang";
    public static final String ACTION_STOP = "com.dichmanhinh.app.ACTION_STOP";

    private static final String CHANNEL_ID = "dich_man_hinh_channel";
    private static final int NOTIFICATION_ID = 1001;

    private WindowManager windowManager;
    private View floatingButton;
    private View resultOverlay;
    private WindowManager.LayoutParams buttonParams;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;

    private int screenWidth;
    private int screenHeight;
    private int screenDensity;

    private String sourceLang = "auto";
    private String targetLang = "vi";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private boolean isCapturing = false;

    public static boolean isRunning = false;

    @Override
    public void onCreate() {
        super.onCreate();
        isRunning = true;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        screenDensity = metrics.densityDpi;
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildNotification());

        if (intent != null) {
            sourceLang = intent.getStringExtra(EXTRA_SOURCE_LANG);
            targetLang = intent.getStringExtra(EXTRA_TARGET_LANG);
            if (sourceLang == null) sourceLang = "auto";
            if (targetLang == null) targetLang = "vi";

            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            if (resultCode == Activity.RESULT_OK && resultData != null && mediaProjection == null) {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                mediaProjection = mpm.getMediaProjection(resultCode, resultData);
                if (mediaProjection != null) {
                    mediaProjection.registerCallback(new MediaProjection.Callback() {
                        @Override
                        public void onStop() {
                            handler.post(() -> stopSelf());
                        }
                    }, handler);
                    setupVirtualDisplay();
                }
            }
        }

        if (floatingButton == null) {
            showFloatingButton();
        }
        return START_STICKY;
    }

    private void setupVirtualDisplay() {
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2);
        virtualDisplay = mediaProjection.createVirtualDisplay(
                "DichManHinhCapture",
                screenWidth,
                screenHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                handler
        );
    }

    private void showFloatingButton() {
        TextView btn = new TextView(this);
        btn.setText("Dịch");
        btn.setTextColor(Color.parseColor("#082f49"));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btn.setGravity(Gravity.CENTER);
        btn.getPaint().setFakeBoldText(true);

        int size = dp(56);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.parseColor("#38bdf8"));
        bg.setStroke(dp(2), Color.parseColor("#e0f2fe"));
        btn.setBackground(bg);
        btn.setElevation(dp(8));

        int layoutType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        buttonParams = new WindowManager.LayoutParams(
                size, size, layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
        );
        buttonParams.gravity = Gravity.TOP | Gravity.START;
        buttonParams.x = screenWidth - size - dp(16);
        buttonParams.y = screenHeight / 3;

        btn.setOnTouchListener(new View.OnTouchListener() {
            private int initialX, initialY;
            private float initialTouchX, initialTouchY;
            private boolean moved = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        initialX = buttonParams.x;
                        initialY = buttonParams.y;
                        initialTouchX = event.getRawX();
                        initialTouchY = event.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (event.getRawX() - initialTouchX);
                        int dy = (int) (event.getRawY() - initialTouchY);
                        if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true;
                        buttonParams.x = initialX + dx;
                        buttonParams.y = initialY + dy;
                        windowManager.updateViewLayout(floatingButton, buttonParams);
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!moved) {
                            captureAndTranslate();
                        }
                        return true;
                }
                return false;
            }
        });

        floatingButton = btn;
        windowManager.addView(floatingButton, buttonParams);
    }

    private void captureAndTranslate() {
        if (isCapturing || imageReader == null) return;
        isCapturing = true;
        removeResultOverlay();
        if (floatingButton != null) floatingButton.setVisibility(View.INVISIBLE);

        // Wait briefly for the floating button to disappear from the frame
        handler.postDelayed(() -> {
            Image image = null;
            Bitmap bitmap = null;
            try {
                image = imageReader.acquireLatestImage();
                if (image == null) {
                    isCapturing = false;
                    if (floatingButton != null) floatingButton.setVisibility(View.VISIBLE);
                    Toast.makeText(this, "Chưa chụp được màn hình, thử lại nhé.", Toast.LENGTH_SHORT).show();
                    return;
                }
                Image.Plane[] planes = image.getPlanes();
                ByteBuffer buffer = planes[0].getBuffer();
                int pixelStride = planes[0].getPixelStride();
                int rowStride = planes[0].getRowStride();
                int rowPadding = rowStride - pixelStride * screenWidth;

                Bitmap fullBitmap = Bitmap.createBitmap(
                        screenWidth + rowPadding / pixelStride,
                        screenHeight,
                        Bitmap.Config.ARGB_8888
                );
                fullBitmap.copyPixelsFromBuffer(buffer);
                bitmap = Bitmap.createBitmap(fullBitmap, 0, 0, screenWidth, screenHeight);
                fullBitmap.recycle();
            } catch (Exception e) {
                isCapturing = false;
                if (floatingButton != null) floatingButton.setVisibility(View.VISIBLE);
                Toast.makeText(this, "Lỗi chụp màn hình: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                return;
            } finally {
                if (image != null) image.close();
            }

            if (floatingButton != null) floatingButton.setVisibility(View.VISIBLE);
            showResultOverlay("Đang nhận diện chữ...", "");

            final Bitmap finalBitmap = bitmap;
            TranslatorHelper.recognizeText(finalBitmap, sourceLang, new TranslatorHelper.OcrCallback() {
                @Override
                public void onSuccess(String text) {
                    finalBitmap.recycle();
                    if (text == null || text.trim().isEmpty()) {
                        isCapturing = false;
                        showResultOverlay("", "Không tìm thấy chữ nào trên màn hình.");
                        return;
                    }
                    executor.execute(() -> {
                        try {
                            String translated = TranslatorHelper.translate(text, sourceLang, targetLang);
                            handler.post(() -> {
                                isCapturing = false;
                                showResultOverlay(text, translated);
                            });
                        } catch (Exception e) {
                            handler.post(() -> {
                                isCapturing = false;
                                showResultOverlay(text, "Lỗi dịch: " + e.getMessage());
                            });
                        }
                    });
                }

                @Override
                public void onError(String error) {
                    finalBitmap.recycle();
                    isCapturing = false;
                    showResultOverlay("", "Lỗi OCR: " + error);
                }
            });
        }, 180);
    }

    private void showResultOverlay(String original, String translated) {
        removeResultOverlay();

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setCornerRadius(dp(16));
        cardBg.setColor(Color.parseColor("#EE0f172a"));
        cardBg.setStroke(dp(1), Color.parseColor("#334155"));
        card.setBackground(cardBg);

        TextView title = new TextView(this);
        title.setText("Kết quả dịch");
        title.setTextColor(Color.parseColor("#38bdf8"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.getPaint().setFakeBoldText(true);
        card.addView(title);

        ScrollView scroll = new ScrollView(this);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollParams.topMargin = dp(8);
        scroll.setLayoutParams(scrollParams);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        TextView tvTrans = new TextView(this);
        tvTrans.setText(translated);
        tvTrans.setTextColor(Color.parseColor("#f1f5f9"));
        tvTrans.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        content.addView(tvTrans);

        if (original != null && !original.isEmpty()) {
            TextView tvOrig = new TextView(this);
            tvOrig.setText("\nGốc: " + original);
            tvOrig.setTextColor(Color.parseColor("#94a3b8"));
            tvOrig.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            content.addView(tvOrig);
        }

        scroll.addView(content);
        card.addView(scroll);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams actParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actParams.topMargin = dp(10);
        actions.setLayoutParams(actParams);

        Button btnCopy = new Button(this);
        btnCopy.setText("Sao chép");
        btnCopy.setTextColor(Color.parseColor("#f1f5f9"));
        btnCopy.setBackgroundColor(Color.parseColor("#334155"));
        btnCopy.setAllCaps(false);
        btnCopy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("DichManHinh", translated));
            Toast.makeText(this, "Đã sao chép bản dịch", Toast.LENGTH_SHORT).show();
        });
        actions.addView(btnCopy);

        Button btnClose = new Button(this);
        btnClose.setText("Đóng");
        btnClose.setTextColor(Color.parseColor("#082f49"));
        btnClose.setBackgroundColor(Color.parseColor("#38bdf8"));
        btnClose.setAllCaps(false);
        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        closeParams.leftMargin = dp(8);
        btnClose.setLayoutParams(closeParams);
        btnClose.setOnClickListener(v -> removeResultOverlay());
        actions.addView(btnClose);

        card.addView(actions);

        int layoutType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                screenWidth - dp(24),
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = dp(32);

        resultOverlay = card;
        windowManager.addView(resultOverlay, params);
    }

    private void removeResultOverlay() {
        if (resultOverlay != null) {
            try {
                windowManager.removeView(resultOverlay);
            } catch (Exception ignored) {
            }
            resultOverlay = null;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Dịch Màn Hình", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, FloatingTranslatorService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Dịch Màn Hình đang chạy")
                .setContentText("Chạm nút nổi 'Dịch' để chụp và dịch màn hình")
                .setSmallIcon(android.R.drawable.ic_menu_search)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Dừng", stopPending)
                .setOngoing(true)
                .build();
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        removeResultOverlay();
        if (floatingButton != null) {
            try {
                windowManager.removeView(floatingButton);
            } catch (Exception ignored) {
            }
            floatingButton = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (mediaProjection != null) {
            mediaProjection.stop();
            mediaProjection = null;
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
