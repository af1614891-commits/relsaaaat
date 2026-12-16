package com.ahmed.reelscutterstudio;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class GeminiReelAssistant {

    private static final String PREFS_NAME = "reels_studio_prefs_v1";
    private static final String KEY_LAST_MODEL = "last_working_gemini_model";

    private static final String[] PRIORITY_MODELS = new String[]{
            "gemini-3.8-flash",
            "gemini-3.5-flash",
            "gemini-3.0-flash",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.0-flash",
            "gemini-3.8-pro",
            "gemini-2.5-pro"
    };

    public interface StatusListener {
        void onStatus(String message);
    }

    public static List<String> fetchLiveAvailableModels(String apiKey) {
        List<String> found = new ArrayList<>();
        if (apiKey == null || apiKey.trim().isEmpty()) return found;
        String cleanKey = apiKey.replaceAll("\\s+", "").trim();
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://generativelanguage.googleapis.com/v1beta/models?key=" + cleanKey);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) return found;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject root = new JSONObject(sb.toString());
            JSONArray models = root.optJSONArray("models");
            if (models == null) return found;

            for (int i = 0; i < models.length(); i++) {
                JSONObject m = models.optJSONObject(i);
                if (m == null) continue;
                String name = m.optString("name", "").replace("models/", "").trim();
                JSONArray methods = m.optJSONArray("supportedGenerationMethods");
                String methodsStr = methods != null ? methods.toString() : "";
                if (name.startsWith("gemini-")
                        && methodsStr.contains("generateContent")
                        && !name.contains("embedding")
                        && !name.contains("vision")
                        && !name.contains("tts")
                        && !name.contains("image")) {
                    found.add(name);
                }
            }

            Collections.sort(found, new Comparator<String>() {
                @Override
                public int compare(String a, String b) {
                    boolean aFlash = a.contains("flash");
                    boolean bFlash = b.contains("flash");
                    if (aFlash != bFlash) return aFlash ? -1 : 1;
                    return b.compareTo(a);
                }
            });
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
        return found;
    }

    public static ReelModels.GeminiExtractionResult suggestReelSegments(
            Context context,
            String apiKey,
            String transcriptOrNotes,
            long durationMs,
            StatusListener statusListener
    ) {
        return suggestReelSegments(context, apiKey, transcriptOrNotes, durationMs, 55, 90, statusListener);
    }

    public static ReelModels.GeminiExtractionResult suggestReelSegments(
            Context context,
            String apiKey,
            String transcriptOrNotes,
            long durationMs,
            int minTargetSec,
            int maxTargetSec,
            StatusListener statusListener
    ) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            return new ReelModels.GeminiExtractionResult(new ArrayList<>(), "يرجى لصق مفتاح Gemini API أولاً.");
        }
        String cleanKey = apiKey.replaceAll("\\s+", "").trim();
        long durationSec = Math.max(15L, durationMs / 1000L);
        String notes = (transcriptOrNotes == null) ? "" : transcriptOrNotes.trim();
        if (notes.isEmpty()) {
            return new ReelModels.GeminiExtractionResult(new ArrayList<>(), "يرجى إدخال نص تفريغ أو نقاط الفيديو أولاً.");
        }

        int safeMinSec = (int) Math.min(durationSec, Math.max(15, minTargetSec));
        int safeMaxSec = (int) Math.min(durationSec, Math.max(safeMinSec + 10, maxTargetSec));
        int idealSec = (safeMinSec + safeMaxSec) / 2;

        String trimmedNotes = notes.length() > 14000 ? notes.substring(0, 14000) : notes;

        String prompt = "أنت مساعد خبير لتحرير مقاطع Reels عمودية (9:16) بأسلوب بصري ديناميكي متوافق مع سياق كل محاضرة.\n"
                + "مدة الفيديو الكلية: " + durationSec + " ثانية.\n"
                + "النص أو التفريغ الزمني المدخل:\n" + trimmedNotes + "\n\n"
                + "المطلوب بدقة:\n"
                + "1. استخرج أفضل 1 إلى 4 مقاطع دسمة ومكتملة الفكرة والقصة (تبدأ بجملة جاذبة، وتستوفي الشرح أو الدليل أو الحديث بالكامل، وتنتهي بخاتمة واضحة دون بتر).\n"
                + "2. الطول الإلزامي لكل مقطع: يجب أن تتراوح مدة كل مقطع بين " + safeMinSec + " ثانية كحد أدنى و " + safeMaxSec + " ثانية كحد أقصى (المدة المثالية حوالي " + idealSec + " ثانية). لا تختر مقاطع قصيرة أقل من " + safeMinSec + " ثانية طالما مدة الفيديو تسمح بذلك، بل ادمج الجمل المترابطة في نفس الموضوع لتكوين ريل طويل ومُشبع.\n"
                + "3. لكل مقطع، استخرج عنوان المحاضرة الفعلي الموجود في النص أو المناسب لموضوع المقطع (بدون تثبيت عنوان سابق).\n"
                + "4. أعد JSON فقط بصيغة كائن يحتوي على مصفوفة \"reels\" أو مصفوفة مباشرة، وكل عنصر يحتوي على:\n"
                + "- \"index\": رقم المقطع (1 إلى 4)\n"
                + "- \"lectureTitle\": عنوان المحاضرة الفعلي أو موضوع المقطع المستخرج من النص\n"
                + "- \"startSec\": وقت البداية بالثواني (رقم مستخرج بدقة من التوقيت [mm:ss] في النص إن وجد، وإلا 0)\n"
                + "- \"endSec\": وقت النهاية بالثواني (بحيث يكون endSec - startSec بين " + safeMinSec + " و " + safeMaxSec + " ثانية، أو startSec + " + idealSec + " إن لم توجد توقيتات)\n"
                + "- \"reason\": سبب قصير باللغة العربية يوضح الفكرة الكاملة للمقطع\n"
                + "- \"captionText\": النص العربي الكامل للمقطع المختار مضبوطاً ومناسباً للتقسيم إلى مجموعات 2 إلى 4 كلمات (واحفظ الآيات القرآنية بين «...» أو ﴿...﴾ إن وجدت)";

        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String lastGood = prefs.getString(KEY_LAST_MODEL, "");

        if (statusListener != null) {
            statusListener.onStatus("جاري فحص نماذج Gemini المتاحة لمفتاحك...");
        }
        List<String> discovered = fetchLiveAvailableModels(cleanKey);

        Set<String> modelQueue = new LinkedHashSet<>();
        if (lastGood != null && !lastGood.trim().isEmpty()) {
            modelQueue.add(lastGood.trim());
        }
        for (String m : PRIORITY_MODELS) {
            modelQueue.add(m);
        }
        for (String m : discovered) {
            modelQueue.add(m);
        }

        StringBuilder errorSummary = new StringBuilder();
        try {
            JSONObject payload = new JSONObject();
            JSONArray parts = new JSONArray().put(new JSONObject().put("text", prompt));
            JSONArray contents = new JSONArray().put(new JSONObject().put("parts", parts));
            payload.put("contents", contents);
            payload.put("generationConfig", new JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("temperature", 0.3));
            String payloadJson = payload.toString();

            int attemptNum = 0;
            int totalModels = modelQueue.size();
            for (String modelName : modelQueue) {
                attemptNum++;
                if (statusListener != null) {
                    statusListener.onStatus("محاولة (" + attemptNum + "/" + totalModels + ") عبر النموذج: " + modelName + " ...");
                }
                String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" + modelName + ":generateContent?key=" + cleanKey;
                AttemptOutcome outcome = executeRequest(endpoint, payloadJson);

                if (outcome.suggestions != null && !outcome.suggestions.isEmpty()) {
                    prefs.edit().putString(KEY_LAST_MODEL, modelName).apply();
                    if (statusListener != null) {
                        statusListener.onStatus("تم الاستخراج بنجاح عبر النموذج: " + modelName);
                    }
                    return new ReelModels.GeminiExtractionResult(outcome.suggestions, "");
                }

                if (outcome.isInvalidKey) {
                    return new ReelModels.GeminiExtractionResult(new ArrayList<>(), outcome.error);
                }

                if (outcome.error != null && !outcome.error.isEmpty()) {
                    errorSummary.append("• ").append(modelName).append(": ").append(outcome.error).append("\n");
                }
                if (statusListener != null) {
                    statusListener.onStatus("النموذج " + modelName + " غير متاح حالياً ← جاري التبديل تلقائياً...");
                }
            }
        } catch (Throwable err) {
            return new ReelModels.GeminiExtractionResult(new ArrayList<>(), "خطأ في الاتصال: " + err.getMessage());
        }

        String finalErr = errorSummary.length() > 0
                ? "تعذر الاستخراج بعد تجربة جميع النماذج:\n" + errorSummary.toString().trim()
                : "تعذر الاتصال بخدمة Gemini API.";
        return new ReelModels.GeminiExtractionResult(new ArrayList<>(), finalErr);
    }

    private static class AttemptOutcome {
        final int httpCode;
        final List<ReelModels.GeminiSuggestion> suggestions;
        final String error;
        final boolean isInvalidKey;

        AttemptOutcome(int httpCode, List<ReelModels.GeminiSuggestion> suggestions, String error, boolean isInvalidKey) {
            this.httpCode = httpCode;
            this.suggestions = suggestions;
            this.error = error;
            this.isInvalidKey = isInvalidKey;
        }
    }

    private static AttemptOutcome executeRequest(String endpoint, String payloadJson) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(45000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            try (OutputStreamWriter writer = new OutputStreamWriter(conn.getOutputStream(), StandardCharsets.UTF_8)) {
                writer.write(payloadJson);
                writer.flush();
            }

            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code <= 299) ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
            }
            String responseBody = sb.toString();

            if (code < 200 || code > 299) {
                String apiMsg = extractGoogleApiError(responseBody);
                boolean badKey = (code == 400 || code == 403)
                        && (responseBody.contains("API_KEY_INVALID") || apiMsg.toLowerCase().contains("api key not valid"));
                String shortErr = formatHttpErrorArabic(code, apiMsg);
                return new AttemptOutcome(code, new ArrayList<>(), shortErr, badKey);
            }

            JSONObject root = new JSONObject(responseBody);
            JSONArray candidates = root.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                return new AttemptOutcome(code, new ArrayList<>(), "استجابة فارغة من المرشحين", false);
            }

            JSONObject content = candidates.optJSONObject(0).optJSONObject("content");
            if (content == null) {
                return new AttemptOutcome(code, new ArrayList<>(), "محتوى فارغ", false);
            }

            JSONArray parts = content.optJSONArray("parts");
            if (parts == null || parts.length() == 0) {
                return new AttemptOutcome(code, new ArrayList<>(), "بدون أجزاء نصية", false);
            }

            String rawText = parts.optJSONObject(0).optString("text", "").trim();
            if (rawText.isEmpty()) {
                return new AttemptOutcome(code, new ArrayList<>(), "نص فارغ", false);
            }

            List<ReelModels.GeminiSuggestion> parsed = parseFlexibleJson(rawText);
            if (parsed.isEmpty()) {
                return new AttemptOutcome(code, new ArrayList<>(), "تعذر تحليل JSON المقاطع", false);
            }
            return new AttemptOutcome(code, parsed, "", false);
        } catch (Throwable e) {
            return new AttemptOutcome(-1, new ArrayList<>(), "خطأ شبكة: " + e.getMessage(), false);
        } finally {
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
        }
    }

    private static List<ReelModels.GeminiSuggestion> parseFlexibleJson(String rawText) throws Exception {
        String cleaned = rawText.trim();
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.replaceFirst("^```[a-zA-Z]*\\s*", "");
            if (cleaned.endsWith("```")) {
                cleaned = cleaned.substring(0, cleaned.length() - 3).trim();
            }
        }

        JSONArray arr = null;
        if (cleaned.startsWith("[")) {
            arr = new JSONArray(cleaned);
        } else if (cleaned.startsWith("{")) {
            JSONObject obj = new JSONObject(cleaned);
            String[] knownKeys = new String[]{"reels", "segments", "clips", "items", "candidates"};
            for (String k : knownKeys) {
                if (obj.has(k) && obj.optJSONArray(k) != null) {
                    arr = obj.optJSONArray(k);
                    break;
                }
            }
            if (arr == null) {
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    JSONArray candidateArr = obj.optJSONArray(k);
                    if (candidateArr != null) {
                        arr = candidateArr;
                        break;
                    }
                }
            }
            if (arr == null && obj.has("captionText")) {
                arr = new JSONArray().put(obj);
            }
        } else {
            int firstBracket = cleaned.indexOf('[');
            int lastBracket = cleaned.lastIndexOf(']');
            if (firstBracket >= 0 && lastBracket > firstBracket) {
                arr = new JSONArray(cleaned.substring(firstBracket, lastBracket + 1));
            }
        }

        List<ReelModels.GeminiSuggestion> parsed = new ArrayList<>();
        if (arr == null) return parsed;

        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            int idx = item.optInt("index", i + 1);
            long startMs = parseFlexibleTimeMs(item, "startSec", "startTime", -1L);
            long endMs = parseFlexibleTimeMs(item, "endSec", "endTime", -1L);
            String reason = item.optString("reason", "مقطع مرشح بواسطة Gemini").trim();
            String lectureTitle = item.optString("lectureTitle", item.optString("title", item.optString("topic", ""))).trim();
            String captionText = item.optString("captionText", "").trim();
            if (captionText.isEmpty()) {
                captionText = item.optString("text", "").trim();
            }
            if (!captionText.isEmpty()) {
                parsed.add(new ReelModels.GeminiSuggestion(idx, startMs, endMs, reason, captionText, lectureTitle));
            }
        }
        return parsed;
    }

    private static long parseFlexibleTimeMs(JSONObject item, String secKey, String strKey, long fallbackMs) {
        if (item.has(secKey)) {
            Object raw = item.opt(secKey);
            if (raw instanceof Number) {
                double sec = ((Number) raw).doubleValue();
                if (sec >= 0.0) return (long) (sec * 1000.0);
            } else if (raw instanceof String) {
                return ReelModels.parseTimestampToMs((String) raw, fallbackMs);
            }
        }
        if (item.has(strKey)) {
            return ReelModels.parseTimestampToMs(item.optString(strKey, ""), fallbackMs);
        }
        return fallbackMs;
    }

    private static String extractGoogleApiError(String responseBody) {
        if (responseBody == null || responseBody.trim().isEmpty()) return "";
        try {
            JSONObject root = new JSONObject(responseBody);
            JSONObject err = root.optJSONObject("error");
            if (err != null) {
                String msg = err.optString("message", "").trim();
                String status = err.optString("status", "").trim();
                if (!status.isEmpty() && !msg.isEmpty()) return status + ": " + msg;
                if (!msg.isEmpty()) return msg;
            }
        } catch (Throwable ignored) {
        }
        return responseBody.length() > 120 ? responseBody.substring(0, 120) : responseBody;
    }

    private static String formatHttpErrorArabic(int code, String apiMsg) {
        if (code == 400 || code == 403) {
            return "مفتاح غير صالح أو غير مصرح (HTTP " + code + ")";
        } else if (code == 404) {
            return "النموذج غير متاح (404)";
        } else if (code == 429) {
            return "مشغول / حد الاستخدام (429)";
        } else if (code >= 500) {
            return "ضغط سيرفر (" + code + ")";
        }
        return "HTTP " + code + (apiMsg.isEmpty() ? "" : " - " + apiMsg);
    }
}
