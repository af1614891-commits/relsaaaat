package com.ahmed.reelscutterstudio;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ReelModels {

    public static final String DEFAULT_SPEAKER_NAME = "د / أحمد يحيى إسماعيل";
    public static final String DEFAULT_LECTURE_TITLE = "محاضرة د / أحمد يحيى إسماعيل";

    public static class CaptionChunk {
        public final String text;
        public final boolean isQuran;
        public final int sceneVariant;
        public final long startMs;
        public final long endMs;

        public CaptionChunk(String text, boolean isQuran, int sceneVariant, long startMs, long endMs) {
            this.text = text;
            this.isQuran = isQuran;
            this.sceneVariant = sceneVariant;
            this.startMs = startMs;
            this.endMs = endMs;
        }
    }

    public static class GeminiSuggestion {
        public final int index;
        public final long startMs;
        public final long endMs;
        public final String reason;
        public final String captionText;
        public final String lectureTitle;

        public GeminiSuggestion(int index, long startMs, long endMs, String reason, String captionText) {
            this(index, startMs, endMs, reason, captionText, "");
        }

        public GeminiSuggestion(int index, long startMs, long endMs, String reason, String captionText, String lectureTitle) {
            this.index = index;
            this.startMs = startMs;
            this.endMs = endMs;
            this.reason = reason;
            this.captionText = captionText;
            this.lectureTitle = (lectureTitle != null) ? lectureTitle.trim() : "";
        }
    }

    public static class GeminiExtractionResult {
        public final List<GeminiSuggestion> suggestions;
        public final String errorMessage;

        public GeminiExtractionResult(List<GeminiSuggestion> suggestions, String errorMessage) {
            this.suggestions = (suggestions != null) ? suggestions : new ArrayList<>();
            this.errorMessage = (errorMessage != null) ? errorMessage : "";
        }

        public boolean isSuccess() {
            return !suggestions.isEmpty();
        }
    }

    public static class ReelCandidate {
        public final String id;
        public long startMs;
        public long endMs;
        public final int score;
        public final String reason;
        public final String captionText;
        public String lectureTitle;
        public String speakerName;
        public List<CaptionChunk> chunks;
        public boolean selected;

        public ReelCandidate(
                String id,
                long startMs,
                long endMs,
                int score,
                String reason,
                String captionText,
                List<CaptionChunk> chunks,
                boolean selected
        ) {
            this(id, startMs, endMs, score, reason, captionText, DEFAULT_LECTURE_TITLE, DEFAULT_SPEAKER_NAME, chunks, selected);
        }

        public ReelCandidate(
                String id,
                long startMs,
                long endMs,
                int score,
                String reason,
                String captionText,
                String lectureTitle,
                String speakerName,
                List<CaptionChunk> chunks,
                boolean selected
        ) {
            this.id = id;
            this.startMs = startMs;
            this.endMs = endMs;
            this.score = score;
            this.reason = reason;
            this.captionText = captionText;
            this.lectureTitle = (lectureTitle == null || lectureTitle.trim().isEmpty())
                    ? DEFAULT_LECTURE_TITLE : lectureTitle.trim();
            this.speakerName = (speakerName == null || speakerName.trim().isEmpty())
                    ? DEFAULT_SPEAKER_NAME : speakerName.trim();
            this.chunks = chunks;
            this.selected = selected;
        }

        public void extendEndByMs(long extraMs, long maxVideoDurationMs) {
            long newEnd = Math.min(maxVideoDurationMs, this.endMs + extraMs);
            if (newEnd > this.endMs) {
                this.endMs = newEnd;
                this.chunks = buildChunks(this.captionText, this.startMs, this.endMs);
            }
        }
    }

    public static class RenderedClipResult {
        public final String clipId;
        public final String label;
        public final String outputPath;
        public final long durationSec;

        public RenderedClipResult(String clipId, String label, String outputPath, long durationSec) {
            this.clipId = clipId;
            this.label = label;
            this.outputPath = outputPath;
            this.durationSec = durationSec;
        }
    }

    private static final Pattern QURAN_PATTERN = Pattern.compile("(«[^»]+»|﴿[^﴾]+﴾)");

    public static String inferLectureTitle(String explicitTitle, String notes, String captionText, String reason) {
        if (explicitTitle != null && !explicitTitle.trim().isEmpty()) {
            return cleanTitleCandidate(explicitTitle.trim());
        }
        if (notes != null && !notes.trim().isEmpty()) {
            String[] lines = notes.split("\r?\n");
            for (String rawLine : lines) {
                String line = rawLine.trim();
                if (line.isEmpty()) continue;
                // Remove leading timestamp tags like [00:12] or 00:12
                line = line.replaceAll("^\\[?[0-9]{1,2}:[0-9]{2}(?::[0-9]{2})?\\]?\\s*", "").trim();
                if (line.isEmpty()) continue;
                if (line.startsWith("عنوان") || line.startsWith("محاضرة") || line.startsWith("موضوع") || line.contains("عنوان المحاضرة")) {
                    String cleaned = line.replaceFirst("^(عنوان\\s*المحاضرة|العنوان|الموضوع|محاضرة)\\s*[:\\-–—]?\\s*", "").trim();
                    if (!cleaned.isEmpty()) {
                        return cleanTitleCandidate(cleaned);
                    }
                }
                if (lines.length >= 2 && line.length() >= 4 && line.length() <= 68 && !line.endsWith(".") && !line.endsWith("؟")) {
                    return cleanTitleCandidate(line);
                }
                break;
            }
        }
        if (reason != null && !reason.trim().isEmpty()) {
            String r = reason.trim();
            if (r.length() <= 55) return cleanTitleCandidate(r);
        }
        if (captionText != null && !captionText.trim().isEmpty()) {
            String[] words = captionText.trim().split("\\s+");
            int take = Math.min(5, words.length);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < take; i++) {
                if (i > 0) sb.append(' ');
                sb.append(words[i]);
            }
            return cleanTitleCandidate(sb.toString());
        }
        return DEFAULT_LECTURE_TITLE;
    }

    private static String cleanTitleCandidate(String s) {
        String out = s.replaceAll("[«»﴿﴾\\[\\]]", "").trim();
        if (out.length() > 52) {
            out = out.substring(0, 50).trim() + "...";
        }
        return out.isEmpty() ? DEFAULT_LECTURE_TITLE : out;
    }

    public static List<CaptionChunk> buildChunks(String rawText, long startMs, long endMs) {
        String cleaned = rawText == null ? "" : rawText.trim().replaceAll("\\s+", " ");
        String sourceText = cleaned.isEmpty() ? "كلام مؤثر وواضح مع تدبر ومعنى متكامل" : cleaned;

        List<String> phrases = new ArrayList<>();
        List<Boolean> flags = new ArrayList<>();

        Matcher matcher = QURAN_PATTERN.matcher(sourceText);
        int lastIndex = 0;
        while (matcher.find()) {
            if (matcher.start() > lastIndex) {
                String plain = sourceText.substring(lastIndex, matcher.start()).trim();
                for (String grp : splitIntoNaturalShortGroups(plain)) {
                    phrases.add(grp);
                    flags.add(false);
                }
            }
            String quran = matcher.group().trim();
            for (String grp : splitIntoNaturalShortGroups(quran)) {
                phrases.add(grp);
                flags.add(true);
            }
            lastIndex = matcher.end();
        }
        if (lastIndex < sourceText.length()) {
            String tail = sourceText.substring(lastIndex).trim();
            for (String grp : splitIntoNaturalShortGroups(tail)) {
                phrases.add(grp);
                flags.add(false);
            }
        }
        if (phrases.isEmpty()) {
            phrases.add("نقطة مركزة قصيرة");
            flags.add(false);
        }

        double[] weights = new double[phrases.size()];
        double totalWeight = 0.0;
        for (int i = 0; i < phrases.size(); i++) {
            double w = computePhraseSpeechWeight(phrases.get(i), flags.get(i));
            weights[i] = w;
            totalWeight += w;
        }
        if (totalWeight <= 0.0) {
            totalWeight = phrases.size();
        }

        long safeDuration = Math.max(1500L, endMs - startMs);
        List<CaptionChunk> result = new ArrayList<>();
        long cursorMs = startMs;

        for (int i = 0; i < phrases.size(); i++) {
            long cStart = cursorMs;
            long cEnd;
            if (i == phrases.size() - 1) {
                cEnd = endMs;
            } else {
                long sliceMs = Math.max(450L, Math.round((weights[i] / totalWeight) * safeDuration));
                long remainingChunks = phrases.size() - 1 - i;
                long maxAllowedEnd = endMs - (remainingChunks * 400L);
                cEnd = Math.min(Math.max(cStart + 450L, maxAllowedEnd), cStart + sliceMs);
            }
            int sceneVariant = computeSceneVariant(phrases.get(i), flags.get(i), i);
            result.add(new CaptionChunk(
                    phrases.get(i),
                    flags.get(i),
                    sceneVariant,
                    cStart,
                    Math.max(cStart + 400L, cEnd)
            ));
            cursorMs = cEnd;
        }
        return result;
    }

    private static double computePhraseSpeechWeight(String phrase, boolean isQuran) {
        if (phrase == null || phrase.trim().isEmpty()) return 8.0;
        String t = phrase.trim();
        String[] words = t.split("\\s+");
        int letterCount = 0;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (Character.isLetterOrDigit(ch)) {
                letterCount++;
            }
        }
        double weight = Math.max(6.0, letterCount) + (words.length * 3.5);
        char lastChar = t.charAt(t.length() - 1);
        if (lastChar == '.' || lastChar == '؟' || lastChar == '?' || lastChar == '!') {
            weight += 5.5;
        } else if (lastChar == '،' || lastChar == ',' || lastChar == '؛' || lastChar == ':' || lastChar == '»' || lastChar == '﴾') {
            weight += 3.0;
        }
        if (isQuran) {
            weight *= 1.18;
        }
        return weight;
    }

    private static int computeSceneVariant(String phrase, boolean isQuran, int index) {
        if (isQuran) return 1;
        if (phrase == null) return 0;
        String p = phrase.trim();

        if (p.contains("؟") || p.contains("?") || containsAny(p, "تخيل", "لماذا", "كيف", "هل", "إيه", "ليه", "يكفي")) {
            return 6;
        }
        if (containsAny(p, "عتق", "نار", "حفظ", "أمان", "نجاة", "ملائكة", "محروم", "حرم", "اتحرم", "الشرطة", "قبر", "سلسلة", "فرار", "ملجأ")) {
            return 8;
        }
        if (containsAny(p, "ميزان", "حسنات", "سيئات", "أجر", "ثواب", "قيمة", "مقارنة", "مضاعفة", "ستة مليون", "أموال", "فلوس", "جواز", "خلفة", "وظيفة", "سباق", "سرعة", "مجهود")) {
            return 3;
        }
        if (containsAny(p, "عمر", "وقت", "سنة", "سنين", "ساعة", "ليلة", "القدر", "ألف شهر", "أيام", "لحظة", "الدنيا", "الآخرة", "تسويف", "انتظر", "يوم")) {
            return 2;
        }
        if (containsAny(p, "نور", "هداية", "فجر", "ضياء", "إيمان", "صلاة", "قيام", "رمضان", "عشر", "الأواخر", "استجيبوا", "توبة")) {
            return 4;
        }
        if (containsAny(p, "خطوة", "خطة", "طريق", "عمل", "اجتهد", "أيقظ", "نشجع", "نمشي", "أول", "ثاني", "1", "2", "3", "مبادرة", "امتثال")) {
            return 5;
        }
        if (containsAny(p, "كتاب", "سورة", "حديث", "علم", "علماء", "نعلم", "آية", "قرآن", "سمى", "كلام الله", "السعدي", "تفسير")) {
            return 7;
        }
        if (containsAny(p, "قلب", "روح", "حياة", "نفس", "رحمة", "خشوع", "أهل", "ولادنا", "إخواتنا", "نفسيته")) {
            return 9;
        }
        int[] fallbackCycle = new int[]{0, 4, 5, 7};
        return fallbackCycle[Math.abs(index) % fallbackCycle.length];
    }

    private static boolean containsAny(String text, String... tokens) {
        for (String t : tokens) {
            if (text.contains(t)) return true;
        }
        return false;
    }

    private static List<String> splitIntoNaturalShortGroups(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.trim().isEmpty()) return out;
        String[] rawWords = text.trim().split("\\s+");
        List<String> words = new ArrayList<>();
        for (String w : rawWords) {
            if (!w.trim().isEmpty()) words.add(w.trim());
        }

        List<String> current = new ArrayList<>();
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            current.add(w);
            boolean endsWithMajorPunct = endsWithBreakPunctuation(w);
            int remainingAfter = words.size() - 1 - i;

            if (endsWithMajorPunct && current.size() >= 2) {
                out.add(joinWords(current));
                current.clear();
            } else if (current.size() == 3 && remainingAfter != 1) {
                out.add(joinWords(current));
                current.clear();
            } else if (current.size() >= 4) {
                out.add(joinWords(current));
                current.clear();
            }
        }
        if (!current.isEmpty()) {
            String joinedTail = joinWords(current).trim();
            boolean hasRealLetters = false;
            for (int k = 0; k < joinedTail.length(); k++) {
                if (Character.isLetterOrDigit(joinedTail.charAt(k))) {
                    hasRealLetters = true;
                    break;
                }
            }
            if (!hasRealLetters && !out.isEmpty()) {
                String prev = out.get(out.size() - 1);
                out.set(out.size() - 1, prev + joinedTail);
            } else if (current.size() == 1 && !out.isEmpty()) {
                String prev = out.get(out.size() - 1);
                String[] prevWords = prev.split("\\s+");
                if (prevWords.length <= 4) {
                    out.set(out.size() - 1, prev + " " + current.get(0));
                } else {
                    out.add(current.get(0));
                }
            } else {
                out.add(joinedTail);
            }
        }
        return out;
    }

    private static boolean endsWithBreakPunctuation(String w) {
        if (w == null || w.isEmpty()) return false;
        char c = w.charAt(w.length() - 1);
        return c == '.' || c == '،' || c == ',' || c == '؟' || c == '?' || c == '!' || c == '؛' || c == ':';
    }

    private static String joinWords(List<String> words) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(words.get(i));
        }
        return sb.toString();
    }

    public static String formatTime(long ms) {
        long totalSec = Math.max(0L, ms / 1000L);
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    public static long parseTimestampToMs(String value, long fallbackMs) {
        if (value == null) return fallbackMs;
        String clean = value.trim().replace("[", "").replace("]", "");
        if (clean.isEmpty()) return fallbackMs;
        try {
            if (clean.contains(":")) {
                String[] parts = clean.split(":");
                if (parts.length == 2) {
                    long m = Long.parseLong(parts[0].trim());
                    long s = Long.parseLong(parts[1].trim());
                    return (m * 60L + s) * 1000L;
                } else if (parts.length == 3) {
                    long h = Long.parseLong(parts[0].trim());
                    long m = Long.parseLong(parts[1].trim());
                    long s = Long.parseLong(parts[2].trim());
                    return (h * 3600L + m * 60L + s) * 1000L;
                }
            }
            double sec = Double.parseDouble(clean);
            return (long) (sec * 1000.0);
        } catch (Throwable ignored) {
            return fallbackMs;
        }
    }

    public static List<ReelCandidate> buildCandidatesFromGemini(
            List<GeminiSuggestion> suggestions,
            long durationMs
    ) {
        return buildCandidatesFromGemini(suggestions, durationMs, 55, 90, "");
    }

    public static List<ReelCandidate> buildCandidatesFromGemini(
            List<GeminiSuggestion> suggestions,
            long durationMs,
            int minTargetSec,
            int maxTargetSec
    ) {
        return buildCandidatesFromGemini(suggestions, durationMs, minTargetSec, maxTargetSec, "");
    }

    public static List<ReelCandidate> buildCandidatesFromGemini(
            List<GeminiSuggestion> suggestions,
            long durationMs,
            int minTargetSec,
            int maxTargetSec,
            String sourceNotes
    ) {
        List<ReelCandidate> list = new ArrayList<>();
        if (suggestions == null || suggestions.isEmpty()) return list;

        long safeDuration = Math.max(15_000L, durationMs);
        long minClipMs = Math.min(safeDuration, Math.max(15_000L, minTargetSec * 1000L));
        long maxClipMs = Math.min(safeDuration, Math.max(minClipMs + 5_000L, maxTargetSec * 1000L));
        long idealClipMs = Math.min(safeDuration, (minClipMs + maxClipMs) / 2L);

        int count = Math.min(4, suggestions.size());
        long fallbackSliceMs = Math.max(minClipMs, Math.min(idealClipMs, safeDuration / count));

        for (int i = 0; i < count; i++) {
            GeminiSuggestion s = suggestions.get(i);
            long start;
            long end;
            if (s.endMs > s.startMs && s.startMs >= 0L) {
                start = Math.min(Math.max(0L, safeDuration - minClipMs), s.startMs);
                end = Math.min(safeDuration, s.endMs);
                if (end - start < minClipMs) {
                    end = Math.min(safeDuration, start + minClipMs);
                    if (end - start < minClipMs && start > 0L) {
                        start = Math.max(0L, end - minClipMs);
                    }
                }
            } else {
                long maxStart = Math.max(0L, safeDuration - minClipMs);
                start = Math.min(maxStart, i * fallbackSliceMs);
                end = Math.min(safeDuration, start + idealClipMs);
            }

            String reason = (s.reason == null || s.reason.trim().isEmpty())
                    ? "مقطع مرشح عبر Gemini بأسلوب متكامل"
                    : s.reason.trim();
            String caption = (s.captionText == null || s.captionText.trim().isEmpty())
                    ? "مقطع مختار عبر Gemini"
                    : s.captionText.trim();
            String title = inferLectureTitle(s.lectureTitle, sourceNotes, caption, reason);
            int score = Math.max(78, Math.min(97, 95 - i * 3));
            list.add(new ReelCandidate(
                    "REEL_" + (i + 1),
                    start,
                    end,
                    score,
                    reason,
                    caption,
                    title,
                    DEFAULT_SPEAKER_NAME,
                    buildChunks(caption, start, end),
                    i == 0
            ));
        }
        return list;
    }
}
