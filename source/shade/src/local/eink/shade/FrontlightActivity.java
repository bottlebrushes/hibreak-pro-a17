package local.eink.shade;

import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/** High-contrast e-ink dual Cool + Warm frontlight controller launched from Quick Settings. */
public final class FrontlightActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private SeekBar coolBar, warmBar;
    private TextView offBtn, autoBtn;

    private static int rawToPct(int raw) {
        return (int) Math.round(Math.sqrt(Math.max(0, raw) / 254.0) * 100);
    }

    private static int pctToRaw(int p) {
        return (int) Math.round(254 * (p / 100.0) * (p / 100.0));
    }

    private int level(String ch) {
        return Settings.Global.getInt(getContentResolver(), "eink_light_" + ch, 0);
    }

    private void sendLight(Intent i) {
        sendBroadcast(i.setAction("EINK_SET_LIGHT"));
    }

    private boolean autoLight() {
        return Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
    }

    private void setAutoLight(boolean on) {
        if (on == autoLight()) return;
        Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE,
                on ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                   : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
        syncButtons();
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        getWindow().setStatusBarColor(Ui.PAPER);
        getWindow().setNavigationBarColor(Ui.PAPER);
        WindowInsetsController ctrl = getWindow().getDecorView().getWindowInsetsController(); // creates the decor view
        if (ctrl != null) {
            ctrl.setSystemBarsAppearance(
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }

        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(Ui.PAPER);
        final int pad = Ui.dp(this, 16);
        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(pad + sys.left, pad + sys.top, pad + sys.right, pad + sys.bottom);
            return WindowInsets.CONSUMED;
        });
        outer.setOnClickListener(v -> finishNow());

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.box(this, 16, false));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 16));
        card.setOnClickListener(v -> {});

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, "Front light", 18, Ui.INK);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView done = Ui.text(this, "Done", 15, Ui.INK);
        done.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        done.setBackground(Ui.box(this, 8, false));
        done.setOnClickListener(v -> finishNow());
        head.addView(done);
        card.addView(head);

        coolBar = makeSlider();
        warmBar = makeSlider();
        offBtn = pill("Off", v -> {
            boolean on = level("cold") + level("warm") > 0;
            setAutoLight(false);
            sendLight(new Intent().putExtra("preset", on ? "off" : "on"));
            main.postDelayed(this::syncBars, 350);
        });
        autoBtn = pill("Auto", v -> setAutoLight(!autoLight()));

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
        rlp.topMargin = Ui.dp(this, 14);
        card.addView(lightRow("Cool", coolBar, "cold", offBtn), rlp);

        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(-1, -2);
        wlp.topMargin = Ui.dp(this, 8);
        card.addView(lightRow("Warm", warmBar, "warm", autoBtn), wlp);

        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        String[][] ps = {{"day", "Day"}, {"reading", "Read"}, {"evening", "Evening"}, {"bedtime", "Bedtime"}};
        for (int i = 0; i < ps.length; i++) {
            final String id = ps[i][0];
            TextView b = pill(ps[i][1], v -> {
                setAutoLight(false);
                sendLight(new Intent().putExtra("preset", id));
                main.postDelayed(this::syncBars, 350);
            });
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, Ui.dp(this, 42), 1f);
            if (i > 0) plp.leftMargin = Ui.dp(this, 8);
            presets.addView(b, plp);
        }
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(-1, -2);
        prlp.topMargin = Ui.dp(this, 14);
        card.addView(presets, prlp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        outer.addView(card, clp);
        setContentView(outer);
        syncBars();
    }

    private TextView pill(String label, View.OnClickListener l) {
        TextView b = Ui.text(this, label, 15, Ui.INK);
        b.setGravity(Gravity.CENTER);
        b.setBackground(Ui.box(this, 8, false));
        b.setOnClickListener(l);
        return b;
    }

    private SeekBar makeSlider() {
        SeekBar b = new SeekBar(this);
        b.setMax(100);
        GradientDrawable line = new GradientDrawable();
        line.setColor(Ui.INK);
        line.setSize(1, Ui.dp(this, 2));
        b.setProgressDrawable(new InsetDrawable(line, 0, Ui.dp(this, 19), 0, Ui.dp(this, 19)));
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Ui.PAPER);
        thumb.setStroke(Ui.dp(this, 2), Ui.INK);
        thumb.setSize(Ui.dp(this, 16), Ui.dp(this, 16));
        b.setThumb(thumb);
        b.setSplitTrack(false);
        return b;
    }

    private View lightRow(String name, SeekBar bar, String channel, View button) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = Ui.text(this, name, 13, Ui.INK);
        label.setGravity(Gravity.CENTER);
        row.addView(label, new LinearLayout.LayoutParams(Ui.dp(this, 44), -2));

        TextView minus = Ui.text(this, "\u2212", 20, Ui.INK);
        TextView plus = Ui.text(this, "+", 20, Ui.INK);
        for (TextView b : new TextView[]{minus, plus}) {
            b.setGravity(Gravity.CENTER);
            b.setBackground(Ui.box(this, 6, false));
        }
        minus.setOnClickListener(v -> {
            setAutoLight(false);
            bar.setProgress(Math.max(0, bar.getProgress() - 6));
            sendLight(new Intent().putExtra(channel, pctToRaw(bar.getProgress())));
        });
        plus.setOnClickListener(v -> {
            setAutoLight(false);
            bar.setProgress(Math.min(100, bar.getProgress() + 6));
            sendLight(new Intent().putExtra(channel, pctToRaw(bar.getProgress())));
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34));
        blp.leftMargin = Ui.dp(this, 6);
        blp.rightMargin = Ui.dp(this, 6);
        row.addView(minus, blp);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (fromUser) sendLight(new Intent().putExtra(channel, pctToRaw(p)));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { setAutoLight(false); }
            @Override public void onStopTrackingTouch(SeekBar s) { main.postDelayed(FrontlightActivity.this::syncButtons, 300); }
        });
        row.addView(bar, new LinearLayout.LayoutParams(0, Ui.dp(this, 40), 1f));

        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(Ui.dp(this, 34), Ui.dp(this, 34));
        plp.leftMargin = Ui.dp(this, 6);
        plp.rightMargin = Ui.dp(this, 6);
        row.addView(plus, plp);

        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(Ui.dp(this, 68), Ui.dp(this, 38));
        olp.leftMargin = Ui.dp(this, 8);
        row.addView(button, olp);
        return row;
    }

    private void syncBars() {
        if (coolBar != null) coolBar.setProgress(rawToPct(level("cold")));
        if (warmBar != null) warmBar.setProgress(rawToPct(level("warm")));
        syncButtons();
    }

    private void syncButtons() {
        if (offBtn != null) offBtn.setText(level("cold") + level("warm") > 0 ? "Off" : "On");
        if (autoBtn != null) {
            boolean a = autoLight();
            autoBtn.setBackground(Ui.box(this, 8, a));
            autoBtn.setTextColor(a ? Ui.PAPER : Ui.INK);
        }
    }

    private void finishNow() {
        finish();
        overridePendingTransition(0, 0);
    }

    @Override protected void onPause() {
        super.onPause();
        if (isFinishing()) overridePendingTransition(0, 0);
    }
}
