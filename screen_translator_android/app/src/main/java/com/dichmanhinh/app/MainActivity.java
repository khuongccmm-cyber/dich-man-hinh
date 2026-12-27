package com.dichmanhinh.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String[] SOURCE_LABELS = {
            "Tự động", "Tiếng Anh", "Tiếng Nhật", "Tiếng Trung", "Tiếng Hàn"
    };
    private static final String[] SOURCE_CODES = {
            "auto", "en", "ja", "zh-CN", "ko"
    };
    private static final String[] TARGET_LABELS = {
            "Tiếng Việt", "Tiếng Anh"
    };
    private static final String[] TARGET_CODES = {
            "vi", "en"
    };

    private Spinner spSource;
    private Spinner spTarget;
    private TextView tvStatus;
    private TextView tvResult;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private final ActivityResultLauncher<Intent> overlayPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> updateStatus());

    private final ActivityResultLauncher<Intent> capturePermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Intent serviceIntent = new Intent(this, FloatingTranslatorService.class);
                    serviceIntent.putExtra(FloatingTranslatorService.EXTRA_RESULT_CODE, result.getResultCode());
                    serviceIntent.putExtra(FloatingTranslatorService.EXTRA_RESULT_DATA, result.getData());
                    serviceIntent.putExtra(FloatingTranslatorService.EXTRA_SOURCE_LANG, SOURCE_CODES[spSource.getSelectedItemPosition()]);
                    serviceIntent.putExtra(FloatingTranslatorService.EXTRA_TARGET_LANG, TARGET_CODES[spTarget.getSelectedItemPosition()]);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(serviceIntent);
                    } else {
                        startService(serviceIntent);
                    }
                    updateStatus();
                    Toast.makeText(this, "Đã bật nút nổi 'Dịch'!", Toast.LENGTH_SHORT).show();
                    moveTaskToBack(true);
                } else {
                    Toast.makeText(this, "Bạn chưa cấp quyền chụp màn hình.", Toast.LENGTH_SHORT).show();
                }
            });

    private final ActivityResultLauncher<Intent> pickImageLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Uri uri = result.getData().getData();
                    if (uri != null) translateImageUri(uri);
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0f172a"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("Dịch Màn Hình");
        title.setTextColor(Color.parseColor("#f1f5f9"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.getPaint().setFakeBoldText(true);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Nút nổi chụp màn hình + OCR offline (ML Kit) + Dịch nhanh");
        subtitle.setTextColor(Color.parseColor("#94a3b8"));
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subParams.topMargin = dp(4);
        subParams.bottomMargin = dp(18);
        subtitle.setLayoutParams(subParams);
        root.addView(subtitle);

        // Language card
        LinearLayout langCard = createCard();
        langCard.addView(createLabel("Ngôn ngữ nguồn"));
        spSource = createSpinner(SOURCE_LABELS);
        langCard.addView(spSource);

        TextView targetLabel = createLabel("Dịch sang");
        LinearLayout.LayoutParams tlParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlParams.topMargin = dp(12);
        targetLabel.setLayoutParams(tlParams);
        langCard.addView(targetLabel);

        spTarget = createSpinner(TARGET_LABELS);
        langCard.addView(spTarget);
        root.addView(langCard);

        // Status card
        tvStatus = new TextView(this);
        tvStatus.setTextColor(Color.parseColor("#94a3b8"));
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams stParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stParams.topMargin = dp(14);
        stParams.bottomMargin = dp(14);
        tvStatus.setLayoutParams(stParams);
        root.addView(tvStatus);

        // Buttons
        Button btnOverlay = createButton("1. Cấp quyền nút nổi (Overlay)", "#334155", "#f1f5f9");
        btnOverlay.setOnClickListener(v -> {
            if (!Settings.canDrawOverlays(this)) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                overlayPermissionLauncher.launch(intent);
            } else {
                Toast.makeText(this, "Đã có quyền nút nổi rồi!", Toast.LENGTH_SHORT).show();
            }
        });
        root.addView(btnOverlay);

        Button btnStart = createButton("2. Bắt đầu dịch màn hình", "#38bdf8", "#082f49");
        btnStart.setOnClickListener(v -> {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Hãy cấp quyền nút nổi trước (bước 1).", Toast.LENGTH_SHORT).show();
                return;
            }
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            capturePermissionLauncher.launch(mpm.createScreenCaptureIntent());
        });
        root.addView(btnStart);

        Button btnStop = createButton("Dừng nút nổi", "#fb7185", "#0f172a");
        btnStop.setOnClickListener(v -> {
            stopService(new Intent(this, FloatingTranslatorService.class));
            updateStatus();
            Toast.makeText(this, "Đã dừng dịch màn hình.", Toast.LENGTH_SHORT).show();
        });
        root.addView(btnStop);

        Button btnPick = createButton("Chọn ảnh từ máy để dịch", "#1e293b", "#38bdf8");
        btnPick.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("image/*");
            pickImageLauncher.launch(Intent.createChooser(intent, "Chọn ảnh cần dịch"));
        });
        root.addView(btnPick);

        // Result card
        LinearLayout resultCard = createCard();
        LinearLayout.LayoutParams rcParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rcParams.topMargin = dp(16);
        resultCard.setLayoutParams(rcParams);

        resultCard.addView(createLabel("Kết quả dịch ảnh"));
        tvResult = new TextView(this);
        tvResult.setText("Chưa có kết quả.");
        tvResult.setTextColor(Color.parseColor("#f1f5f9"));
        tvResult.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams trParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trParams.topMargin = dp(8);
        tvResult.setLayoutParams(trParams);
        resultCard.addView(tvResult);

        Button btnCopy = createButton("Sao chép kết quả", "#334155", "#f1f5f9");
        btnCopy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("DichManHinh", tvResult.getText().toString()));
            Toast.makeText(this, "Đã sao chép!", Toast.LENGTH_SHORT).show();
        });
        resultCard.addView(btnCopy);
        root.addView(resultCard);

        setContentView(scroll);
        updateStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private void updateStatus() {
        boolean hasOverlay = Settings.canDrawOverlays(this);
        String s = "Trạng thái: ";
        s += hasOverlay ? "✔ Có quyền nút nổi" : "✘ Chưa có quyền nút nổi";
        s += FloatingTranslatorService.isRunning ? "  •  ● Đang chạy" : "  •  ○ Đã tắt";
        tvStatus.setText(s);
    }

    private void translateImageUri(Uri uri) {
        tvResult.setText("Đang đọc chữ và dịch...");
        String src = SOURCE_CODES[spSource.getSelectedItemPosition()];
        String tgt = TARGET_CODES[spTarget.getSelectedItemPosition()];

        executor.execute(() -> {
            try {
                InputStream is = getContentResolver().openInputStream(uri);
                Bitmap bitmap = BitmapFactory.decodeStream(is);
                if (is != null) is.close();
                if (bitmap == null) {
                    runOnUiThread(() -> tvResult.setText("Không mở được ảnh."));
                    return;
                }
                TranslatorHelper.recognizeText(bitmap, src, new TranslatorHelper.OcrCallback() {
                    @Override
                    public void onSuccess(String text) {
                        bitmap.recycle();
                        if (text == null || text.trim().isEmpty()) {
                            runOnUiThread(() -> tvResult.setText("Không tìm thấy chữ trong ảnh."));
                            return;
                        }
                        executor.execute(() -> {
                            try {
                                String translated = TranslatorHelper.translate(text, src, tgt);
                                runOnUiThread(() -> tvResult.setText(translated + "\n\n---\nGốc:\n" + text));
                            } catch (Exception e) {
                                runOnUiThread(() -> tvResult.setText("Lỗi dịch: " + e.getMessage()));
                            }
                        });
                    }

                    @Override
                    public void onError(String error) {
                        bitmap.recycle();
                        runOnUiThread(() -> tvResult.setText("Lỗi OCR: " + error));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> tvResult.setText("Lỗi: " + e.getMessage()));
            }
        });
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(Color.parseColor("#1e293b"));
        bg.setStroke(dp(1), Color.parseColor("#334155"));
        card.setBackground(bg);
        return card;
    }

    private TextView createLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#94a3b8"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.getPaint().setFakeBoldText(true);
        return tv;
    }

    private Spinner createSpinner(String[] items) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_dropdown_item, items);
        sp.setAdapter(adapter);
        sp.setBackgroundColor(Color.parseColor("#0b1220"));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        params.topMargin = dp(6);
        sp.setLayoutParams(params);
        return sp;
    }

    private Button createButton(String text, String bgColor, String textColor) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.parseColor(textColor));
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btn.getPaint().setFakeBoldText(true);
        btn.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(Color.parseColor(bgColor));
        btn.setBackground(bg);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        params.topMargin = dp(10);
        btn.setLayoutParams(params);
        return btn;
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
