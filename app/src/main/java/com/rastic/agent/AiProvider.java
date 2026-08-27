package com.rastic.agent;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * ارتباط با مدل هوش مصنوعی از طریق یک API سازگار با OpenAI Chat
 * Completions. endpoint و مدل از تنظیمات کاربر خوانده می‌شوند تا بتوان
 * بین GPT / Claude (سازگار با OpenAI schema از طریق proxy) / Gemini
 * جابه‌جا شد بدون تغییر کد.
 *
 * از یک "استخر" کلید (تا ۱۰-۱۵ کلید یا بیشتر) پشتیبانی می‌کند: کلیدها
 * هر کدام در یک خط جدا در تنظیمات ذخیره می‌شوند. وقتی یک کلید به خطای
 * سهمیه (429) یا خطای سرور (5xx) بخورد، به‌صورت خودکار سراغ کلید بعدی
 * در لیست می‌رود، بدون این‌که کاربر کاری انجام دهد. اگر همه‌ی کلیدها
 * ناموفق باشند، آخرین خطا برگردانده می‌شود.
 */
public class AiProvider {

    private final SharedPreferences prefs;

    // اندیس آخرین کلیدی که کار کرد، تا دفعه‌ی بعد از همان‌جا شروع کنیم
    // (round-robin) و کلید سوخته را دوباره اول امتحان نکنیم.
    private static int lastWorkingIndex = 0;

    public AiProvider(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    public String getEndpoint() {
        return prefs.getString("endpoint", "https://api.openai.com/v1/chat/completions");
    }

    public String getModel() {
        return prefs.getString("model", "gpt-4o-mini");
    }

    /**
     * لیست کلیدهای API را برمی‌گرداند. کلیدها هر کدام در یک خط جدا در
     * SharedPreferences (کلید "apiKeys") ذخیره شده‌اند. خطوط خالی و
     * فاصله‌های اضافه نادیده گرفته می‌شوند. برای سازگاری با نسخه‌های
     * قبلی، اگر "apiKeys" خالی باشد از کلید تکی قدیمی "apiKey" استفاده
     * می‌شود.
     */
    public List<String> getApiKeys() {
        List<String> keys = new ArrayList<>();
        String raw = prefs.getString("apiKeys", "");
        if (raw != null) {
            for (String line : raw.split("\\r?\\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) keys.add(trimmed);
            }
        }
        if (keys.isEmpty()) {
            String legacy = prefs.getString("apiKey", "");
            if (legacy != null && !legacy.trim().isEmpty()) keys.add(legacy.trim());
        }
        return keys;
    }

    /**
     * یک پیام ساده (بدون تاریخچه) به مدل می‌فرستد و پاسخ متنی را برمی‌گرداند.
     * روی استخر کلیدها حلقه می‌زند: اگر کلید فعلی با خطای سهمیه/سرور
     * مواجه شود، خودکار به کلید بعدی سوییچ می‌کند.
     */
    public String chat(String systemPrompt, String userMessage) throws Exception {
        List<String> keys = getApiKeys();
        if (keys.isEmpty()) {
            return "خطا: هیچ API Key ای تنظیم نشده. از دکمه «تنظیمات API» حداقل یک کلید معتبر وارد کنید.";
        }

        int n = keys.size();
        String lastError = null;

        // از آخرین کلیدی که کار کرد شروع می‌کنیم، نه لزوماً از اول لیست
        int start = lastWorkingIndex % n;

        for (int i = 0; i < n; i++) {
            int idx = (start + i) % n;
            String apiKey = keys.get(idx);
            try {
                Result r = callOnce(systemPrompt, userMessage, apiKey);
                if (r.success) {
                    lastWorkingIndex = idx; // دفعه‌ی بعد از همین کلید شروع کن
                    return r.text;
                }
                lastError = r.text;
                if (!r.shouldRetryNextKey) {
                    // خطایی که ربطی به این کلید خاص ندارد (مثلاً پرامپت
                    // نامعتبر)؛ سوییچ کردن به کلید بعدی کمکی نمی‌کند.
                    return r.text;
                }
                // در غیر این صورت (429 / 5xx / شبکه) برو سراغ کلید بعدی
            } catch (Exception e) {
                lastError = "خطای اتصال با کلید #" + (idx + 1) + ": " + e.getMessage();
            }
        }

        return "همه‌ی " + n + " کلید امتحان شدند و هیچ‌کدام جواب ندادند.\nآخرین خطا: " + lastError;
    }

    private static class Result {
        boolean success;
        String text;
        boolean shouldRetryNextKey;
    }

    private Result callOnce(String systemPrompt, String userMessage, String apiKey) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", getModel());
        JSONArray messages = new JSONArray();

        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", systemPrompt);
        messages.put(sys);

        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", userMessage);
        messages.put(user);

        body.put("messages", messages);
        body.put("temperature", 0.3);

        URL url = new URL(getEndpoint());
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        conn.setDoOutput(true);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);

        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String responseText = readStream(is);

        Result result = new Result();

        if (code < 200 || code >= 300) {
            result.success = false;
            result.text = "خطا از سرور AI (کد " + code + "): " + responseText;
            // 429 = quota/rate-limit تمام شده، 5xx = مشکل موقت سرور ->
            // این‌ها دلیل خوبی برای امتحان کلید بعدی هستند.
            // 401/403 = کلید نامعتبر/غیرمجاز -> باز هم کلید بعدی را امتحان کن.
            // 400 = درخواست بدشکل -> کلید بعدی هم همین مشکل را خواهد داشت.
            result.shouldRetryNextKey = (code == 429 || code == 401 || code == 403 || code >= 500);
            return result;
        }

        JSONObject json = new JSONObject(responseText);
        JSONArray choices = json.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            result.success = false;
            result.text = "پاسخ نامعتبر از مدل: " + responseText;
            result.shouldRetryNextKey = false;
            return result;
        }
        JSONObject message = choices.getJSONObject(0).optJSONObject("message");
        if (message == null) {
            result.success = false;
            result.text = "پاسخ نامعتبر از مدل.";
            result.shouldRetryNextKey = false;
            return result;
        }
        result.success = true;
        result.text = message.optString("content", "(پاسخ خالی)");
        return result;
    }

    private String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int len;
        while ((len = is.read(chunk)) != -1) {
            buffer.write(chunk, 0, len);
        }
        return buffer.toString("UTF-8");
    }
}
