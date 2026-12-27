package com.dichmanhinh.app;

import android.graphics.Bitmap;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions;
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

public class TranslatorHelper {

    public interface OcrCallback {
        void onSuccess(String text);
        void onError(String error);
    }

    public static void recognizeText(Bitmap bitmap, String sourceLang, OcrCallback callback) {
        TextRecognizer recognizer = createRecognizer(sourceLang);
        InputImage image = InputImage.fromBitmap(bitmap, 0);
        recognizer.process(image)
                .addOnSuccessListener(result -> {
                    StringBuilder sb = new StringBuilder();
                    for (Text.TextBlock block : result.getTextBlocks()) {
                        String t = block.getText().trim();
                        if (!t.isEmpty()) {
                            if (sb.length() > 0) sb.append("\n");
                            sb.append(t.replace('\n', ' '));
                        }
                    }
                    recognizer.close();
                    callback.onSuccess(sb.toString());
                })
                .addOnFailureListener(e -> {
                    recognizer.close();
                    callback.onError(e.getMessage() != null ? e.getMessage() : "Lỗi OCR");
                });
    }

    private static TextRecognizer createRecognizer(String sourceLang) {
        if ("ja".equals(sourceLang)) {
            return TextRecognition.getClient(new JapaneseTextRecognizerOptions.Builder().build());
        } else if ("zh-CN".equals(sourceLang)) {
            return TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());
        } else if ("ko".equals(sourceLang)) {
            return TextRecognition.getClient(new KoreanTextRecognizerOptions.Builder().build());
        } else {
            return TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        }
    }

    public static String translate(String text, String sourceLang, String targetLang) throws Exception {
        if (text == null || text.trim().isEmpty()) {
            return "";
        }
        String sl = (sourceLang == null || sourceLang.isEmpty()) ? "auto" : sourceLang;
        String tl = (targetLang == null || targetLang.isEmpty()) ? "vi" : targetLang;

        String urlStr = "https://translate.googleapis.com/translate_a/single?client=gtx"
                + "&sl=" + URLEncoder.encode(sl, "UTF-8")
                + "&tl=" + URLEncoder.encode(tl, "UTF-8")
                + "&dt=t&q=" + URLEncoder.encode(text, "UTF-8");

        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");

        int code = conn.getResponseCode();
        if (code != 200) {
            throw new RuntimeException("Lỗi dịch (HTTP " + code + ")");
        }

        BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder response = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            response.append(line);
        }
        reader.close();
        conn.disconnect();

        JSONArray root = new JSONArray(response.toString());
        JSONArray sentences = root.getJSONArray(0);
        StringBuilder translated = new StringBuilder();
        for (int i = 0; i < sentences.length(); i++) {
            JSONArray part = sentences.getJSONArray(i);
            if (!part.isNull(0)) {
                translated.append(part.getString(0));
            }
        }
        return translated.toString().trim();
    }
}
