package cn.axi.psportal;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Lightweight PS Portal mini launcher, real-time running-process manager (via loopback ADB-TLS),
 * and quick system console. Zero external dependencies, full DualSense + touch support.
 */
public final class PortalLauncherActivity extends Activity {
    private static final String TAG = "PortalConsole";
    private static final String ADB_TLS_SERVICE_TYPE = "_adb-tls-connect._tcp.";
    private static final String EXTRA_TRIGGER_TCP_PAIR = "trigger_tcp_pair";
    private static final long DOUBLE_BACK_MS = 2000L;
    private static final long STATUS_CLOCK_INTERVAL_MS = 15_000L;

    private static final int COLOR_BG = Color.parseColor("#101114");
    private static final int COLOR_PANEL = Color.parseColor("#11FFFFFF");
    private static final int COLOR_CARD = Color.parseColor("#13FFFFFF");
    private static final int COLOR_CARD_FOCUSED = Color.parseColor("#26FFFFFF");
    private static final int COLOR_BORDER = Color.parseColor("#22FFFFFF");
    private static final int COLOR_BORDER_FOCUSED = Color.parseColor("#FFFFFF");
    private static final int COLOR_TEXT_PRIMARY = Color.parseColor("#F5F6F8");
    private static final int COLOR_TEXT_SECONDARY = Color.parseColor("#9297A3");
    private static final int COLOR_TEXT_TERTIARY = Color.parseColor("#6B707D");
    private static final int COLOR_ACCENT_GREEN = Color.parseColor("#34D399");
    private static final int COLOR_ACCENT_RED = Color.parseColor("#F87171");
    private static final int COLOR_ACCENT_RED_BG = Color.parseColor("#20EF4444");
    private static final int COLOR_ACCENT_RED_BG_FOCUSED = Color.parseColor("#52EF4444");
    private static final int COLOR_ACCENT_BLUE_BG = Color.parseColor("#1EFFFFFF");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService adbExecutor = Executors.newSingleThreadExecutor();
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("HH:mm", Locale.US);

    private List<PortalSystemHelper.AppEntry> allUserApps = new ArrayList<>();
    private Set<String> runningPackages = new HashSet<>();
    private boolean localAdbAuthorized;
    private PortalSystemHelper.AppEntry focusedApp;
    private boolean focusedInRunningRow;
    private PortalSystemHelper.AppEntry pendingUninstallApp;

    private TextView adbStatusView;
    private TextView storageStatusView;
    private PortalQuickMenuOverlay.WifiIconView headerWifiIcon;
    private TextView headerBatteryText;
    private PortalQuickMenuOverlay.BatteryIconView headerBatteryIcon;
    private TextView headerClockView;
    private TextView runningSectionTitle;
    private TextView sortAppsLabel;
    private LinearLayout recentRow;
    private LinearLayout appGridContainer;
    private TextView bannerView;
    private FrameLayout uninstallOverlay;
    private FrameLayout uninstallIconSlot;
    private TextView uninstallTitleView;
    private TextView uninstallSubView;
    private TextView uninstallCancelBtn;
    private TextView uninstallConfirmBtn;
    private FrameLayout installOverlay;
    private ImageView installQrView;
    private TextView installUrlView;
    private TextView installStatusView;
    private TextView installCloseBtn;
    private TextView installDeclineBtn;
    private TextView installApproveBtn;
    private CompletableFuture<Boolean> pendingInstallApproval;
    private PortalApkWebServer apkWebServer;
    private int apkWebSession;

    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener nsdListener;
    private boolean nsdDiscovering;
    private int discoveredTlsPort = -1;
    private int adbPortRediscoverAttempts;
    private long lastBackPressAtMs;
    private float edgeDownX;
    private float edgeDownY;
    private boolean edgeSwipeCandidate;

    private final Runnable rediscoverTlsPortRunnable = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            restartNsdDiscovery();
            refreshRunningPackagesAsync(false);
        }
    };

    private final Runnable hideBannerRunnable = new Runnable() {
        @Override
        public void run() {
            if (bannerView != null) {
                bannerView.setVisibility(View.GONE);
            }
        }
    };

    private final Runnable periodicStatusRunnable = new Runnable() {
        @Override
        public void run() {
            updateTopStatus();
            mainHandler.postDelayed(this, STATUS_CLOCK_INTERVAL_MS);
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        // Keep English plural rules and digits with the device display settings.
        Configuration english = new Configuration();
        english.setLocale(Locale.ENGLISH);
        super.attachBaseContext(base.createConfigurationContext(english));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        nsdManager = (NsdManager) getSystemService(NSD_SERVICE);
        setContentView(buildRootView());
        initLocalAdbKeyAsync(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        initLocalAdbKeyAsync(intent);
        refreshAll(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        adbPortRediscoverAttempts = 0;
        PortalHotkeyService.notifyForegroundPackage(getPackageName());
        PortalSystemHelper.restoreBootState(this, "activity_resume");
        refreshAll(false);
        startNsdDiscovery();
        mainHandler.removeCallbacks(periodicStatusRunnable);
        mainHandler.postDelayed(periodicStatusRunnable, STATUS_CLOCK_INTERVAL_MS);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            updateTopStatus();
            if (PortalSystemHelper.isWifiAdbEnabled(this)) {
                if (!nsdDiscovering) {
                    startNsdDiscovery();
                }
                refreshRunningPackagesAsync(false);
            } else if (localAdbAuthorized) {
                localAdbAuthorized = false;
                runningPackages.clear();
                populateRunningRow();
                populateAppGrid();
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isInstallModalVisible()) {
            hideInstallModal();
        }
        stopNsdDiscovery();
        mainHandler.removeCallbacks(rediscoverTlsPortRunnable);
        mainHandler.removeCallbacks(periodicStatusRunnable);
    }

    @Override
    protected void onDestroy() {
        stopApkWebServer();
        stopNsdDiscovery();
        mainHandler.removeCallbacksAndMessages(null);
        adbExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (ev != null && !isUninstallModalVisible() && !isInstallModalVisible()) {
            int action = ev.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                int screenW = getResources().getDisplayMetrics().widthPixels;
                float x = ev.getRawX();
                float y = ev.getRawY();
                edgeSwipeCandidate = (x >= screenW - dp(72)) && (y <= dp(200));
                edgeDownX = x;
                edgeDownY = y;
            } else if (action == android.view.MotionEvent.ACTION_MOVE && edgeSwipeCandidate) {
                float dx = edgeDownX - ev.getRawX();
                float dy = Math.abs(ev.getRawY() - edgeDownY);
                if (dx >= dp(40) && dx > dy * 1.3f) {
                    edgeSwipeCandidate = false;
                    PortalHotkeyService.openQuickMenu();
                    return true;
                }
            } else if (action == android.view.MotionEvent.ACTION_UP
                    || action == android.view.MotionEvent.ACTION_CANCEL) {
                edgeSwipeCandidate = false;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (isInstallModalVisible()) {
                if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
                    hideInstallModal();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (pendingInstallApproval != null) {
                        View selected = getCurrentFocus();
                        boolean right = code == KeyEvent.KEYCODE_DPAD_RIGHT;
                        if (selected == installDeclineBtn) {
                            (right ? installApproveBtn : installCloseBtn).requestFocus();
                        } else if (selected == installApproveBtn) {
                            (right ? installCloseBtn : installDeclineBtn).requestFocus();
                        } else {
                            (right ? installDeclineBtn : installApproveBtn).requestFocus();
                        }
                    }
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            if (isUninstallModalVisible()) {
                if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
                    hideUninstallModal();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            if (code == KeyEvent.KEYCODE_BUTTON_X) {
                if (focusedApp != null) {
                    if (focusedInRunningRow) {
                        stopSingleApp(focusedApp);
                    } else {
                        showUninstallModal(focusedApp);
                    }
                    return true;
                }
            } else if (code == KeyEvent.KEYCODE_BUTTON_Y) {
                stopAllApps();
                return true;
            } else if (code == KeyEvent.KEYCODE_BUTTON_L1 || code == KeyEvent.KEYCODE_BUTTON_R1) {
                refreshAll(true);
                return true;
            } else if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
                handleBackPress();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void initLocalAdbKeyAsync(final Intent intent) {
        final boolean triggerPair = intent != null && intent.getBooleanExtra(EXTRA_TRIGGER_TCP_PAIR, false);
        adbExecutor.execute(new Runnable() {
            @Override
            public void run() {
                LocalAdbClient.ensureAndLogPublicKey(PortalLauncherActivity.this);
                if (triggerPair) {
                    LocalAdbClient.triggerTcp5555PublicKeyRegistration(PortalLauncherActivity.this, 5555);
                }
            }
        });
    }

    private void handleBackPress() {
        long now = SystemClock.uptimeMillis();
        if (now - lastBackPressAtMs <= DOUBLE_BACK_MS) {
            lastBackPressAtMs = 0L;
            PortalSystemHelper.launchStockHome(this);
            return;
        }
        lastBackPressAtMs = now;
        showBanner(getString(R.string.back_again), false);
    }

    private View buildRootView() {
        FrameLayout root = new FrameLayout(this);
        root.setBackground(LiquidGlassDrawable.ambientBackdrop());

        LinearLayout mainColumn = new LinearLayout(this);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        mainColumn.setPadding(dp(24), dp(18), dp(24), dp(14));

        // 1. Top Header Bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(12));

        Drawable selfIcon = null;
        try {
            selfIcon = getPackageManager().getApplicationIcon(getPackageName());
        } catch (Exception ignored) {
        }
        if (selfIcon != null) {
            View brandIcon = createRoundedIconView(selfIcon, dp(32), dp(9));
            LinearLayout.LayoutParams brandLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            brandLp.rightMargin = dp(10);
            header.addView(brandIcon, brandLp);
        }

        TextView title = new TextView(this);
        title.setText(getString(R.string.app_name));
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title);

        String versionName = "";
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                versionName = "v" + pi.versionName.trim();
            }
        } catch (Exception ignored) {
        }
        if (!versionName.isEmpty()) {
            TextView versionView = new TextView(this);
            versionView.setText(versionName);
            versionView.setTextColor(COLOR_TEXT_SECONDARY);
            versionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            verLp.leftMargin = dp(7);
            verLp.topMargin = dp(5);
            header.addView(versionView, verLp);
        }

        adbStatusView = new TextView(this);
        adbStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        adbStatusView.setPadding(dp(12), dp(5), dp(12), dp(5));
        LinearLayout.LayoutParams adbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        adbLp.leftMargin = dp(14);
        header.addView(adbStatusView, adbLp);

        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        storageStatusView = new TextView(this);
        storageStatusView.setTextColor(COLOR_TEXT_SECONDARY);
        storageStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        LinearLayout.LayoutParams storageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        storageLp.rightMargin = dp(12);
        header.addView(storageStatusView, storageLp);

        // Frosted Liquid Glass status capsule: Wi-Fi icon + Battery % & icon + Clock
        LinearLayout statusCapsule = new LinearLayout(this);
        statusCapsule.setOrientation(LinearLayout.HORIZONTAL);
        statusCapsule.setGravity(Gravity.CENTER_VERTICAL);
        statusCapsule.setPadding(dp(14), dp(7), dp(14), dp(7));
        statusCapsule.setBackground(LiquidGlassDrawable.floatingPill(Color.parseColor("#16FFFFFF"), dp(18)));

        headerWifiIcon = new PortalQuickMenuOverlay.WifiIconView(this);
        LinearLayout.LayoutParams wifiLp = new LinearLayout.LayoutParams(dp(18), dp(14));
        wifiLp.rightMargin = dp(12);
        statusCapsule.addView(headerWifiIcon, wifiLp);

        headerBatteryText = new TextView(this);
        headerBatteryText.setTextColor(COLOR_TEXT_PRIMARY);
        headerBatteryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        headerBatteryText.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams batTextLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        batTextLp.rightMargin = dp(6);
        statusCapsule.addView(headerBatteryText, batTextLp);

        headerBatteryIcon = new PortalQuickMenuOverlay.BatteryIconView(this);
        LinearLayout.LayoutParams batIconLp = new LinearLayout.LayoutParams(dp(24), dp(12));
        batIconLp.rightMargin = dp(14);
        statusCapsule.addView(headerBatteryIcon, batIconLp);

        headerClockView = new TextView(this);
        headerClockView.setTextColor(COLOR_TEXT_PRIMARY);
        headerClockView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        headerClockView.setTypeface(Typeface.DEFAULT_BOLD);
        statusCapsule.addView(headerClockView);

        header.addView(statusCapsule, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout quickMenuBtn = createHeaderIconButton(
                PortalQuickMenuOverlay.PsIconView.ICON_SLIDERS,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!PortalHotkeyService.openQuickMenu()) {
                            showBanner(getString(R.string.quick_menu_service_offline), true);
                        }
                    }
                });
        quickMenuBtn.setContentDescription(getString(R.string.quick_menu));
        LinearLayout.LayoutParams qmLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        qmLp.leftMargin = dp(10);
        header.addView(quickMenuBtn, qmLp);

        mainColumn.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Fixed Running header with Stop all and Refresh actions
        LinearLayout runningHeader = new LinearLayout(this);
        runningHeader.setOrientation(LinearLayout.HORIZONTAL);
        runningHeader.setGravity(Gravity.CENTER_VERTICAL);
        runningHeader.setPadding(0, dp(2), 0, dp(6));

        runningSectionTitle = createSectionTitle(getString(R.string.running));
        runningSectionTitle.setPadding(dp(2), 0, 0, 0);
        runningHeader.addView(runningSectionTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout clearAllBtn = new LinearLayout(this);
        clearAllBtn.setOrientation(LinearLayout.HORIZONTAL);
        clearAllBtn.setGravity(Gravity.CENTER_VERTICAL);
        clearAllBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
        clearAllBtn.setFocusable(true);
        clearAllBtn.setClickable(true);
        clearAllBtn.setDefaultFocusHighlightEnabled(false);
        clearAllBtn.setBackground(LiquidGlassDrawable.subtleCard(COLOR_ACCENT_RED_BG, dp(16)));
        clearAllBtn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus
                        ? makeGlassRect(COLOR_ACCENT_RED_BG_FOCUSED, COLOR_ACCENT_RED, dp(16), true)
                        : LiquidGlassDrawable.subtleCard(COLOR_ACCENT_RED_BG, dp(16)));
            }
        });
        clearAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopAllApps();
            }
        });
        PortalQuickMenuOverlay.PsIconView trashIcon = new PortalQuickMenuOverlay.PsIconView(
                this, PortalQuickMenuOverlay.PsIconView.ICON_TRASH);
        LinearLayout.LayoutParams trashLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        trashLp.rightMargin = dp(6);
        clearAllBtn.addView(trashIcon, trashLp);

        TextView clearAllLabel = new TextView(this);
        clearAllLabel.setText(getString(R.string.stop_all));
        clearAllLabel.setTextColor(COLOR_TEXT_PRIMARY);
        clearAllLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        clearAllLabel.setTypeface(Typeface.DEFAULT_BOLD);
        clearAllBtn.addView(clearAllLabel);

        LinearLayout.LayoutParams clearAllLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearAllLp.rightMargin = dp(8);
        runningHeader.addView(clearAllBtn, clearAllLp);

        FrameLayout refreshIconBtn = createSectionIconButton(
                PortalQuickMenuOverlay.PsIconView.ICON_REFRESH,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        refreshAll(true);
                    }
                });
        refreshIconBtn.setContentDescription(getString(R.string.refresh));
        runningHeader.addView(refreshIconBtn, new LinearLayout.LayoutParams(dp(32), dp(32)));
        mainColumn.addView(runningHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HorizontalScrollView recentScroll = new HorizontalScrollView(this);
        recentScroll.setHorizontalScrollBarEnabled(false);
        recentScroll.setFocusable(false);
        recentScroll.setDefaultFocusHighlightEnabled(false);
        recentRow = new LinearLayout(this);
        recentRow.setOrientation(LinearLayout.HORIZONTAL);
        recentRow.setPadding(dp(2), dp(6), dp(2), dp(14));
        recentScroll.addView(recentRow);
        mainColumn.addView(recentScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3. Fixed All User Apps header with right-aligned Sort + Install pills
        LinearLayout appsHeader = new LinearLayout(this);
        appsHeader.setOrientation(LinearLayout.HORIZONTAL);
        appsHeader.setGravity(Gravity.CENTER_VERTICAL);
        appsHeader.setPadding(0, dp(2), 0, dp(6));

        TextView appsTitle = createSectionTitle(getString(R.string.all_apps));
        appsTitle.setPadding(dp(2), 0, 0, 0);
        appsHeader.addView(appsTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout sortBtn = new LinearLayout(this);
        sortBtn.setOrientation(LinearLayout.HORIZONTAL);
        sortBtn.setGravity(Gravity.CENTER_VERTICAL);
        sortBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
        sortBtn.setFocusable(true);
        sortBtn.setClickable(true);
        sortBtn.setDefaultFocusHighlightEnabled(false);
        sortBtn.setBackground(LiquidGlassDrawable.subtleCard(COLOR_CARD, dp(16)));
        sortBtn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus
                        ? makeGlassRect(COLOR_CARD_FOCUSED, dp(16), true)
                        : LiquidGlassDrawable.subtleCard(COLOR_CARD, dp(16)));
            }
        });
        sortBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cycleAppSortMode();
            }
        });
        PortalQuickMenuOverlay.PsIconView sortIcon = new PortalQuickMenuOverlay.PsIconView(
                this, PortalQuickMenuOverlay.PsIconView.ICON_SORT);
        LinearLayout.LayoutParams sortIconLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        sortIconLp.rightMargin = dp(6);
        sortBtn.addView(sortIcon, sortIconLp);

        sortAppsLabel = new TextView(this);
        sortAppsLabel.setText(PortalPrefs.getAppSortLabel(PortalPrefs.getAppSortMode(this)));
        sortAppsLabel.setTextColor(COLOR_TEXT_PRIMARY);
        sortAppsLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sortAppsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        sortBtn.addView(sortAppsLabel);

        LinearLayout.LayoutParams sortBtnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sortBtnLp.rightMargin = dp(8);
        appsHeader.addView(sortBtn, sortBtnLp);

        LinearLayout installBtn = new LinearLayout(this);
        installBtn.setOrientation(LinearLayout.HORIZONTAL);
        installBtn.setGravity(Gravity.CENTER_VERTICAL);
        installBtn.setPadding(dp(12), dp(6), dp(14), dp(6));
        installBtn.setFocusable(true);
        installBtn.setClickable(true);
        installBtn.setDefaultFocusHighlightEnabled(false);
        installBtn.setBackground(LiquidGlassDrawable.subtleCard(COLOR_CARD, dp(16)));
        installBtn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus
                        ? makeGlassRect(COLOR_CARD_FOCUSED, dp(16), true)
                        : LiquidGlassDrawable.subtleCard(COLOR_CARD, dp(16)));
            }
        });
        installBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showInstallModal();
            }
        });
        PortalQuickMenuOverlay.PsIconView plusIcon = new PortalQuickMenuOverlay.PsIconView(
                this, PortalQuickMenuOverlay.PsIconView.ICON_PLUS);
        LinearLayout.LayoutParams plusIconLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        plusIconLp.rightMargin = dp(5);
        installBtn.addView(plusIcon, plusIconLp);

        TextView installLabel = new TextView(this);
        installLabel.setText(getString(R.string.install_app));
        installLabel.setTextColor(COLOR_TEXT_PRIMARY);
        installLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        installLabel.setTypeface(Typeface.DEFAULT_BOLD);
        installBtn.addView(installLabel);

        appsHeader.addView(installBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mainColumn.addView(appsHeader, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3b. Independent vertically scrollable All Apps grid
        ScrollView appGridScroll = new ScrollView(this);
        appGridScroll.setVerticalScrollBarEnabled(false);
        appGridScroll.setVerticalFadingEdgeEnabled(true);
        appGridScroll.setFadingEdgeLength(dp(14));
        appGridScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        appGridScroll.setFocusable(false);
        appGridScroll.setDefaultFocusHighlightEnabled(false);

        appGridContainer = new LinearLayout(this);
        appGridContainer.setOrientation(LinearLayout.VERTICAL);
        appGridContainer.setPadding(0, dp(4), 0, dp(16));
        appGridScroll.addView(appGridContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mainColumn.addView(appGridScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 4. Bottom Controller Hint Bar
        TextView hints = new TextView(this);
        hints.setText(getString(R.string.controls));
        hints.setTextColor(COLOR_TEXT_SECONDARY);
        hints.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hints.setGravity(Gravity.CENTER);
        hints.setPadding(0, dp(8), 0, 0);
        mainColumn.addView(hints, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(mainColumn, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 5. Embedded Uninstall Confirmation Modal (in-window overlay, immune to PS Portal Dialog issues)
        uninstallOverlay = buildUninstallOverlay();
        root.addView(uninstallOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 5b. Embedded LAN QR APK Installer Modal
        installOverlay = buildInstallOverlay();
        root.addView(installOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 6. Inline Feedback Banner
        bannerView = new TextView(this);
        bannerView.setTextColor(COLOR_TEXT_PRIMARY);
        bannerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        bannerView.setTypeface(Typeface.DEFAULT_BOLD);
        bannerView.setPadding(dp(20), dp(10), dp(20), dp(10));
        bannerView.setVisibility(View.GONE);
        FrameLayout.LayoutParams bannerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bannerLp.bottomMargin = dp(42);
        root.addView(bannerView, bannerLp);

        return root;
    }

    private TextView createSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT_SECONDARY);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(2), dp(4), 0, dp(2));
        return tv;
    }

    private FrameLayout createHeaderIconButton(int iconType, View.OnClickListener onClick) {
        return createSquareIconButton(iconType, dp(20), dp(18), true, onClick);
    }

    private FrameLayout createSectionIconButton(int iconType, View.OnClickListener onClick) {
        return createSquareIconButton(iconType, dp(16), dp(16), false, onClick);
    }

    private FrameLayout createSquareIconButton(
            int iconType, int iconSizePx, final int radiusPx, final boolean floating, View.OnClickListener onClick) {
        FrameLayout btn = new FrameLayout(this);
        btn.setFocusable(true);
        btn.setClickable(true);
        btn.setDefaultFocusHighlightEnabled(false);
        btn.setBackground(floating
                ? LiquidGlassDrawable.floatingPill(Color.parseColor("#16FFFFFF"), radiusPx)
                : LiquidGlassDrawable.subtleCard(COLOR_CARD, radiusPx));
        btn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    v.setBackground(makeGlassRect(COLOR_CARD_FOCUSED, radiusPx, true));
                } else {
                    v.setBackground(floating
                            ? LiquidGlassDrawable.floatingPill(Color.parseColor("#16FFFFFF"), radiusPx)
                            : LiquidGlassDrawable.subtleCard(COLOR_CARD, radiusPx));
                }
            }
        });
        btn.setOnClickListener(onClick);
        PortalQuickMenuOverlay.PsIconView icon = new PortalQuickMenuOverlay.PsIconView(this, iconType);
        btn.addView(icon, new FrameLayout.LayoutParams(iconSizePx, iconSizePx, Gravity.CENTER));
        return btn;
    }

    private LinearLayout.LayoutParams pillMargins() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(10);
        return lp;
    }

    private TextView createActionPill(String label, final int normalColor, final int focusedColor) {
        final TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextColor(COLOR_TEXT_PRIMARY);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        btn.setFocusable(true);
        btn.setFocusableInTouchMode(false);
        btn.setDefaultFocusHighlightEnabled(false);
        btn.setClickable(true);
        btn.setBackground(LiquidGlassDrawable.quietTile(normalColor, dp(18)));
        btn.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                focusedApp = null;
                v.setBackground(hasFocus
                        ? makeGlassRect(focusedColor, dp(18), true)
                        : LiquidGlassDrawable.quietTile(normalColor, dp(18)));
            }
        });
        return btn;
    }

    private int getEffectiveTlsPort() {
        if (discoveredTlsPort > 0) {
            return discoveredTlsPort;
        }
        return parsePort(PortalSystemHelper.getSystemProperty("service.adb.tls.port"));
    }

    private void refreshAll(final boolean showFeedback) {
        if (showFeedback) {
            adbPortRediscoverAttempts = 0;
            if (!localAdbAuthorized && PortalSystemHelper.isWifiAdbEnabled(this)) {
                discoveredTlsPort = -1;
                restartNsdDiscovery();
            }
        }
        allUserApps = PortalSystemHelper.loadUserApps(this);
        updateSortButtonLabel();
        updateTopStatus();
        populateRunningRow();
        populateAppGrid();
        refreshRunningPackagesAsync(showFeedback);
    }

    private void updateSortButtonLabel() {
        if (sortAppsLabel != null) {
            sortAppsLabel.setText(PortalPrefs.getAppSortLabel(PortalPrefs.getAppSortMode(this)));
        }
    }

    private void cycleAppSortMode() {
        int next = PortalPrefs.nextAppSortMode(PortalPrefs.getAppSortMode(this));
        PortalPrefs.setAppSortMode(this, next);
        PortalSystemHelper.sortUserApps(allUserApps, next);
        updateSortButtonLabel();
        populateAppGrid();
        showBanner(getString(R.string.app_sort_changed, PortalPrefs.getAppSortLabel(next)), false);
    }

    private void refreshRunningPackagesAsync(final boolean showFeedback) {
        final int tlsPort = getEffectiveTlsPort();
        if (tlsPort <= 0) {
            localAdbAuthorized = false;
            runningPackages.clear();
            updateTopStatus();
            populateRunningRow();
            populateAppGrid();
            if (PortalSystemHelper.isWifiAdbEnabled(this) && adbPortRediscoverAttempts < 3) {
                adbPortRediscoverAttempts++;
                mainHandler.removeCallbacks(rediscoverTlsPortRunnable);
                mainHandler.postDelayed(rediscoverTlsPortRunnable, 1200L);
            }
            if (showFeedback) {
                showBanner(getString(R.string.searching), false);
            }
            return;
        }

        adbExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final Set<String> live = LocalAdbClient.queryRunningPackages(PortalLauncherActivity.this, tlsPort);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (live != null) {
                            adbPortRediscoverAttempts = 0;
                            mainHandler.removeCallbacks(rediscoverTlsPortRunnable);
                            localAdbAuthorized = true;
                            runningPackages = live;
                        } else {
                            localAdbAuthorized = false;
                            runningPackages.clear();
                            if (discoveredTlsPort == tlsPort) {
                                discoveredTlsPort = -1;
                            }
                            if (PortalSystemHelper.isWifiAdbEnabled(PortalLauncherActivity.this)
                                    && adbPortRediscoverAttempts < 3) {
                                adbPortRediscoverAttempts++;
                                mainHandler.removeCallbacks(rediscoverTlsPortRunnable);
                                mainHandler.postDelayed(rediscoverTlsPortRunnable, 1200L);
                            }
                        }
                        updateTopStatus();
                        populateRunningRow();
                        populateAppGrid();
                        if (showFeedback) {
                            int runningCount = countRunningUserApps();
                            if (localAdbAuthorized) {
                                showBanner(getResources().getQuantityString(R.plurals.refresh_result, runningCount, runningCount), false);
                            } else {
                                showBanner(getString(R.string.port_changed), false);
                            }
                        }
                    }
                });
            }
        });
    }

    private int countRunningUserApps() {
        int count = 0;
        for (PortalSystemHelper.AppEntry entry : allUserApps) {
            if (runningPackages.contains(entry.packageName)) {
                count++;
            }
        }
        return count;
    }

    private void updateTopStatus() {
        String ip = PortalSystemHelper.getWifiIpAddress(this);
        boolean wifiAdb = PortalSystemHelper.isWifiAdbEnabled(this);
        int effectiveTlsPort = getEffectiveTlsPort();
        int effectiveTcpPort = parsePort(PortalSystemHelper.getSystemProperty("service.adb.tcp.port"));

        String statusText;
        int badgeBg;
        int badgeText;
        if (wifiAdb && effectiveTlsPort > 0 && ip != null) {
            statusText = getString(R.string.adb_address, ip, effectiveTlsPort,
                    localAdbAuthorized ? getString(R.string.ready) : "");
            badgeBg = Color.parseColor("#1834D399");
            badgeText = COLOR_ACCENT_GREEN;
        } else if (effectiveTcpPort > 0 && ip != null) {
            statusText = getString(R.string.adb_address, ip, effectiveTcpPort, "");
            badgeBg = Color.parseColor("#1834D399");
            badgeText = COLOR_ACCENT_GREEN;
        } else if (wifiAdb && ip != null) {
            statusText = getString(R.string.waiting, ip);
            badgeBg = Color.parseColor("#1AFFFFFF");
            badgeText = COLOR_TEXT_PRIMARY;
        } else if (ip != null) {
            statusText = getString(R.string.wifi_ip, ip);
            badgeBg = COLOR_PANEL;
            badgeText = COLOR_TEXT_SECONDARY;
        } else {
            statusText = getString(R.string.no_wifi);
            badgeBg = COLOR_PANEL;
            badgeText = COLOR_TEXT_SECONDARY;
        }

        adbStatusView.setText(statusText);
        adbStatusView.setTextColor(badgeText);
        adbStatusView.setBackground(LiquidGlassDrawable.floatingPill(badgeBg, dp(14)));

        String storage = PortalSystemHelper.getStorageText();
        if (storageStatusView != null) {
            if (!storage.isEmpty()) {
                storageStatusView.setText(storage);
                storageStatusView.setVisibility(View.VISIBLE);
            } else {
                storageStatusView.setVisibility(View.GONE);
            }
        }
        if (headerWifiIcon != null) {
            headerWifiIcon.setConnected(PortalSystemHelper.isWifiConnected(this));
        }
        int batteryPct = PortalSystemHelper.getBatteryPercent(this);
        boolean charging = PortalSystemHelper.isBatteryCharging(this);
        if (headerBatteryText != null) {
            headerBatteryText.setText(batteryPct >= 0 ? (batteryPct + "%") : "--%");
        }
        if (headerBatteryIcon != null) {
            headerBatteryIcon.setBattery(batteryPct, charging);
        }
        if (headerClockView != null) {
            headerClockView.setText(clockFormat.format(new Date()));
        }
    }

    private void populateRunningRow() {
        recentRow.removeAllViews();

        boolean wirelessEnabled = PortalSystemHelper.isWifiAdbEnabled(this);
        List<PortalSystemHelper.AppEntry> runningUserApps = new ArrayList<>();
        if (localAdbAuthorized) {
            for (PortalSystemHelper.AppEntry entry : allUserApps) {
                if (runningPackages.contains(entry.packageName)) {
                    runningUserApps.add(entry);
                }
            }
            Collections.sort(runningUserApps, new Comparator<PortalSystemHelper.AppEntry>() {
                @Override
                public int compare(PortalSystemHelper.AppEntry a, PortalSystemHelper.AppEntry b) {
                    if (a.lastTimeUsed != b.lastTimeUsed) {
                        return Long.compare(b.lastTimeUsed, a.lastTimeUsed);
                    }
                    return a.label.compareToIgnoreCase(b.label);
                }
            });
            runningSectionTitle.setText(getString(R.string.running_count, runningUserApps.size()));
        } else {
            runningSectionTitle.setText(wirelessEnabled ? R.string.running_wait : R.string.running);
        }

        if (runningUserApps.isEmpty()) {
            TextView emptyPill = new TextView(this);
            if (localAdbAuthorized) {
                emptyPill.setText(R.string.no_running);
            } else if (!wirelessEnabled) {
                emptyPill.setText(R.string.enable_running);
            } else {
                emptyPill.setText(getEffectiveTlsPort() > 0 ? R.string.authorize_running : R.string.searching);
            }
            emptyPill.setTextColor(COLOR_TEXT_SECONDARY);
            emptyPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            emptyPill.setPadding(dp(16), dp(12), dp(16), dp(12));
            emptyPill.setBackground(LiquidGlassDrawable.subtleCard(COLOR_PANEL, dp(14)));
            recentRow.addView(emptyPill);
            return;
        }

        for (final PortalSystemHelper.AppEntry entry : runningUserApps) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(10), dp(8), dp(12), dp(8));
            card.setBackground(LiquidGlassDrawable.subtleCard(COLOR_PANEL, dp(16)));

            LinearLayout launchArea = new LinearLayout(this);
            launchArea.setOrientation(LinearLayout.HORIZONTAL);
            launchArea.setGravity(Gravity.CENTER_VERTICAL);
            launchArea.setFocusable(true);
            launchArea.setDefaultFocusHighlightEnabled(false);
            launchArea.setClickable(true);
            launchArea.setPadding(dp(8), dp(6), dp(10), dp(6));
            launchArea.setBackground(null);
            launchArea.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean hasFocus) {
                    if (hasFocus) {
                        focusedApp = entry;
                        focusedInRunningRow = true;
                    }
                    v.setBackground(hasFocus
                            ? makeGlassRect(COLOR_CARD_FOCUSED, dp(12), true)
                            : null);
                }
            });
            launchArea.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launchAppEntry(entry);
                }
            });
            launchArea.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    stopSingleApp(entry);
                    return true;
                }
            });

            View icon = createRoundedIconView(entry.icon, dp(38), dp(10));
            launchArea.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                    dp(116), ViewGroup.LayoutParams.WRAP_CONTENT);
            textLp.leftMargin = dp(10);

            TextView name = new TextView(this);
            name.setText(entry.label);
            name.setTextColor(COLOR_TEXT_PRIMARY);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(name);

            TextView sub = new TextView(this);
            String timeText = PortalSystemHelper.formatRelativeTime(entry.lastTimeUsed);
            sub.setText(timeText.isEmpty() ? getString(R.string.running_badge) : getString(R.string.running_when, timeText));
            sub.setTextColor(COLOR_ACCENT_GREEN);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            sub.setSingleLine(true);
            textCol.addView(sub);

            launchArea.addView(textCol, textLp);
            card.addView(launchArea);

            TextView stopBtn = createActionPill(getString(R.string.stop), COLOR_ACCENT_RED_BG, COLOR_ACCENT_RED_BG_FOCUSED);
            stopBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            stopBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
            stopBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stopSingleApp(entry);
                }
            });
            LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            stopLp.leftMargin = dp(6);
            card.addView(stopBtn, stopLp);

            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.rightMargin = dp(12);
            recentRow.addView(card, cardLp);
        }
    }

    private void populateAppGrid() {
        appGridContainer.removeAllViews();
        if (allUserApps.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(getString(R.string.no_apps));
            empty.setTextColor(COLOR_TEXT_SECONDARY);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            empty.setPadding(dp(8), dp(24), dp(8), dp(24));
            appGridContainer.addView(empty);
            return;
        }

        final int columns = 4;
        int total = allUserApps.size();
        View firstCard = null;

        for (int i = 0; i < total; i += columns) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.bottomMargin = dp(12);

            for (int c = 0; c < columns; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (c < columns - 1) {
                    cellLp.rightMargin = dp(12);
                }
                if (idx < total) {
                    View card = createAppCard(allUserApps.get(idx));
                    if (firstCard == null) {
                        firstCard = card;
                    }
                    row.addView(card, cellLp);
                } else {
                    View filler = new View(this);
                    row.addView(filler, cellLp);
                }
            }
            appGridContainer.addView(row, rowLp);
        }

        if (firstCard != null && getCurrentFocus() == null) {
            firstCard.requestFocus();
        }
    }

    private View createAppCard(final PortalSystemHelper.AppEntry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setFocusable(true);
        card.setDefaultFocusHighlightEnabled(false);
        card.setClickable(true);
        card.setBackground(LiquidGlassDrawable.subtleCard(COLOR_CARD, dp(16)));

        card.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    focusedApp = entry;
                    focusedInRunningRow = false;
                }
                v.setBackground(hasFocus
                        ? makeGlassRect(COLOR_CARD_FOCUSED, dp(16), true)
                        : LiquidGlassDrawable.subtleCard(COLOR_CARD, dp(16)));
            }
        });

        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchAppEntry(entry);
            }
        });

        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showUninstallModal(entry);
                return true;
            }
        });

        View icon = createRoundedIconView(entry.icon, dp(44), dp(12));
        card.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        infoLp.leftMargin = dp(12);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = new TextView(this);
        name.setText(entry.label);
        name.setTextColor(COLOR_TEXT_PRIMARY);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (localAdbAuthorized && runningPackages.contains(entry.packageName)) {
            TextView runningBadge = new TextView(this);
            runningBadge.setText(getString(R.string.running_badge));
            runningBadge.setTextColor(COLOR_ACCENT_GREEN);
            runningBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            runningBadge.setTypeface(Typeface.DEFAULT_BOLD);
            runningBadge.setSingleLine(true);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            badgeLp.leftMargin = dp(6);
            titleRow.addView(runningBadge, badgeLp);
        }

        info.addView(titleRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView pkgView = new TextView(this);
        pkgView.setText(entry.packageName);
        pkgView.setTextColor(COLOR_TEXT_TERTIARY);
        pkgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        pkgView.setSingleLine(true);
        pkgView.setEllipsize(TextUtils.TruncateAt.END);
        pkgView.setPadding(0, dp(2), 0, 0);
        info.addView(pkgView);

        card.addView(info, infoLp);
        return card;
    }

    private void launchAppEntry(PortalSystemHelper.AppEntry entry) {
        if (!PortalSystemHelper.launchApp(this, entry)) {
            showBanner(getString(R.string.launch_failed, entry.label), true);
        }
    }

    private void stopSingleApp(final PortalSystemHelper.AppEntry entry) {
        final int tlsPort = getEffectiveTlsPort();
        if (tlsPort <= 0) {
            showBanner(getString(R.string.enable_stop), true);
            return;
        }
        adbExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final LocalAdbClient.ShellResult res = LocalAdbClient.forceStopPackage(
                        PortalLauncherActivity.this, tlsPort, entry.packageName);
                final Set<String> live = res.ok
                        ? LocalAdbClient.queryRunningPackages(PortalLauncherActivity.this, tlsPort)
                        : null;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (res.ok) {
                            localAdbAuthorized = true;
                            if (live != null) {
                                runningPackages = live;
                            } else {
                                runningPackages.remove(entry.packageName);
                            }
                            updateTopStatus();
                            populateRunningRow();
                            populateAppGrid();
                            showBanner(getString(R.string.stopped, entry.label), false);
                        } else {
                            showBanner(getString(R.string.stop_failed, res.error != null ? res.error : getString(R.string.unauthorized)), true);
                        }
                    }
                });
            }
        });
    }

    private void stopAllApps() {
        final int tlsPort = getEffectiveTlsPort();
        if (tlsPort <= 0) {
            showBanner(getString(R.string.enable_stop), true);
            return;
        }
        final List<String> targets = new ArrayList<>();
        for (PortalSystemHelper.AppEntry entry : allUserApps) {
            if (!localAdbAuthorized || runningPackages.contains(entry.packageName)) {
                targets.add(entry.packageName);
            }
        }
        if (targets.isEmpty()) {
            showBanner(getString(R.string.no_running), false);
            return;
        }
        adbExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final LocalAdbClient.ShellResult res = LocalAdbClient.forceStopPackages(
                        PortalLauncherActivity.this, tlsPort, targets);
                final Set<String> live = res.ok
                        ? LocalAdbClient.queryRunningPackages(PortalLauncherActivity.this, tlsPort)
                        : null;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (res.ok) {
                            localAdbAuthorized = true;
                            if (live != null) {
                                runningPackages = live;
                            } else {
                                runningPackages.clear();
                            }
                            updateTopStatus();
                            populateRunningRow();
                            populateAppGrid();
                            showBanner(getResources().getQuantityString(R.plurals.stop_result, targets.size(), targets.size()), false);
                        } else {
                            showBanner(getString(R.string.stop_all_failed, res.error != null ? res.error : getString(R.string.unauthorized)), true);
                        }
                    }
                });
            }
        });
    }

    private void toggleWifiAdb() {
        if (!PortalSystemHelper.hasWriteSecureSettings(this)) {
            showBanner(getString(R.string.secure_permission), true);
            return;
        }
        boolean target = !PortalSystemHelper.isWifiAdbEnabled(this);
        PortalPrefs.setAutoWifiAdbEnabled(this, target);
        if (!target) {
            discoveredTlsPort = -1;
            localAdbAuthorized = false;
            runningPackages.clear();
        }
        boolean ok = PortalSystemHelper.setWifiAdbEnabled(this, target);
        if (ok) {
            showBanner(target ? getString(R.string.adb_enabled) : getString(R.string.adb_disabled), false);
            if (target) {
                restartNsdDiscovery();
            }
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    refreshAll(false);
                }
            }, 1800L);
        } else {
            showBanner(getString(R.string.adb_failed), true);
        }
        updateTopStatus();
        populateRunningRow();
        populateAppGrid();
    }

    private void cycleScreenTimeout() {
        if (!PortalSystemHelper.hasWriteSettings(this)) {
            showBanner(getString(R.string.settings_permission), true);
            return;
        }
        int current = PortalSystemHelper.getScreenOffTimeoutMs(this);
        int next = PortalSystemHelper.nextTimeoutMs(current);
        if (PortalSystemHelper.setScreenOffTimeoutMs(this, next)) {
            PortalPrefs.setPreferredScreenTimeoutMs(this, next);
            updateTopStatus();
            showBanner(getString(R.string.timeout_saved, PortalSystemHelper.formatTimeout(next)), false);
        } else {
            showBanner(getString(R.string.timeout_failed), true);
        }
    }

    private void toggleCaptivePortal() {
        if (!PortalSystemHelper.hasWriteSecureSettings(this)) {
            showBanner(getString(R.string.secure_permission), true);
            return;
        }
        boolean targetDomestic = !PortalSystemHelper.isDomesticCaptivePortal(this);
        if (PortalSystemHelper.setDomesticCaptivePortal(this, targetDomestic)) {
            updateTopStatus();
            showBanner(
                    targetDomestic
                            ? getString(R.string.china_enabled)
                            : getString(R.string.default_restored),
                    false);
        } else {
            showBanner(getString(R.string.check_failed), true);
        }
    }

    private FrameLayout buildInstallOverlay() {
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(Color.parseColor("#B806070A"));
        scrim.setClickable(true);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideInstallModal();
            }
        });
        scrim.setFocusable(false);
        scrim.setFocusableInTouchMode(false);
        scrim.setDefaultFocusHighlightEnabled(false);
        scrim.setVisibility(View.GONE);

        LinearLayout dialog = new LinearLayout(this);
        dialog.setOrientation(LinearLayout.HORIZONTAL);
        dialog.setGravity(Gravity.CENTER_VERTICAL);
        dialog.setPadding(dp(26), dp(24), dp(26), dp(24));
        dialog.setClickable(true);
        dialog.setFocusable(false);
        dialog.setFocusableInTouchMode(false);
        dialog.setDefaultFocusHighlightEnabled(false);
        dialog.setBackground(LiquidGlassDrawable.floatingPill(Color.parseColor("#EE16181D"), dp(22)));

        // Left: Crisp white rounded QR card
        final int qrRadius = dp(14);
        FrameLayout qrFrame = new FrameLayout(this);
        qrFrame.setBackgroundColor(Color.WHITE);
        qrFrame.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), qrRadius);
            }
        });
        qrFrame.setClipToOutline(true);

        installQrView = new ImageView(this);
        installQrView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrFrame.addView(installQrView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(dp(188), dp(188));
        qrLp.rightMargin = dp(24);
        dialog.addView(qrFrame, qrLp);

        // Right: Title, URL pill, live status, Close button
        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(getString(R.string.wireless_install_title));
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        rightCol.addView(title);

        TextView sub = new TextView(this);
        sub.setText(getString(R.string.wireless_install_description));
        sub.setTextColor(COLOR_TEXT_SECONDARY);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sub.setPadding(0, dp(5), 0, dp(12));
        rightCol.addView(sub);

        installUrlView = new TextView(this);
        installUrlView.setTextColor(COLOR_TEXT_PRIMARY);
        installUrlView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        installUrlView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        installUrlView.setPadding(dp(14), dp(9), dp(14), dp(9));
        installUrlView.setBackground(LiquidGlassDrawable.subtleCard(Color.parseColor("#18FFFFFF"), dp(12)));
        rightCol.addView(installUrlView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        installStatusView = new TextView(this);
        installStatusView.setTextColor(COLOR_TEXT_SECONDARY);
        installStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        installStatusView.setPadding(dp(2), dp(12), dp(2), dp(16));
        installStatusView.setMinLines(2);
        rightCol.addView(installStatusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);

        installDeclineBtn = createActionPill(getString(R.string.wireless_install_decline), COLOR_CARD, COLOR_CARD_FOCUSED);
        installDeclineBtn.setVisibility(View.GONE);
        installDeclineBtn.setOnClickListener(v -> finishInstallApproval(false));
        btnRow.addView(installDeclineBtn, pillMargins());

        installApproveBtn = createActionPill(getString(R.string.wireless_install_approve), COLOR_CARD, COLOR_CARD_FOCUSED);
        installApproveBtn.setVisibility(View.GONE);
        installApproveBtn.setOnClickListener(v -> finishInstallApproval(true));
        btnRow.addView(installApproveBtn, pillMargins());

        installCloseBtn = createActionPill(getString(R.string.close), COLOR_CARD, COLOR_CARD_FOCUSED);
        installCloseBtn.setPadding(dp(24), dp(9), dp(24), dp(9));
        installCloseBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideInstallModal();
            }
        });
        btnRow.addView(installCloseBtn);
        rightCol.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.addView(rightCol, new LinearLayout.LayoutParams(
                dp(360), ViewGroup.LayoutParams.WRAP_CONTENT));

        scrim.addView(dialog, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return scrim;
    }

    private boolean isInstallModalVisible() {
        return installOverlay != null && installOverlay.getVisibility() == View.VISIBLE;
    }

    private void showInstallModal() {
        String ip = PortalSystemHelper.getWifiIpAddress(this);
        if (ip == null || ip.isEmpty()) {
            showBanner(getString(R.string.wireless_install_wifi_required), true);
            return;
        }
        if (getEffectiveTlsPort() <= 0) {
            showBanner(getString(R.string.wireless_install_adb_required), true);
            return;
        }

        stopApkWebServer();
        final int currentSession = apkWebSession;
        apkWebServer = new PortalApkWebServer(
                this,
                new PortalApkWebServer.TlsPortProvider() {
                    @Override
                    public int getEffectiveTlsPort() {
                        return PortalLauncherActivity.this.getEffectiveTlsPort();
                    }
                },
                new PortalApkWebServer.Callback() {
                    @Override
                    public void onStatusChanged(final String statusText, final boolean isError, final boolean isSuccess) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (installStatusView == null || currentSession != apkWebSession) {
                                    return;
                                }
                                installStatusView.setText(statusText);
                                if (isError) {
                                    installStatusView.setTextColor(COLOR_ACCENT_RED);
                                } else if (isSuccess) {
                                    installStatusView.setTextColor(COLOR_ACCENT_GREEN);
                                } else {
                                    installStatusView.setTextColor(COLOR_TEXT_PRIMARY);
                                }
                            }
                        });
                    }

                    @Override
                    public boolean confirmInstall(String fileName, String packageName) {
                        return requestInstallApproval(currentSession, fileName, packageName);
                    }

                    @Override
                    public void onAppInstalled(final String fileName) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (currentSession == apkWebSession && !isFinishing() && !isDestroyed()) {
                                    refreshAll(false);
                                    showBanner(getString(R.string.wireless_install_success, fileName), false);
                                }
                            }
                        });
                    }
                });

        int port;
        try {
            port = apkWebServer.start(ip);
        } catch (Exception e) {
            stopApkWebServer();
            showBanner(getString(R.string.wireless_install_server_failed, e.getMessage() != null
                    ? e.getMessage() : getString(R.string.unknown_error)), true);
            return;
        }

        final String url = apkWebServer.getInstallUrl(ip, port);
        installUrlView.setText(url);
        Bitmap qr = QrCodeGenerator.createBitmap(url, dp(188));
        installQrView.setImageBitmap(qr);
        installStatusView.setText(getString(R.string.wireless_install_waiting));
        installStatusView.setTextColor(COLOR_TEXT_SECONDARY);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        installOverlay.setVisibility(View.VISIBLE);
        installCloseBtn.post(new Runnable() {
            @Override
            public void run() {
                installCloseBtn.requestFocus();
            }
        });
    }

    private void hideInstallModal() {
        stopApkWebServer();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (installOverlay != null) {
            installOverlay.setVisibility(View.GONE);
        }
    }

    private boolean requestInstallApproval(int session, String fileName, String packageName) {
        CompletableFuture<Boolean> approval = new CompletableFuture<>();
        if (!mainHandler.post(() -> {
            if (session != apkWebSession || !isInstallModalVisible() || approval.isDone()) {
                approval.complete(false);
                return;
            }
            // One upload can wait for approval at a time.
            pendingInstallApproval = approval;
            installStatusView.setText(getString(R.string.wireless_install_review, fileName, packageName));
            installStatusView.setTextColor(COLOR_TEXT_PRIMARY);
            installDeclineBtn.setVisibility(View.VISIBLE);
            installApproveBtn.setVisibility(View.VISIBLE);
            installDeclineBtn.requestFocus();
        })) {
            return false;
        }

        try {
            return approval.get(45, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException ignored) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            approval.complete(false);
            mainHandler.post(() -> clearInstallApproval(approval));
        }
    }

    private void clearInstallApproval(CompletableFuture<Boolean> approval) {
        if (pendingInstallApproval != approval) {
            return;
        }
        pendingInstallApproval = null;
        if (installDeclineBtn.hasFocus() || installApproveBtn.hasFocus()) {
            installCloseBtn.requestFocus();
        }
        installDeclineBtn.setVisibility(View.GONE);
        installApproveBtn.setVisibility(View.GONE);
    }

    private void finishInstallApproval(boolean allowed) {
        if (pendingInstallApproval != null) {
            CompletableFuture<Boolean> approval = pendingInstallApproval;
            approval.complete(allowed);
            clearInstallApproval(approval);
        }
    }

    private void stopApkWebServer() {
        apkWebSession++;
        finishInstallApproval(false);
        if (apkWebServer != null) {
            apkWebServer.stop();
            apkWebServer = null;
        }
    }

    private FrameLayout buildUninstallOverlay() {
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(Color.parseColor("#B8050912"));
        scrim.setClickable(true);
        scrim.setFocusable(false);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideUninstallModal();
            }
        });

        LinearLayout dialog = new LinearLayout(this);
        dialog.setOrientation(LinearLayout.VERTICAL);
        dialog.setPadding(dp(24), dp(22), dp(24), dp(20));
        dialog.setClickable(true);
        dialog.setBackground(LiquidGlassDrawable.floatingPill(Color.parseColor("#EB181A1F"), dp(20)));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        uninstallIconSlot = new FrameLayout(this);
        topRow.addView(uninstallIconSlot, new LinearLayout.LayoutParams(dp(48), dp(48)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleColLp.leftMargin = dp(14);

        uninstallTitleView = new TextView(this);
        uninstallTitleView.setTextColor(COLOR_TEXT_PRIMARY);
        uninstallTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        uninstallTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(uninstallTitleView);

        uninstallSubView = new TextView(this);
        uninstallSubView.setTextColor(COLOR_TEXT_SECONDARY);
        uninstallSubView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        uninstallSubView.setPadding(0, dp(3), 0, 0);
        titleCol.addView(uninstallSubView);

        topRow.addView(titleCol, titleColLp);
        dialog.addView(topRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView desc = new TextView(this);
        desc.setText(getString(R.string.uninstall_message));
        desc.setTextColor(COLOR_TEXT_SECONDARY);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        desc.setPadding(0, dp(16), 0, dp(20));
        dialog.addView(desc);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);

        uninstallCancelBtn = createActionPill(getString(R.string.cancel), COLOR_CARD, COLOR_CARD_FOCUSED);
        uninstallCancelBtn.setPadding(dp(22), dp(10), dp(22), dp(10));
        uninstallCancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideUninstallModal();
            }
        });
        btnRow.addView(uninstallCancelBtn, pillMargins());

        uninstallConfirmBtn = createActionPill(getString(R.string.uninstall), COLOR_ACCENT_RED_BG, COLOR_ACCENT_RED_BG_FOCUSED);
        uninstallConfirmBtn.setPadding(dp(22), dp(10), dp(22), dp(10));
        uninstallConfirmBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmUninstallApp();
            }
        });
        btnRow.addView(uninstallConfirmBtn);

        dialog.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams dlgLp = new FrameLayout.LayoutParams(
                dp(420), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        scrim.addView(dialog, dlgLp);
        return scrim;
    }

    private boolean isUninstallModalVisible() {
        return uninstallOverlay != null && uninstallOverlay.getVisibility() == View.VISIBLE;
    }

    private void showUninstallModal(PortalSystemHelper.AppEntry entry) {
        if (entry == null) {
            return;
        }
        pendingUninstallApp = entry;
        uninstallIconSlot.removeAllViews();
        uninstallIconSlot.addView(
                createRoundedIconView(entry.icon, dp(48), dp(12)),
                new FrameLayout.LayoutParams(dp(48), dp(48)));
        uninstallTitleView.setText(getString(R.string.uninstall_title, entry.label));
        uninstallSubView.setText(entry.packageName);
        uninstallConfirmBtn.setEnabled(true);
        uninstallConfirmBtn.setText(getString(R.string.uninstall));
        uninstallOverlay.setVisibility(View.VISIBLE);
        uninstallCancelBtn.post(new Runnable() {
            @Override
            public void run() {
                uninstallCancelBtn.requestFocus();
            }
        });
    }

    private void hideUninstallModal() {
        pendingUninstallApp = null;
        if (uninstallOverlay != null) {
            uninstallOverlay.setVisibility(View.GONE);
        }
    }

    private void confirmUninstallApp() {
        final PortalSystemHelper.AppEntry target = pendingUninstallApp;
        if (target == null) {
            hideUninstallModal();
            return;
        }
        final int tlsPort = getEffectiveTlsPort();
        if (tlsPort <= 0) {
            hideUninstallModal();
            showBanner(getString(R.string.enable_uninstall), true);
            return;
        }
        uninstallConfirmBtn.setEnabled(false);
        uninstallConfirmBtn.setText(getString(R.string.uninstalling));

        adbExecutor.execute(new Runnable() {
            @Override
            public void run() {
                final LocalAdbClient.ShellResult res = LocalAdbClient.uninstallPackage(
                        PortalLauncherActivity.this, tlsPort, target.packageName);
                final boolean success = res.ok && res.output != null && res.output.contains("Success");
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        hideUninstallModal();
                        if (success) {
                            refreshAll(false);
                            showBanner(getString(R.string.uninstalled, target.label), false);
                        } else {
                            String reason = (res.output != null && !res.output.trim().isEmpty())
                                    ? res.output.trim()
                                    : (res.error != null ? res.error : getString(R.string.unknown_error));
                            showBanner(getString(R.string.uninstall_failed, reason), true);
                        }
                    }
                });
            }
        });
    }

    private void showBanner(String message, boolean isError) {
        mainHandler.removeCallbacks(hideBannerRunnable);
        bannerView.setText(message);
        bannerView.setBackground(makeGlassRect(
                isError ? Color.parseColor("#DD5B1B1B") : Color.parseColor("#E61C1E24"),
                isError ? COLOR_ACCENT_RED : COLOR_BORDER_FOCUSED,
                dp(20),
                true));
        bannerView.setVisibility(View.VISIBLE);
        mainHandler.postDelayed(hideBannerRunnable, 3200L);
    }

    private void restartNsdDiscovery() {
        stopNsdDiscovery();
        startNsdDiscovery();
    }

    private void startNsdDiscovery() {
        if (nsdManager == null || nsdDiscovering) {
            return;
        }
        nsdListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {
                nsdDiscovering = true;
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (serviceInfo == null) {
                    return;
                }
                try {
                    nsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                        @Override
                        public void onResolveFailed(NsdServiceInfo si, int errorCode) {
                        }

                        @Override
                        public void onServiceResolved(NsdServiceInfo si) {
                            InetAddress host = si.getHost();
                            int port = si.getPort();
                            if (port > 0 && PortalSystemHelper.isLocalAddress(PortalLauncherActivity.this, host)) {
                                boolean portChanged = (discoveredTlsPort != port);
                                discoveredTlsPort = port;
                                mainHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        updateTopStatus();
                                        if (portChanged || !localAdbAuthorized) {
                                            refreshRunningPackagesAsync(false);
                                        }
                                    }
                                });
                            }
                        }
                    });
                } catch (Exception e) {
                    Log.w(TAG, "NSD resolve failed", e);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                discoveredTlsPort = -1;
                if (!PortalSystemHelper.isWifiAdbEnabled(PortalLauncherActivity.this)) {
                    localAdbAuthorized = false;
                    runningPackages.clear();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            updateTopStatus();
                            populateRunningRow();
                            populateAppGrid();
                        }
                    });
                }
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                nsdDiscovering = false;
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                nsdDiscovering = false;
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                nsdDiscovering = false;
            }
        };
        try {
            nsdManager.discoverServices(ADB_TLS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, nsdListener);
        } catch (Exception e) {
            Log.w(TAG, "Failed to start NSD discovery", e);
        }
    }

    private void stopNsdDiscovery() {
        if (nsdManager != null && nsdListener != null && nsdDiscovering) {
            try {
                nsdManager.stopServiceDiscovery(nsdListener);
            } catch (Exception ignored) {
            }
        }
        nsdDiscovering = false;
        nsdListener = null;
    }

    private static int parsePort(String s) {
        if (s == null || s.isEmpty()) {
            return -1;
        }
        try {
            int p = Integer.parseInt(s);
            return p > 0 ? p : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private View createRoundedIconView(Drawable drawable, int sizePx, final int radiusPx) {
        FrameLayout container = new FrameLayout(this);
        container.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        container.setClipToOutline(true);

        ImageView iv = new ImageView(this);
        iv.setImageDrawable(drawable);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        container.addView(iv, new FrameLayout.LayoutParams(sizePx, sizePx));
        return container;
    }

    private Drawable makeGlassRect(int fillColor, int radiusPx, boolean focused) {
        return LiquidGlassDrawable.card(fillColor, COLOR_BORDER_FOCUSED, radiusPx, focused);
    }

    private Drawable makeGlassRect(int fillColor, int glowColor, int radiusPx, boolean focused) {
        return LiquidGlassDrawable.card(fillColor, glowColor, radiusPx, focused);
    }

    private GradientDrawable makeRoundedRect(int fillColor, int strokeColor, int strokePx, int radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) {
            d.setStroke(strokePx, strokeColor);
        }
        return d;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
