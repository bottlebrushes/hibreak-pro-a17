package local.eink.shade;

import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.service.notification.StatusBarNotification;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RemoteViews;
import android.widget.ScrollView;
import android.widget.TextClock;
import android.widget.TextView;
import com.android.internal.widget.NotificationExpandButton;
import java.io.File;
import java.util.List;

/**
 * Hisense-style e-ink lock screen drawn over the system keyguard:
 * framed picture, large clock + date, a row of app squircles whose notifications open over the page, "Slide up to unlock".
 * The real keyguard stays underneath, so fingerprint unlock and the PIN pad keep working.
 */
final class LockScreen {
    /** Makes the card of one notification; {@code first} and {@code last} say where it is in its stack. */
    interface CardFactory { View card(StatusBarNotification sbn, boolean first, boolean last); }

    static final String USER_PICTURE = "/sdcard/Pictures/lockscreen.png";
    static final String MODE_FILE = "/sdcard/lockscreen_mode.txt";          // legacy; migrated into LockStyles prefs

    private final ShadeService svc;
    private final WindowManager wm;
    private final CardFactory cards;
    private FrameLayout root;
    private int width, height;
    private TextView weatherView;
    private int fpFeedbackSeq;
    private boolean wakeLightSent;
    private int notifPage;

    LockScreen(ShadeService svc, WindowManager wm, CardFactory cards) {
        this.svc = svc; this.wm = wm; this.cards = cards;
    }

    boolean isShowing() { return root != null; }

    /** Show only when the device is actually locked with a secure lock (PIN/fingerprint). */
    void showIfLocked(int screenW, int screenH) {
        KeyguardManager km = svc.getSystemService(KeyguardManager.class);
        if (km == null || !km.isDeviceSecure()) return;
        if (root != null) {
            // already up (going to sleep again): close an open app group / list / PIN pad, so the page sleeps
            // and wakes in the quality mode instead of staying in Extreme
            if (unlocking || (openApp == null && pinPad == null)) return;
            openApp = null;
            if (pinPad != null) { root.removeView(pinPad); pinPad = null; pin.setLength(0); afterUnlock = null; }
            populate();
            updateEinkMode();
            return;
        }
        width = screenW; height = screenH;
        rotated = false;
        wakeLightSent = false; notifPage = 0;
        build();
        android.util.Log.i("EinkLock", "lock page shown");
    }

    /** The page the next lock will show (same style choice as build()), drawn off-screen; null while the lock is up. */
    android.graphics.Bitmap renderNextPage(int w, int h) {
        String st = LockStyles.style(svc);
        if (LockStyles.pinned(svc)) st = "pinned";
        return renderPreview(st, w, h);
    }

    /** Show the page now even though the phone is unlocked (settings "Preview"); unlocking just closes it. */
    void preview(int screenW, int screenH) {
        hide();
        width = screenW; height = screenH;
        rotated = false;
        wakeLightSent = false; notifPage = 0;
        build();
        clean();
    }

    /** Draw a style off-screen at full size (for the settings page). Returns null while the lock screen is up. */
    android.graphics.Bitmap renderPreview(String st, int w, int h) {
        if (root != null) return null;
        android.media.session.MediaController m = music;
        music = null; reading = false;
        style = st; width = w; height = h; rotated = false;
        root = new FrameLayout(svc);
        root.setBackgroundColor(Ui.PAPER);
        try {
            if (style.equals("current") && !LockStyles.currentFile(svc).canRead()) style = "window";
            populate();
            fillClocks(root);
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, w, h);
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            root.draw(new android.graphics.Canvas(b));
            return b;
        } catch (Exception e) {
            return null;
        } finally {
            root = null; todoBox = null; weatherView = null; hintBox = null; hint = null; music = m;
            dropNotifViews(); openApp = null;
        }
    }

    /** TextClocks only fill themselves in once attached to a window; set their text by hand off-screen. */
    private void fillClocks(View v) {
        if (v instanceof TextClock) {
            TextClock t = (TextClock) v;
            CharSequence f = android.text.format.DateFormat.is24HourFormat(svc) ? t.getFormat24Hour() : t.getFormat12Hour();
            if (f != null) t.setText(android.text.format.DateFormat.format(f, System.currentTimeMillis()));
        } else if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) fillClocks(g.getChildAt(i));
        }
    }

    void hide() {
        pinPad = null; pin.setLength(0); unlocking = false; wakeLightSent = false; reading = false;
        if (root == null) return;
        try { wm.removeView(root); } catch (Exception ignored) {}
        root = null; rootLp = null; todoBox = null; hintBox = null; hint = null; message = "";
        dropNotifViews(); openApp = null;
        unwatchMusic();
        einkMode(-1);
        // move on to the next word / poem / painting now (not at lock time), so the picture the sleep dream draws at the
        // next lock is that page; the painting is decoded off the main thread meanwhile
        advanceOnLock();
        if ("art".equals(LockStyles.style(svc))) {
            final File next = ArtCover.current(svc);
            if (next != null) new Thread(() -> artBitmap(next)).start();
        }
    }

    private static File cachedArt;
    private static long cachedArtTime;
    private static android.graphics.Bitmap cachedArtBitmap;

    /** The painting's bitmap, decoded once per file (decoding took ~0.15 s, which the lock page can't spare). */
    private static synchronized android.graphics.Bitmap artBitmap(File f) {
        if (f.equals(cachedArt) && f.lastModified() == cachedArtTime && cachedArtBitmap != null) return cachedArtBitmap;
        cachedArtBitmap = BitmapFactory.decodeFile(f.getAbsolutePath());
        cachedArt = f; cachedArtTime = f.lastModified();
        return cachedArtBitmap;
    }

    void refreshNotifications() {
        if (notifRow != null) fillNotifs();
    }

    private int dp(float v) { return Ui.dp(svc, v); }

    private String style;
    private WindowManager.LayoutParams rootLp;
    private boolean rotated;
    private int contentIdx;

    /** Counts lock pages, so a delayed fallback from one unlock attempt never acts on a later lock page. */
    private int pageNo;

    private void build() {
        pageNo++;
        style = LockStyles.style(svc);
        if (style.equals("current") && !LockStyles.currentFile(svc).canRead()) style = "window";
        if (LockStyles.pinned(svc)) style = "pinned";
        if (style.equals("art")) ArtCover.ensure(svc, () -> root_post(() -> { if (root != null && "art".equals(style)) { populate(); clean(); } }, 0));
        watchMusic();
        final String unlockMode = LockStyles.unlock(svc);
        final boolean slideOk = !unlockMode.equals("longpress");
        final boolean longOk = !unlockMode.equals("slide");
        final android.view.GestureDetector gd = new android.view.GestureDetector(svc, new android.view.GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            // a page of the book turns on every tap at once, without waiting to see whether it is a double tap
            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (openApp == null && bookShown()) turnPage(e.getRawX() < width / 3f ? -1 : 1);
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (openApp == null && bookShown()) turnPage(e.getRawX() < width / 3f ? -1 : 1);
                else onDoubleTapContent();
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                // a tap on the page closes an open app's notifications
                if (openApp != null && pinPad == null) { openApp = null; fillNotifs(); }
                else if (pinPad == null && !bookShown()) sayHowToUnlock();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) { if (longOk && pinPad == null) revealKeyguard(); }
        });
        root = new FrameLayout(svc) {
            float downY, dragY;
            boolean fromBottom, told;
            @Override public boolean dispatchTouchEvent(MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { dragY = e.getRawY(); told = false; cornerTouch = false; }
                boolean handled = super.dispatchTouchEvent(e);
                // the start of a slide up: someone is trying to unlock
                if (e.getActionMasked() == MotionEvent.ACTION_MOVE && !told && !cornerTouch && openApp == null && pinPad == null
                        && dragY - e.getRawY() > dp(14)) {
                    told = true;
                    sayHowToUnlock();
                }
                return handled;
            }
            @Override public boolean onInterceptTouchEvent(MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) notifyUserTouch();
                if (pinPad != null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = e.getRawY();
                        fromBottom = downY > height * 0.82f;
                        return false;
                    case MotionEvent.ACTION_MOVE:
                        // swipe up anywhere; an app's notifications open: from the bottom strip (they scroll)
                        if (slideOk && downY - e.getRawY() > dp(70) && (openApp == null || fromBottom)) {
                            revealKeyguard();
                            return true;
                        }
                        return false;
                    default:
                        return false;
                }
            }
        };
        root.setBackgroundColor(Ui.PAPER);
        populate();

        root.setOnTouchListener(new View.OnTouchListener() {
            float downY;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (pinPad != null) return true;
                gd.onTouchEvent(e);
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) downY = e.getRawY();
                if (slideOk && e.getActionMasked() == MotionEvent.ACTION_UP && downY - e.getRawY() > dp(80)) revealKeyguard();
                return true;
            }
        });

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.OPAQUE);
        lp.gravity = Gravity.TOP;
        lp.windowAnimations = 0;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("EinkLockScreen");
        wm.addView(root, lp);
        rootLp = lp;
        lastEinkMode = -2;
        updateEinkMode();
    }

    /** (Re)draw the page for the current style into root. */
    private void populate() {
        root.removeAllViews();
        weatherView = null; hintBox = null; hint = null;
        dropNotifViews(); torchButton = null;
        String chosen = style;
        if (music != null) style = "music";
        try { if (reading) fullPage(); else populateStyle(); } finally { style = chosen; }
        showMessageView();
    }

    private void populateStyle() {
        if (style.equals("blank")) return;
        boolean clock = LockStyles.showClock(svc);
        boolean notifs = !LockStyles.notifs(svc).equals("hidden");

        if (style.equals("wallpaper") || style.equals("current") || style.equals("pinned")) {
            ImageView bg = new ImageView(svc);
            bg.setScaleType(style.equals("wallpaper") ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_XY);
            File f = style.equals("current") ? LockStyles.currentFile(svc) : style.equals("pinned") ? LockStyles.pinnedFile(svc) : LockStyles.pictureFile(svc);
            if (f.canRead()) bg.setImageBitmap(BitmapFactory.decodeFile(f.getAbsolutePath()));
            else { bg.setImageResource(R.drawable.art_branch); bg.setScaleType(ImageView.ScaleType.FIT_CENTER); bg.setPadding(dp(40), dp(40), dp(40), dp(40)); }
            root.addView(bg, new FrameLayout.LayoutParams(-1, -1));
        }

        LinearLayout col = new LinearLayout(svc);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(22), dp(38), dp(22), dp(14));

        if (style.equals("alarm") && rotated) {
            // turned sideways: lay the page out in a height x width box, rotated 90 degrees
            FrameLayout.LayoutParams rl = new FrameLayout.LayoutParams(height, width, Gravity.CENTER);
            col.setRotation(90);
            root.addView(col, rl);
        } else {
            root.addView(col, new FrameLayout.LayoutParams(-1, -1));
        }

        // A clock row at the top goes in col; the rest of the style goes in body, whose lower part an app's
        // notifications are laid over (see fillNotifs).
        LinearLayout body = new LinearLayout(svc);
        body.setOrientation(LinearLayout.VERTICAL);

        switch (style) {
            case "wallpaper": {
                if (clock) col.addView(onPaper(clockBlock(false)), fill(0));
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                break;
            }
            case "current":
            case "pinned": {
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                if (clock) body.addView(onPaper(clockRow()), fill(0));
                break;
            }
            case "book": {
                if (clock) col.addView(artClockRow(), fill(0));
                LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(-1, 0, 1f); bl.topMargin = dp(18);
                body.addView(bookPage(), bl);
                body.addView(bookFooter(false), fill(dp(4)));
                break;
            }
            case "window": {
                FrameLayout frame = new FrameLayout(svc);
                android.graphics.drawable.GradientDrawable border = new android.graphics.drawable.GradientDrawable();
                border.setColor(Ui.PAPER); border.setCornerRadius(dp(8)); border.setStroke(dp(1.5f), Ui.INK);
                frame.setBackground(border);
                frame.setPadding(dp(6), dp(6), dp(6), dp(6));
                ImageView pic = new ImageView(svc);
                File user = LockStyles.pictureFile(svc);
                if (user.canRead()) {
                    pic.setImageBitmap(BitmapFactory.decodeFile(user.getAbsolutePath()));
                    pic.setScaleType(ImageView.ScaleType.CENTER_CROP);
                } else {
                    pic.setImageResource(R.drawable.art_branch);
                    pic.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    pic.setPadding(dp(18), dp(18), dp(18), dp(18));
                }
                frame.addView(pic, new FrameLayout.LayoutParams(-1, -1));
                body.addView(frame, new LinearLayout.LayoutParams(-1, (int) (height * (clock ? 0.36f : 0.60f))));
                if (clock) body.addView(clockBlock(false), fill(dp(26)));
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                break;
            }
            case "words": {
                if (clock) col.addView(clockRow(), fill(0));
                String[][] w = LockStyles.words();
                int i = Math.floorMod(prefs().getInt("lock_word_idx", 0), w.length);
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                TextView word = Ui.text(svc, w[i][0], 40, Ui.INK);
                word.setTypeface(Typeface.create("serif", Typeface.BOLD));
                body.addView(word, wrap(0));
                if (!w[i][1].isEmpty()) {
                    TextView pos = Ui.text(svc, w[i][1], 16, Ui.MUTED);
                    pos.setTypeface(Typeface.create("serif", Typeface.ITALIC));
                    body.addView(pos, wrap(dp(8)));
                }
                View rule = new View(svc); rule.setBackgroundColor(Ui.INK);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(dp(48), dp(2)); rl.topMargin = dp(18);
                body.addView(rule, rl);
                TextView def = Ui.text(svc, w[i][2], 21, Ui.INK);
                def.setLineSpacing(0, 1.2f);
                body.addView(def, wrap(dp(18)));
                if (!w[i][3].isEmpty()) {
                    TextView ex = Ui.text(svc, "“" + w[i][3] + "”", 17, Ui.MUTED);
                    ex.setTypeface(Typeface.create("serif", Typeface.ITALIC)); ex.setLineSpacing(0, 1.2f);
                    body.addView(ex, wrap(dp(14)));
                }
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                body.addView(footnote("Double-tap for the next word  ·  " + (i + 1) + "/" + w.length), wrap(0));
                break;
            }
            case "poetry": {
                if (clock) col.addView(clockRow(), fill(0));
                String[][] p = LockStyles.poems();
                int i = Math.floorMod(prefs().getInt("lock_poem_idx", 0), p.length);
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                if (!p[i][0].isEmpty()) {
                    TextView title = Ui.text(svc, p[i][0], 22, Ui.INK);
                    title.setTypeface(Typeface.create("serif", Typeface.BOLD)); title.setGravity(Gravity.CENTER);
                    body.addView(title, fill(0));
                }
                if (!p[i][1].isEmpty()) {
                    TextView au = Ui.text(svc, p[i][1], 15, Ui.MUTED); au.setGravity(Gravity.CENTER);
                    body.addView(au, fill(dp(8)));
                }
                TextView poem = Ui.text(svc, p[i][2], 19, Ui.INK);
                poem.setTypeface(Typeface.create("serif", Typeface.NORMAL));
                poem.setGravity(Gravity.CENTER); poem.setLineSpacing(0, 1.35f);
                body.addView(poem, fill(dp(22)));
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                body.addView(footnote("Double-tap for another poem"), wrap(0));
                break;
            }
            case "alarm": {
                body.setGravity(Gravity.CENTER_HORIZONTAL);
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                body.addView(LockStyles.clockFace(svc, LockStyles.clockFace(svc), rotated ? 1.15f : 1f), fill(0));
                TextClock date = new TextClock(svc);
                date.setFormat12Hour("EEEE, MMMM d"); date.setFormat24Hour("EEEE, MMMM d");
                date.setTextSize(19); date.setTextColor(Ui.INK); date.setGravity(Gravity.CENTER);
                body.addView(date, fill(dp(22)));
                body.addView(centered(nextAlarm(), 16, Ui.MUTED), fill(dp(10)));
                String bat = battery();
                if (!bat.isEmpty()) body.addView(centered(bat, 16, Ui.MUTED), fill(dp(4)));
                if (LockStyles.showWeather(svc)) {
                    weatherView = centered(prefs().getString("weather_cache", ""), 16, Ui.MUTED);
                    body.addView(weatherView, fill(dp(4)));
                    fetchWeatherAsync();
                }
                body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                body.addView(footnote(rotated ? "Double-tap to turn upright" : "Double-tap to turn sideways"), fill(0));
                break;
            }
            case "art": {
                if (clock) col.addView(artClockRow(), fill(0));
                File art = ArtCover.current(svc);
                if (art == null) {
                    body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                    body.addView(centered("Fetching paintings\u2026\nThey appear once the phone has been online.", 16, Ui.MUTED), fill(0));
                    body.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
                    break;
                }
                // the painting never changes size; its caption is hidden while an app's notifications are open
                ImageView pic = new ImageView(svc);
                pic.setScaleType(ImageView.ScaleType.FIT_CENTER);
                pic.setImageBitmap(artBitmap(art));
                LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-1, 0, 1f); pl.topMargin = dp(18);
                body.addView(pic, pl);
                artCaption = new LinearLayout(svc);
                artCaption.setOrientation(LinearLayout.VERTICAL);
                String[] m = ArtCover.meta(art);
                TextView t = Ui.text(svc, m[0], 18, Ui.INK);
                t.setTypeface(Typeface.create("serif", Typeface.BOLD_ITALIC)); t.setGravity(Gravity.CENTER);
                t.setMaxLines(2); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                artCaption.addView(t, fill(dp(14)));
                String by = m[1].isEmpty() ? m[2] : (m[2].isEmpty() ? m[1] : m[1] + ", " + m[2]);
                TextView a = centered(by, 14, Ui.MUTED); a.setMaxLines(2);
                artCaption.addView(a, fill(dp(4)));
                artCaption.addView(footnote("Art Institute of Chicago \u00B7 public domain \u00B7 double-tap for another"), fill(dp(6)));
                body.addView(artCaption, fill(0));
                break;
            }
            case "music": {
                if (clock) col.addView(clockRow(), fill(0));
                body.addView(musicPanel(), new LinearLayout.LayoutParams(-1, 0, 1f));
                break;
            }
            case "todo": {
                if (clock) col.addView(clockRow(), fill(0));
                body.addView(todoList(), new LinearLayout.LayoutParams(-1, 0, 1f));
                break;
            }
        }

        FrameLayout stage = new FrameLayout(svc);
        stage.addView(body, new FrameLayout.LayoutParams(-1, -1));
        col.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1f));

        // notifications: a row of app squircles; an open app's notifications are laid over the lower part of the stage,
        // bottom-anchored just above the row
        if (notifs) {
            ScrollView os = new ScrollView(svc);
            os.setVerticalScrollBarEnabled(false);
            os.setOverScrollMode(View.OVER_SCROLL_NEVER);
            notifOverlay = new LinearLayout(svc);
            notifOverlay.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable paper = new GradientDrawable(); // the page must not show between the cards
            paper.setColor(Ui.PAPER); paper.setCornerRadius(dp(StockCard.ROUND_DP));
            notifOverlay.setBackground(paper);
            os.addView(notifOverlay, new ViewGroup.LayoutParams(-1, -2));
            os.setVisibility(View.GONE);
            notifOverlayScroll = os;
            stage.addView(os, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
            notifRow = new LinearLayout(svc);
            notifRow.setOrientation(LinearLayout.HORIZONTAL);
            notifRow.setGravity(Gravity.CENTER);
            col.addView(notifRow, fill(dp(12)));
            fillNotifs();
        }

        String sig = LockStyles.signature(svc);
        if (!sig.isEmpty() && !style.equals("current") && !style.equals("pinned")) {
            TextView s = centered(sig, 15, Ui.INK);
            s.setTypeface(Typeface.create("serif", Typeface.ITALIC));
            col.addView(onPaperIf(s), fill(dp(12)));
        }

        hint = Ui.text(svc, "", 15, Ui.INK);
        hintIdle = "";
        hint.setGravity(Gravity.CENTER);
        hint.setMaxLines(2);
        LinearLayout bottom = new LinearLayout(svc);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        View left = cornerButton("lock_corner_left"), right = cornerButton("lock_corner_right");
        LinearLayout.LayoutParams corner = new LinearLayout.LayoutParams(dp(CORNER_DP), dp(CORNER_DP));
        if (left != null) bottom.addView(left, corner);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(0, -1, 1f);
        hl.setMargins(dp(8), 0, dp(8), 0);
        // keep the hint in the middle when only one corner is used
        if (left == null && right != null) hl.leftMargin += dp(CORNER_DP);
        if (right == null && left != null) hl.rightMargin += dp(CORNER_DP);
        hintBox = onPaperIf(hint);
        bottom.addView(hintBox, hl);
        if (right != null) bottom.addView(right, corner);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(-1, dp(CORNER_DP));
        rowLp.topMargin = dp(8);
        col.addView(bottom, rowLp);
    }

    // ---------------------------------------------------------------- the line at the bottom: how to unlock, fingerprint, shortcuts

    /** Empty until there is something to say, except in the full-page reader, where it is the book's title. */
    private TextView hint;
    private View hintBox;
    private String hintIdle = "";
    private String message = "";
    private int messageNo;

    /** Say something for a while, or until the next message if {@code ms} is 0. Survives a redraw of the page. */
    private void say(String text, long ms) {
        message = text;
        final int no = ++messageNo;
        showMessageView();
        if (ms > 0) root_post(() -> { if (no == messageNo) { message = ""; showMessageView(); } }, ms);
    }

    private void showMessageView() {
        if (hint == null) return;
        boolean idle = message.isEmpty();
        hint.setText(idle ? hintIdle : message);
        hint.setTextColor(idle && reading ? Ui.MUTED : Ui.INK);
        hintBox.setVisibility(hint.length() == 0 ? View.INVISIBLE : View.VISIBLE);
    }

    private void sayHowToUnlock() {
        String how = LockStyles.unlock(svc);
        say(how.equals("slide") ? "Slide up to unlock" : how.equals("longpress") ? "Press and hold to unlock"
                : "Slide up or press and hold to unlock", 3000);
    }

    // ---------------------------------------------------------------- corner shortcuts

    private static final int CORNER_DP = 52;
    /** The current touch began on a corner shortcut, so it doesn't unlock. */
    private boolean cornerTouch;
    private View torchButton;

    /**
     * A round button for one bottom corner, or null if that corner is empty. It works on press and hold, so a pocket or a
     * swipe doesn't set it off. The flashlight and the book work while locked; apps open once the phone is unlocked.
     */
    private View cornerButton(String key) {
        final String what = LockStyles.corner(svc, key);
        final Drawable icon = LockStyles.cornerIcon(svc, what);
        if (icon == null || (what.equals("flashlight") && !svc.hasTorch())) return null;
        final ImageView b = new ImageView(svc);
        b.setImageDrawable(icon);
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.setPadding(dp(13), dp(13), dp(13), dp(13));
        b.setContentDescription(LockStyles.cornerName(svc, what));
        final boolean torch = what.equals("flashlight");
        if (torch) torchButton = b;
        cornerOn(b, torch && svc.torchOn());
        b.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            boolean done;
            final Runnable hold = () -> {
                done = true;
                try {
                    svc.getSystemService(android.os.Vibrator.class).vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK));
                } catch (RuntimeException ignored) {}
                runCorner(what);
            };
            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX(); downY = e.getRawY(); done = false;
                        cornerTouch = true;
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        v.postDelayed(hold, 400);
                        if (!torch) cornerOn(b, true);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!done && Math.hypot(e.getRawX() - downX, e.getRawY() - downY) > dp(24)) missed(v);
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!done) missed(v);
                        release(v);
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        release(v);
                        return true;
                    default: return true;
                }
            }
            private void missed(View v) {
                done = true;
                release(v);
                say("Tap and hold to activate shortcut", 2500);
            }
            private void release(View v) {
                v.removeCallbacks(hold);
                if (!torch) cornerOn(b, false);
            }
        });
        return b;
    }

    /** Black on white, or white on black while held or while the light is on. */
    private void cornerOn(ImageView b, boolean on) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(on ? Ui.INK : Ui.PAPER); g.setStroke(dp(2), Ui.INK);
        b.setBackground(g);
        b.getDrawable().setTint(on ? Ui.PAPER : Ui.INK);
    }

    void torchChanged() {
        if (torchButton instanceof ImageView && root != null) cornerOn((ImageView) torchButton, svc.torchOn());
    }

    private void runCorner(String what) {
        if (root == null || pinPad != null) return;
        if (what.equals("flashlight")) { svc.toggleTorch(); return; }
        if (what.equals("book")) { setReading(true); return; }
        runAfterUnlock(() -> {
            android.content.Intent i = LockStyles.cornerIntent(svc, what);
            if (i == null) return;
            try { svc.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); }
            catch (RuntimeException e) { android.util.Log.w("EinkLock", "corner shortcut " + what, e); }
        });
    }

    private void onDoubleTapContent() {
        if (root == null || pinPad != null) return;
        switch (style) {
            case "words": prefs().edit().putInt("lock_word_idx", prefs().getInt("lock_word_idx", 0) + 1).apply(); break;
            case "poetry": prefs().edit().putInt("lock_poem_idx", prefs().getInt("lock_poem_idx", 0) + 1).apply(); break;
            case "alarm": rotated = !rotated; break;
            case "art": ArtCover.next(svc); ArtCover.ensure(svc, null); break;
            default: return;
        }
        // new content wants the full page in the quality mode: close an open app's notifications (they put the panel in
        // the fast, dithered mode), switch back first, then redraw once the mode has landed
        openApp = null;
        updateEinkMode();
        root_post(() -> { if (root != null) { populate(); clean(); } }, 150);
    }

    // ---------------------------------------------------------------- reading style

    /** The book fills the whole screen, over any style. */
    private boolean reading;

    private boolean bookShown() { return pinPad == null && (reading || ("book".equals(style) && music == null)); }

    private void setReading(boolean on) {
        if (root == null || pinPad != null || reading == on) return;
        reading = on; openApp = null;
        updateEinkMode();
        populate();
    }

    private BookPage bookPage() {
        String text = LockStyles.bookText(svc);
        return new BookPage(text, Math.max(0, Math.min(prefs().getInt("lock_book_pos", 0), text.length())));
    }

    private void fullPage() {
        LinearLayout col = new LinearLayout(svc);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(24), dp(30), dp(24), dp(8));
        col.addView(bookPage(), new LinearLayout.LayoutParams(-1, 0, 1f));
        col.addView(bookFooter(true), fill(dp(4)));
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    /** Title and progress, with the button that makes the page fill the screen or puts it back. */
    private View bookFooter(boolean full) {
        LinearLayout r = new LinearLayout(svc);
        r.setGravity(Gravity.CENTER_VERTICAL);
        if (full) {
            TextClock time = new TextClock(svc);
            time.setFormat12Hour("h:mm"); time.setFormat24Hour("HH:mm");
            time.setTextSize(14); time.setTextColor(Ui.INK); time.setIncludeFontPadding(false);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2); tl.rightMargin = dp(14);
            r.addView(time, tl);
        }
        String text = LockStyles.bookText(svc);
        int pct = text.isEmpty() ? 100 : Math.round(100f * Math.min(prefs().getInt("lock_book_pos", 0), text.length()) / text.length());
        TextView t = Ui.text(svc, LockStyles.bookTitle(svc), 14, Ui.MUTED);
        if (full) { hint = t; hintBox = t; hintIdle = LockStyles.bookTitle(svc); }
        t.setSingleLine(true); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        r.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView p = Ui.text(svc, pct + "%", 14, Ui.MUTED);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(-2, -2); pl.leftMargin = dp(12);
        r.addView(p, pl);
        ImageView b = Ui.icon(svc, full ? R.drawable.i_fullscreen_exit : R.drawable.i_fullscreen, Ui.INK, 30);
        b.setPadding(dp(9), dp(9), dp(9), dp(9));
        b.setContentDescription(full ? "Back to the lock screen" : "Read on the full screen");
        b.setOnClickListener(v -> setReading(!full));
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(dp(48), dp(48)); bl.leftMargin = dp(6); bl.rightMargin = -dp(9);
        r.addView(b, bl);
        return r;
    }

    /** Where the page on screen ends (set when it is laid out); the next page starts there. */
    private int bookPageEnd = -1;

    /** Turn the book page: +1 next, -1 back. Taps, and the e-ink buttons via the controller's LOCK_PAGE broadcast. */
    void turnPage(int d) {
        if (root == null || !bookShown()) return;
        android.content.SharedPreferences p = prefs();
        int pos = p.getInt("lock_book_pos", 0);
        java.util.ArrayList<String> back = new java.util.ArrayList<>();
        for (String s : p.getString("lock_book_back", "").split(",")) if (!s.isEmpty()) back.add(s);
        if (d > 0) {
            if (bookPageEnd <= pos || bookPageEnd >= LockStyles.bookText(svc).length() + 1) return;
            back.add(String.valueOf(pos));
            while (back.size() > 300) back.remove(0);
            pos = bookPageEnd;
        } else {
            if (back.isEmpty()) return;
            try { pos = Integer.parseInt(back.remove(back.size() - 1)); } catch (NumberFormatException e) { pos = 0; }
        }
        p.edit().putInt("lock_book_pos", pos).putString("lock_book_back", String.join(",", back)).apply();
        populate();
    }

    /** One page of text: lays out from `start` and draws only the lines that fit, noting where it stopped. */
    private final class BookPage extends View {
        private final String text;
        private final int start;
        private final android.text.TextPaint paint = new android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private android.text.StaticLayout layout;
        private int shownBottom;

        BookPage(String text, int start) {
            super(svc);
            this.text = text; this.start = start;
            paint.setColor(Ui.INK);
            paint.setTypeface(Typeface.create("serif", Typeface.NORMAL));
            paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 19, svc.getResources().getDisplayMetrics()));
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            int w = r - l, h = b - t;
            if (w <= 0 || h <= 0) return;
            if (start >= text.length()) { layout = null; bookPageEnd = text.length() + 1; return; }
            // a page never holds more than a few thousand characters, so lay out only that slice
            String slice = text.substring(start, Math.min(text.length(), start + 6000));
            layout = android.text.StaticLayout.Builder.obtain(slice, 0, slice.length(), paint, w)
                    .setLineSpacing(0, 1.3f).setIncludePad(false)
                    .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
                    .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NORMAL).build();
            int last = -1;
            for (int i = 0; i < layout.getLineCount() && layout.getLineBottom(i) <= h; i++) last = i;
            if (last < 0) last = 0;
            shownBottom = layout.getLineBottom(last);
            bookPageEnd = start + layout.getLineEnd(last);
        }

        @Override protected void onDraw(android.graphics.Canvas c) {
            if (layout == null) {
                android.text.TextPaint p = new android.text.TextPaint(paint);
                p.setTextAlign(android.graphics.Paint.Align.CENTER);
                c.drawText("The end", getWidth() / 2f, getHeight() / 2f, p);
                return;
            }
            c.save();
            c.clipRect(0, 0, getWidth(), shownBottom);
            layout.draw(c);
            c.restore();
        }
    }

    /** Words, poems and paintings move on once per lock (done at unlock, see hide()). */
    private void advanceOnLock() {
        String s = LockStyles.style(svc);
        if (s.equals("words")) prefs().edit().putInt("lock_word_idx", prefs().getInt("lock_word_idx", 0) + 1).apply();
        if (s.equals("poetry")) prefs().edit().putInt("lock_poem_idx", prefs().getInt("lock_poem_idx", 0) + 1).apply();
        if (s.equals("art") && ArtCover.unseen(svc) > 0) ArtCover.next(svc);
    }

    // ---------------------------------------------------------------- building blocks

    private LinearLayout.LayoutParams wrap(int top) { LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2); l.topMargin = top; return l; }
    private LinearLayout.LayoutParams fill(int top) { LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-1, -2); l.topMargin = top; return l; }

    private TextView centered(String s, float sp, int color) { TextView t = Ui.text(svc, s, sp, color); t.setGravity(Gravity.CENTER); return t; }

    private TextView footnote(String s) { TextView t = centered(s, 13, Ui.MUTED); return t; }

    /** On a picture background, put text on a white rounded card so it stays readable. */
    private View onPaper(View v) {
        LinearLayout box = new LinearLayout(svc);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.box(svc, 14, false));
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.addView(v);
        return box;
    }
    private View onPaperIf(View v) {
        if (!style.equals("wallpaper") && !style.equals("current") && !style.equals("pinned")) return v;
        View b = onPaper(v);
        return b;
    }

    /** Big clock + date + weather, left-aligned (window / wallpaper styles). */
    private View clockBlock(boolean small) {
        LinearLayout c = new LinearLayout(svc);
        c.setOrientation(LinearLayout.VERTICAL);
        TextClock time = new TextClock(svc);
        time.setFormat12Hour("h:mm"); time.setFormat24Hour("HH:mm");
        time.setTextSize(small ? 44 : 66);
        time.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        time.setTextColor(Ui.INK); time.setIncludeFontPadding(false);
        c.addView(time, new LinearLayout.LayoutParams(-1, -2));
        TextClock date = new TextClock(svc);
        date.setFormat12Hour("EEE, MMM d"); date.setFormat24Hour("EEE, MMM d");
        date.setTextSize(15); date.setTextColor(Ui.MUTED);
        c.addView(date, wrap(dp(6)));
        if (LockStyles.showWeather(svc)) {
            weatherView = Ui.text(svc, prefs().getString("weather_cache", ""), 15, Ui.MUTED);
            c.addView(weatherView, wrap(dp(4)));
            fetchWeatherAsync();
        }
        return c;
    }

    /** Compact one-line clock header for the words / poetry / to-do / current styles. */
    private View clockRow() {
        LinearLayout r = new LinearLayout(svc);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextClock time = new TextClock(svc);
        time.setFormat12Hour("h:mm"); time.setFormat24Hour("HH:mm");
        time.setTextSize(40); time.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        time.setTextColor(Ui.INK); time.setIncludeFontPadding(false);
        time.setSingleLine(true);
        r.addView(time, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout side = new LinearLayout(svc);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(dp(14), 0, 0, 0);
        TextClock date = new TextClock(svc);
        date.setFormat12Hour("EEE, MMM d"); date.setFormat24Hour("EEE, MMM d");
        date.setTextSize(15); date.setTextColor(Ui.INK);
        side.addView(date);
        if (LockStyles.showWeather(svc)) {
            weatherView = Ui.text(svc, prefs().getString("weather_cache", ""), 14, Ui.MUTED);
            side.addView(weatherView, wrap(dp(3)));
            fetchWeatherAsync();
        }
        r.addView(side, new LinearLayout.LayoutParams(0, -2, 1f));
        return r;
    }

    /** Art style header: a large clock spanning three lines on its right (date, weather, next calendar event). */
    private View artClockRow() {
        LinearLayout r = new LinearLayout(svc);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        TextClock time = new TextClock(svc);
        time.setFormat12Hour("h:mm"); time.setFormat24Hour("HH:mm");
        time.setTextSize(60); time.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        time.setTextColor(Ui.INK); time.setIncludeFontPadding(false);
        time.setSingleLine(true);
        r.addView(time, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout side = new LinearLayout(svc);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(dp(16), 0, 0, 0);
        TextClock date = new TextClock(svc);
        date.setFormat12Hour("EEE, MMM d"); date.setFormat24Hour("EEE, MMM d");
        date.setTextSize(16); date.setTextColor(Ui.INK);
        date.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        side.addView(date);
        if (LockStyles.showWeather(svc)) {
            weatherView = Ui.text(svc, prefs().getString("weather_cache", ""), 15, Ui.MUTED);
            weatherView.setSingleLine(true); weatherView.setEllipsize(android.text.TextUtils.TruncateAt.END);
            side.addView(weatherView, wrap(dp(5)));
            fetchWeatherAsync();
        }
        String ev = nextEvent();
        if (ev != null) {
            TextView e = Ui.text(svc, ev, 15, Ui.MUTED);
            e.setSingleLine(true); e.setEllipsize(android.text.TextUtils.TruncateAt.END);
            side.addView(e, wrap(dp(5)));
        }
        r.addView(side, new LinearLayout.LayoutParams(0, -2, 1f));
        return r;
    }

    /** "<title> at <time>" for the next timed calendar event in the coming 24 hours, or null. */
    private String nextEvent() {
        if (!LockStyles.isUserUnlocked(svc)) return null;
        long now = System.currentTimeMillis();
        for (Agenda.Event e : Agenda.between(svc, now, now + 86_400_000L)) {
            if (e.allDay || e.begin < now) continue;
            String title = e.title.isEmpty() ? "(No title)" : e.title;
            boolean h24 = android.text.format.DateFormat.is24HourFormat(svc);
            return title + " at " + android.text.format.DateFormat.format(h24 ? "HH:mm" : "h:mm a", e.begin);
        }
        return null;
    }

    // ---------------------------------------------------------------- notifications: app squircles + overlay

    private LinearLayout notifRow, notifOverlay, artCaption;
    private ScrollView notifOverlayScroll;
    private String openApp;   // package whose notifications are laid over the page, or null

    private void dropNotifViews() {
        notifRow = null; notifOverlay = null; notifOverlayScroll = null; artCaption = null;
    }

    private void fillNotifs() {
        if (notifRow == null) return;
        java.util.LinkedHashMap<String, List<StatusBarNotification>> groups = new java.util.LinkedHashMap<>();
        if (LockStyles.isUserUnlocked(svc)) {
            for (StatusBarNotification s : NotifService.visible())
                groups.computeIfAbsent(s.getPackageName(), k -> new java.util.ArrayList<>()).add(s);
        }
        if (openApp != null && !groups.containsKey(openApp)) openApp = null; // its last notification went

        java.util.List<java.util.Map.Entry<String, List<StatusBarNotification>>> entries = new java.util.ArrayList<>(groups.entrySet());
        final int pageSize = 4;
        int maxPage = entries.isEmpty() ? 0 : (entries.size() - 1) / pageSize;
        if (notifPage < 0) notifPage = 0;
        if (notifPage > maxPage) notifPage = maxPage;
        int start = notifPage * pageSize;
        int end = Math.min(entries.size(), start + pageSize);

        notifRow.removeAllViews();
        notifRow.setVisibility(entries.isEmpty() ? View.GONE : View.VISIBLE);
        if (start > 0) {
            TextView prev = Ui.text(svc, "\u2039" + start, 13, Ui.INK);
            prev.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            prev.setGravity(Gravity.CENTER);
            prev.setBackground(Ui.box(svc, 30 * 0.3f, false));
            prev.setOnClickListener(v -> { notifPage--; fillNotifs(); });
            LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(dp(34), dp(30));
            pl.setMargins(dp(4), 0, dp(4), 0);
            notifRow.addView(prev, pl);
        }
        for (int i = start; i < end; i++) {
            java.util.Map.Entry<String, List<StatusBarNotification>> g = entries.get(i);
            final String pkg = g.getKey();
            boolean on = pkg.equals(openApp);
            FrameLayout sq = new FrameLayout(svc);
            sq.setBackground(Ui.box(svc, 56 * 0.3f, on));
            ImageView ic = new ImageView(svc);
            Drawable d = smallIcon(g.getValue().get(0));
            if (d != null) { d.mutate().setTint(on ? Ui.PAPER : Ui.INK); ic.setImageDrawable(d); }
            sq.addView(ic, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
            sq.setContentDescription(appName(pkg));
            sq.setOnClickListener(v -> { openApp = pkg.equals(openApp) ? null : pkg; fillNotifs(); });
            attachHorizontalPager(sq, () -> { if (notifPage < maxPage) { notifPage++; fillNotifs(); } },
                    () -> { if (notifPage > 0) { notifPage--; fillNotifs(); } });
            LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(dp(56), dp(56));
            l.setMargins(dp(6), 0, dp(6), 0);
            notifRow.addView(sq, l);
        }
        int more = entries.size() - end;
        if (more > 0) {
            TextView m = Ui.text(svc, "+" + more, 13, Ui.INK);
            m.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            m.setGravity(Gravity.CENTER);
            m.setBackground(Ui.box(svc, 30 * 0.3f, false));
            m.setOnClickListener(v -> { notifPage++; fillNotifs(); });
            LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(dp(34), dp(30));
            ml.setMargins(dp(4), 0, dp(6), 0);
            notifRow.addView(m, ml);
        }
        attachHorizontalPager(notifRow, () -> { if (notifPage < maxPage) { notifPage++; fillNotifs(); } },
                () -> { if (notifPage > 0) { notifPage--; fillNotifs(); } });

        notifOverlay.removeAllViews();
        boolean open = openApp != null;
        notifOverlayScroll.setVisibility(open ? View.VISIBLE : View.GONE);
        if (artCaption != null) artCaption.setVisibility(open ? View.INVISIBLE : View.VISIBLE);
        if (open) {
            final List<StatusBarNotification> g = groups.get(openApp);
            if (g.size() == 1) {
                notifOverlay.addView(cards.card(g.get(0), true, true), new LinearLayout.LayoutParams(-1, -2));
            } else {
                LinearLayout head = new LinearLayout(svc);
                head.setOrientation(LinearLayout.HORIZONTAL);
                head.setGravity(Gravity.CENTER_VERTICAL);
                head.setBackground(StockCard.segment(svc, true, false));
                head.setPadding(dp(18), dp(8), dp(12), dp(8));
                ImageView ic = new ImageView(svc);
                Drawable d = smallIcon(g.get(0));
                if (d != null) { d.mutate().setTint(Ui.INK); ic.setImageDrawable(d); }
                head.addView(ic, new LinearLayout.LayoutParams(dp(20), dp(20)));
                TextView name = Ui.text(svc, appName(openApp) + " \u00B7 " + g.size(), 16, Ui.INK);
                name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                name.setSingleLine(true); name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(0, -2, 1f); nl.leftMargin = dp(10);
                head.addView(name, nl);
                final List<StatusBarNotification> listed = g.subList(0, Math.min(g.size(), 8));
                if (svc.anyExpandable(listed)) {
                    final boolean close = svc.allExpanded(listed);
                    ImageView each = Ui.icon(svc, close ? R.drawable.i_less : R.drawable.i_more, Ui.INK, 30);
                    each.setPadding(dp(7), dp(7), dp(7), dp(7));
                    each.setContentDescription(close ? "Collapse all" : "Expand all");
                    each.setOnClickListener(v -> { svc.expandAll(listed, !close); fillNotifs(); });
                    head.addView(each, new LinearLayout.LayoutParams(dp(44), dp(40)));
                }
                TextView all = Ui.text(svc, "\u2715  Dismiss all", 15, Ui.INK);
                all.setPadding(dp(10), dp(8), dp(4), dp(8));
                all.setOnClickListener(v -> {
                    for (StatusBarNotification s : g) NotifService.hide(s);
                    openApp = null;
                    fillNotifs();
                    root_post(() -> { if (notifRow != null) fillNotifs(); }, 400);
                });
                head.addView(all, new LinearLayout.LayoutParams(-2, -2));
                notifOverlay.addView(head, new LinearLayout.LayoutParams(-1, -2));
                int count = listed.size();
                for (int i = 0; i < count; i++) {
                    LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-1, -2); cl.topMargin = dp(2);
                    notifOverlay.addView(cards.card(g.get(i), false, i == count - 1), cl);
                }
            }
        }
        if (root != null && root.getWindowToken() != null) updateEinkMode();
    }

    private Drawable smallIcon(StatusBarNotification s) {
        try {
            Icon small = s.getNotification().getSmallIcon();
            return small != null ? small.loadDrawable(svc.createPackageContext(s.getPackageName(), 0)) : null;
        } catch (Exception e) { return null; }
    }

    private String appName(String pkg) {
        try {
            android.content.pm.PackageManager pm = svc.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) { return pkg; }
    }

    private String nextAlarm() {
        android.app.AlarmManager am = svc.getSystemService(android.app.AlarmManager.class);
        android.app.AlarmManager.AlarmClockInfo a = am == null ? null : am.getNextAlarmClock();
        if (a == null) return "No alarm set";
        java.util.Calendar t = java.util.Calendar.getInstance();
        t.setTimeInMillis(a.getTriggerTime());
        boolean h24 = android.text.format.DateFormat.is24HourFormat(svc);
        long hours = (a.getTriggerTime() - System.currentTimeMillis()) / 3_600_000L;
        String when = android.text.format.DateFormat.format(hours < 20 ? (h24 ? "HH:mm" : "h:mm a") : (h24 ? "EEE HH:mm" : "EEE h:mm a"), t).toString();
        return "Alarm  " + when;
    }

    private String battery() {
        android.content.Intent b = svc.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return "";
        int lvl = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1), sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
        int st = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, 0);
        int pct = lvl < 0 ? -1 : lvl * 100 / sc;
        if (st == android.os.BatteryManager.BATTERY_STATUS_CHARGING) return "Charging  " + pct + "%";
        if (st == android.os.BatteryManager.BATTERY_STATUS_FULL) return "Charged";
        return pct >= 0 ? "Battery  " + pct + "%" : "";
    }

    // ---------------------------------------------------------------- music cover

    private android.media.session.MediaController music;
    private android.media.session.MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;
    private final android.media.session.MediaController.Callback musicCb = new android.media.session.MediaController.Callback() {
        @Override public void onMetadataChanged(android.media.MediaMetadata m) { musicChanged(); }
        @Override public void onPlaybackStateChanged(android.media.session.PlaybackState st) { musicChanged(); }
        @Override public void onSessionDestroyed() { setMusic(null); }
    };
    private String lastTrack = "";

    private android.media.session.MediaSessionManager msm() { return svc.getSystemService(android.media.session.MediaSessionManager.class); }
    private android.content.ComponentName listenerName() { return new android.content.ComponentName(svc, NotifService.class); }

    private static boolean playing(android.media.session.MediaController c) {
        android.media.session.PlaybackState st = c.getPlaybackState();
        return st != null && (st.getState() == android.media.session.PlaybackState.STATE_PLAYING
                || st.getState() == android.media.session.PlaybackState.STATE_BUFFERING);
    }

    /** Pick the session that is playing right now (null if nothing plays or the option is off). */
    private android.media.session.MediaController findPlaying() {
        if (!LockStyles.musicCover(svc)) return null;
        try {
            for (android.media.session.MediaController c : msm().getActiveSessions(listenerName()))
                if (playing(c)) return c;
        } catch (Exception ignored) {}
        return null;
    }

    private void watchMusic() {
        setMusicQuiet(findPlaying());
        if (sessionsListener != null || !LockStyles.musicCover(svc)) return;
        sessionsListener = list -> root_post(() -> {
            if (root == null) return;
            android.media.session.MediaController p = findPlaying();
            if (p != null && (music == null || !p.getSessionToken().equals(music.getSessionToken()))) setMusic(p);
        }, 0);
        try { msm().addOnActiveSessionsChangedListener(sessionsListener, listenerName()); } catch (Exception e) { sessionsListener = null; }
    }

    private void unwatchMusic() {
        if (music != null) { try { music.unregisterCallback(musicCb); } catch (Exception ignored) {} music = null; }
        if (sessionsListener != null) { try { msm().removeOnActiveSessionsChangedListener(sessionsListener); } catch (Exception ignored) {} sessionsListener = null; }
    }

    private void setMusicQuiet(android.media.session.MediaController c) {
        if (music != null) { try { music.unregisterCallback(musicCb); } catch (Exception ignored) {} }
        music = c;
        lastTrack = trackKey();
        if (c != null) c.registerCallback(musicCb, new android.os.Handler(android.os.Looper.getMainLooper()));
    }

    private void setMusic(android.media.session.MediaController c) {
        setMusicQuiet(c);
        if (root != null && pinPad == null) { populate(); clean(); }
    }

    private String trackKey() {
        if (music == null || music.getMetadata() == null) return "";
        android.media.MediaMetadata m = music.getMetadata();
        return m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) + "|" + playing(music);
    }

    /** Redraw only when the track or play/pause state actually changes (each redraw flashes the e-ink panel). */
    private void musicChanged() {
        String k = trackKey();
        if (k.equals(lastTrack)) return;
        lastTrack = k;
        if (root != null && pinPad == null) { populate(); clean(); }
    }

    private View musicPanel() {
        LinearLayout p = new LinearLayout(svc);
        p.setOrientation(LinearLayout.VERTICAL);
        p.setGravity(Gravity.CENTER_HORIZONTAL);
        android.media.MediaMetadata m = music.getMetadata();
        android.graphics.Bitmap art = null;
        String title = "", artist = "", album = "";
        if (m != null) {
            for (String key : new String[]{android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, android.media.MediaMetadata.METADATA_KEY_ART,
                    android.media.MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
                if (art == null) art = m.getBitmap(key);
            }
            title = nz(m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE));
            artist = nz(m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST));
            if (artist.isEmpty()) artist = nz(m.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM_ARTIST));
            album = nz(m.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM));
        }
        p.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
        FrameLayout frame = new FrameLayout(svc);
        frame.setBackground(Ui.box(svc, 12, false));
        frame.setPadding(dp(6), dp(6), dp(6), dp(6));
        ImageView cover = new ImageView(svc);
        if (art != null) {
            cover.setImageBitmap(ArtCover.grayscale(art));
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        } else {
            cover.setImageDrawable(svc.getDrawable(R.drawable.i_music));
            cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
            cover.setPadding(dp(60), dp(60), dp(60), dp(60));
        }
        frame.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        int side = Math.min(width - dp(44), (int) (height * 0.40f));
        p.addView(frame, new LinearLayout.LayoutParams(side, side));
        TextView t = centered(title.isEmpty() ? "Playing" : title, 21, Ui.INK);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setMaxLines(2); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        p.addView(t, fill(dp(20)));
        String sub = artist.isEmpty() ? album : (album.isEmpty() ? artist : artist + " \u00B7 " + album);
        if (!sub.isEmpty()) { TextView a = centered(sub, 15, Ui.MUTED); a.setMaxLines(1); a.setEllipsize(android.text.TextUtils.TruncateAt.END); p.addView(a, fill(dp(6))); }
        String app = "";
        try { app = svc.getPackageManager().getApplicationLabel(svc.getPackageManager().getApplicationInfo(music.getPackageName(), 0)).toString(); } catch (Exception ignored) {}
        if (!app.isEmpty()) p.addView(centered(app, 13, Ui.MUTED), fill(dp(4)));

        LinearLayout ctl = new LinearLayout(svc);
        ctl.setGravity(Gravity.CENTER);
        boolean isPlaying = playing(music);
        android.media.session.MediaController.TransportControls tc = music.getTransportControls();
        ctl.addView(mediaButton(R.drawable.i_prev, false, v -> tc.skipToPrevious()));
        ctl.addView(mediaButton(isPlaying ? R.drawable.i_pause : R.drawable.i_play, true, v -> { if (playing(music)) tc.pause(); else tc.play(); }));
        ctl.addView(mediaButton(R.drawable.i_next, false, v -> tc.skipToNext()));
        p.addView(ctl, fill(dp(24)));
        p.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
        return p;
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }

    private View mediaButton(int icon, boolean primary, View.OnClickListener l) {
        FrameLayout b = new FrameLayout(svc);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        g.setColor(primary ? Ui.INK : Ui.PAPER); g.setStroke(dp(2), Ui.INK);
        b.setBackground(g);
        ImageView i = Ui.icon(svc, icon, primary ? Ui.PAPER : Ui.INK, primary ? 34 : 28);
        b.addView(i, new FrameLayout.LayoutParams(dp(primary ? 34 : 28), dp(primary ? 34 : 28), Gravity.CENTER));
        b.setOnClickListener(l);
        int sz = dp(primary ? 76 : 60);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
        lp.setMargins(dp(14), 0, dp(14), 0);
        b.setLayoutParams(lp);
        return b;
    }

    // ---------------------------------------------------------------- to-do list

    private LinearLayout todoBox;

    private View todoList() {
        ScrollView sv = new ScrollView(svc);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        todoBox = new LinearLayout(svc);
        todoBox.setOrientation(LinearLayout.VERTICAL);
        todoBox.setPadding(0, dp(18), 0, dp(6));
        sv.addView(todoBox, new ViewGroup.LayoutParams(-1, -2));
        fillTodos(java.util.Collections.emptyList(), false);
        if (LockStyles.todoHabits(svc)) {
            new Thread(() -> {
                List<String> h = LockStyles.openHabits(svc);
                root_post(() -> { if (todoBox != null && root != null) { fillTodos(h, true); clean(); } }, 0);
            }).start();
        }
        return sv;
    }

    private List<String> lastHabits = java.util.Collections.emptyList();

    private void fillTodos(List<String> habits, boolean habitsLoaded) {
        if (habitsLoaded) lastHabits = habits;
        todoBox.removeAllViews();
        List<String[]> items = LockStyles.todos(svc);
        int open = 0;
        for (String[] it : items) if (it[1].equals("0")) open++;
        TextView head = Ui.text(svc, "To-dos", 24, Ui.INK);
        head.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        todoBox.addView(head, wrap(0));
        if (items.isEmpty() && lastHabits.isEmpty())
            todoBox.addView(Ui.text(svc, "No to-dos. Add some in the Lock screen app.", 16, Ui.MUTED), wrap(dp(14)));
        for (int k = 0; k < items.size(); k++) if (items.get(k)[1].equals("0")) todoBox.addView(todoRow(items, k), fill(dp(12)));
        if (!lastHabits.isEmpty()) {
            TextView hh = Ui.text(svc, "Habits today", 15, Ui.MUTED);
            todoBox.addView(hh, wrap(dp(24)));
            for (String h : lastHabits) todoBox.addView(checkRow(h, false, null), fill(dp(10)));
        }
        if (open < items.size()) {
            TextView fh = Ui.text(svc, "Finished", 15, Ui.MUTED);
            todoBox.addView(fh, wrap(dp(24)));
            for (int k = 0; k < items.size(); k++) if (items.get(k)[1].equals("1")) todoBox.addView(todoRow(items, k), fill(dp(10)));
        }
    }

    private View todoRow(List<String[]> items, int k) {
        String[] it = items.get(k);
        return checkRow(it[0], it[1].equals("1"), v -> {
            it[1] = it[1].equals("1") ? "0" : "1";
            LockStyles.saveTodos(svc, items);
            fillTodos(lastHabits, false);
            clean();
        });
    }

    private View checkRow(String text, boolean done, View.OnClickListener tap) {
        LinearLayout r = new LinearLayout(svc);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        View box = new View(svc);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(5)); g.setStroke(dp(2), Ui.INK); g.setColor(done ? Ui.INK : Ui.PAPER);
        box.setBackground(g);
        r.addView(box, new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView t = Ui.text(svc, text, 18, done ? Ui.MUTED : Ui.INK);
        if (done) t.setPaintFlags(t.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, -2, 1f); tl.leftMargin = dp(14);
        r.addView(t, tl);
        r.setPadding(0, dp(4), 0, dp(4));
        if (tap != null) r.setOnClickListener(tap);
        return r;
    }

    private Runnable afterUnlock;

    /** Run r once the phone is unlocked (notification tap, Reply, an action that opens an app): asks for the PIN first. */
    void runAfterUnlock(Runnable r) {
        KeyguardManager km = svc.getSystemService(KeyguardManager.class);
        if (km != null && !km.isKeyguardLocked()) { hide(); clean(); r.run(); return; } // preview while unlocked
        afterUnlock = r;
        revealKeyguard();
    }

    /** Called on ACTION_USER_PRESENT: the real keyguard is gone. */
    Runnable takeAfterUnlock() {
        Runnable r = afterUnlock; afterUnlock = null;
        return r;
    }

    // ---------------------------------------------------------------- e-ink PIN pad (replaces the stock bouncer)

    private FrameLayout pinPad;
    private final StringBuilder pin = new StringBuilder();
    private LinearLayout dots;
    private TextView pinMsg;
    private boolean unlocking;
    private long padShownAt;

    /**
     * Slide-up / long-press / notification tap. A secure keyguard gets our own PIN pad (our layer stays up, so the stock
     * lock screen never shows); an insecure one is dismissed underneath us and our layer goes on ACTION_USER_PRESENT.
     */
    private void revealKeyguard() {
        if (root == null) { revealStockKeyguard(); return; }
        KeyguardManager kmp = svc.getSystemService(KeyguardManager.class);
        if (kmp != null && !kmp.isKeyguardLocked()) { hide(); clean(); return; } // preview while unlocked
        if (pinPad != null) return;
        if (kmp == null || kmp.isKeyguardSecure()) { showPinPad(); return; }
        try {
            PlatformControls.dismissKeyguard();
            final int page = pageNo;
            root_post(() -> { if (root != null && pageNo == page && kmp.isKeyguardLocked()) revealStockKeyguard(); }, 3000);
        } catch (SecurityException e) {
            revealStockKeyguard();
        }
    }

    private void showPinPad() {
        pin.setLength(0); unlocking = false;
        padShownAt = android.os.SystemClock.uptimeMillis();
        pinPad = new FrameLayout(svc);
        pinPad.setBackgroundColor(Ui.PAPER);
        pinPad.setClickable(true);
        LinearLayout col = new LinearLayout(svc);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(28), dp(70), dp(28), dp(24));
        pinPad.addView(col, new FrameLayout.LayoutParams(-1, -1));

        TextClock t = new TextClock(svc);
        t.setFormat12Hour("h:mm"); t.setFormat24Hour("HH:mm");
        t.setTextSize(44); t.setTextColor(Ui.INK);
        t.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        col.addView(t, new LinearLayout.LayoutParams(-1, -2));

        TextView title = Ui.text(svc, "Enter PIN", 20, Ui.INK);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2); tl.topMargin = dp(22);
        col.addView(title, tl);

        dots = new LinearLayout(svc);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(-1, dp(30)); dl.topMargin = dp(16);
        col.addView(dots, dl);

        pinMsg = Ui.text(svc, "or use your fingerprint", 14, Ui.MUTED);
        pinMsg.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(-1, -2); ml.topMargin = dp(8);
        col.addView(pinMsg, ml);

        col.addView(new View(svc), new LinearLayout.LayoutParams(-1, 0, 1f));
        String[][] keys = {{"1","2","3"},{"4","5","6"},{"7","8","9"},{"\u232B","0","OK"}};
        for (String[] row : keys) {
            LinearLayout r = new LinearLayout(svc);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER);
            for (String k : row) {
                TextView b = Ui.text(svc, k, k.length() == 1 && Character.isDigit(k.charAt(0)) ? 30 : 20, Ui.INK);
                b.setGravity(Gravity.CENTER);
                if (k.equals("OK")) {
                    b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                    b.setTextColor(Ui.PAPER);
                    b.setBackground(Ui.box(svc, 18, true));
                } else {
                    b.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
                    b.setBackground(Ui.box(svc, 18, false));
                }
                b.setOnClickListener(v -> onKey(k));
                LinearLayout.LayoutParams kl = new LinearLayout.LayoutParams(dp(92), dp(70));
                kl.setMargins(dp(9), dp(7), dp(9), dp(7));
                r.addView(b, kl);
            }
            col.addView(r, new LinearLayout.LayoutParams(-1, -2));
        }
        TextView cancel = Ui.text(svc, "Cancel", 16, Ui.INK);
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(dp(20), dp(14), dp(20), dp(6));
        cancel.setOnClickListener(v -> closePinPad());
        col.addView(cancel, new LinearLayout.LayoutParams(-2, -2));

        root.addView(pinPad, new FrameLayout.LayoutParams(-1, -1));
        updateEinkMode();
        renderDots();
    }

    private void closePinPad() {
        if (root != null && pinPad != null) root.removeView(pinPad);
        pinPad = null; pin.setLength(0); unlocking = false; afterUnlock = null;
        updateEinkMode(); // back to quality: einkMode cleans once
    }

    private void renderDots() {
        if (dots == null) return;
        dots.removeAllViews();
        int n = Math.max(4, pin.length());
        for (int i = 0; i < n; i++) {
            View d = new View(svc);
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            g.setStroke(dp(1.5f), Ui.INK);
            g.setColor(i < pin.length() ? Ui.INK : Ui.PAPER);
            d.setBackground(g);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(14), dp(14));
            lp.setMargins(dp(7), 0, dp(7), 0);
            dots.addView(d, lp);
        }
    }

    private void onKey(String k) {
        if (unlocking) return;
        // ignore the tail of the swipe that opened the pad
        if (android.os.SystemClock.uptimeMillis() - padShownAt < 600) return;
        if (k.equals("OK")) { submitPin(); return; }
        if (k.equals("\u232B")) { if (pin.length() > 0) pin.setLength(pin.length() - 1); }
        else if (pin.length() < 16) pin.append(k);
        if (pinMsg != null) { pinMsg.setText("or use your fingerprint"); pinMsg.setTextColor(Ui.MUTED); }
        renderDots();
    }

    private void submitPin() {
        if (pin.length() < 4) { showPinError("PIN is at least 4 digits"); return; }
        unlocking = true;
        final String entered = pin.toString();
        pinMsg.setText("Unlocking\u2026"); pinMsg.setTextColor(Ui.INK);
        final int page = pageNo;
        new Thread(() -> {
            final long result;
            try {
                result = PlatformControls.verifyPin(svc, entered);
            } catch (SecurityException e) {
                android.util.Log.w("EinkLock", "PIN verify unavailable, using the stock keyguard", e);
                if (Root.legacyAllowed(svc)) {
                    boolean legacy = legacyVerifyAndDismiss(entered);
                    root_post(() -> { if (legacy) hide(); else showPinError("Wrong PIN"); }, 0);
                } else {
                    root_post(this::revealStockKeyguard, 0);
                }
                return;
            }
            if (result != 0) {
                root_post(() -> showPinError(result > 0
                        ? "Too many attempts. Try again in " + ((result + 999) / 1000) + " s" : "Wrong PIN"), 0);
                return;
            }
            // Verified. Dismiss the keyguard under our layer; if it still wants its bouncer, type the same PIN into it.
            // Our layer stays until ACTION_USER_PRESENT (ShadeService hides it), so no stock frame is ever visible.
            KeyguardManager km = svc.getSystemService(KeyguardManager.class);
            try {
                PlatformControls.dismissKeyguard();
                Thread.sleep(600);
                boolean stillLocked = km != null && km.isKeyguardLocked();
                android.util.Log.i("EinkLock", "PIN verified; keyguard " + (stillLocked ? "still locked, typing into bouncer" : "dismissed"));
                if (stillLocked) {
                    PlatformControls.typeIntoFocusedWindow(entered);
                    Thread.sleep(500);
                    // the bouncer usually confirms a correct PIN by itself; Enter only if it is still waiting
                    if (km.isKeyguardLocked()) PlatformControls.typeIntoFocusedWindow("\n");
                }
            } catch (SecurityException | InterruptedException e) {
                android.util.Log.w("EinkLock", "keyguard dismiss failed", e);
            }
            root_post(() -> {
                if (root == null || pageNo != page) return;
                boolean locked = km != null && km.isKeyguardLocked();
                if (locked) android.util.Log.w("EinkLock", "still locked 5 s after a verified PIN: stock keyguard fallback");
                if (locked) revealStockKeyguard(); else hide();
            }, 5000);
        }).start();
    }
    private boolean legacyVerifyAndDismiss(String entered) {
        String out = Root.exec("cmd lock_settings verify --old " + entered);
        if (!out.contains("verified successfully")) return false;
        Root.exec("wm dismiss-keyguard");
        try { Thread.sleep(450); } catch (InterruptedException ignored) {}
        Root.exec("input text " + entered);
        try { Thread.sleep(500); } catch (InterruptedException ignored) {}
        KeyguardManager km = svc.getSystemService(KeyguardManager.class);
        if (km != null && km.isKeyguardLocked()) Root.exec("input keyevent 66");
        return true;
    }
    private void showPinError(String msg) {
        unlocking = false; pin.setLength(0); renderDots();
        if (pinMsg != null) { pinMsg.setText(msg); pinMsg.setTextColor(Ui.INK); }
    }

    /**
     * Last resort (PIN verification unavailable): swipe the system keyguard up so the stock PIN pad appears. Our layer
     * stops taking touches first so the gesture reaches the keyguard, and goes away only once the bouncer is up.
     */
    private void revealStockKeyguard() {
        if (root != null && rootLp != null) {
            rootLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            try { wm.updateViewLayout(root, rootLp); } catch (Exception ignored) {}
        }
        Path path = new Path();
        path.moveTo(width / 2f, height * 0.85f);
        path.lineTo(width / 2f, height * 0.25f);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 120, 220)).build();
        svc.dispatchGesture(g, null, null);
        root_post(() -> { hide(); clean(); }, 700);
    }

    private void notifyUserTouch() {
        if (wakeLightSent || root == null) return;
        wakeLightSent = true;
        try { svc.sendBroadcast(new android.content.Intent("EINK_WAKE_LIGHT")); } catch (Exception ignored) {}
    }

    /** Called by ShadeService when SystemUI reports fingerprint failure/help/lockout while locked. */
    void onBiometricFeedback(String message, boolean lockout) {
        final String msg = (message == null || message.isEmpty()) ? "Fingerprint not recognized" : message;
        root_post(() -> {
            if (root == null) return;
            notifyUserTouch();
            try {
                android.os.Vibrator vib = svc.getSystemService(android.os.Vibrator.class);
                if (vib != null && vib.hasVibrator()) {
                    vib.vibrate(android.os.VibrationEffect.createWaveform(new long[]{0, 35, 50, 35}, -1));
                }
            } catch (Exception ignored) {}
            final int seq = ++fpFeedbackSeq;
            if (pinPad != null && pinMsg != null) {
                pinMsg.setText(msg);
                pinMsg.setTextColor(Ui.INK);
                if (!lockout) {
                    root_post(() -> {
                        if (seq == fpFeedbackSeq && pinMsg != null && !unlocking) {
                            pinMsg.setText("or use your fingerprint");
                            pinMsg.setTextColor(Ui.MUTED);
                        }
                    }, 3000);
                }
            }
            say(msg, lockout ? 0 : 3000);
        }, 0);
    }

    private void attachHorizontalPager(View v, Runnable onNext, Runnable onPrev) {
        final int thresh = dp(36);
        final int slop = dp(10);
        v.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            boolean swiping;
            @Override public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX(); downY = e.getRawY(); swiping = false;
                        return false;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                        if (!swiping && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            swiping = true;
                            if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                        return swiping;
                    }
                    case MotionEvent.ACTION_UP:
                        if (swiping) {
                            float dx = e.getRawX() - downX;
                            if (dx < -thresh) onNext.run();
                            else if (dx > thresh) onPrev.run();
                            swiping = false;
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_CANCEL:
                        swiping = false;
                        return false;
                    default:
                        return false;
                }
            }
        });
    }

    /** Ask the e-ink controller for a temporary refresh mode (0 Regal .. 4 Hyper, -1 = back to normal). */
    private void einkMode(int mode) {
        if (mode == lastEinkMode) return;
        lastEinkMode = mode;
        android.util.Log.i("EinkLock", "EINK_OVERRIDE_MODE " + mode);
        svc.sendBroadcast(new android.content.Intent("EINK_OVERRIDE_MODE")
                .putExtra("mode", mode).putExtra("neutral", mode >= 0));
    }
    private int lastEinkMode = -2;
    static final int MODE_QUALITY = 0, MODE_FAST = 3;

    /** The owner's mode for this style; fast while an app's notifications are open or the PIN pad is up. */
    private void updateEinkMode() {
        if (root == null) { einkMode(-1); return; }
        einkMode(pinPad != null || openApp != null ? MODE_FAST : LockStyles.refreshMode(svc, reading ? "book" : style));
    }

    private void clean() {
        root_post(() -> svc.sendBroadcast(new android.content.Intent("EINK_FORCE_CLEAR").putExtra("auto", true)), 200);
    }

    private void root_post(Runnable r, long delay) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(r, delay);
    }

    private android.content.SharedPreferences prefs() {
        return LockStyles.prefs(svc);
    }

    /** The weather line comes from the Weather app's forecast; refresh it when it is over half an hour old. */
    private void fetchWeatherAsync() {
        if (!LockStyles.isUserUnlocked(svc) || Weather.fresh(svc)) return;
        Weather.refreshAsync(svc, f -> {
            TextView wv = weatherView;
            if (f != null && wv != null) wv.setText(Weather.lockLine(f));
        });
    }

    // ---------------------------------------------------------------- notification cards

    /** A notification in Android's own layout, the one the stock shade shows, on a white card with a black outline. */
    static final class StockCard {
        /** Corners of the stock shade's cards: the ends of a group are round, the cards inside it nearly square. */
        private static final float ROUND_DP = 28, SQUARE_DP = 4, STROKE_DP = 1.5f;
        /** SystemUI's notification_max_height, notification_2025_min_height, and ..._before_s for an app's own layout. */
        private static final float OPEN_DP = 358, CLOSED_DP = 72, CLOSED_CUSTOM_DP = 106;

        /** A button or link inside the notification; {@code action} is null when it isn't one of the notification's actions. */
        interface Tap { void on(Notification.Action action, PendingIntent intent); }

        private StockCard() {}

        static GradientDrawable segment(Context c, boolean first, boolean last) {
            float t = Ui.dp(c, first ? ROUND_DP : SQUARE_DP), b = Ui.dp(c, last ? ROUND_DP : SQUARE_DP);
            GradientDrawable g = new GradientDrawable();
            g.setColor(Ui.PAPER);
            g.setCornerRadii(new float[] {t, t, t, t, b, b, b, b});
            g.setStroke(Ui.dp(c, STROKE_DP), Ui.INK);
            return g;
        }

        /** @param toggle opens or closes the card, or null if there is nothing more to show
         *  @throws RuntimeException if the app's own layout can't be shown here */
        static ViewGroup create(Context svc, StatusBarNotification sbn, boolean open, Runnable toggle, Tap tap) {
            Context c = new ContextThemeWrapper(svc, android.R.style.Theme_DeviceDefault_DayNight);
            final Notification.Action[] actions = sbn.getNotification().actions;
            Notification n = sbn.getNotification().clone();
            n.color = Color.BLACK;
            n.extras.putBoolean(Notification.EXTRA_COLORIZED, false);
            Notification.Builder b = Notification.Builder.recoverBuilder(c, n);
            RemoteViews views = open ? b.createBigContentView() : null;
            if (views == null) views = b.createContentView();

            // These layouts count on the shade to limit their height; without a limit some fill the whole screen.
            float font = Math.max(1f, svc.getResources().getConfiguration().fontScale);
            final int limit = Ui.dp(svc, font * (open ? OPEN_DP : n.contentView != null ? CLOSED_CUSTOM_DP : CLOSED_DP));
            FrameLayout card = new FrameLayout(svc) {
                @Override protected void onMeasure(int w, int h) {
                    super.onMeasure(w, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
                }
            };
            View v = views.apply(c, card, (view, intent, response) -> {
                Object i = view.getTag(com.android.internal.R.id.notification_action_index_tag);
                boolean known = i instanceof Integer && actions != null && (Integer) i >= 0 && (Integer) i < actions.length;
                tap.on(known ? actions[(Integer) i] : null, intent);
                return true;
            });
            View button = v.findViewById(com.android.internal.R.id.expand_button);
            if (button instanceof NotificationExpandButton) {
                ((NotificationExpandButton) button).setExpanded(open);
                button.setVisibility(toggle != null ? View.VISIBLE : View.GONE);
                if (toggle != null) {
                    button.setOnClickListener(x -> toggle.run());
                    View around = v.findViewById(com.android.internal.R.id.expand_button_touch_container);
                    if (around != null) around.setOnClickListener(x -> toggle.run());
                }
            }
            card.addView(v, new FrameLayout.LayoutParams(-1, -2));
            card.setClipToOutline(true);
            return card;
        }
    }
}
