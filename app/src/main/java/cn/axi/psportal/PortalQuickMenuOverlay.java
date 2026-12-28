package cn.axi.psportal;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * PS Portal native-style right-edge Quick Menu overlay hosted inside PortalHotkeyService
 * via TYPE_ACCESSIBILITY_OVERLAY (no extra SYSTEM_ALERT_WINDOW permission required).
 *
 * - Provides an invisible top-right edge swipe strip on Portal Console and all third-party apps
 *   (automatically hidden when Sony's native qmaster / systemui is in the foreground so the stock
 *   Quick Menu swipe continues working untouched).
 * - Visual style aligns with PS Portal's native Quick Menu: 324dp dark midnight panel, top clock
 *   + Wi-Fi + battery bar, rounded dark cards with signature white focus outline, and real-time
 *   brightness & volume sliders with full touch + DualSense D-pad support.
 */
final class PortalQuickMenuOverlay {
    private static final String TAG = "PortalQuickMenu";

    private static final int PANEL_WIDTH_DP = 324;
    private static final int EDGE_WIDTH_DP = 24;
    private static final int EDGE_HEIGHT_DP = 160;

    private static final int COLOR_SCRIM = Color.parseColor("#9E08090B");
    private static final int COLOR_CARD_BG = Color.parseColor("#10FFFFFF");
    private static final int COLOR_CARD_FOCUSED = Color.parseColor("#24FFFFFF");
    private static final int COLOR_FOCUS_RING = Color.parseColor("#FFFFFF");
    private static final int COLOR_TEXT_PRIMARY = Color.parseColor("#F5F6F8");
    private static final int COLOR_TEXT_MUTED = Color.parseColor("#9297A3");
    private static final int COLOR_ACCENT_BLUE = Color.parseColor("#D4DAE6");
    private static final int COLOR_ACCENT_GREEN = Color.parseColor("#4ADE80");

    private final PortalHotkeyService service;
    private final Context themedContext;
    private final WindowManager windowManager;
    private final AudioManager audioManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());

    private View edgeStripView;
    private boolean edgeStripAttached;
    private boolean edgeTriggerAllowed = true;
    private String currentForegroundPackage = "";

    private FrameLayout overlayRoot;
    private WindowManager.LayoutParams panelWindowParams;
    private View scrimView;
    private FrameLayout panelShell;
    private LinearLayout panelView;
    private boolean panelAttached;
    private boolean panelVisible;
    private boolean panelAnimatingOut;
    private boolean focusTemporarilyReleased;

    private final Runnable restorePanelFocusRunnable = new Runnable() {
        @Override
        public void run() {
            restorePanelFocus();
        }
    };

    private TextView clockView;
    private WifiIconView wifiIconView;
    private TextView batteryTextView;
    private BatteryIconView batteryIconView;

    private LinearLayout brightnessCard;
    private PsSliderView brightnessSlider;
    private TextView brightnessValueView;

    private LinearLayout volumeCard;
    private PsIconView volumeIconView;
    private PsSliderView volumeSlider;
    private TextView volumeValueView;

    private View consoleRow;
    private TextView wifiAdbValueView;
    private TextView timeoutValueView;
    private TextView captiveValueView;

    private int maxMusicVolume = 15;

    private final Runnable refreshClockRunnable = new Runnable() {
        @Override
        public void run() {
            if (!panelVisible) {
                return;
            }
            refreshDynamicState();
            mainHandler.postDelayed(this, 10_000L);
        }
    };

    PortalQuickMenuOverlay(PortalHotkeyService service) {
        this.service = service;
        this.themedContext = new ContextThemeWrapper(service, android.R.style.Theme_DeviceDefault_NoActionBar);
        this.windowManager = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        this.audioManager = (AudioManager) service.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager != null) {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max > 0) {
                maxMusicVolume = max;
            }
        }
    }

    void attach() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                ensureEdgeStripAttached();
                updateEdgeStripVisibility();
            }
        });
    }

    void destroy() {
        mainHandler.removeCallbacksAndMessages(null);
        dismissImmediate();
        detachEdgeStrip();
    }

    void onForegroundPackageChanged(final String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        // Ignore transient system overlays / IMEs that do not replace the user app.
        if ("android".equals(packageName)
                || "com.android.systemui".equals(packageName)
                || packageName.startsWith("jp.co.omronsoft.")) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                currentForegroundPackage = packageName;
                boolean isSonyNative = PortalSystemHelper.STOCK_HOME_PACKAGE.equals(packageName)
                        || "com.playstation.qlite.systemui".equals(packageName);
                edgeTriggerAllowed = !isSonyNative;
                updateEdgeStripVisibility();
            }
        });
    }

    boolean isVisible() {
        return panelVisible;
    }

    void show() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                showOnMainThread();
            }
        });
    }

    void dismiss() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                dismissAnimated();
            }
        });
    }

    private void ensureEdgeStripAttached() {
        if (edgeStripAttached || windowManager == null) {
            return;
        }
        View strip = new View(themedContext);
        strip.setBackgroundColor(Color.TRANSPARENT);
        strip.setOnTouchListener(new EdgeSwipeTouchListener());

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                dp(EDGE_WIDTH_DP),
                dp(EDGE_HEIGHT_DP),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.x = 0;
        lp.y = 0;

        try {
            windowManager.addView(strip, lp);
            edgeStripView = strip;
            edgeStripAttached = true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to attach top-right edge swipe strip", e);
        }
    }

    private void detachEdgeStrip() {
        if (edgeStripAttached && edgeStripView != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(edgeStripView);
            } catch (Exception ignored) {
            }
        }
        edgeStripView = null;
        edgeStripAttached = false;
    }

    private void updateEdgeStripVisibility() {
        if (!edgeStripAttached || edgeStripView == null) {
            return;
        }
        int target = (edgeTriggerAllowed && !panelVisible) ? View.VISIBLE : View.GONE;
        if (edgeStripView.getVisibility() != target) {
            edgeStripView.setVisibility(target);
        }
    }

    private void showOnMainThread() {
        if (windowManager == null) {
            return;
        }
        if (panelVisible && !panelAnimatingOut) {
            refreshDynamicState();
            return;
        }
        if (panelAttached) {
            dismissImmediate();
        }

        overlayRoot = buildQuickMenuOverlay();

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        panelWindowParams = lp;
        focusTemporarilyReleased = false;

        try {
            windowManager.addView(overlayRoot, lp);
            panelAttached = true;
            panelVisible = true;
            panelAnimatingOut = false;
            refreshDynamicState();
            updateEdgeStripVisibility();
        } catch (Exception e) {
            Log.w(TAG, "Failed to show Quick Menu overlay", e);
            overlayRoot = null;
            panelAttached = false;
            panelVisible = false;
            return;
        }

        final int widthPx = dp(PANEL_WIDTH_DP);
        scrimView.setAlpha(0f);
        panelShell.setTranslationX(widthPx);
        scrimView.animate().alpha(1f).setDuration(180L).start();
        panelShell.animate()
                .translationX(0f)
                .setDuration(210L)
                .setInterpolator(new DecelerateInterpolator(2.0f))
                .start();

        if (brightnessCard != null) {
            brightnessCard.post(new Runnable() {
                @Override
                public void run() {
                    if (brightnessCard != null) {
                        brightnessCard.requestFocus();
                    }
                }
            });
        }

        mainHandler.removeCallbacks(refreshClockRunnable);
        mainHandler.postDelayed(refreshClockRunnable, 10_000L);
    }

    private void dismissAnimated() {
        if (!panelAttached || overlayRoot == null || panelAnimatingOut) {
            return;
        }
        panelAnimatingOut = true;
        mainHandler.removeCallbacks(refreshClockRunnable);
        final int widthPx = dp(PANEL_WIDTH_DP);
        scrimView.animate().alpha(0f).setDuration(140L).start();
        panelShell.animate()
                .translationX(widthPx)
                .setDuration(160L)
                .setInterpolator(new AccelerateInterpolator(1.6f))
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        dismissImmediate();
                    }
                })
                .start();
    }

    private void dismissImmediate() {
        mainHandler.removeCallbacks(refreshClockRunnable);
        mainHandler.removeCallbacks(restorePanelFocusRunnable);
        focusTemporarilyReleased = false;
        if (panelAttached && overlayRoot != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(overlayRoot);
            } catch (Exception ignored) {
            }
        }
        overlayRoot = null;
        panelWindowParams = null;
        scrimView = null;
        panelShell = null;
        panelView = null;
        panelAttached = false;
        panelVisible = false;
        panelAnimatingOut = false;
        updateEdgeStripVisibility();
    }

    /**
     * Send Android Back to the underlying app WITHOUT closing the Quick Menu sidebar.
     * Temporarily drops window focus (FLAG_NOT_FOCUSABLE) so GLOBAL_ACTION_BACK routes
     * to the app underneath, then restores focus shortly after for DualSense navigation.
     */
    private void dispatchBackToUnderlyingApp() {
        if (!panelAttached || overlayRoot == null || panelWindowParams == null || windowManager == null) {
            PortalHotkeyService.performBackAction();
            return;
        }
        mainHandler.removeCallbacks(restorePanelFocusRunnable);
        if (!focusTemporarilyReleased) {
            panelWindowParams.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            try {
                windowManager.updateViewLayout(overlayRoot, panelWindowParams);
                focusTemporarilyReleased = true;
            } catch (Exception e) {
                Log.w(TAG, "Failed to temporarily release overlay focus for Back", e);
            }
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                PortalHotkeyService.performBackAction();
            }
        }, 40L);
        mainHandler.postDelayed(restorePanelFocusRunnable, 260L);
    }

    private void restorePanelFocus() {
        if (!focusTemporarilyReleased || !panelAttached || overlayRoot == null
                || panelWindowParams == null || windowManager == null) {
            focusTemporarilyReleased = false;
            return;
        }
        panelWindowParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        try {
            windowManager.updateViewLayout(overlayRoot, panelWindowParams);
        } catch (Exception e) {
            Log.w(TAG, "Failed to restore overlay focus after Back", e);
        }
        focusTemporarilyReleased = false;
    }

    private FrameLayout buildQuickMenuOverlay() {
        FrameLayout root = new FrameLayout(themedContext) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    int code = event.getKeyCode();
                    if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
                        dismissAnimated();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        View focused = findFocus();
                        int dir = (code == KeyEvent.KEYCODE_DPAD_RIGHT) ? 1 : -1;
                        if (focused == brightnessCard) {
                            stepBrightness(dir);
                            return true;
                        }
                        if (focused == volumeCard) {
                            stepVolume(dir);
                            return true;
                        }
                    }
                }
                return super.dispatchKeyEvent(event);
            }
        };

        // Dimmed left scrim; tapping outside closes the sidebar.
        scrimView = new View(themedContext);
        scrimView.setBackgroundColor(COLOR_SCRIM);
        scrimView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissAnimated();
            }
        });
        scrimView.setFocusable(false);
        scrimView.setFocusableInTouchMode(false);
        scrimView.setDefaultFocusHighlightEnabled(false);
        root.addView(scrimView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Right-docked Liquid Glass sidebar panel (324dp ~= 567px).
        panelView = new LinearLayout(themedContext);
        panelView.setOrientation(LinearLayout.VERTICAL);
        panelView.setBackground(LiquidGlassDrawable.drawerPanel());
        panelView.setClickable(true);
        panelView.setFocusable(false);
        panelView.setFocusableInTouchMode(false);
        panelView.setDefaultFocusHighlightEnabled(false);
        panelView.setOnTouchListener(new PanelSwipeCloseTouchListener());

        panelShell = new FrameLayout(themedContext);
        panelShell.addView(panelView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1. Top status bar matching PS Portal native Quick Menu: [16:11] ... [WiFi 46% Battery]
        LinearLayout topBar = new LinearLayout(themedContext);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(22), dp(14), dp(22), dp(12));

        clockView = new TextView(themedContext);
        clockView.setTextColor(COLOR_TEXT_PRIMARY);
        clockView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        clockView.setTypeface(Typeface.DEFAULT_BOLD);
        topBar.addView(clockView);

        View topSpacer = new View(themedContext);
        topBar.addView(topSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        wifiIconView = new WifiIconView(themedContext);
        LinearLayout.LayoutParams wifiLp = new LinearLayout.LayoutParams(dp(18), dp(14));
        wifiLp.rightMargin = dp(10);
        topBar.addView(wifiIconView, wifiLp);

        batteryTextView = new TextView(themedContext);
        batteryTextView.setTextColor(COLOR_TEXT_PRIMARY);
        batteryTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        LinearLayout.LayoutParams batTextLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        batTextLp.rightMargin = dp(6);
        topBar.addView(batteryTextView, batTextLp);

        batteryIconView = new BatteryIconView(themedContext);
        topBar.addView(batteryIconView, new LinearLayout.LayoutParams(dp(25), dp(13)));

        panelView.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Scrollable cards container
        ScrollView scroll = new ScrollView(themedContext);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false);
        scroll.setDefaultFocusHighlightEnabled(false);

        LinearLayout cards = new LinearLayout(themedContext);
        cards.setOrientation(LinearLayout.VERTICAL);
        cards.setPadding(dp(18), dp(2), dp(18), dp(6));

        // Card 1: Brightness slider (aligned with PS Portal native brightness card)
        brightnessCard = createSliderCard(PsIconView.ICON_SUN, true);
        cards.addView(brightnessCard, cardMargins());

        // Card 2: Media Volume slider
        volumeCard = createSliderCard(PsIconView.ICON_VOLUME, false);
        cards.addView(volumeCard, cardMargins());

        // Card 3: Portal Console shortcut (shown when currently in another app like RemoteLight/Moonlight)
        consoleRow = createActionCard(PsIconView.ICON_GRID, "Portal Console", null, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissImmediate();
                service.openConsoleActivity();
            }
        });
        cards.addView(consoleRow, cardMargins());

        // Card 4: Wireless ADB toggle
        LinearLayout wifiAdbCard = createActionCardWithValue(
                PsIconView.ICON_ADB,
                "Wireless ADB",
                COLOR_ACCENT_GREEN,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        boolean next = !PortalSystemHelper.isWifiAdbEnabled(service);
                        if (PortalSystemHelper.setWifiAdbEnabled(service, next)) {
                            PortalPrefs.setAutoWifiAdbEnabled(service, next);
                        }
                        refreshDynamicState();
                    }
                });
        wifiAdbValueView = (TextView) wifiAdbCard.getTag();
        cards.addView(wifiAdbCard, cardMargins());

        // Card 5: Screen timeout toggle
        LinearLayout timeoutCard = createActionCardWithValue(
                PsIconView.ICON_CLOCK,
                "Screen timeout",
                COLOR_ACCENT_BLUE,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int current = PortalSystemHelper.getScreenOffTimeoutMs(service);
                        int next = PortalSystemHelper.nextTimeoutMs(current);
                        if (PortalSystemHelper.setScreenOffTimeoutMs(service, next)) {
                            PortalPrefs.setPreferredScreenTimeoutMs(service, next);
                        }
                        refreshDynamicState();
                    }
                });
        timeoutValueView = (TextView) timeoutCard.getTag();
        cards.addView(timeoutCard, cardMargins());

        // Card 6: Domestic Captive Portal toggle
        LinearLayout captiveCard = createActionCardWithValue(
                PsIconView.ICON_GLOBE,
                "Wi-Fi check",
                COLOR_ACCENT_GREEN,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        boolean next = !PortalSystemHelper.isDomesticCaptivePortal(service);
                        PortalSystemHelper.setDomesticCaptivePortal(service, next);
                        refreshDynamicState();
                    }
                });
        captiveValueView = (TextView) captiveCard.getTag();
        cards.addView(captiveCard, cardMargins());

        // Card 7: Sleep / Lock screen
        View lockCard = createActionCard(PsIconView.ICON_POWER, "Screen off", null, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissImmediate();
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        PortalHotkeyService.lockScreen();
                    }
                }, 80L);
            }
        });
        cards.addView(lockCard, cardMargins());

        // Card 8: Native PS Portal UI / Settings (matches the native Settings card)
        View nativeCard = createActionCard(PsIconView.ICON_GEAR, "Settings / PS Portal Home", null, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissImmediate();
                PortalSystemHelper.launchStockHome(service);
            }
        });
        cards.addView(nativeCard, cardMargins());

        // Card 9 (Bottom): Standalone Android Back button — keeps sidebar open for consecutive backs
        View backCard = createActionCard(PsIconView.ICON_BACK, "System Back", null, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dispatchBackToUnderlyingApp();
            }
        });
        LinearLayout.LayoutParams lastCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cards.addView(backCard, lastCardLp);

        scroll.addView(cards, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panelView.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 3. Subtle bottom hint
        TextView hint = new TextView(themedContext);
        hint.setText("Swipe right or press ○ to close  •  Use Left and Right to adjust sliders");
        hint.setTextColor(COLOR_TEXT_MUTED);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(14), dp(6), dp(14), dp(10));
        panelView.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                dp(PANEL_WIDTH_DP), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        root.addView(panelShell, panelLp);
        return root;
    }

    private LinearLayout createSliderCard(int iconType, final boolean isBrightness) {
        final LinearLayout card = new LinearLayout(themedContext);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(10), dp(16), dp(10));
        card.setMinimumHeight(dp(54));
        card.setFocusable(true);
        card.setFocusableInTouchMode(false);
        card.setDefaultFocusHighlightEnabled(false);
        card.setBackground(makeCardBg(false));
        card.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(makeCardBg(hasFocus));
            }
        });

        PsIconView icon = new PsIconView(themedContext, iconType);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(24), dp(24));
        iconLp.rightMargin = dp(14);
        card.addView(icon, iconLp);

        PsSliderView slider = new PsSliderView(themedContext, new PsSliderView.OnProgressChangedListener() {
            @Override
            public void onProgressChanged(float fraction) {
                if (isBrightness) {
                    int value = PortalSystemHelper.MIN_BRIGHTNESS
                            + Math.round(fraction * (255 - PortalSystemHelper.MIN_BRIGHTNESS));
                    PortalSystemHelper.setScreenBrightness(service, value);
                    updateBrightnessUi(value);
                } else {
                    int vol = Math.round(fraction * maxMusicVolume);
                    if (audioManager != null) {
                        try {
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
                        } catch (Exception ignored) {
                        }
                    }
                    updateVolumeUi(vol);
                }
            }
        });
        LinearLayout.LayoutParams sliderLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        sliderLp.rightMargin = dp(8);
        card.addView(slider, sliderLp);

        TextView valView = new TextView(themedContext);
        valView.setTextColor(COLOR_TEXT_MUTED);
        valView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        valView.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        valView.setMinWidth(dp(36));
        card.addView(valView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (isBrightness) {
            brightnessSlider = slider;
            brightnessValueView = valView;
        } else {
            volumeIconView = icon;
            volumeSlider = slider;
            volumeValueView = valView;
        }
        return card;
    }

    private LinearLayout createActionCard(
            int iconType,
            String label,
            String trailingText,
            View.OnClickListener clickListener) {
        final LinearLayout card = new LinearLayout(themedContext);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(10), dp(16), dp(10));
        card.setMinimumHeight(dp(46));
        card.setFocusable(true);
        card.setFocusableInTouchMode(false);
        card.setDefaultFocusHighlightEnabled(false);
        card.setClickable(true);
        card.setBackground(makeCardBg(false));
        card.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(makeCardBg(hasFocus));
            }
        });
        card.setOnClickListener(clickListener);

        PsIconView icon = new PsIconView(themedContext, iconType);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        iconLp.rightMargin = dp(13);
        card.addView(icon, iconLp);

        TextView title = new TextView(themedContext);
        title.setText(label);
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        card.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (trailingText != null) {
            TextView trailing = new TextView(themedContext);
            trailing.setText(trailingText);
            trailing.setTextColor(COLOR_TEXT_MUTED);
            trailing.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            card.addView(trailing);
        }
        return card;
    }

    private LinearLayout createActionCardWithValue(
            int iconType,
            String label,
            int valueColor,
            View.OnClickListener clickListener) {
        LinearLayout card = createActionCard(iconType, label, null, clickListener);
        TextView valueView = new TextView(themedContext);
        valueView.setTextColor(valueColor);
        valueView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        valueView.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(valueView);
        card.setTag(valueView);
        return card;
    }

    private void refreshDynamicState() {
        if (overlayRoot == null) {
            return;
        }
        if (clockView != null) {
            clockView.setText(clockFormat.format(new Date()));
        }
        if (wifiIconView != null) {
            wifiIconView.setConnected(PortalSystemHelper.isWifiConnected(service));
        }
        int batteryPct = PortalSystemHelper.getBatteryPercent(service);
        boolean charging = PortalSystemHelper.isBatteryCharging(service);
        if (batteryTextView != null) {
            batteryTextView.setText(batteryPct >= 0 ? (batteryPct + "%") : "--%");
        }
        if (batteryIconView != null) {
            batteryIconView.setBattery(batteryPct, charging);
        }

        int brightness = PortalSystemHelper.getScreenBrightness(service);
        updateBrightnessUi(brightness);

        int vol = 0;
        if (audioManager != null) {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max > 0) {
                maxMusicVolume = max;
            }
            vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        }
        updateVolumeUi(vol);

        if (consoleRow != null) {
            boolean alreadyInConsole = service.getPackageName().equals(currentForegroundPackage);
            consoleRow.setVisibility(alreadyInConsole ? View.GONE : View.VISIBLE);
        }

        if (wifiAdbValueView != null) {
            boolean wifiAdb = PortalSystemHelper.isWifiAdbEnabled(service);
            wifiAdbValueView.setText(wifiAdb ? "On" : "Off");
            wifiAdbValueView.setTextColor(wifiAdb ? COLOR_ACCENT_GREEN : COLOR_TEXT_MUTED);
        }
        if (timeoutValueView != null) {
            int timeoutMs = PortalSystemHelper.getScreenOffTimeoutMs(service);
            timeoutValueView.setText(PortalSystemHelper.formatTimeout(timeoutMs));
        }
        if (captiveValueView != null) {
            boolean domestic = PortalSystemHelper.isDomesticCaptivePortal(service);
            captiveValueView.setText(domestic ? "China" : "Default");
            captiveValueView.setTextColor(domestic ? COLOR_ACCENT_GREEN : COLOR_TEXT_MUTED);
        }
    }

    private void stepBrightness(int direction) {
        int current = PortalSystemHelper.getScreenBrightness(service);
        int next = current + direction * 18;
        int applied = PortalSystemHelper.setScreenBrightness(service, next);
        updateBrightnessUi(applied);
    }

    private void stepVolume(int direction) {
        if (audioManager == null) {
            return;
        }
        int current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int next = Math.max(0, Math.min(maxMusicVolume, current + direction));
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0);
        } catch (Exception ignored) {
        }
        updateVolumeUi(next);
    }

    private void updateBrightnessUi(int brightness) {
        float fraction = (brightness - PortalSystemHelper.MIN_BRIGHTNESS)
                / (float) (255 - PortalSystemHelper.MIN_BRIGHTNESS);
        fraction = Math.max(0f, Math.min(1f, fraction));
        if (brightnessSlider != null) {
            brightnessSlider.setProgress(fraction);
        }
        if (brightnessValueView != null) {
            brightnessValueView.setText(Math.round(fraction * 100f) + "%");
        }
    }

    private void updateVolumeUi(int volume) {
        float fraction = maxMusicVolume > 0 ? (volume / (float) maxMusicVolume) : 0f;
        fraction = Math.max(0f, Math.min(1f, fraction));
        if (volumeSlider != null) {
            volumeSlider.setProgress(fraction);
        }
        if (volumeValueView != null) {
            volumeValueView.setText(Math.round(fraction * 100f) + "%");
        }
        if (volumeIconView != null) {
            volumeIconView.setIconType(volume <= 0 ? PsIconView.ICON_VOLUME_MUTE : PsIconView.ICON_VOLUME);
        }
    }

    private LinearLayout.LayoutParams cardMargins() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        return lp;
    }

    private android.graphics.drawable.Drawable makeCardBg(boolean focused) {
        if (focused) {
            return LiquidGlassDrawable.card(COLOR_CARD_FOCUSED, COLOR_FOCUS_RING, dp(14), true);
        }
        return LiquidGlassDrawable.quietTile(COLOR_CARD_BG, dp(14));
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, service.getResources().getDisplayMetrics()));
    }

    private final class EdgeSwipeTouchListener implements View.OnTouchListener {
        private float downX;
        private float downY;
        private boolean triggered;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            if (!edgeTriggerAllowed || panelVisible) {
                return false;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    triggered = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!triggered) {
                        float dx = downX - event.getRawX();
                        float dy = Math.abs(event.getRawY() - downY);
                        if (dx >= dp(36) && dx > dy * 1.25f) {
                            triggered = true;
                            showOnMainThread();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    triggered = false;
                    return true;
                default:
                    return false;
            }
        }
    }

    private final class PanelSwipeCloseTouchListener implements View.OnTouchListener {
        private float downX;
        private float downY;
        private boolean tracking;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    tracking = true;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (tracking) {
                        float dx = event.getRawX() - downX;
                        float dy = Math.abs(event.getRawY() - downY);
                        if (dx >= dp(52) && dx > dy * 1.4f) {
                            tracking = false;
                            dismissAnimated();
                        }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    tracking = false;
                    return true;
                default:
                    return false;
            }
        }
    }

    /**
     * Sleek monochrome PS Portal style pill slider (white active fill + crisp circular thumb).
     */
    private static final class PsSliderView extends View {
        interface OnProgressChangedListener {
            void onProgressChanged(float fraction);
        }

        private final OnProgressChangedListener listener;
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbSpecPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final RectF fillRect = new RectF();
        private float progress = 0.5f;

        PsSliderView(Context context, OnProgressChangedListener listener) {
            super(context);
            this.listener = listener;
            trackPaint.setColor(Color.parseColor("#24FFFFFF"));
            trackRimPaint.setStyle(Paint.Style.STROKE);
            trackRimPaint.setStrokeWidth(1.0f);
            trackRimPaint.setColor(Color.parseColor("#18FFFFFF"));
            fillPaint.setColor(Color.parseColor("#F2FFFFFF"));
            thumbShadowPaint.setColor(Color.parseColor("#44000000"));
            thumbPaint.setColor(Color.WHITE);
            thumbSpecPaint.setColor(Color.parseColor("#20FFFFFF"));
        }

        void setProgress(float fraction) {
            float clamped = Math.max(0f, Math.min(1f, fraction));
            if (Math.abs(progress - clamped) > 0.001f) {
                progress = clamped;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float density = getResources().getDisplayMetrics().density;
            float thumbR = 7.8f * density;
            float trackH = 5.2f * density;
            float left = thumbR;
            float right = Math.max(left + 1f, getWidth() - thumbR);
            float cy = getHeight() * 0.5f;
            float top = cy - trackH * 0.5f;
            float bottom = cy + trackH * 0.5f;
            float radius = trackH * 0.5f;

            trackRect.set(left, top, right, bottom);
            canvas.drawRoundRect(trackRect, radius, radius, trackPaint);
            canvas.drawRoundRect(trackRect, radius, radius, trackRimPaint);

            float thumbX = left + (right - left) * progress;
            fillRect.set(left, top, thumbX, bottom);
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint);

            canvas.drawCircle(thumbX, cy + 1.2f * density, thumbR + 0.6f * density, thumbShadowPaint);
            canvas.drawCircle(thumbX, cy, thumbR, thumbPaint);
            canvas.drawCircle(thumbX - thumbR * 0.25f, cy - thumbR * 0.25f, thumbR * 0.35f, thumbSpecPaint);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                float density = getResources().getDisplayMetrics().density;
                float thumbR = 7.5f * density;
                float left = thumbR;
                float right = Math.max(left + 1f, getWidth() - thumbR);
                float next = (event.getX() - left) / (right - left);
                next = Math.max(0f, Math.min(1f, next));
                progress = next;
                invalidate();
                if (listener != null) {
                    listener.onProgressChanged(progress);
                }
                return true;
            }
            return action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        }
    }

    /**
     * Crisp vector Wi-Fi signal icon matching PS Portal status bar.
     */
    static final class WifiIconView extends View {
        private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private boolean connected = true;

        WifiIconView(Context context) {
            super(context);
            arcPaint.setStyle(Paint.Style.STROKE);
            arcPaint.setStrokeCap(Paint.Cap.ROUND);
            dotPaint.setStyle(Paint.Style.FILL);
        }

        void setConnected(boolean connected) {
            if (this.connected != connected) {
                this.connected = connected;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int color = connected ? COLOR_TEXT_PRIMARY : COLOR_TEXT_MUTED;
            arcPaint.setColor(color);
            dotPaint.setColor(color);
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.88f;
            float stroke = Math.max(1.5f, h * 0.13f);
            arcPaint.setStrokeWidth(stroke);

            float[] radii = { h * 0.78f, h * 0.52f, h * 0.28f };
            for (float r : radii) {
                oval.set(cx - r, cy - r, cx + r, cy + r);
                canvas.drawArc(oval, 225f, 90f, false, arcPaint);
            }
            canvas.drawCircle(cx, cy, stroke * 0.75f, dotPaint);
        }
    }

    /**
     * Crisp vector Battery icon matching PS Portal status bar.
     */
    static final class BatteryIconView extends View {
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF body = new RectF();
        private final RectF cap = new RectF();
        private final RectF fill = new RectF();
        private int percent = 50;
        private boolean charging;

        BatteryIconView(Context context) {
            super(context);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setColor(COLOR_TEXT_PRIMARY);
            fillPaint.setStyle(Paint.Style.FILL);
        }

        void setBattery(int percent, boolean charging) {
            this.percent = Math.max(0, Math.min(100, percent));
            this.charging = charging;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            float sw = Math.max(1.5f, h * 0.13f);
            strokePaint.setStrokeWidth(sw);

            float capW = Math.max(2f, w * 0.09f);
            float bodyRight = w - capW - sw * 0.8f;
            body.set(sw * 0.5f, sw * 0.5f, bodyRight, h - sw * 0.5f);
            float r = h * 0.2f;
            canvas.drawRoundRect(body, r, r, strokePaint);

            cap.set(bodyRight + sw * 0.4f, h * 0.28f, w, h * 0.72f);
            fillPaint.setColor(COLOR_TEXT_PRIMARY);
            canvas.drawRoundRect(cap, capW * 0.4f, capW * 0.4f, fillPaint);

            float inset = sw * 1.45f;
            float availW = Math.max(0f, (bodyRight - inset) - inset);
            float fillW = availW * (percent / 100f);
            if (fillW > 0.5f) {
                if (charging) {
                    fillPaint.setColor(COLOR_ACCENT_GREEN);
                } else if (percent <= 15) {
                    fillPaint.setColor(Color.parseColor("#F87171"));
                } else {
                    fillPaint.setColor(COLOR_TEXT_PRIMARY);
                }
                fill.set(inset, inset, inset + fillW, h - inset);
                canvas.drawRoundRect(fill, r * 0.45f, r * 0.45f, fillPaint);
            }
        }
    }

    /**
     * Zero-dependency vector icon renderer for Quick Menu cards (Sun, Volume, Gear, Clock, Globe, Grid, Power).
     */
    static final class PsIconView extends View {
        static final int ICON_SUN = 1;
        static final int ICON_VOLUME = 2;
        static final int ICON_VOLUME_MUTE = 3;
        static final int ICON_GEAR = 4;
        static final int ICON_BACK = 5;
        static final int ICON_CLOCK = 6;
        static final int ICON_GRID = 7;
        static final int ICON_POWER = 8;
        static final int ICON_SLIDERS = 9;
        static final int ICON_GLOBE = 10;
        static final int ICON_ADB = 11;
        static final int ICON_REFRESH = 12;
        static final int ICON_TRASH = 13;
        static final int ICON_SORT = 14;
        static final int ICON_PLUS = 15;

        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private int iconType;

        PsIconView(Context context, int iconType) {
            super(context);
            this.iconType = iconType;
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setColor(COLOR_TEXT_PRIMARY);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(COLOR_TEXT_PRIMARY);
        }

        void setIconType(int iconType) {
            if (this.iconType != iconType) {
                this.iconType = iconType;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float s = Math.min(getWidth(), getHeight());
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float sw = Math.max(1.8f, s * 0.085f);
            strokePaint.setStrokeWidth(sw);

            switch (iconType) {
                case ICON_SUN: {
                    float coreR = s * 0.21f;
                    canvas.drawCircle(cx, cy, coreR, strokePaint);
                    float r1 = s * 0.33f;
                    float r2 = s * 0.44f;
                    for (int i = 0; i < 8; i++) {
                        double a = i * Math.PI / 4.0;
                        float cos = (float) Math.cos(a);
                        float sin = (float) Math.sin(a);
                        canvas.drawLine(cx + cos * r1, cy + sin * r1, cx + cos * r2, cy + sin * r2, strokePaint);
                    }
                    break;
                }
                case ICON_VOLUME:
                case ICON_VOLUME_MUTE: {
                    path.reset();
                    path.moveTo(cx - s * 0.34f, cy - s * 0.12f);
                    path.lineTo(cx - s * 0.16f, cy - s * 0.12f);
                    path.lineTo(cx + s * 0.03f, cy - s * 0.28f);
                    path.lineTo(cx + s * 0.03f, cy + s * 0.28f);
                    path.lineTo(cx - s * 0.16f, cy + s * 0.12f);
                    path.lineTo(cx - s * 0.34f, cy + s * 0.12f);
                    path.close();
                    canvas.drawPath(path, fillPaint);

                    if (iconType == ICON_VOLUME) {
                        rect.set(cx - s * 0.06f, cy - s * 0.18f, cx + s * 0.22f, cy + s * 0.18f);
                        canvas.drawArc(rect, -48f, 96f, false, strokePaint);
                        rect.set(cx - s * 0.08f, cy - s * 0.30f, cx + s * 0.36f, cy + s * 0.30f);
                        canvas.drawArc(rect, -48f, 96f, false, strokePaint);
                    } else {
                        canvas.drawLine(cx + s * 0.14f, cy - s * 0.13f, cx + s * 0.36f, cy + s * 0.13f, strokePaint);
                        canvas.drawLine(cx + s * 0.36f, cy - s * 0.13f, cx + s * 0.14f, cy + s * 0.13f, strokePaint);
                    }
                    break;
                }
                case ICON_GEAR: {
                    float outerR = s * 0.30f;
                    float innerR = s * 0.13f;
                    canvas.drawCircle(cx, cy, outerR, strokePaint);
                    canvas.drawCircle(cx, cy, innerR, strokePaint);
                    float t1 = s * 0.31f;
                    float t2 = s * 0.43f;
                    strokePaint.setStrokeWidth(sw * 1.45f);
                    for (int i = 0; i < 8; i++) {
                        double a = i * Math.PI / 4.0;
                        float cos = (float) Math.cos(a);
                        float sin = (float) Math.sin(a);
                        canvas.drawLine(cx + cos * t1, cy + sin * t1, cx + cos * t2, cy + sin * t2, strokePaint);
                    }
                    break;
                }
                case ICON_BACK: {
                    float tipX = cx - s * 0.30f;
                    float tailX = cx + s * 0.30f;
                    float wingX = cx - s * 0.04f;
                    float wingDy = s * 0.24f;
                    canvas.drawLine(tailX, cy, tipX, cy, strokePaint);
                    canvas.drawLine(wingX, cy - wingDy, tipX, cy, strokePaint);
                    canvas.drawLine(wingX, cy + wingDy, tipX, cy, strokePaint);
                    break;
                }
                case ICON_CLOCK: {
                    canvas.drawCircle(cx, cy, s * 0.38f, strokePaint);
                    canvas.drawLine(cx, cy, cx, cy - s * 0.20f, strokePaint);
                    canvas.drawLine(cx, cy, cx + s * 0.17f, cy + s * 0.08f, strokePaint);
                    break;
                }
                case ICON_GLOBE: {
                    float r = s * 0.38f;
                    canvas.drawCircle(cx, cy, r, strokePaint);
                    canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint);
                    rect.set(cx - r * 0.48f, cy - r, cx + r * 0.48f, cy + r);
                    canvas.drawOval(rect, strokePaint);
                    break;
                }
                case ICON_ADB: {
                    // Clean terminal >_ symbol for Wireless ADB
                    rect.set(cx - s * 0.38f, cy - s * 0.30f, cx + s * 0.38f, cy + s * 0.30f);
                    canvas.drawRoundRect(rect, s * 0.10f, s * 0.10f, strokePaint);
                    canvas.drawLine(cx - s * 0.20f, cy - s * 0.11f, cx - s * 0.06f, cy, strokePaint);
                    canvas.drawLine(cx - s * 0.20f, cy + s * 0.11f, cx - s * 0.06f, cy, strokePaint);
                    canvas.drawLine(cx + s * 0.03f, cy + s * 0.11f, cx + s * 0.21f, cy + s * 0.11f, strokePaint);
                    break;
                }
                case ICON_REFRESH: {
                    float r = s * 0.33f;
                    rect.set(cx - r, cy - r, cx + r, cy + r);
                    canvas.drawArc(rect, -35f, 295f, false, strokePaint);
                    float ax = cx + r * 0.82f;
                    float ay = cy - r * 0.57f;
                    canvas.drawLine(ax, ay, ax + s * 0.03f, ay - s * 0.19f, strokePaint);
                    canvas.drawLine(ax, ay, ax - s * 0.18f, ay - s * 0.02f, strokePaint);
                    break;
                }
                case ICON_TRASH: {
                    float topY = cy - s * 0.22f;
                    float botY = cy + s * 0.34f;
                    canvas.drawLine(cx - s * 0.32f, topY, cx + s * 0.32f, topY, strokePaint);
                    canvas.drawLine(cx - s * 0.13f, topY, cx - s * 0.10f, cy - s * 0.34f, strokePaint);
                    canvas.drawLine(cx - s * 0.10f, cy - s * 0.34f, cx + s * 0.10f, cy - s * 0.34f, strokePaint);
                    canvas.drawLine(cx + s * 0.10f, cy - s * 0.34f, cx + s * 0.13f, topY, strokePaint);
                    path.reset();
                    path.moveTo(cx - s * 0.24f, topY);
                    path.lineTo(cx - s * 0.20f, botY);
                    path.lineTo(cx + s * 0.20f, botY);
                    path.lineTo(cx + s * 0.24f, topY);
                    canvas.drawPath(path, strokePaint);
                    canvas.drawLine(cx - s * 0.08f, cy - s * 0.08f, cx - s * 0.07f, cy + s * 0.20f, strokePaint);
                    canvas.drawLine(cx + s * 0.08f, cy - s * 0.08f, cx + s * 0.07f, cy + s * 0.20f, strokePaint);
                    break;
                }
                case ICON_GRID: {
                    float cell = s * 0.28f;
                    float gap = s * 0.10f;
                    float startX = cx - cell - gap * 0.5f;
                    float startY = cy - cell - gap * 0.5f;
                    float rad = s * 0.07f;
                    for (int rIdx = 0; rIdx < 2; rIdx++) {
                        for (int cIdx = 0; cIdx < 2; cIdx++) {
                            float x = startX + cIdx * (cell + gap);
                            float y = startY + rIdx * (cell + gap);
                            rect.set(x, y, x + cell, y + cell);
                            canvas.drawRoundRect(rect, rad, rad, strokePaint);
                        }
                    }
                    break;
                }
                case ICON_POWER: {
                    float r = s * 0.34f;
                    rect.set(cx - r, cy - r, cx + r, cy + r);
                    canvas.drawArc(rect, -55f, 290f, false, strokePaint);
                    canvas.drawLine(cx, cy - s * 0.42f, cx, cy - s * 0.06f, strokePaint);
                    break;
                }
                case ICON_SLIDERS: {
                    // Matches PS Portal top-right Quick Menu sliders icon
                    float x1 = cx - s * 0.34f;
                    float x2 = cx + s * 0.34f;
                    float y1 = cy - s * 0.16f;
                    float y2 = cy + s * 0.16f;
                    float kr = s * 0.10f;
                    canvas.drawLine(x1, y1, x2, y1, strokePaint);
                    canvas.drawLine(x1, y2, x2, y2, strokePaint);
                    canvas.drawCircle(cx + s * 0.12f, y1, kr, fillPaint);
                    canvas.drawCircle(cx - s * 0.12f, y2, kr, fillPaint);
                    break;
                }
                case ICON_SORT: {
                    // Clean 3 staggered horizontal bars + small down arrow
                    float lx = cx - s * 0.36f;
                    canvas.drawLine(lx, cy - s * 0.24f, cx + s * 0.08f, cy - s * 0.24f, strokePaint);
                    canvas.drawLine(lx, cy, cx - s * 0.02f, cy, strokePaint);
                    canvas.drawLine(lx, cy + s * 0.24f, cx - s * 0.14f, cy + s * 0.24f, strokePaint);
                    float ax = cx + s * 0.24f;
                    float topY = cy - s * 0.24f;
                    float botY = cy + s * 0.26f;
                    canvas.drawLine(ax, topY, ax, botY, strokePaint);
                    canvas.drawLine(ax - s * 0.12f, botY - s * 0.13f, ax, botY, strokePaint);
                    canvas.drawLine(ax + s * 0.12f, botY - s * 0.13f, ax, botY, strokePaint);
                    break;
                }
                case ICON_PLUS: {
                    float arm = s * 0.30f;
                    canvas.drawLine(cx - arm, cy, cx + arm, cy, strokePaint);
                    canvas.drawLine(cx, cy - arm, cx, cy + arm, strokePaint);
                    break;
                }
                default:
                    break;
            }
        }
    }
}
