package com.minidesk.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final String PREFS_NAME = "minidesk_prefs";
    private static final String KEY_LAST_ADDR = "last_addr";
    private static final String KEY_LAST_PIN = "last_pin";
    private static final String KEY_REMEMBER_PIN = "remember_pin";
    private static final String KEY_DECK_BUTTONS = "stream_deck_buttons";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newCachedThreadPool();
    private final ExecutorService inputExec = Executors.newSingleThreadExecutor();

    private LinearLayout connectContainer;
    private LinearLayout remoteContainer;

    private EditText addrInput;
    private EditText pinInput;
    private CheckBox rememberPinBox;
    private TextView errorText;
    private Button connectBtn;

    private Button switchModeBtn;
    private Button rotateBtn;
    private Button zoomResetBtn;
    private Button qualityBtn;

    private LinearLayout screenModePane;
    private LinearLayout deckModePane;
    private LinearLayout deckGridContainer;
    private Button deckEditBtn;
    private TextView nowPlayingText;
    private TextView songTime;
    private SeekBar songSeek;
    private Button songPlay;
    private boolean seekingSong = false;
    private boolean spotifyPlaying = false;
    private TextView discordMicState;
    private TextView volumeLabel;
    private SeekBar volumeSeekBar;
    private boolean userSeekingVolume = false;
    private ImageView screenView;

    private volatile boolean connected = false;
    private volatile String baseUrl = "";
    private volatile String currentPin = "";
    private volatile int jpegQuality = 65;
    private volatile int streamWidth = 1280;
    private volatile int targetFps = 10;
    private static final int[] STREAM_WIDTHS = {640, 960, 1280, 1920, 2560, 3840};

    private volatile boolean isDeckMode = false;
    private boolean isDeckEditMode = false;
    private boolean forceLandscape = false;

    private static class DeckItem {
        String label;
        String type;
        String value;
        String color;
        String group;

        DeckItem(String label, String type, String value, String color, String group) {
            this.label = label;
            this.type = type;
            this.value = value;
            this.color = color;
            this.group = group;
        }

        JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("label", label);
                j.put("type", type);
                j.put("value", value);
                j.put("color", color);
                j.put("group", group);
            } catch (Exception ignored) {
            }
            return j;
        }

        static DeckItem fromJson(JSONObject j) {
            String t = j.optString("type", "hotkey");
            String g = j.optString("group", "");
            if (g.isEmpty()) {
                if ("media".equals(t)) g = "🔊 音量與媒體";
                else if ("open_url".equals(t) || "open_app".equals(t)) g = "🚀 程式與網頁";
                else g = "⌨️ 常用快捷鍵";
            }
            return new DeckItem(
                    j.optString("label", "按鈕"),
                    t,
                    j.optString("value", "ctrl+c"),
                    j.optString("color", "#2563EB"),
                    g
            );
        }
    }

    private final List<DeckItem> deckItems = new ArrayList<>();

    // Zoom & Pan state
    private int bmpW = 0;
    private int bmpH = 0;
    private float zoomFactor = 1.0f;
    private float panX = 0f;
    private float panY = 0f;
    private final Matrix drawMatrix = new Matrix();

    private static final int MODE_NONE = 0;
    private static final int MODE_SINGLE = 1;
    private static final int MODE_PINCH = 2;
    private int touchMode = MODE_NONE;

    private float downX = 0f;
    private float downY = 0f;
    private boolean isDraggingMouse = false;
    private boolean longPressFired = false;
    private long lastMoveSentAt = 0L;

    private float prevPinchDist = 0f;
    private float prevMidX = 0f;
    private float prevMidY = 0f;

    private float lastNormX = 0.5f;
    private float lastNormY = 0.5f;

    private final Runnable longPressRunnable = () -> {
        if (touchMode == MODE_SINGLE && !isDraggingMouse && connected && !isDeckMode) {
            longPressFired = true;
            float[] norm = imageToNormalized(downX, downY);
            if (norm != null) {
                lastNormX = norm[0];
                lastNormY = norm[1];
                sendInput(buildJson("rclick", norm[0], norm[1]));
                Toast.makeText(MainActivity.this, "已送出右鍵點擊", Toast.LENGTH_SHORT).show();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences streamPrefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        jpegQuality = Math.max(20, Math.min(90, streamPrefs.getInt("stream_quality", 65)));
        streamWidth = Math.max(640, Math.min(3840, streamPrefs.getInt("stream_width", 1280)));
        targetFps = Math.max(1, Math.min(60, streamPrefs.getInt("stream_fps", 10)));
        loadDeckItems();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0F172A"));

        connectContainer = buildConnectView();
        remoteContainer = buildRemoteView();
        remoteContainer.setVisibility(View.GONE);

        root.addView(connectContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        root.addView(remoteContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(root);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mainHandler.post(() -> {
            applyImageMatrix();
            renderDeckGrid();
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        connected = false;
        mainHandler.removeCallbacks(longPressRunnable);
        inputExec.shutdownNow();
        netExec.shutdownNow();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable roundedBox(String fillHex, String strokeHex, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        try {
            gd.setColor(Color.parseColor(fillHex));
        } catch (Exception e) {
            gd.setColor(Color.parseColor("#2563EB"));
        }
        if (strokeHex != null) {
            gd.setStroke(dp(1), Color.parseColor(strokeHex));
        }
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private LinearLayout buildConnectView() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(dp(20), dp(42), dp(20), dp(24));

        TextView title = new TextView(this);
        title.setText("MiniDesk 遠端桌面 + Stream Deck");
        title.setTextColor(Color.parseColor("#F8FAFC"));
        title.setTextSize(22);
        title.setTypeface(null, Typeface.BOLD);
        outer.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("在 Windows 電腦啟動 pc_host.py 後，把視窗上的位址和 4 位數 PIN 碼填進來：");
        subtitle.setTextColor(Color.parseColor("#94A3B8"));
        subtitle.setTextSize(14);
        subtitle.setPadding(0, dp(6), 0, dp(20));
        outer.addView(subtitle);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedBox("#1E293B", "#334155", 16));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));

        TextView addrLabel = new TextView(this);
        addrLabel.setText("電腦連線位址 (IP:Port)");
        addrLabel.setTextColor(Color.parseColor("#CBD5E1"));
        addrLabel.setTextSize(13);
        card.addView(addrLabel);

        addrInput = new EditText(this);
        addrInput.setHint("例如：192.168.1.25:8765");
        addrInput.setHintTextColor(Color.parseColor("#64748B"));
        addrInput.setTextColor(Color.parseColor("#F8FAFC"));
        addrInput.setTextSize(16);
        addrInput.setSingleLine(true);
        addrInput.setBackground(roundedBox("#0F172A", "#475569", 10));
        addrInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        addrInput.setText(prefs.getString(KEY_LAST_ADDR, ""));
        LinearLayout.LayoutParams lpAddr = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpAddr.topMargin = dp(6);
        lpAddr.bottomMargin = dp(14);
        card.addView(addrInput, lpAddr);

        TextView pinLabel = new TextView(this);
        pinLabel.setText("4 位數安全 PIN 碼");
        pinLabel.setTextColor(Color.parseColor("#CBD5E1"));
        pinLabel.setTextSize(13);
        card.addView(pinLabel);

        pinInput = new EditText(this);
        pinInput.setHint("請輸入電腦視窗上的 4 碼數字");
        pinInput.setHintTextColor(Color.parseColor("#64748B"));
        pinInput.setTextColor(Color.parseColor("#F8FAFC"));
        pinInput.setTextSize(18);
        pinInput.setSingleLine(true);
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pinInput.setBackground(roundedBox("#0F172A", "#475569", 10));
        pinInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        boolean remPin = prefs.getBoolean(KEY_REMEMBER_PIN, true);
        if (remPin) {
            pinInput.setText(prefs.getString(KEY_LAST_PIN, ""));
        }
        LinearLayout.LayoutParams lpPin = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpPin.topMargin = dp(6);
        lpPin.bottomMargin = dp(8);
        card.addView(pinInput, lpPin);

        rememberPinBox = new CheckBox(this);
        rememberPinBox.setText("記住 PIN 碼（不小心關掉 App 可直接重連）");
        rememberPinBox.setTextColor(Color.parseColor("#CBD5E1"));
        rememberPinBox.setTextSize(12);
        rememberPinBox.setChecked(remPin);
        LinearLayout.LayoutParams lpRem = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpRem.bottomMargin = dp(12);
        card.addView(rememberPinBox, lpRem);

        errorText = new TextView(this);
        errorText.setTextColor(Color.parseColor("#FCA5A5"));
        errorText.setTextSize(13);
        errorText.setVisibility(View.GONE);
        errorText.setPadding(0, 0, 0, dp(10));
        card.addView(errorText);

        connectBtn = new Button(this);
        connectBtn.setText("開始連線");
        connectBtn.setTextColor(Color.WHITE);
        connectBtn.setTextSize(16);
        connectBtn.setTypeface(null, Typeface.BOLD);
        connectBtn.setBackground(roundedBox("#2563EB", null, 12));
        connectBtn.setPadding(dp(12), dp(14), dp(12), dp(14));
        connectBtn.setOnClickListener(v -> attemptConnect());
        card.addView(connectBtn);

        outer.addView(card);

        TextView tip = new TextView(this);
        tip.setText("💡 連線後可隨時切換：\n• 🖥️ 電腦畫面：單指點擊/拖曳、雙指放大縮小\n• 🎛️ Stream Deck：分類排版、即時音量與歌曲顯示\n• 支援直向與橫向自由切換！");
        tip.setTextColor(Color.parseColor("#94A3B8"));
        tip.setTextSize(12);
        tip.setLineSpacing(dp(4), 1f);
        tip.setPadding(dp(4), dp(18), dp(4), 0);
        outer.addView(tip);

        Button updateBtn = new Button(this);
        updateBtn.setText("🔄 檢查 App 更新 (目前 v1.6.0)");
        updateBtn.setTextColor(Color.parseColor("#CBD5E1"));
        updateBtn.setTextSize(13);
        updateBtn.setAllCaps(false);
        updateBtn.setBackground(roundedBox("#1E293B", "#334155", 10));
        updateBtn.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams lpUpd = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpUpd.topMargin = dp(18);
        updateBtn.setOnClickListener(v -> checkAppUpdate(updateBtn));
        outer.addView(updateBtn, lpUpd);

        scroll.addView(outer);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return wrapper;
    }

    private void checkAppUpdate(final Button updateBtn) {
        final int currentCode = 7;
        final String currentName = "1.6.0";
        final String jsonUrl = "https://raw.githubusercontent.com/lyc-8900/MiniDesk/main/version.json?t=" + System.currentTimeMillis();
        updateBtn.setEnabled(false);
        updateBtn.setText("正在檢查更新…");

        netExec.execute(() -> {
            try {
                URL url = new URL(jsonUrl);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("Cache-Control", "no-cache");
                if (conn.getResponseCode() != 200) {
                    throw new RuntimeException("HTTP " + conn.getResponseCode());
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject info = new JSONObject(sb.toString());
                int latestCode = info.optInt("apk_version_code", currentCode);
                String latestName = info.optString("apk_version_name", currentName);
                String apkUrl = info.optString("apk_url", "");

                mainHandler.post(() -> {
                    updateBtn.setEnabled(true);
                    updateBtn.setText("🔄 檢查 App 更新 (目前 v" + currentName + ")");
                    if (latestCode > currentCode && !apkUrl.isEmpty()) {
                        String bustedApkUrl = apkUrl + (apkUrl.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis();
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("發現新版本 v" + latestName)
                                .setMessage("目前版本是 v" + currentName + "，是否立即下載新版 APK 安裝？")
                                .setPositiveButton("下載安裝", (d, w) -> {
                                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(bustedApkUrl));
                                    startActivity(intent);
                                })
                                .setNegativeButton("稍後", null)
                                .show();
                    } else {
                        Toast.makeText(MainActivity.this, "目前已經是最新版 (v" + currentName + ")", Toast.LENGTH_SHORT).show();
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    updateBtn.setEnabled(true);
                    updateBtn.setText("🔄 檢查 App 更新 (目前 v" + currentName + ")");
                    Toast.makeText(MainActivity.this, "檢查更新失敗，請確認網路連線", Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private LinearLayout buildRemoteView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(6), dp(24), dp(6), dp(8));

        // Top bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(4), dp(4), dp(4), dp(6));

        switchModeBtn = makeSmallBtn("🎛️ 切換按鈕盤", "#2563EB", "#FFFFFF");
        switchModeBtn.setOnClickListener(v -> toggleScreenDeckMode());
        LinearLayout.LayoutParams lpSwitch = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpSwitch.rightMargin = dp(6);
        topBar.addView(switchModeBtn, lpSwitch);

        rotateBtn = makeSmallBtn("🔄 橫/直", "#1E293B", "#E2E8F0");
        rotateBtn.setOnClickListener(v -> toggleOrientation());
        LinearLayout.LayoutParams lpRot = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpRot.rightMargin = dp(6);
        topBar.addView(rotateBtn, lpRot);

        View spacer = new View(this);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        zoomResetBtn = makeSmallBtn("1.0x", "#1E293B", "#93C5FD");
        zoomResetBtn.setOnClickListener(v -> resetZoom());
        LinearLayout.LayoutParams lpZ = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpZ.rightMargin = dp(6);
        topBar.addView(zoomResetBtn, lpZ);

        qualityBtn = makeSmallBtn("串流設定", "#1E293B", "#E2E8F0");
        qualityBtn.setOnClickListener(v -> showStreamSettings());
        LinearLayout.LayoutParams lpQ = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpQ.rightMargin = dp(6);
        topBar.addView(qualityBtn, lpQ);

        Button disconnectBtn = makeSmallBtn("掛斷", "#7F1D1D", "#FECACA");
        disconnectBtn.setOnClickListener(v -> disconnect());
        topBar.addView(disconnectBtn);

        root.addView(topBar);

        // 1. Screen Mode Pane
        screenModePane = new LinearLayout(this);
        screenModePane.setOrientation(LinearLayout.VERTICAL);

        screenView = new ImageView(this);
        screenView.setScaleType(ImageView.ScaleType.MATRIX);
        screenView.setBackgroundColor(Color.parseColor("#020617"));
        screenView.setOnTouchListener((v, ev) -> handleScreenTouch(ev));
        LinearLayout.LayoutParams lpScreen = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lpScreen.bottomMargin = dp(4);
        screenModePane.addView(screenView, lpScreen);

        TextView hintStrip = new TextView(this);
        hintStrip.setText("單指點＝左鍵 ｜ 單指滑＝拖曳 ｜ 單指長按＝右鍵 ｜ 雙指＝放大/移動畫面");
        hintStrip.setTextColor(Color.parseColor("#64748B"));
        hintStrip.setTextSize(10);
        hintStrip.setGravity(Gravity.CENTER);
        hintStrip.setPadding(0, 0, 0, dp(4));
        screenModePane.addView(hintStrip);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);
        String[][] actions = {
                {"雙擊", "dblclick"},
                {"右鍵", "rclick"},
                {"↑滾輪", "scroll_up"},
                {"↓滾輪", "scroll_down"},
                {"打字", "dialog_text"},
                {"Enter", "key_enter"},
                {"退格", "key_backspace"}
        };
        for (int i = 0; i < actions.length; i++) {
            final String act = actions[i][1];
            Button b = makeSmallBtn(actions[i][0], "#1E293B", "#F8FAFC");
            b.setOnClickListener(v -> handleQuickAction(act));
            LinearLayout.LayoutParams lpB = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < actions.length - 1) lpB.rightMargin = dp(4);
            btnRow.addView(b, lpB);
        }
        screenModePane.addView(btnRow);

        root.addView(screenModePane, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 2. Stream Deck Mode Pane
        deckModePane = new LinearLayout(this);
        deckModePane.setOrientation(LinearLayout.VERTICAL);
        deckModePane.setVisibility(View.GONE);

        LinearLayout deckBar = new LinearLayout(this);
        deckBar.setOrientation(LinearLayout.HORIZONTAL);
        deckBar.setPadding(dp(4), dp(2), dp(4), dp(6));

        Button addDeckBtn = makeSmallBtn("＋ 新增按鈕", "#059669", "#FFFFFF");
        addDeckBtn.setOnClickListener(v -> showDeckItemDialog(-1));
        LinearLayout.LayoutParams lpAdd = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpAdd.rightMargin = dp(8);
        deckBar.addView(addDeckBtn, lpAdd);

        deckEditBtn = makeSmallBtn("✏️ 編輯與排版：關", "#1E293B", "#F8FAFC");
        deckEditBtn.setOnClickListener(v -> {
            isDeckEditMode = !isDeckEditMode;
            deckEditBtn.setText(isDeckEditMode ? "✏️ 編輯中 (點按鈕改分類/順序)" : "✏️ 編輯與排版：關");
            deckEditBtn.setBackground(roundedBox(isDeckEditMode ? "#D97706" : "#1E293B", "#334155", 8));
        });
        LinearLayout.LayoutParams lpEdit = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpEdit.rightMargin = dp(8);
        deckBar.addView(deckEditBtn, lpEdit);

        Button resetDeckBtn = makeSmallBtn("重設預設", "#1E293B", "#94A3B8");
        resetDeckBtn.setOnClickListener(v -> confirmResetDeck());
        deckBar.addView(resetDeckBtn);

        deckModePane.addView(deckBar);

        // Live Status Card (Now Playing + Computer Volume Slider)
        LinearLayout statusCard = new LinearLayout(this);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setBackground(roundedBox("#1E293B", "#334155", 12));
        statusCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lpStat = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpStat.leftMargin = dp(2);
        lpStat.rightMargin = dp(2);
        lpStat.bottomMargin = dp(8);

        nowPlayingText = new TextView(this);
        nowPlayingText.setText("🎵 目前沒有偵測到播放中的歌曲");
        nowPlayingText.setTextColor(Color.parseColor("#E2E8F0"));
        nowPlayingText.setTextSize(13);
        nowPlayingText.setTypeface(null, Typeface.BOLD);
        nowPlayingText.setSingleLine(true);
        nowPlayingText.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        nowPlayingText.setSelected(true);
        statusCard.addView(nowPlayingText);
        discordMicState = new TextView(this);
        discordMicState.setText("Discord 麥克風：狀態未知");
        discordMicState.setTextColor(Color.parseColor("#CBD5E1"));
        statusCard.addView(discordMicState);
        Button mic = makeSmallBtn("🎙 切換 Discord 麥克風", "#334155", "#F8FAFC");
        mic.setOnClickListener(v -> {
            JSONObject j = new JSONObject();
            try { j.put("type", "hotkey"); j.put("keys", "ctrl+shift+m"); sendInput(j); }
            catch (Exception ignored) {}
        });
        statusCard.addView(mic);
        LinearLayout transport = new LinearLayout(this);
        transport.setGravity(Gravity.CENTER);
        Button previous = makeSmallBtn("上一首", "#334155", "#F8FAFC");
        previous.setOnClickListener(v -> spotifyCommand("previous", 0));
        transport.addView(previous);
        songPlay = makeSmallBtn("播放", "#2563EB", "#F8FAFC");
        songPlay.setOnClickListener(v -> spotifyCommand(spotifyPlaying ? "pause" : "play", 0));
        transport.addView(songPlay);
        Button next = makeSmallBtn("下一首", "#334155", "#F8FAFC");
        next.setOnClickListener(v -> spotifyCommand("next", 0));
        transport.addView(next);
        statusCard.addView(transport);
        songTime = new TextView(this);
        songTime.setTextColor(Color.parseColor("#93C5FD"));
        songTime.setText("0:00 / 0:00");
        statusCard.addView(songTime);
        songSeek = new SeekBar(this);
        songSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                if (user) songTime.setText(formatSongTime(progress) + " / " + formatSongTime(bar.getMax()));
            }
            public void onStartTrackingTouch(SeekBar bar) { seekingSong = true; }
            public void onStopTrackingTouch(SeekBar bar) {
                seekingSong = false;
                spotifyCommand("seek", bar.getProgress());
            }
        });
        statusCard.addView(songSeek);

        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER_VERTICAL);
        volRow.setPadding(0, dp(6), 0, 0);

        volumeLabel = new TextView(this);
        volumeLabel.setText("🔊 音量：--%");
        volumeLabel.setTextColor(Color.parseColor("#93C5FD"));
        volumeLabel.setTextSize(12);
        volRow.addView(volumeLabel);

        volumeSeekBar = new SeekBar(this);
        volumeSeekBar.setMax(100);
        volumeSeekBar.setProgress(50);
        volumeSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    volumeLabel.setText("🔊 音量：" + progress + "%");
                }
            }
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                userSeekingVolume = true;
            }
            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                userSeekingVolume = false;
                try {
                    JSONObject j = new JSONObject();
                    j.put("type", "set_volume");
                    j.put("level", seekBar.getProgress());
                    sendInput(j);
                } catch (Exception ignored) {
                }
            }
        });
        LinearLayout.LayoutParams lpSeek = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lpSeek.leftMargin = dp(8);
        volRow.addView(volumeSeekBar, lpSeek);

        statusCard.addView(volRow);
        deckModePane.addView(statusCard, lpStat);

        ScrollView deckScroll = new ScrollView(this);
        deckScroll.setFillViewport(true);
        deckGridContainer = new LinearLayout(this);
        deckGridContainer.setOrientation(LinearLayout.VERTICAL);
        deckGridContainer.setPadding(dp(2), dp(2), dp(2), dp(14));
        deckScroll.addView(deckGridContainer);
        deckModePane.addView(deckScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(deckModePane, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        renderDeckGrid();
        return root;
    }

    private void toggleScreenDeckMode() {
        isDeckMode = !isDeckMode;
        screenModePane.setVisibility(isDeckMode ? View.GONE : View.VISIBLE);
        deckModePane.setVisibility(isDeckMode ? View.VISIBLE : View.GONE);
        zoomResetBtn.setVisibility(isDeckMode ? View.GONE : View.VISIBLE);
        qualityBtn.setVisibility(isDeckMode ? View.GONE : View.VISIBLE);
        switchModeBtn.setText(isDeckMode ? "🖥️ 切換電腦畫面" : "🎛️ 切換按鈕盤");
        if (isDeckMode) {
            renderDeckGrid();
        } else {
            mainHandler.post(this::applyImageMatrix);
        }
    }

    private void toggleOrientation() {
        forceLandscape = !forceLandscape;
        setRequestedOrientation(forceLandscape
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    private Button makeSmallBtn(String text, String bgHex, String fgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.parseColor(fgHex));
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setBackground(roundedBox(bgHex, "#334155", 8));
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    // ---- Stream Deck Storage & Grouped Grid ----
    private void loadDefaultDeck() {
        deckItems.clear();
        deckItems.add(new DeckItem("🔊 音量＋", "media", "volup", "#0284C7", "🔊 音量與媒體"));
        deckItems.add(new DeckItem("🔉 音量－", "media", "voldown", "#0284C7", "🔊 音量與媒體"));
        deckItems.add(new DeckItem("🔇 靜音", "media", "volmute", "#0369A1", "🔊 音量與媒體"));
        deckItems.add(new DeckItem("⏯️ 播放/暫停", "media", "playpause", "#0D9488", "🔊 音量與媒體"));
        deckItems.add(new DeckItem("⏭️ 下一首", "media", "nexttrack", "#0D9488", "🔊 音量與媒體"));

        deckItems.add(new DeckItem("📋 複製", "hotkey", "ctrl+c", "#4F46E5", "⌨️ 常用快捷鍵"));
        deckItems.add(new DeckItem("📌 貼上", "hotkey", "ctrl+v", "#4F46E5", "⌨️ 常用快捷鍵"));
        deckItems.add(new DeckItem("↩️ 復原", "hotkey", "ctrl+z", "#6366F1", "⌨️ 常用快捷鍵"));
        deckItems.add(new DeckItem("✂️ 截圖", "hotkey", "win+shift+s", "#7C3AED", "⌨️ 常用快捷鍵"));
        deckItems.add(new DeckItem("🔄 切視窗", "hotkey", "alt+tab", "#7C3AED", "⌨️ 常用快捷鍵"));
        deckItems.add(new DeckItem("🏠 回桌面", "hotkey", "win+d", "#9333EA", "⌨️ 常用快捷鍵"));
        deckItems.add(new DeckItem("🔒 鎖定電腦", "hotkey", "win+l", "#DC2626", "⌨️ 常用快捷鍵"));

        deckItems.add(new DeckItem("🎵 Spotify 網頁", "open_url", "https://open.spotify.com", "#16A34A", "🚀 程式與網頁"));
        deckItems.add(new DeckItem("▶️ YouTube", "open_url", "https://www.youtube.com", "#E11D48", "🚀 程式與網頁"));
        deckItems.add(new DeckItem("💬 Discord", "open_app", "discord", "#5865F2", "🚀 程式與網頁"));
    }

    private void loadDeckItems() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String raw = prefs.getString(KEY_DECK_BUTTONS, null);
        if (raw == null || raw.isEmpty()) {
            loadDefaultDeck();
            saveDeckItems();
            return;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            deckItems.clear();
            for (int i = 0; i < arr.length(); i++) {
                deckItems.add(DeckItem.fromJson(arr.getJSONObject(i)));
            }
            if (deckItems.isEmpty()) {
                loadDefaultDeck();
            }
        } catch (Exception e) {
            loadDefaultDeck();
        }
    }

    private void saveDeckItems() {
        JSONArray arr = new JSONArray();
        for (DeckItem item : deckItems) {
            arr.put(item.toJson());
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putString(KEY_DECK_BUTTONS, arr.toString())
                .apply();
    }

    private void confirmResetDeck() {
        new AlertDialog.Builder(this)
                .setTitle("重設按鈕盤")
                .setMessage("確定要恢復成預設的分類按鈕嗎？（你自訂的按鈕會被清掉）")
                .setPositiveButton("確定重設", (d, w) -> {
                    loadDefaultDeck();
                    saveDeckItems();
                    renderDeckGrid();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renderDeckGrid() {
        if (deckGridContainer == null) return;
        deckGridContainer.removeAllViews();

        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        int cols = landscape ? 5 : 3;

        // Group items by category while preserving order
        Map<String, List<Integer>> groupedIndices = new LinkedHashMap<>();
        for (int i = 0; i < deckItems.size(); i++) {
            String g = deckItems.get(i).group;
            if (g == null || g.trim().isEmpty()) g = "✨ 自訂區";
            if (!groupedIndices.containsKey(g)) {
                groupedIndices.put(g, new ArrayList<>());
            }
            groupedIndices.get(g).add(i);
        }

        for (Map.Entry<String, List<Integer>> entry : groupedIndices.entrySet()) {
            LinearLayout sectionCard = new LinearLayout(this);
            sectionCard.setOrientation(LinearLayout.VERTICAL);
            sectionCard.setBackground(roundedBox("#111827", "#1E293B", 14));
            sectionCard.setPadding(dp(10), dp(10), dp(10), dp(4));
            LinearLayout.LayoutParams lpSec = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lpSec.bottomMargin = dp(10);

            TextView header = new TextView(this);
            header.setText(entry.getKey());
            header.setTextColor(Color.parseColor("#CBD5E1"));
            header.setTextSize(13);
            header.setTypeface(null, Typeface.BOLD);
            header.setPadding(dp(2), 0, 0, dp(8));
            sectionCard.addView(header);

            List<Integer> indices = entry.getValue();
            LinearLayout currentRow = null;
            for (int pos = 0; pos < indices.size(); pos++) {
                if (pos % cols == 0) {
                    currentRow = new LinearLayout(this);
                    currentRow.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lpRow.bottomMargin = dp(8);
                    sectionCard.addView(currentRow, lpRow);
                }

                final int realIdx = indices.get(pos);
                final DeckItem item = deckItems.get(realIdx);

                Button b = new Button(this);
                b.setText(item.label);
                b.setTextColor(Color.WHITE);
                b.setTextSize(13);
                b.setTypeface(null, Typeface.BOLD);
                b.setAllCaps(false);
                b.setGravity(Gravity.CENTER);
                b.setBackground(roundedBox(item.color, "#FFFFFF33", 12));
                b.setPadding(dp(6), dp(10), dp(6), dp(10));
                b.setMinimumHeight(dp(landscape ? 62 : 74));

                b.setOnClickListener(v -> {
                    if (isDeckEditMode) {
                        showDeckItemDialog(realIdx);
                    } else {
                        triggerDeckItem(item);
                    }
                });

                LinearLayout.LayoutParams lpCell = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (pos % cols != cols - 1) lpCell.rightMargin = dp(8);
                currentRow.addView(b, lpCell);
            }

            int remainder = indices.size() % cols;
            if (remainder != 0 && currentRow != null) {
                for (int k = remainder; k < cols; k++) {
                    View empty = new View(this);
                    LinearLayout.LayoutParams lpE = new LinearLayout.LayoutParams(0, dp(10), 1f);
                    if (k != cols - 1) lpE.rightMargin = dp(8);
                    currentRow.addView(empty, lpE);
                }
            }

            deckGridContainer.addView(sectionCard, lpSec);
        }
    }

    private void triggerDeckItem(DeckItem item) {
        if (!connected) return;
        try {
            JSONObject j = new JSONObject();
            switch (item.type) {
                case "media":
                    j.put("type", "media");
                    j.put("key", item.value);
                    break;
                case "hotkey":
                    j.put("type", "hotkey");
                    j.put("keys", item.value);
                    break;
                case "open_url":
                    j.put("type", "open_url");
                    j.put("url", item.value);
                    break;
                case "open_app":
                    j.put("type", "open_app");
                    j.put("app", item.value);
                    break;
                case "text":
                    j.put("type", "text");
                    j.put("text", item.value);
                    break;
            }
            sendInput(j);
            Toast.makeText(this, "已執行：" + item.label, Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
        }
    }

    private void showDeckItemDialog(final int editIndex) {
        final boolean isNew = (editIndex < 0);
        final DeckItem existing = isNew
                ? new DeckItem("", "hotkey", "ctrl+c", "#2563EB", "✨ 自訂區")
                : deckItems.get(editIndex);

        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(18), dp(12), dp(18), dp(8));

        TextView l1 = new TextView(this);
        l1.setText("按鈕顯示名稱");
        form.addView(l1);

        final EditText nameEt = new EditText(this);
        nameEt.setHint("例如：開計算機、截圖、靜音");
        nameEt.setText(existing.label);
        form.addView(nameEt);

        TextView lg = new TextView(this);
        lg.setText("所屬分類區（可自訂名稱，相同名稱會排在同一區）");
        lg.setPadding(0, dp(8), 0, 0);
        form.addView(lg);

        final EditText groupEt = new EditText(this);
        groupEt.setText(existing.group);
        form.addView(groupEt);

        final String[] groupPresets = {"選擇常用分類…", "🔊 音量與媒體", "⌨️ 常用快捷鍵", "🚀 程式與網頁", "✨ 自訂區"};
        final Spinner groupSpin = new Spinner(this);
        groupSpin.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, groupPresets));
        groupSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position > 0) groupEt.setText(groupPresets[position]);
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        form.addView(groupSpin);

        TextView l2 = new TextView(this);
        l2.setText("動作類型");
        l2.setPadding(0, dp(8), 0, 0);
        form.addView(l2);

        final String[] typeCodes = {"media", "hotkey", "open_app", "open_url", "text"};
        final String[] typeLabels = {
                "媒體與音量控制",
                "電腦組合快捷鍵",
                "一鍵打開電腦程式或路徑",
                "一鍵打開網頁",
                "一鍵輸入常用文字"
        };
        final Spinner typeSpin = new Spinner(this);
        typeSpin.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, typeLabels));
        int typeSel = 1;
        for (int i = 0; i < typeCodes.length; i++) {
            if (typeCodes[i].equals(existing.type)) typeSel = i;
        }
        typeSpin.setSelection(typeSel);
        form.addView(typeSpin);

        TextView l3 = new TextView(this);
        l3.setText("動作內容（選擇或輸入）");
        l3.setPadding(0, dp(8), 0, 0);
        form.addView(l3);

        final EditText valEt = new EditText(this);
        valEt.setText(existing.value);
        form.addView(valEt);

        final Spinner presetSpin = new Spinner(this);
        form.addView(presetSpin);

        final String[][] presets = {
                {"volup (音量+)", "voldown (音量-)", "volmute (靜音)", "playpause (播放/暫停)", "nexttrack (下一首)", "prevtrack (上一首)"},
                {"ctrl+shift+m (Discord 麥克風切換)", "ctrl+c (複製)", "ctrl+v (貼上)", "ctrl+z (復原)", "win+shift+s (截圖)", "alt+tab (切換視窗)", "win+d (回桌面)", "win+l (鎖定電腦)", "alt+f4 (關閉視窗)"},
                {"calc (計算機)", "notepad (記事本)", "explorer (檔案總管)", "chrome (Chrome)", "discord (Discord)", "spotify (Spotify 網頁版)"},
                {"https://open.spotify.com", "https://www.youtube.com", "https://www.google.com"},
                {"自行在上方輸入想自動打出的文字"}
        };

        Runnable refreshPresets = () -> {
            int pos = typeSpin.getSelectedItemPosition();
            presetSpin.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, presets[pos]));
            if (pos == 3) {
                valEt.setHint("輸入網址，例如 https://open.spotify.com");
            } else if (pos == 2) {
                valEt.setHint("輸入完整路徑，例如 C:\\Apps\\App.exe");
            } else if (pos == 4) {
                valEt.setHint("輸入想一鍵打出的文字（支援中文）");
            } else {
                valEt.setHint("可點下方選單快速填入");
            }
        };
        refreshPresets.run();

        typeSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                refreshPresets.run();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        presetSpin.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean first = true;
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (first) {
                    first = false;
                    return;
                }
                int tPos = typeSpin.getSelectedItemPosition();
                if (tPos == 4) return;
                String raw = presets[tPos][position];
                int spaceIdx = raw.indexOf(' ');
                valEt.setText(spaceIdx > 0 ? raw.substring(0, spaceIdx) : raw);
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        TextView l4 = new TextView(this);
        l4.setText("按鈕顏色");
        l4.setPadding(0, dp(8), 0, 0);
        form.addView(l4);

        final String[] colorNames = {"藍色", "綠色", "紫色", "橘色", "紅色", "深灰"};
        final String[] colorHexes = {"#2563EB", "#16A34A", "#7C3AED", "#D97706", "#DC2626", "#475569"};
        final Spinner colorSpin = new Spinner(this);
        colorSpin.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, colorNames));
        int cSel = 0;
        for (int i = 0; i < colorHexes.length; i++) {
            if (colorHexes[i].equalsIgnoreCase(existing.color)) cSel = i;
        }
        colorSpin.setSelection(cSel);
        form.addView(colorSpin);

        final AlertDialog[] holder = new AlertDialog[1];

        if (!isNew) {
            TextView l5 = new TextView(this);
            l5.setText("調整排版順序");
            l5.setPadding(0, dp(10), 0, dp(4));
            form.addView(l5);

            LinearLayout moveRow = new LinearLayout(this);
            moveRow.setOrientation(LinearLayout.HORIZONTAL);
            Button moveBackBtn = makeSmallBtn("⬅️ 往前移", "#334155", "#F8FAFC");
            moveBackBtn.setOnClickListener(v -> {
                if (editIndex > 0) {
                    DeckItem tmp = deckItems.get(editIndex - 1);
                    deckItems.set(editIndex - 1, deckItems.get(editIndex));
                    deckItems.set(editIndex, tmp);
                    saveDeckItems();
                    renderDeckGrid();
                    if (holder[0] != null) holder[0].dismiss();
                }
            });
            Button moveFwdBtn = makeSmallBtn("➡️ 往後移", "#334155", "#F8FAFC");
            moveFwdBtn.setOnClickListener(v -> {
                if (editIndex < deckItems.size() - 1) {
                    DeckItem tmp = deckItems.get(editIndex + 1);
                    deckItems.set(editIndex + 1, deckItems.get(editIndex));
                    deckItems.set(editIndex, tmp);
                    saveDeckItems();
                    renderDeckGrid();
                    if (holder[0] != null) holder[0].dismiss();
                }
            });
            LinearLayout.LayoutParams lpM1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lpM1.rightMargin = dp(8);
            moveRow.addView(moveBackBtn, lpM1);
            moveRow.addView(moveFwdBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            form.addView(moveRow);
        }

        ScrollView dlgScroll = new ScrollView(this);
        dlgScroll.addView(form);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(isNew ? "新增 Stream Deck 按鈕" : "修改按鈕")
                .setView(dlgScroll)
                .setPositiveButton("儲存", (d, w) -> {
                    String lbl = nameEt.getText().toString().trim();
                    String grp = groupEt.getText().toString().trim();
                    String val = valEt.getText().toString().trim();
                    if (lbl.isEmpty()) lbl = "自訂按鈕";
                    if (grp.isEmpty()) grp = "✨ 自訂區";
                    if (val.isEmpty()) {
                        Toast.makeText(this, "動作內容不能空白喔", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String tCode = typeCodes[typeSpin.getSelectedItemPosition()];
                    String cHex = colorHexes[colorSpin.getSelectedItemPosition()];
                    DeckItem updated = new DeckItem(lbl, tCode, val, cHex, grp);
                    if (isNew) {
                        deckItems.add(updated);
                    } else {
                        deckItems.set(editIndex, updated);
                    }
                    saveDeckItems();
                    renderDeckGrid();
                })
                .setNegativeButton("取消", null);

        if (!isNew) {
            builder.setNeutralButton("刪除這顆", (d, w) -> {
                deckItems.remove(editIndex);
                saveDeckItems();
                renderDeckGrid();
            });
        }
        holder[0] = builder.show();
    }

    // ---- Zoom & Direct Screen Touch ----
    private void resetZoom() {
        zoomFactor = 1.0f;
        panX = 0f;
        panY = 0f;
        applyImageMatrix();
        zoomResetBtn.setText("1.0x");
    }

    private void applyImageMatrix() {
        if (screenView == null) return;
        int vw = screenView.getWidth();
        int vh = screenView.getHeight();
        if (vw <= 0 || vh <= 0 || bmpW <= 0 || bmpH <= 0) return;

        float fitScale = Math.min((float) vw / bmpW, (float) vh / bmpH);
        float totalScale = fitScale * zoomFactor;

        float scaledW = bmpW * totalScale;
        float scaledH = bmpH * totalScale;

        float baseLeft = (vw - scaledW) / 2f;
        float baseTop = (vh - scaledH) / 2f;

        float maxPanX = Math.max(0f, (scaledW - vw) / 2f + dp(40));
        float maxPanY = Math.max(0f, (scaledH - vh) / 2f + dp(40));
        if (zoomFactor <= 1.01f) {
            panX = 0f;
            panY = 0f;
        } else {
            panX = Math.max(-maxPanX, Math.min(maxPanX, panX));
            panY = Math.max(-maxPanY, Math.min(maxPanY, panY));
        }

        drawMatrix.reset();
        drawMatrix.postScale(totalScale, totalScale);
        drawMatrix.postTranslate(baseLeft + panX, baseTop + panY);
        screenView.setImageMatrix(drawMatrix);
        zoomResetBtn.setText(String.format("%.1fx", zoomFactor));
    }

    private float[] imageToNormalized(float vx, float vy) {
        if (bmpW <= 0 || bmpH <= 0) return null;
        Matrix inv = new Matrix();
        if (!drawMatrix.invert(inv)) return null;
        float[] pts = new float[]{vx, vy};
        inv.mapPoints(pts);
        float nx = Math.max(0f, Math.min(1f, pts[0] / bmpW));
        float ny = Math.max(0f, Math.min(1f, pts[1] / bmpH));
        return new float[]{nx, ny};
    }

    private float pinchDistance(MotionEvent ev) {
        float dx = ev.getX(0) - ev.getX(1);
        float dy = ev.getY(0) - ev.getY(1);
        return (float) Math.hypot(dx, dy);
    }

    private boolean handleScreenTouch(MotionEvent ev) {
        if (!connected) return true;
        int action = ev.getActionMasked();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                touchMode = MODE_SINGLE;
                downX = ev.getX();
                downY = ev.getY();
                isDraggingMouse = false;
                longPressFired = false;
                mainHandler.removeCallbacks(longPressRunnable);
                mainHandler.postDelayed(longPressRunnable, 480);
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                mainHandler.removeCallbacks(longPressRunnable);
                if (isDraggingMouse) {
                    sendInput(buildSimple("mouse_up"));
                    isDraggingMouse = false;
                }
                if (ev.getPointerCount() >= 2) {
                    touchMode = MODE_PINCH;
                    prevPinchDist = pinchDistance(ev);
                    prevMidX = (ev.getX(0) + ev.getX(1)) / 2f;
                    prevMidY = (ev.getY(0) + ev.getY(1)) / 2f;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (touchMode == MODE_PINCH && ev.getPointerCount() >= 2) {
                    float newDist = pinchDistance(ev);
                    float midX = (ev.getX(0) + ev.getX(1)) / 2f;
                    float midY = (ev.getY(0) + ev.getY(1)) / 2f;

                    if (prevPinchDist > 10f) {
                        float scaleDelta = newDist / prevPinchDist;
                        zoomFactor = Math.max(1.0f, Math.min(5.0f, zoomFactor * scaleDelta));
                    }
                    panX += (midX - prevMidX);
                    panY += (midY - prevMidY);
                    prevPinchDist = newDist;
                    prevMidX = midX;
                    prevMidY = midY;
                    applyImageMatrix();
                    return true;
                }

                if (touchMode == MODE_SINGLE && !longPressFired) {
                    float dist = (float) Math.hypot(ev.getX() - downX, ev.getY() - downY);
                    if (!isDraggingMouse && dist > dp(10)) {
                        mainHandler.removeCallbacks(longPressRunnable);
                        isDraggingMouse = true;
                        float[] startNorm = imageToNormalized(downX, downY);
                        if (startNorm != null) {
                            lastNormX = startNorm[0];
                            lastNormY = startNorm[1];
                            sendInput(buildJson("mouse_down", startNorm[0], startNorm[1]));
                        }
                    }
                    if (isDraggingMouse) {
                        long now = System.currentTimeMillis();
                        if (now - lastMoveSentAt >= 35) {
                            lastMoveSentAt = now;
                            float[] norm = imageToNormalized(ev.getX(), ev.getY());
                            if (norm != null) {
                                lastNormX = norm[0];
                                lastNormY = norm[1];
                                sendInput(buildJson("move_abs", norm[0], norm[1]));
                            }
                        }
                    }
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                touchMode = MODE_NONE;
                return true;

            case MotionEvent.ACTION_CANCEL:
                mainHandler.removeCallbacks(longPressRunnable);
                if (isDraggingMouse) sendInput(buildSimple("mouse_up"));
                touchMode = MODE_NONE;
                isDraggingMouse = false;
                return true;
            case MotionEvent.ACTION_UP:
                mainHandler.removeCallbacks(longPressRunnable);
                if (touchMode == MODE_SINGLE && !longPressFired) {
                    float[] norm = imageToNormalized(ev.getX(), ev.getY());
                    if (isDraggingMouse) {
                        if (norm != null) {
                            lastNormX = norm[0];
                            lastNormY = norm[1];
                            sendInput(buildJson("mouse_up", norm[0], norm[1]));
                        } else {
                            sendInput(buildSimple("mouse_up"));
                        }
                    } else if (norm != null) {
                        lastNormX = norm[0];
                        lastNormY = norm[1];
                        sendInput(buildJson("click", norm[0], norm[1]));
                    }
                }
                touchMode = MODE_NONE;
                isDraggingMouse = false;
                return true;
        }
        return true;
    }

    private void handleQuickAction(String act) {
        if (!connected) return;
        if ("dialog_text".equals(act)) {
            showTextDialog();
        } else if ("scroll_up".equals(act)) {
            sendScroll(360);
        } else if ("scroll_down".equals(act)) {
            sendScroll(-360);
        } else if ("rclick".equals(act) || "dblclick".equals(act)) {
            sendInput(buildJson(act, lastNormX, lastNormY));
        } else if (act.startsWith("key_")) {
            try {
                JSONObject j = new JSONObject();
                j.put("type", "key");
                j.put("key", act.substring(4));
                sendInput(j);
            } catch (Exception ignored) {
            }
        }
    }

    private void sendScroll(int dy) {
        try {
            JSONObject j = new JSONObject();
            j.put("type", "scroll");
            j.put("dy", dy);
            sendInput(j);
        } catch (Exception ignored) {
        }
    }

    private void showTextDialog() {
        final EditText input = new EditText(this);
        input.setHint("輸入中文或英文，按傳送會打到電腦上");
        new AlertDialog.Builder(this)
                .setTitle("傳送文字到電腦")
                .setView(input)
                .setPositiveButton("傳送", (d, w) -> {
                    String txt = input.getText().toString();
                    if (!txt.isEmpty()) {
                        try {
                            JSONObject j = new JSONObject();
                            j.put("type", "text");
                            j.put("text", txt);
                            sendInput(j);
                        } catch (Exception ignored) {
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showStreamSettings() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(20), dp(8), dp(20), dp(8));
        int[] values = {jpegQuality, targetFps, streamWidth};
        addStreamSlider(panel, "JPEG 畫質", 20, 90, jpegQuality, values, 0);
        addStreamSlider(panel, "目標幀率（FPS）", 1, 60, targetFps, values, 1);
        int index = 0;
        for (int i = 0; i < STREAM_WIDTHS.length; i++)
            if (STREAM_WIDTHS[i] == streamWidth) index = i;
        TextView widthLabel = new TextView(this);
        widthLabel.setText("最大畫面寬度：" + STREAM_WIDTHS[index] + " px");
        panel.addView(widthLabel);
        SeekBar widthBar = new SeekBar(this);
        widthBar.setMax(STREAM_WIDTHS.length - 1);
        widthBar.setProgress(index);
        widthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                values[2] = STREAM_WIDTHS[progress];
                widthLabel.setText("最大畫面寬度：" + values[2] + " px");
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
        });
        panel.addView(widthBar);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        new AlertDialog.Builder(this).setTitle("串流設定").setView(scroll)
            .setPositiveButton("儲存", (dialog, which) -> saveStreamSettings(values))
            .setNeutralButton("遊戲預設", (dialog, which) -> saveStreamSettings(new int[]{60, 60, 1280}))
            .setNegativeButton("取消", null).show();
    }

    private void addStreamSlider(LinearLayout panel, String title, int min, int max,
                                 int initial, int[] values, int slot) {
        TextView label = new TextView(this);
        label.setText(title + "：" + initial);
        panel.addView(label);
        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        bar.setProgress(initial - min);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int progress, boolean user) {
                values[slot] = min + progress;
                label.setText(title + "：" + values[slot]);
            }
            public void onStartTrackingTouch(SeekBar b) {}
            public void onStopTrackingTouch(SeekBar b) {}
        });
        panel.addView(bar);
    }

    private void saveStreamSettings(int[] values) {
        jpegQuality = values[0];
        targetFps = values[1];
        streamWidth = values[2];
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt("stream_quality", jpegQuality).putInt("stream_fps", targetFps)
            .putInt("stream_width", streamWidth).apply();
    }

    private JSONObject buildSimple(String type) {
        JSONObject j = new JSONObject();
        try {
            j.put("type", type);
        } catch (Exception ignored) {
        }
        return j;
    }

    private JSONObject buildJson(String type, float nx, float ny) {
        JSONObject j = new JSONObject();
        try {
            j.put("type", type);
            j.put("nx", nx);
            j.put("ny", ny);
        } catch (Exception ignored) {
        }
        return j;
    }

    private void attemptConnect() {
        String rawAddr = addrInput.getText().toString().trim();
        String pin = pinInput.getText().toString().trim();
        if (rawAddr.isEmpty()) {
            showError("請輸入電腦視窗上顯示的位址，例如 192.168.1.25:8765");
            return;
        }
        if (!rawAddr.contains(":")) {
            rawAddr = rawAddr + ":8765";
        }
        if (pin.length() != 4) {
            showError("請輸入 4 位數安全 PIN 碼");
            return;
        }

        final String targetUrl = "http://" + rawAddr;
        final String finalAddr = rawAddr;
        errorText.setVisibility(View.GONE);
        connectBtn.setEnabled(false);
        connectBtn.setText("連線中…");

        netExec.execute(() -> {
            try {
                URL url = new URL(targetUrl + "/ping?pin=" + pin);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(4000);
                int code = conn.getResponseCode();
                if (code == 403) {
                    mainHandler.post(() -> {
                        connectBtn.setEnabled(true);
                        connectBtn.setText("開始連線");
                        showError("PIN 碼不正確，請確認電腦視窗上的 4 位數數字。");
                    });
                    return;
                }
                if (code != 200) {
                    throw new RuntimeException("HTTP " + code);
                }

                boolean savePin = rememberPinBox != null && rememberPinBox.isChecked();
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                        .edit()
                        .putString(KEY_LAST_ADDR, finalAddr)
                        .putBoolean(KEY_REMEMBER_PIN, savePin)
                        .putString(KEY_LAST_PIN, savePin ? pin : "")
                        .apply();

                baseUrl = targetUrl;
                currentPin = pin;
                connected = true;

                mainHandler.post(() -> {
                    connectBtn.setEnabled(true);
                    connectBtn.setText("開始連線");
                    connectContainer.setVisibility(View.GONE);
                    remoteContainer.setVisibility(View.VISIBLE);
                    resetZoom();
                });

                startFrameLoop();
            } catch (Exception e) {
                mainHandler.post(() -> {
                    connectBtn.setEnabled(true);
                    connectBtn.setText("開始連線");
                    showError("連不到電腦！請確認：\n1. 電腦的 pc_host.py 有開著\n2. 手機跟電腦連在同一個 Wi-Fi\n3. Windows 防火牆有放行 8765");
                });
            }
        });
    }

    private void showError(String msg) {
        errorText.setText(msg);
        errorText.setVisibility(View.VISIBLE);
    }

    private void disconnect() {
        connected = false;
        mainHandler.removeCallbacks(longPressRunnable);
        forceLandscape = false;
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        remoteContainer.setVisibility(View.GONE);
        connectContainer.setVisibility(View.VISIBLE);
        screenView.setImageBitmap(null);
        bmpW = 0;
        bmpH = 0;
    }

    private void startFrameLoop() {
        netExec.execute(() -> {
            int failCount = 0;
            while (connected) {
                if (isDeckMode) {
                    // Poll live volume & now-playing song while in Stream Deck mode
                    try {
                        URL url = new URL(baseUrl + "/status?pin=" + currentPin);
                        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                        conn.setConnectTimeout(2500);
                        conn.setReadTimeout(2500);
                        if (conn.getResponseCode() == 200) {
                            StringBuilder sb = new StringBuilder();
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                                String line;
                                while ((line = br.readLine()) != null) sb.append(line);
                            }
                            JSONObject st = new JSONObject(sb.toString());
                            final int vol = st.optInt("volume", -1);
                            final boolean muted = st.optBoolean("muted", false);
                            final String song = st.optString("now_playing", "");
                            failCount = 0;
                            mainHandler.post(() -> {
                                if (!connected) return;
                                if (song.isEmpty()) {
                                    nowPlayingText.setText("🎵 目前沒有偵測到播放中的歌曲");
                                } else {
                                    nowPlayingText.setText("🎵 正在播放：" + song);
                                }
                                if (discordMicState != null) {
                                    String mic = st.optString("discord_mic", "unavailable");
                                    String label;
                                    switch (mic) {
                                        case "open": label = "開啟"; break;
                                        case "muted": label = "已靜音"; break;
                                        case "server_muted": label = "伺服器已靜音"; break;
                                        case "deafened": label = "已關閉聽覺"; break;
                                        case "not_in_voice": label = "未在可見的語音頻道"; break;
                                        default: label = "狀態未知"; break;
                                    }
                                    discordMicState.setText("Discord 麥克風：" + label);
                                    discordMicState.setTextColor(Color.parseColor(
                                        "open".equals(mic) ? "#4ADE80" : "muted".equals(mic) ? "#F87171" : "#CBD5E1"));
                                }
                                boolean available = st.optBoolean("spotify", false);
                                spotifyPlaying = st.optBoolean("playing", false);
                                songPlay.setText(spotifyPlaying ? "暫停" : "播放");
                                if (!seekingSong) {
                                    int duration = Math.max(0, st.optInt("duration_ms", 0));
                                    int position = Math.max(0, Math.min(duration, st.optInt("position_ms", 0)));
                                    songSeek.setMax(Math.max(1, duration));
                                    songSeek.setProgress(position);
                                    songSeek.setEnabled(available && duration > 0);
                                    songTime.setText(formatSongTime(position) + " / " + formatSongTime(duration));
                                }
                                if (vol >= 0 && !userSeekingVolume) {
                                    volumeSeekBar.setProgress(vol);
                                    volumeLabel.setText(muted ? ("🔇 已靜音 (" + vol + "%)") : ("🔊 音量：" + vol + "%"));
                                }
                            });
                        }
                        Thread.sleep(1300);
                    } catch (Exception e) {
                        try {
                            Thread.sleep(1500);
                        } catch (InterruptedException ignored) {
                            break;
                        }
                    }
                    continue;
                }

                long frameStart = System.nanoTime();
                try {
                    URL url = new URL(baseUrl + "/frame?pin=" + currentPin + "&q=" + jpegQuality + "&w=" + streamWidth);
                    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                    conn.setConnectTimeout(3000);
                    conn.setReadTimeout(4000);
                    if (conn.getResponseCode() == 200) {
                        InputStream is = conn.getInputStream();
                        final Bitmap bmp = BitmapFactory.decodeStream(is);
                        is.close();
                        failCount = 0;
                        if (bmp != null && connected) {
                            mainHandler.post(() -> {
                                bmpW = bmp.getWidth();
                                bmpH = bmp.getHeight();
                                screenView.setImageBitmap(bmp);
                                applyImageMatrix();
                            });
                        }
                    } else {
                        failCount++;
                        if (failCount >= 12 && connected) {
                            mainHandler.post(() -> {
                                Toast.makeText(MainActivity.this, "與電腦的連線中斷了", Toast.LENGTH_SHORT).show();
                                disconnect();
                            });
                            break;
                        }
                    }
                    conn.disconnect();
                    long remaining = 1_000_000_000L / targetFps - (System.nanoTime() - frameStart);
                    if (remaining > 0) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(remaining);
                } catch (Exception e) {
                    failCount++;
                    if (failCount >= 12 && connected) {
                        mainHandler.post(() -> {
                            Toast.makeText(MainActivity.this, "與電腦的連線中斷了", Toast.LENGTH_SHORT).show();
                            disconnect();
                        });
                        break;
                    }
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        });
    }

    private String formatSongTime(int ms) {
        int seconds = ms / 1000;
        return String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void spotifyCommand(String command, int position) {
        if (!connected) return;
        try {
            JSONObject j = new JSONObject();
            j.put("type", "spotify");
            j.put("command", command);
            j.put("position_ms", position);
            sendInput(j);
        } catch (Exception ignored) {}
    }

    private void sendInput(JSONObject payload) {
        inputExec.execute(() -> {
            try {
                payload.put("pin", currentPin);
                byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
                URL url = new URL(baseUrl + "/input");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(2500);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }
                int code = conn.getResponseCode();
                if (code == 200) {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                        String line = br.readLine();
                        if (line != null && line.contains("\"blocked\":true")) {
                            mainHandler.post(() -> Toast.makeText(MainActivity.this, "電腦端目前暫停了手機操作", Toast.LENGTH_SHORT).show());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }
}




