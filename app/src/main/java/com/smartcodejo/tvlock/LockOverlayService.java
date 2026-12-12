package com.smartcodejo.tvlock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class LockOverlayService extends Service {
    private static final String CHANNEL = "tv_lock_guard";
    private static final int NOTIF_ID = 22;

    private WindowManager wm;
    private View overlay;
    private TextView clock;
    private TextView sideClock;
    private TextView pinDots;
    private TextView hint;
    private TextView countdown;
    private ProgressBar sleepBar;
    private TextView tipView;
    private int tickN = 0;
    private int tipIdx = new java.util.Random().nextInt(1000);
    private static final String[] TIPS = {
        "النوم باكرًا عبادة تعين على صلاة الفجر",
        "صلاة الفجر في وقتها بركة لليوم كله",
        "لا تنسَ أذكار النوم: آية الكرسي والمعوّذات",
        "اجعل آخر كلامك قبل النوم ذكر الله",
        "الصلاة في وقتها من أحب الأعمال إلى الله",
        "بر الوالدين طريق إلى الجنة",
        "الصدقة تطفئ الخطيئة ولو بالقليل",
        "الكلمة الطيبة صدقة",
        "اقرأ صفحة من القرآن كل يوم",
        "احمد الله على نعمة الصحة والأمان"
    };
    private final StringBuilder entered = new StringBuilder();
    private boolean forced;
    private static final long SLEEP_AFTER_MS = 5 * 60 * 1000L;
    private long lastInteraction = SystemClock.elapsedRealtime();
    private long verifyAt = 0L;
    private int sleepAttempts = 0;
    private boolean wasOff = false;
    private boolean sleepExhausted = false;
    private final BroadcastReceiver powerEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                checkStandby();
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                // The CPU may have slept before the polling handler could observe OFF.
                if (verifyAt != 0L) SecurityAudit.add(LockOverlayService.this, "SLEEP_INTERRUPTED_OR_UNVERIFIED");
                wasOff = false;
                noteInteraction();
            }
        }
    };

    // Require both the display and interactive state; UNKNOWN is not success.
    private boolean isStandby() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        return display != null && display.getState() == Display.STATE_OFF
                && pm != null && !pm.isInteractive();
    }

    private void setKeepScreenOn(boolean keep) {
        if (overlay == null || wm == null) return;
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) overlay.getLayoutParams();
        int flags = keep ? lp.flags | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                : lp.flags & ~WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        if (lp.flags != flags) {
            lp.flags = flags;
            try { wm.updateViewLayout(overlay, lp); }
            catch (RuntimeException e) { SecurityAudit.add(this, "SLEEP_WINDOW_FLAG_FAILED"); }
        }
    }

    private void noteInteraction() {
        lastInteraction = SystemClock.elapsedRealtime();
        verifyAt = 0L;
        sleepAttempts = 0;
        sleepExhausted = false;
        if (!isStandby()) setKeepScreenOn(true);
    }

    private void checkStandby() {
        if (overlay == null) return;
        long now = SystemClock.elapsedRealtime();
        if (isStandby()) {
            if (verifyAt != 0L) SecurityAudit.add(this, "SLEEP_OS_CONFIRMED");
            wasOff = true;
            verifyAt = 0L;
            sleepAttempts = 0;
            sleepExhausted = false;
            return;
        }
        if (wasOff) {
            wasOff = false;
            noteInteraction();
            return;
        }
        if (verifyAt != 0L) {
            if (now < verifyAt) return;
            verifyAt = 0L;
            if (sleepAttempts >= 2) {
                sleepExhausted = true;
                SecurityAudit.add(this, "SLEEP_FAILED");
                return;
            }
            SecurityAudit.add(this, "SLEEP_RETRY");
        }
        if (sleepExhausted || now - lastInteraction < SLEEP_AFTER_MS) return;
        setKeepScreenOn(false);
        sleepAttempts++;
        SecurityAudit.add(this, "SLEEP_REQUESTED");
        boolean accepted = GuardAccessibilityService.sleepTv(this);
        if (!accepted) SecurityAudit.add(this, "SLEEP_ACTION_REJECTED");
        verifyAt = now + 10000L;
    }
    private int sw;
    private int sh;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            updateClock();
            updateCountdown();
            if (!forced && !ScheduleUtil.shouldLock(LockOverlayService.this)) {
                stopSelf();
                return;
            }
            checkStandby();
            handler.postDelayed(this, 1000);
        }
    };

    public static void sync(Context c) {
        if (ScheduleUtil.shouldLock(c) && Settings.canDrawOverlays(c)) {
            Intent i = new Intent(c, LockOverlayService.class);
            try {
                if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
                else c.startService(i);
            } catch (Exception ignored) {}
        } else {
            try { c.stopService(new Intent(c, LockOverlayService.class)); }
            catch (Exception ignored) {}
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIF_ID, notification());
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        IntentFilter powerFilter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        powerFilter.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerEvents, powerFilter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(powerEvents, powerFilter);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra("force", false)) forced = true;

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "يجب تفعيل صلاحية الظهور فوق التطبيقات", Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (forced || ScheduleUtil.shouldLock(this)) showOverlay();
        else stopSelf();

        return START_STICKY;
    }

    private void showOverlay() {
        if (overlay != null) return;
        noteInteraction();

        sw = Math.max(1280, getResources().getDisplayMetrics().widthPixels);
        sh = Math.max(720, getResources().getDisplayMetrics().heightPixels);

        FrameLayout frame = new FrameLayout(this) {
            @Override public boolean dispatchKeyEvent(KeyEvent e) {
                noteInteraction();
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) onRemoteKey(e.getKeyCode());
                return super.dispatchKeyEvent(e);
            }
        };
        frame.setBackgroundColor(Color.rgb(3, 12, 31));
        frame.addView(new LockBackgroundView(this),
                new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout safe = new LinearLayout(this);
        safe.setOrientation(LinearLayout.VERTICAL);
        safe.setGravity(Gravity.CENTER_HORIZONTAL);
        int safeX = Math.round(sw * 0.045f);
        int safeY = Math.round(sh * 0.030f);
        safe.setPadding(safeX, safeY, safeX, safeY);
        safe.setFocusableInTouchMode(true);
        safe.setOnKeyListener((v, key, event) -> {
            noteInteraction();
            return event.getAction() == KeyEvent.ACTION_DOWN && key == KeyEvent.KEYCODE_BACK;
        });

        frame.addView(safe, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        float dn = getResources().getDisplayMetrics().density;
        frame.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        safe.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(Math.round(sw * .14f), Math.round(sh * .06f), Math.round(sw * .14f), 0);
        safe.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- لوحة الأرقام (يسار) ----
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setGravity(Gravity.CENTER);
        pinDots = tv("○  ○  ○  ○", sh * .042f, Color.WHITE, true);
        pinDots.setGravity(Gravity.CENTER);
        pad.addView(pinDots, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        int bs = Math.round(sh * .082f);
        int gap = Math.max(3, Math.round(sh * .005f));
        String[][] rows = {{"1","2","3"},{"4","5","6"},{"7","8","9"},{"⌫","0","✓"}};
        Button first = null;
        for (String[] r : rows) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (String label : r) {
                Button b = new Button(this);
                if (label.equals("5")) first = b;
                b.setText(label);
                b.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh * .028f);
                b.setTextColor(Color.WHITE);
                b.setAllCaps(false);
                b.setFocusable(true);
                b.setMinWidth(0);
                b.setMinHeight(0);
                b.setPadding(0, 0, 0, 0);
                b.setStateListAnimator(null);
                b.setBackground(keyBg(dn));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(bs, bs);
                lp.setMargins(gap, gap, gap, gap);
                if (label.matches("\\d")) b.setOnClickListener(v -> digit(label));
                else if (label.equals("⌫")) b.setOnClickListener(v -> backspace());
                else b.setOnClickListener(v -> tryUnlock());
                line.addView(b, lp);
            }
            pad.addView(line, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        hint = tv("أدخل الرمز للفتح", sh * .018f, Color.argb(215, 255, 255, 255), false);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hl.setMargins(0, Math.round(sh * .010f), 0, 0);
        pad.addView(hint, hl);
        row.addView(pad, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // ---- الساعة والحالة والعدّاد (يمين) ----
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setGravity(Gravity.CENTER);
        clock = tv("", sh * .17f, Color.WHITE, false);
        clock.setTypeface(Typeface.create("sans-serif-thin", Typeface.NORMAL));
        clock.setIncludeFontPadding(false);
        clock.setGravity(Gravity.CENTER);
        info.addView(clock, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView date = tv(new SimpleDateFormat("EEEE d MMMM", Locale.forLanguageTag("ar-u-nu-latn")).format(new Date()),
                sh * .024f, Color.argb(215, 255, 255, 255), false);
        date.setGravity(Gravity.CENTER);
        info.addView(date, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView chip = tv("🔒  مقفل  ·  يُفتح " + formatEnd(), sh * .022f, Color.WHITE, false);
        chip.setGravity(Gravity.CENTER);
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setColor(Color.argb(60, 255, 255, 255));
        chipBg.setCornerRadius(sh * .035f);
        chip.setBackground(chipBg);
        chip.setPadding(Math.round(sh * .022f), Math.round(sh * .008f), Math.round(sh * .022f), Math.round(sh * .008f));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cl.setMargins(0, Math.round(sh * .020f), 0, 0);
        info.addView(chip, cl);

        countdown = tv("", sh * .021f, Color.argb(230, 255, 255, 255), false);
        countdown.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ctl = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ctl.setMargins(0, Math.round(sh * .018f), 0, 0);
        info.addView(countdown, ctl);

        sleepBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        sleepBar.setMax((int) (SLEEP_AFTER_MS / 1000));
        sleepBar.setProgress((int) (SLEEP_AFTER_MS / 1000));
        sleepBar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        sleepBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)));
        LinearLayout.LayoutParams pbl = new LinearLayout.LayoutParams(
                Math.round(sw * .20f), Math.max(4, Math.round(sh * .006f)));
        pbl.setMargins(0, Math.round(sh * .008f), 0, 0);
        info.addView(sleepBar, pbl);
        row.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // ---- نصيحة متغيّرة ----
        tipView = tv("", sh * .034f, Color.WHITE, true);
        tipView.setGravity(Gravity.CENTER);
        tipView.setSingleLine(true);
        tipView.setIncludeFontPadding(false);
        GradientDrawable tipBg = new GradientDrawable();
        tipBg.setColor(Color.argb(70, 0, 0, 0));
        tipBg.setCornerRadius(sh * .040f);
        tipView.setBackground(tipBg);
        tipView.setPadding(Math.round(sh * .045f), 0, Math.round(sh * .045f), 0);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(sh * .075f));
        tl.gravity = Gravity.CENTER_HORIZONTAL;
        tl.setMargins(0, 0, 0, Math.round(sh * .015f));
        safe.addView(tipView, tl);
        tipView.setText("💡 " + TIPS[tipIdx % TIPS.length]);

        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER);

        HksLogoView logo = new HksLogoView(this);
        brand.addView(logo, new LinearLayout.LayoutParams(
                Math.round(sw * .070f), Math.round(sh * .045f)));

        TextView footer = tv("من صنع  hksalameh  |  HKS", sh * .015f,
                Color.rgb(166, 196, 231), false);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        brand.addView(footer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(sh * .045f)));

        safe.addView(brand, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(sh * .055f)));

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN |
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;

        overlay = frame;
        wm.addView(overlay, p);
        SecurityAudit.add(this, "LOCK_OVERLAY_SHOWN");

        if (first != null) first.requestFocus();
        else safe.requestFocus();


        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    private StateListDrawable keyBg(float dn) {
        GradientDrawable on = new GradientDrawable();
        on.setShape(GradientDrawable.OVAL);
        on.setColor(Color.argb(85, 255, 255, 255));
        on.setStroke(Math.max(2, (int) (2 * dn)), Color.WHITE);
        GradientDrawable off = new GradientDrawable();
        off.setShape(GradientDrawable.OVAL);
        off.setColor(Color.argb(30, 255, 255, 255));
        off.setStroke(Math.max(1, (int) dn), Color.argb(90, 255, 255, 255));
        StateListDrawable sd = new StateListDrawable();
        sd.addState(new int[]{android.R.attr.state_pressed}, on);
        sd.addState(new int[]{android.R.attr.state_focused}, on);
        sd.addState(new int[]{}, off);
        return sd;
    }

    private void updateCountdown() {
        long left = Math.max(0, SLEEP_AFTER_MS - (SystemClock.elapsedRealtime() - lastInteraction));
        int sec = (int) (left / 1000);
        if (countdown != null)
            countdown.setText(String.format(Locale.US, "تنطفئ الشاشة بعد %d:%02d", sec / 60, sec % 60));
        if (sleepBar != null) sleepBar.setProgress(sec);
        if (tipView != null && tickN++ % 30 == 29)
            tipView.setText("💡 " + TIPS[++tipIdx % TIPS.length]);
    }

    private LinearLayout.LayoutParams boxParams(int w, int h, int horizontalMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMargins(horizontalMargin, 0, horizontalMargin, 0);
        return lp;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        int px = Math.round(sw * .014f);
        int py = Math.round(sh * .018f);
        l.setPadding(px, py, px, py);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(105, 24, 55, 96));
        bg.setStroke(Math.max(1, Math.round(sh * .0015f)), Color.argb(145, 90, 151, 225));
        bg.setCornerRadius(sh * .026f);
        l.setBackground(bg);
        return l;
    }

    private TextView cardText(String s, float sizePx, int color, boolean bold) {
        TextView t = tv(s, sizePx, color, bold);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Math.round(sh * .004f), 0, Math.round(sh * .004f));
        return t;
    }

    private void digit(String d) {
        if (entered.length() == 0) {
            hint.setText("أدخل الرمز للفتح");
            hint.setTextColor(Color.argb(215, 255, 255, 255));
        }
        if (entered.length() < 8) {
            noteInteraction(); entered.append(d);
            updateDots();
        }
    }

    private void backspace() {
        if (entered.length() > 0) {
            entered.deleteCharAt(entered.length() - 1);
            updateDots();
        }
    }

    private void updateDots() {
        StringBuilder s = new StringBuilder();
        int n = Math.max(4, Math.max(Prefs.pinLength(this), entered.length()));
        for (int i = 0; i < n; i++) {
            if (i > 0) s.append("  ");
            s.append(i < entered.length() ? "●" : "○");
        }
        pinDots.setText(s.toString());
    }

    // ---- emergency remote sequence: UP UP DOWN DOWN OK (once per night, 30 minutes) ----
    private static final int[] EMERGENCY_SEQ = {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER};
    private final int[] recentKeys = new int[EMERGENCY_SEQ.length];
    private int recentCount = 0;
    private static int wrongPins = 0;

    private void onRemoteKey(int code) {
        if (code == KeyEvent.KEYCODE_ENTER) code = KeyEvent.KEYCODE_DPAD_CENTER;
        if (recentCount == recentKeys.length) {
            System.arraycopy(recentKeys, 1, recentKeys, 0, recentKeys.length - 1);
            recentCount--;
        }
        recentKeys[recentCount++] = code;
        if (recentCount < EMERGENCY_SEQ.length) return;
        for (int i = 0; i < EMERGENCY_SEQ.length; i++) if (recentKeys[i] != EMERGENCY_SEQ[i]) return;
        recentCount = 0;
        String key = ScheduleUtil.nightKey(this);
        if (key.equals(Prefs.emergencyUsedKey(this))) {
            EventLog.add(this, "محاولة طوارئ مرفوضة: استُخدمت هذه الليلة");
            hint.setText("زر الطوارئ استُخدم لهذه الليلة");
            hint.setTextColor(Color.rgb(255, 125, 125));
            return;
        }
        Prefs.setEmergencyUsedKey(this, key);
        Prefs.setForceLockUntil(this, 0L);
        Prefs.setBypassUntil(this, System.currentTimeMillis() + 30 * 60_000L);
        EventLog.alert(this, "🆘 استُخدم زر الطوارئ: فتح 30 دقيقة");
        entered.setLength(0);
        forced = false;
        stopSelf();
    }

    private void unlockSuccess() {
        wrongPins = 0;
        EventLog.add(this, "فتح القفل بالـPIN");
        Prefs.setForceLockUntil(this, 0L);
        ScreenTracker.restartSessionAt(this, System.currentTimeMillis());
        if (!forced && ScheduleUtil.shouldLock(this)) {
            Prefs.setBypassUntil(this, ScheduleUtil.currentWindowEnd(this));
        }
        entered.setLength(0);
        forced = false;
        stopSelf();
    }

    private void tryUnlock() {
        if (Prefs.checkPin(this, entered.toString())) {
            unlockSuccess();
        } else {
            entered.setLength(0);
            updateDots();
            if (++wrongPins >= 3) {
                wrongPins = 0;
                EventLog.alert(this, "⚠ 3 محاولات PIN غلط على شاشة التلفزيون");
            } else {
                EventLog.add(this, "PIN غلط على شاشة القفل");
            }
            hint.setText("PIN غير صحيح — حاول مرة أخرى");
            hint.setTextColor(Color.rgb(255, 125, 125));
        }
    }

    private void updateClock() {
        String now = new SimpleDateFormat("h:mm", Locale.US).format(new Date());
        if (clock != null) clock.setText(now);
        if (sideClock != null) sideClock.setText(now);
    }

    private String formatEnd() {
        if (!ScheduleUtil.shouldLock(this)) {
            int h0 = Prefs.endHour(this), m0 = Prefs.endMinute(this), hh0 = h0 % 12;
            if (hh0 == 0) hh0 = 12;
            return String.format(Locale.US, "%d:%02d %s", hh0, m0, h0 < 12 ? "ص" : "م");
        }
        java.time.ZonedDateTime z = java.time.Instant.ofEpochMilli(ScheduleUtil.currentWindowEnd(this))
                .atZone(java.time.ZoneOffset.ofHours(3));
        int h = z.getHour(), m = z.getMinute(), hh = h % 12;
        if (hh == 0) hh = 12;
        return String.format(Locale.US, "%d:%02d %s", hh, m, h < 12 ? "ص" : "م");
    }

    private TextView tv(String s, float sizePx, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "TV Lock", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Keeps scheduled TV lock active");
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                    .createNotificationChannel(ch);
        }
    }

    private Notification notification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("TV Lock")
                .setContentText("الحماية والجدول يعملان")
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setOngoing(true)
                .build();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(ticker);
        try { unregisterReceiver(powerEvents); } catch (IllegalArgumentException ignored) {}
        if (overlay != null && wm != null) {
            try { wm.removeView(overlay); SecurityAudit.add(this, "LOCK_OVERLAY_REMOVED"); } catch (Exception ignored) {}
            overlay = null;
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }
}
