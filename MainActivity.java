package com.ahmed.reelscutterstudio;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_PICK_VIDEO = 101;
    private static final String CURRENT_VERSION = "1.1.0";
    private static final String PREFS_NAME = "reels_studio_prefs_v1";
    private static final String KEY_API = "saved_gemini_api_key";
    private static final String KEY_TRANSCRIPT = "saved_transcript_text";
    private static final String KEY_LENGTH_MODE = "saved_reel_length_mode";

    // Duration presets: 0 = Short (25-40s), 1 = Medium (40-60s), 2 = Long & Complete (55-90s, default)
    private int selectedLengthMode = 2;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private Uri selectedVideoUri = null;
    private long videoDurationMs = 0L;
    private final List<ReelModels.ReelCandidate> candidates = new ArrayList<>();

    private Button pickVideoBtn;
    private EditText apiKeyInput;
    private LinearLayout instantDotsRow;
    private TextView instantStatusText;
    private TextView instantDotsText;
    private EditText transcriptInput;
    private Button lenShortBtn;
    private Button lenMediumBtn;
    private Button lenLongBtn;
    private Button extractBtn;
    private TextView statusBox;
    private TextView candidatesHeader;
    private LinearLayout candidatesContainer;
    private ProgressBar renderProgressBar;
    private Button renderBtn;
    private TextView resultsHeader;
    private LinearLayout resultsContainer;
    private Button checkModelsBtn;

    private boolean isBusy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestMediaPermissionsIfNeeded();

        ScrollView scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(Color.parseColor("#0B1120"));
        scrollView.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, dp(28));
        scrollView.addView(root);

        // Header Row
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleCol.setLayoutParams(titleParams);

        TextView appTitle = new TextView(this);
        appTitle.setText("Reels Cutter Studio");
        appTitle.setTextColor(Color.WHITE);
        appTitle.setTextSize(22f);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(appTitle);

        TextView subTitle = new TextView(this);
        subTitle.setText("إصدار 1.1.0 • النور الهادي • رندر سريع • ريلزات طويلة ومشبعة");
        subTitle.setTextColor(Color.parseColor("#34D399"));
        subTitle.setTextSize(12f);
        titleCol.addView(subTitle);

        headerRow.addView(titleCol);

        checkModelsBtn = createStyledButton("فحص النماذج", "#1E293B", "#38BDF8");
        checkModelsBtn.setOnClickListener(v -> runModelsCheck());
        headerRow.addView(checkModelsBtn);
        root.addView(headerRow);

        addSpacer(root, 14);

        // Main Input Card
        LinearLayout inputCard = createCard();
        root.addView(inputCard);

        pickVideoBtn = createStyledButton("اختيار الفيديو من الهاتف", "#38BDF8", "#06131E");
        pickVideoBtn.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("video/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQ_PICK_VIDEO);
        });
        inputCard.addView(pickVideoBtn);

        addSpacer(inputCard, 12);

        TextView apiLabel = new TextView(this);
        apiLabel.setText("مفتاح Gemini API (تبديل تلقائي ذكي بين جميع الإصدارات)");
        apiLabel.setTextColor(Color.parseColor("#CBD5E1"));
        apiLabel.setTextSize(13f);
        inputCard.addView(apiLabel);

        addSpacer(inputCard, 4);

        apiKeyInput = createStyledEditText("ألصق مفتاح Gemini API هنا...", true);
        inputCard.addView(apiKeyInput);

        instantDotsRow = new LinearLayout(this);
        instantDotsRow.setOrientation(LinearLayout.HORIZONTAL);
        instantDotsRow.setGravity(Gravity.CENTER_VERTICAL);
        instantDotsRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams dotsRowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        dotsRowParams.topMargin = dp(6);
        instantDotsRow.setLayoutParams(dotsRowParams);

        instantStatusText = new TextView(this);
        instantStatusText.setTextColor(Color.parseColor("#34D399"));
        instantStatusText.setTextSize(12f);
        instantStatusText.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        instantDotsRow.addView(instantStatusText);

        instantDotsText = new TextView(this);
        instantDotsText.setTextColor(Color.parseColor("#FBBF24"));
        instantDotsText.setTextSize(18f);
        instantDotsText.setTypeface(Typeface.DEFAULT_BOLD);
        instantDotsRow.addView(instantDotsText);
        inputCard.addView(instantDotsRow);

        apiKeyInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                String trimmed = (s == null) ? "" : s.toString().trim();
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putString(KEY_API, trimmed).apply();

                if (trimmed.isEmpty()) {
                    instantDotsRow.setVisibility(View.GONE);
                } else {
                    int dotsCount = trimmed.length() < 10 ? 1 : (trimmed.length() < 22 ? 2 : 3);
                    StringBuilder dots = new StringBuilder();
                    for (int i = 0; i < dotsCount; i++) dots.append('•');
                    dots.append(" •");
                    instantStatusText.setText("تم حفظ المفتاح تلقائياً • التبديل الذكي مفعّل");
                    instantDotsText.setText(dots.toString());
                    instantDotsRow.setVisibility(View.VISIBLE);
                }
                refreshButtonsState();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        addSpacer(inputCard, 12);

        TextView transcriptLabel = new TextView(this);
        transcriptLabel.setText("نص تفريغ أو نقاط الفيديو (ضع الآيات بين «...» أو ﴿...﴾)");
        transcriptLabel.setTextColor(Color.parseColor("#CBD5E1"));
        transcriptLabel.setTextSize(13f);
        inputCard.addView(transcriptLabel);

        addSpacer(inputCard, 4);

        transcriptInput = createStyledEditText("اكتب التفريغ أو النقاط هنا (يمكن تضمين توقيتات [mm:ss])...", false);
        transcriptInput.setMinLines(4);
        transcriptInput.setMaxLines(8);
        transcriptInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                String txt = (s == null) ? "" : s.toString();
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putString(KEY_TRANSCRIPT, txt).apply();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });
        inputCard.addView(transcriptInput);

        addSpacer(inputCard, 12);

        // Target Reel Length Selector Row
        TextView lengthLabel = new TextView(this);
        lengthLabel.setText("مدة الريلز المطلوبة من Gemini:");
        lengthLabel.setTextColor(Color.parseColor("#CBD5E1"));
        lengthLabel.setTextSize(13f);
        inputCard.addView(lengthLabel);

        addSpacer(inputCard, 6);

        LinearLayout lengthRow = new LinearLayout(this);
        lengthRow.setOrientation(LinearLayout.HORIZONTAL);
        lengthRow.setGravity(Gravity.CENTER_VERTICAL);

        lenShortBtn = createLengthChipButton("قصير (25–40ث)");
        lenMediumBtn = createLengthChipButton("متوسط (40–60ث)");
        lenLongBtn = createLengthChipButton("طويل ومشبع (55–90ث)");

        lenShortBtn.setOnClickListener(v -> setLengthMode(0));
        lenMediumBtn.setOnClickListener(v -> setLengthMode(1));
        lenLongBtn.setOnClickListener(v -> setLengthMode(2));

        LinearLayout.LayoutParams chipLp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        chipLp1.leftMargin = dp(4);
        lenShortBtn.setLayoutParams(chipLp1);

        LinearLayout.LayoutParams chipLp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        chipLp2.leftMargin = dp(4);
        chipLp2.rightMargin = dp(4);
        lenMediumBtn.setLayoutParams(chipLp2);

        LinearLayout.LayoutParams chipLp3 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f);
        chipLp3.rightMargin = dp(4);
        lenLongBtn.setLayoutParams(chipLp3);

        lengthRow.addView(lenShortBtn);
        lengthRow.addView(lenMediumBtn);
        lengthRow.addView(lenLongBtn);
        inputCard.addView(lengthRow);

        addSpacer(inputCard, 12);

        extractBtn = createStyledButton("استخراج الفيديوهات عبر Gemini", "#F59E0B", "#111827");
        extractBtn.setOnClickListener(v -> runGeminiExtraction());
        inputCard.addView(extractBtn);

        addSpacer(root, 12);

        // Status Card
        statusBox = new TextView(this);
        statusBox.setText("جاهز: اختيار مقاطع طويلة مكتملة الفكرة (55–90 ثانية) + إمكانية تمديد أي مقطع +15 ثانية + رندر سريع بالهاردوير.");
        statusBox.setTextColor(Color.parseColor("#E2E8F0"));
        statusBox.setTextSize(13f);
        statusBox.setPadding(dp(14), dp(14), dp(14), dp(14));
        statusBox.setBackground(createRoundBg("#111827", "#1E293B", 14));
        root.addView(statusBox);

        addSpacer(root, 14);

        // Candidates Section
        candidatesHeader = new TextView(this);
        candidatesHeader.setTextColor(Color.WHITE);
        candidatesHeader.setTextSize(16f);
        candidatesHeader.setTypeface(Typeface.DEFAULT_BOLD);
        candidatesHeader.setVisibility(View.GONE);
        root.addView(candidatesHeader);

        candidatesContainer = new LinearLayout(this);
        candidatesContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(candidatesContainer);

        renderProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        renderProgressBar.setMax(100);
        renderProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8)
        );
        pbParams.topMargin = dp(8);
        pbParams.bottomMargin = dp(8);
        renderProgressBar.setLayoutParams(pbParams);
        root.addView(renderProgressBar);

        renderBtn = createStyledButton("رندر وحفظ في المعرض", "#10B981", "#042F2E");
        renderBtn.setVisibility(View.GONE);
        renderBtn.setOnClickListener(v -> runRenderSelected());
        root.addView(renderBtn);

        addSpacer(root, 14);

        // Rendered Results Section
        resultsHeader = new TextView(this);
        resultsHeader.setText("الفيديوهات الجاهزة");
        resultsHeader.setTextColor(Color.parseColor("#34D399"));
        resultsHeader.setTextSize(16f);
        resultsHeader.setTypeface(Typeface.DEFAULT_BOLD);
        resultsHeader.setVisibility(View.GONE);
        root.addView(resultsHeader);

        resultsContainer = new LinearLayout(this);
        resultsContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(resultsContainer);

        setContentView(scrollView);
        restoreSavedInputs();
        updateLengthChipsVisuals();
        refreshButtonsState();
    }

    private void setLengthMode(int mode) {
        selectedLengthMode = mode;
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putInt(KEY_LENGTH_MODE, mode).apply();
        updateLengthChipsVisuals();
    }

    private int getMinTargetSec() {
        if (selectedLengthMode == 0) return 25;
        if (selectedLengthMode == 1) return 40;
        return 55;
    }

    private int getMaxTargetSec() {
        if (selectedLengthMode == 0) return 40;
        if (selectedLengthMode == 1) return 60;
        return 90;
    }

    private void updateLengthChipsVisuals() {
        styleSingleLengthChip(lenShortBtn, selectedLengthMode == 0);
        styleSingleLengthChip(lenMediumBtn, selectedLengthMode == 1);
        styleSingleLengthChip(lenLongBtn, selectedLengthMode == 2);
    }

    private void styleSingleLengthChip(Button btn, boolean active) {
        if (btn == null) return;
        if (active) {
            btn.setBackground(createRoundBg("#1B5E4B", "#34D399", 10));
            btn.setTextColor(Color.WHITE);
        } else {
            btn.setBackground(createRoundBg("#0F172A", "#334155", 10));
            btn.setTextColor(Color.parseColor("#94A3B8"));
        }
    }

    private Button createLengthChipButton(String text) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextSize(11.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(6), dp(8), dp(6), dp(8));
        return btn;
    }

    private void requestMediaPermissionsIfNeeded() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.READ_MEDIA_VIDEO);
            }
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), 201);
        }
    }

    private void restoreSavedInputs() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String savedKey = prefs.getString(KEY_API, "");
        String savedText = prefs.getString(KEY_TRANSCRIPT, "");
        selectedLengthMode = prefs.getInt(KEY_LENGTH_MODE, 2);
        if (savedKey != null && !savedKey.isEmpty()) {
            apiKeyInput.setText(savedKey);
        }
        if (savedText != null && !savedText.isEmpty()) {
            transcriptInput.setText(savedText);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_VIDEO && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Throwable ignored) {}
            selectedVideoUri = uri;

            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            long dur = 0L;
            try {
                retriever.setDataSource(this, uri);
                String dStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (dStr != null) dur = Long.parseLong(dStr);
            } catch (Throwable ignored) {
            } finally {
                try { retriever.release(); } catch (Throwable ignored) {}
            }
            videoDurationMs = dur;
            candidates.clear();
            rebuildCandidatesUi();
            resultsContainer.removeAllViews();
            resultsHeader.setVisibility(View.GONE);

            pickVideoBtn.setText("تغيير الفيديو (" + ReelModels.formatTime(dur) + ")");
            statusBox.setText("تم اختيار الفيديو (" + ReelModels.formatTime(dur) + "). اضغط استخراج الفيديوهات عبر Gemini.");
            refreshButtonsState();
        }
    }

    private void runModelsCheck() {
        String key = apiKeyInput.getText().toString().trim();
        if (key.isEmpty()) {
            statusBox.setText("يرجى إدخال مفتاح Gemini API أولاً لفحص النماذج المتاحة.");
            return;
        }
        if (isBusy) return;
        checkModelsBtn.setEnabled(false);
        checkModelsBtn.setText("جاري الفحص...");
        statusBox.setText("جاري الاستعلام من سيرفر جوجل عن النماذج النشطة لمفتاحك...");

        executor.execute(() -> {
            List<String> models = GeminiReelAssistant.fetchLiveAvailableModels(key);
            mainHandler.post(() -> {
                checkModelsBtn.setEnabled(true);
                checkModelsBtn.setText("فحص النماذج");
                if (models.isEmpty()) {
                    statusBox.setText("تعذر جلب القائمة المباشرة (سيتم استخدام التبديل التلقائي بين gemini-3.8-flash و 3.5 و 3.0 و 2.5).");
                } else {
                    StringBuilder sb = new StringBuilder();
                    int limit = Math.min(8, models.size());
                    for (int i = 0; i < limit; i++) {
                        if (i > 0) sb.append(" • ");
                        sb.append(models.get(i));
                    }
                    statusBox.setText("النماذج النشطة المتاحة لمفتاحك (" + models.size() + "):\n" + sb.toString());
                }
            });
        });
    }

    private void runGeminiExtraction() {
        String key = apiKeyInput.getText().toString().trim();
        if (selectedVideoUri == null) {
            statusBox.setText("يرجى اختيار الفيديو من الهاتف أولاً.");
            return;
        }
        if (key.isEmpty() || isBusy) return;

        isBusy = true;
        refreshButtonsState();
        final int minSec = getMinTargetSec();
        final int maxSec = getMaxTargetSec();
        statusBox.setText("جاري استخراج مقاطع (" + minSec + "–" + maxSec + " ثانية) عبر Gemini API...");
        final String notes = transcriptInput.getText().toString();
        final long dur = videoDurationMs;

        executor.execute(() -> {
            ReelModels.GeminiExtractionResult outcome = GeminiReelAssistant.suggestReelSegments(
                    MainActivity.this,
                    key,
                    notes,
                    dur,
                    minSec,
                    maxSec,
                    msg -> mainHandler.post(() -> statusBox.setText(msg))
            );
            List<ReelModels.ReelCandidate> built = ReelModels.buildCandidatesFromGemini(
                    outcome.suggestions,
                    dur,
                    minSec,
                    maxSec
            );

            mainHandler.post(() -> {
                candidates.clear();
                candidates.addAll(built);
                rebuildCandidatesUi();
                if (built.isEmpty()) {
                    String reason = outcome.errorMessage.isEmpty()
                            ? "لم يرجع Gemini أي مقاطع. راجع مفتاح Gemini API أو النص وأعد المحاولة."
                            : outcome.errorMessage;
                    statusBox.setText(reason);
                } else {
                    statusBox.setText("تم استخراج " + built.size() + " مقاطع طويلة مكتملة المعنى (" + minSec + "–" + maxSec + " ثانية).");
                }
                isBusy = false;
                refreshButtonsState();
            });
        });
    }

    private void runRenderSelected() {
        if (selectedVideoUri == null || isBusy) return;
        List<ReelModels.ReelCandidate> chosen = new ArrayList<>();
        for (ReelModels.ReelCandidate c : candidates) {
            if (c.selected) chosen.add(c);
        }
        if (chosen.isEmpty()) return;

        isBusy = true;
        refreshButtonsState();
        renderProgressBar.setVisibility(View.VISIBLE);
        renderProgressBar.setProgress(0);
        resultsContainer.removeAllViews();
        resultsHeader.setVisibility(View.GONE);
        statusBox.setText("جاري رندر " + chosen.size() + " مقطع بالمحرك السريع مع الخطوط المدمجة ودمج المؤثر الصوتي...");

        final Uri videoUri = selectedVideoUri;
        executor.execute(() -> {
            List<ReelModels.RenderedClipResult> doneList = new ArrayList<>();
            for (int i = 0; i < chosen.size(); i++) {
                final int idx = i;
                ReelModels.ReelCandidate clip = chosen.get(i);
                try {
                    ReelModels.RenderedClipResult res = VideoRenderEngine.renderCandidateToMp4(
                            MainActivity.this,
                            videoUri,
                            clip,
                            progress -> mainHandler.post(() -> {
                                int pct = (int) (((idx + progress) / chosen.size()) * 100f);
                                renderProgressBar.setProgress(Math.max(0, Math.min(100, pct)));
                            })
                    );
                    doneList.add(res);
                } catch (final Throwable err) {
                    mainHandler.post(() -> statusBox.setText("حدث خطأ أثناء الرندر: " + err.getMessage()));
                }
            }

            mainHandler.post(() -> {
                renderProgressBar.setProgress(100);
                renderProgressBar.setVisibility(View.GONE);
                rebuildResultsUi(doneList);
                if (!doneList.isEmpty()) {
                    statusBox.setText("اكتمل رندر " + doneList.size() + " مقطع (1080×1920 30fps + صوت مدمج) وحُفظت في المعرض.");
                }
                isBusy = false;
                refreshButtonsState();
            });
        });
    }

    private void rebuildCandidatesUi() {
        candidatesContainer.removeAllViews();
        if (candidates.isEmpty()) {
            candidatesHeader.setVisibility(View.GONE);
            renderBtn.setVisibility(View.GONE);
            return;
        }
        candidatesHeader.setVisibility(View.VISIBLE);
        renderBtn.setVisibility(View.VISIBLE);

        for (final ReelModels.ReelCandidate item : candidates) {
            LinearLayout card = createCard();
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
            );
            lp.topMargin = dp(8);
            card.setLayoutParams(lp);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);

            CheckBox cb = new CheckBox(this);
            cb.setChecked(item.selected);
            cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
                item.selected = isChecked;
                updateSelectionHeaderAndButton();
            });
            card.addView(cb);

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            infoLp.leftMargin = dp(8);
            infoCol.setLayoutParams(infoLp);

            LinearLayout topItemRow = new LinearLayout(this);
            topItemRow.setOrientation(LinearLayout.HORIZONTAL);
            topItemRow.setGravity(Gravity.CENTER_VERTICAL);

            long clipSec = Math.max(1L, (item.endMs - item.startMs) / 1000L);
            final TextView title = new TextView(this);
            title.setText(item.id + " (" + ReelModels.formatTime(item.startMs) + " → " + ReelModels.formatTime(item.endMs) + " • " + clipSec + "ث)");
            title.setTextColor(Color.WHITE);
            title.setTextSize(13.5f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            topItemRow.addView(title);

            Button extendBtn = new Button(this);
            extendBtn.setText("+15ث");
            extendBtn.setAllCaps(false);
            extendBtn.setTextSize(11f);
            extendBtn.setTypeface(Typeface.DEFAULT_BOLD);
            extendBtn.setTextColor(Color.parseColor("#34D399"));
            extendBtn.setBackground(createRoundBg("#0F172A", "#34D399", 8));
            extendBtn.setPadding(dp(8), dp(2), dp(8), dp(2));
            extendBtn.setMinimumHeight(0);
            extendBtn.setMinHeight(0);
            extendBtn.setOnClickListener(v -> {
                long maxDur = videoDurationMs > 0L ? videoDurationMs : (item.endMs + 60_000L);
                item.extendEndByMs(15_000L, maxDur);
                long updatedSec = Math.max(1L, (item.endMs - item.startMs) / 1000L);
                title.setText(item.id + " (" + ReelModels.formatTime(item.startMs) + " → " + ReelModels.formatTime(item.endMs) + " • " + updatedSec + "ث)");
            });
            topItemRow.addView(extendBtn);

            infoCol.addView(topItemRow);

            TextView reason = new TextView(this);
            reason.setText("ملاءمة الريلز: " + item.score + "% • " + item.reason);
            reason.setTextColor(Color.parseColor("#94A3B8"));
            reason.setTextSize(12f);
            infoCol.addView(reason);

            TextView caption = new TextView(this);
            caption.setText(item.captionText);
            caption.setTextColor(Color.parseColor("#FBBF24"));
            caption.setTextSize(12f);
            infoCol.addView(caption);

            card.addView(infoCol);
            candidatesContainer.addView(card);
        }
        updateSelectionHeaderAndButton();
    }

    private void rebuildResultsUi(List<ReelModels.RenderedClipResult> results) {
        resultsContainer.removeAllViews();
        if (results.isEmpty()) {
            resultsHeader.setVisibility(View.GONE);
            return;
        }
        resultsHeader.setVisibility(View.VISIBLE);
        for (ReelModels.RenderedClipResult res : results) {
            LinearLayout card = createCard();
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
            );
            lp.topMargin = dp(8);
            card.setLayoutParams(lp);

            TextView t1 = new TextView(this);
            t1.setText("✓ " + res.label);
            t1.setTextColor(Color.WHITE);
            t1.setTextSize(13f);
            t1.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(t1);

            TextView t2 = new TextView(this);
            t2.setText(res.outputPath);
            t2.setTextColor(Color.parseColor("#94A3B8"));
            t2.setTextSize(11f);
            card.addView(t2);

            resultsContainer.addView(card);
        }
    }

    private void updateSelectionHeaderAndButton() {
        int sel = 0;
        for (ReelModels.ReelCandidate c : candidates) {
            if (c.selected) sel++;
        }
        candidatesHeader.setText("اختر المقاطع المراد رندرها (" + sel + " / " + candidates.size() + ")");
        renderBtn.setText(isBusy ? "جاري الرندر..." : "رندر وحفظ في المعرض (" + sel + ")");
        renderBtn.setEnabled(!isBusy && sel > 0);
    }

    private void refreshButtonsState() {
        boolean hasVideo = selectedVideoUri != null;
        boolean hasKey = apiKeyInput != null && !apiKeyInput.getText().toString().trim().isEmpty();
        if (extractBtn != null) {
            extractBtn.setEnabled(!isBusy && hasVideo && hasKey);
            extractBtn.setText(isBusy ? "جاري التنفيذ..." : "استخراج الفيديوهات عبر Gemini");
        }
        if (pickVideoBtn != null) {
            pickVideoBtn.setEnabled(!isBusy);
        }
        updateSelectionHeaderAndButton();
    }

    private LinearLayout createCard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(14), dp(14), dp(14));
        box.setBackground(createRoundBg("#111827", "#1E293B", 16));
        return box;
    }

    private Button createStyledButton(String text, String bgHex, String textHex) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(Color.parseColor(textHex));
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setTextSize(14f);
        btn.setPadding(dp(16), dp(12), dp(16), dp(12));
        btn.setBackground(createRoundBg(bgHex, bgHex, 12));
        return btn;
    }

    private EditText createStyledEditText(String hint, boolean singleLine) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setTextColor(Color.WHITE);
        et.setTextSize(14f);
        et.setSingleLine(singleLine);
        if (singleLine) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        }
        et.setPadding(dp(12), dp(12), dp(12), dp(12));
        et.setBackground(createRoundBg("#0F172A", "#334155", 10));
        return et;
    }

    private GradientDrawable createRoundBg(String fillHex, String strokeHex, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private void addSpacer(LinearLayout parent, int heightDp) {
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)));
        parent.addView(spacer);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
